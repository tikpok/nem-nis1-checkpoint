package org.nem.nis.checkpoint;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.*;
import org.hibernate.SessionFactory;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.nem.core.crypto.*;
import org.nem.core.model.*;
import org.nem.core.model.mosaic.*;
import org.nem.core.model.namespace.*;
import org.nem.core.model.primitive.*;
import org.nem.core.serialization.DeserializationContext;
import org.nem.core.time.TimeInstant;
import org.nem.nis.cache.*;
import org.nem.nis.cache.DefaultNisCache.DefaultNisCacheCopy;
import org.nem.nis.dao.*;
import org.nem.nis.mappers.*;
import org.nem.nis.state.ReadOnlyAccountState;
import org.nem.nis.test.NisCacheFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.hibernate4.HibernateTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

public class CheckpointRestartITCase {
	private static final int NUM_BLOCKS = Math.max(380, Integer.getInteger("checkpoint.test.blocks", 380));
	private static final String FUNDED_TEST_NET_KEY = "a19b6703da86ea9b09fba1d1f5be83f0f77dae11d946d4b4175845225e0254d0";
	private static final NamespaceId NAMESPACE = new NamespaceId("checkpoint");
	private static final MosaicId MOSAIC = new MosaicId(NAMESPACE, "test");
	private static final String LOCAL_PEERS = "{\"knownPeers\":[{\"endpoint\":{\"host\":\"127.0.0.1\",\"port\":17890,\"protocol\":\"http\"},"
			+ "\"identity\":{\"name\":\"isolated-fixture\",\"public-key\":\"7C814B3B44B1A98B917D223D81A9FF36A3EBA9DC784634FA93627A29B56C235D\"}}]}";

	@Rule
	public final TemporaryFolder folder = new TemporaryFolder();

	@Test
	public void restartsWithDeltaAndReactivatesConfiguredDelegation() throws Exception {
		final Path node = this.folder.getRoot().toPath();
		final int httpPort = freePort();
		final int websocketPort = freePort();
		final Path checkpoint = node.resolve("nis/data/checkpoint/testnet");
		Files.writeString(node.resolve("peers-config_testnet.json"), LOCAL_PEERS);
		this.configure(node, httpPort, websocketPort, null, List.of(), true);
		final Run initial = this.runNode(node, httpPort, "initial", 1, List.of(), Stop.SIGNAL);
		Assert.assertTrue(initial.log, initial.log.contains("restored height 0, executed 1 blocks"));
		Assert.assertEquals(1, generationFiles(checkpoint).size());

		NetworkInfos.setDefault(null);
		NetworkInfos.setDefault(NetworkInfos.getTestNetworkInfo());
		final KeyPair remote = new KeyPair();
		try {
			this.appendChain(node, List.of(remote), NUM_BLOCKS);
		} finally {
			NetworkInfos.setDefault(null);
		}
		final byte[] databaseBefore = databaseDigest(node);
		this.configure(node, httpPort, websocketPort, null, List.of(remote.getPrivateKey()), true);
		final List<String> delegates = List.of(toTestnetAddress(remote));
		final Path first = generationFiles(checkpoint).get(0);
		final byte[] original = Files.readAllBytes(first);
		this.runNode(node, httpPort, "forced-stop", NUM_BLOCKS + 1, delegates, Stop.FORCE);
		Assert.assertEquals(1, generationFiles(checkpoint).size());
		Assert.assertArrayEquals(original, Files.readAllBytes(first));
		final Run restored = this.runNode(node, httpPort, "delta", NUM_BLOCKS + 1, delegates, Stop.HTTP);
		Assert.assertTrue(restored.log, restored.log.contains("restored height 1, executed " + NUM_BLOCKS + " blocks"));
		Assert.assertEquals(2, generationFiles(checkpoint).size());

		final Run sameHeight = this.runNode(node, httpPort, "same-height", NUM_BLOCKS + 1, delegates, Stop.HTTP);
		Assert.assertTrue(sameHeight.log, sameHeight.log.contains("executed 0 blocks"));
		Assert.assertEquals(restored.score, sameHeight.score);

		final List<Path> generations = generationFiles(checkpoint);
		final byte[] deltaCheckpoint = Files.readAllBytes(generations.get(1));
		Files.write(generations.get(1), new byte[]{
				0
		}, StandardOpenOption.APPEND);
		final Run previous = this.runNode(node, httpPort, "previous", NUM_BLOCKS + 1, delegates, Stop.HTTP);
		Assert.assertTrue(previous.log, previous.log.contains("restored height 1, executed " + NUM_BLOCKS + " blocks"));
		Assert.assertEquals(restored.score, previous.score);

		for (final Path path : generationFiles(checkpoint)) {
			Files.write(path, new byte[]{
					0
			}, StandardOpenOption.APPEND);
		}
		final Run fallback = this.runNode(node, httpPort, "full", NUM_BLOCKS + 1, delegates, Stop.HTTP);
		Assert.assertTrue(fallback.log, fallback.log.contains("restored height 0, executed " + (NUM_BLOCKS + 1) + " blocks"));
		Assert.assertEquals(restored.score, fallback.score);
		Assert.assertEquals(restored.account, fallback.account);

		this.configure(node, httpPort, websocketPort, null, List.of(remote.getPrivateKey()), false);
		final Run legacy = this.runNode(node, httpPort, "legacy", NUM_BLOCKS + 1, delegates, Stop.HTTP);
		Assert.assertEquals(restored.score, legacy.score);
		Assert.assertEquals(restored.account, legacy.account);
		Assert.assertArrayEquals(databaseBefore, databaseDigest(node));
		final List<Path> files = generationFiles(checkpoint);
		for (final Path path : files) {
			System.out.printf("checkpoint fixture height=%d, file=%s, bytes=%d%n", NUM_BLOCKS + 1, path.getFileName(), Files.size(path));
		}
		NetworkInfos.setDefault(NetworkInfos.getTestNetworkInfo());
		try {
			final NisCache deltaCache = loadPublishedCache(deltaCheckpoint);
			final NisCache fullCache = loadPublishedCache(Files.readAllBytes(files.get(1)));
			Assert.assertEquals(accountKeys(fullCache), accountKeys(deltaCache));
			Assert.assertEquals(accountStateKeys(fullCache), accountStateKeys(deltaCache));
		} finally {
			NetworkInfos.setDefault(null);
		}
	}

	@Test
	public void restartsWithTwoConfiguredAndThreeWalletRegisteredDelegates() throws Exception {
		final Path node = this.folder.getRoot().toPath();
		final Path checkpoint = node.resolve("nis/data/checkpoint/testnet");
		final int httpPort = freePort();
		final int websocketPort = freePort();
		Files.writeString(node.resolve("peers-config_testnet.json"), LOCAL_PEERS);
		this.configure(node, httpPort, websocketPort, null, List.of(), true);
		this.runNode(node, httpPort, "five-delegates-initial", 1, List.of(), Stop.HTTP);
		Assert.assertEquals(1, generationFiles(checkpoint).size());

		// Allow the four accounts funded after Nemesis to vest their balances before testing harvesting.
		final int blocks = 2000;
		final List<KeyPair> remotes = List.of(new KeyPair(), new KeyPair(), new KeyPair(), new KeyPair(), new KeyPair());
		NetworkInfos.setDefault(null);
		NetworkInfos.setDefault(NetworkInfos.getTestNetworkInfo());
		try {
			this.appendChain(node, remotes, blocks);
		} finally {
			NetworkInfos.setDefault(null);
		}
		final List<String> delegates = remotes.stream().map(CheckpointRestartITCase::toTestnetAddress).collect(Collectors.toList());
		this.configure(node, httpPort, websocketPort, remotes.get(0).getPrivateKey(), List.of(remotes.get(1).getPrivateKey()), true);
		final Path secret = Files.createFile(node.resolve("harvester-store.key"),
				PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		final byte[] key = new byte[32];
		new SecureRandom().nextBytes(key);
		Files.write(secret, key);
		Files.writeString(node.resolve("config-user.properties"), "nis.harvesterStore.keyFile = " + secret + "\n",
				StandardOpenOption.APPEND);

		final Run delta = this.runNode(node, httpPort, "five-delegates-delta", blocks + 1, delegates, Stop.HTTP, client -> {
			for (final KeyPair remote : remotes.subList(2, remotes.size())) {
				requestHarvester(client, httpPort, "unlock", remote.getPrivateKey());
			}
		});
		Assert.assertTrue(delta.log, delta.log.contains("restored height 1, executed " + blocks + " blocks"));
		Assert.assertEquals(2, generationFiles(checkpoint).size());
		final Path registrations = node.resolve("nis/data/harvester-keys/testnet/delegates.dat");
		Assert.assertTrue(Files.isRegularFile(registrations));
		Assert.assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(registrations)));

		final Run restored = this.runNode(node, httpPort, "five-delegates-same-height", blocks + 1, delegates, Stop.HTTP);
		Assert.assertTrue(restored.log, restored.log.contains("restored height " + (blocks + 1) + ", executed 0 blocks"));
		Assert.assertEquals(delta.score, restored.score);

		final List<String> remaining = delegates.subList(0, 4);
		this.runNode(node, httpPort, "four-delegates-after-lock", blocks + 1, remaining, Stop.HTTP,
				client -> requestHarvester(client, httpPort, "lock", remotes.get(4).getPrivateKey()));
		this.runNode(node, httpPort, "four-delegates-after-restart", blocks + 1, remaining, Stop.HTTP, client -> {
			final HttpResponse<String> locked = send(client, httpPort, "/account/get?address=" + delegates.get(4), false);
			Assert.assertEquals(200, locked.statusCode());
			Assert.assertTrue(locked.body().contains("\"status\":\"LOCKED\""));
		});
	}

	private static String toTestnetAddress(final KeyPair remote) {
		return Address.fromPublicKey(NetworkInfos.getTestNetworkInfo().getVersion(), remote.getPublicKey()).getEncoded();
	}

	private static byte[] databaseDigest(final Path node) throws Exception {
		final MessageDigest digest = MessageDigest.getInstance("SHA-256");
		try (final Connection connection = DriverManager
				.getConnection("jdbc:h2:" + node.resolve("nis/data/nis5_testnet") + ";IFEXISTS=TRUE", "", "");
				final Statement statement = connection.createStatement();
				final DataOutputStream out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
			final List<String> tables = new ArrayList<>();
			try (final ResultSet result = statement
					.executeQuery("SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='PUBLIC' ORDER BY TABLE_NAME")) {
				while (result.next()) {
					tables.add(result.getString(1));
				}
			}
			for (final String table : tables) {
				out.writeUTF(table);
				try (final ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM \"" + table.replace("\"", "\"\"") + "\"")) {
					result.next();
					out.writeLong(result.getLong(1));
				}
			}
			try (final ResultSet result = statement
					.executeQuery("SELECT height, blockHash, prevBlockHash, difficulty FROM blocks ORDER BY height")) {
				while (result.next()) {
					out.writeLong(result.getLong(1));
					out.write(result.getBytes(2));
					out.write(result.getBytes(3));
					out.writeLong(result.getLong(4));
				}
			}
			statement.execute("SHUTDOWN");
		}
		return digest.digest();
	}

	private static Map<Address, PublicKey> accountKeys(final ReadOnlyNisCache cache) {
		final Map<Address, PublicKey> keys = new TreeMap<>();
		for (final Account account : cache.getAccountCache().contents().asCollection()) {
			final Address address = account.getAddress();
			keys.put(address, address.getPublicKey());
		}
		return keys;
	}

	private static Map<Address, PublicKey> accountStateKeys(final ReadOnlyNisCache cache) {
		final Map<Address, PublicKey> keys = new TreeMap<>();
		for (final ReadOnlyAccountState state : cache.getAccountStateCache().contents().asCollection()) {
			final Address address = state.getAddress();
			keys.put(address, address.getPublicKey());
		}
		return keys;
	}

	private static NisCache loadPublishedCache(final byte[] data) throws IOException {
		try (final DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
			in.readInt();
			in.readInt();
			in.readUTF();
			in.readUTF();
			in.readUTF();
			in.readFully(new byte[32]);
			new CheckpointHeader(in);
			final DefaultNisCacheCopy cache = ((DefaultNisCache) NisCacheFactory.createReal()).copyForCheckpoint();
			cache.readCheckpoint(in);
			return cache;
		}
	}

	private void appendChain(final Path node, final List<KeyPair> remotes, final int blocks) throws Exception {
		final DriverManagerDataSource source = new DriverManagerDataSource(
				"jdbc:h2:" + node.resolve("nis/data/nis5_testnet") + ";IFEXISTS=TRUE", "", "");
		source.setDriverClassName("org.h2.Driver");
		final DefaultMosaicIdCache mosaicIds = new DefaultMosaicIdCache();
		final DefaultAccountCache accounts = new DefaultAccountCache();
		final Block nemesisBlock = NemesisBlock.fromResource(NetworkInfos.getDefault().getNemesisBlockInfo(),
				new DeserializationContext(accounts));
		final Account owner = new Account(new KeyPair(PrivateKey.fromHexString(FUNDED_TEST_NET_KEY)));
		final Account harvester = new Account(new KeyPair());
		final List<Account> additionalOwners = remotes.stream().skip(1).map(remote -> new Account(new KeyPair()))
				.collect(Collectors.toList());
		final SessionFactory sessions = SessionFactoryLoader.load(source);
		try {
			final BlockDao dao = new BlockDaoImpl(sessions, address -> Collections.emptyList(), mosaicIds);
			final NisModelToDbModelMapper mapper = new NisModelToDbModelMapper(new DefaultMapperFactory(mosaicIds)
					.createModelToDbModelMapper(new AccountDaoLookupAdapter(new AccountDaoImpl(sessions))));
			final TransactionTemplate transaction = new TransactionTemplate(new HibernateTransactionManager(sessions));
			Block parent = nemesisBlock;
			for (int i = 1; i <= blocks; ++i) {
				final Block block = new Block(harvester, parent, new TimeInstant(i * 60));
				if (1 == i) {
					final Transaction delegate = new ImportanceTransferTransaction(new TimeInstant(1), owner,
							ImportanceTransferMode.Activate, new Account(Address.fromPublicKey(remotes.get(0).getPublicKey())));
					addTransaction(block, delegate);
					addTransaction(block, new ProvisionNamespaceTransaction(new TimeInstant(2), owner, harvester, Amount.ZERO,
							new NamespaceIdPart(NAMESPACE.toString()), null));
					final MosaicDefinition definition = new MosaicDefinition(owner, MOSAIC, new MosaicDescriptor("test mosaic"),
							new DefaultMosaicProperties(new Properties()), null);
					addTransaction(block,
							new MosaicDefinitionCreationTransaction(new TimeInstant(3), owner, definition, harvester, Amount.ZERO));
					for (final Account additionalOwner : additionalOwners) {
						addTransaction(block,
								new TransferTransaction(new TimeInstant(4), owner, additionalOwner, Amount.fromNem(200_000), null));
					}
				} else if (2 == i) {
					final TransferTransactionAttachment attachment = new TransferTransactionAttachment();
					attachment.addMosaic(MOSAIC, Quantity.fromValue(2));
					addTransaction(block, new TransferTransaction(2, new TimeInstant(61), owner, harvester, Amount.fromNem(1), attachment));
					for (int j = 0; j < additionalOwners.size(); ++j) {
						final Account remote = new Account(Address.fromPublicKey(remotes.get(j + 1).getPublicKey()));
						addTransaction(block, new ImportanceTransferTransaction(new TimeInstant(62), additionalOwners.get(j),
								ImportanceTransferMode.Activate, remote));
					}
				}
				block.sign();
				transaction.execute(status -> {
					dao.save(mapper.map(block));
					return null;
				});
				parent = block;
			}
		} finally {
			sessions.close();
			try (final Connection connection = source.getConnection(); final Statement statement = connection.createStatement()) {
				statement.execute("SHUTDOWN");
			}
		}
	}

	private static void addTransaction(final Block block, final Transaction transaction) {
		transaction.setFee(Amount.fromNem(1));
		transaction.setDeadline(new TimeInstant(3600));
		transaction.sign();
		block.addTransaction(transaction);
	}

	private void configure(final Path node, final int httpPort, final int websocketPort, final PrivateKey bootKey,
			final List<PrivateKey> remotes, final boolean checkpoint) throws IOException {
		final String remoteKeys = remotes.stream().map(PrivateKey::toString).collect(Collectors.joining("|"));
		Files.writeString(node.resolve("config-user.properties"),
				String.join("\n", "nem.folder = " + node, "nem.network = testnet", "nem.httpPort = " + httpPort,
						"nem.websocketPort = " + websocketPort, "nem.maxThreads = 32", "nis.ipDetectionMode = Disabled",
						"nis.useNetworkTime = false", "nis.shouldAutoBoot = " + (null != bootKey || !remotes.isEmpty()),
						null == bootKey ? "" : "nis.bootKey = " + bootKey, "nis.shouldAutoHarvestOnBoot = true", "nis.unlockedLimit = 5",
						"nis.additionalHarvesterPrivateKeys = " + remoteKeys, "nis.checkpoint.enabled = " + checkpoint, ""));
	}

	private Run runNode(final Path node, final int port, final String label, final int height, final List<String> delegates,
			final Stop stop) throws Exception {
		return this.runNode(node, port, label, height, delegates, stop, client -> {
		});
	}

	private Run runNode(final Path node, final int port, final String label, final int height, final List<String> delegates,
			final Stop stop, final NodeAction action) throws Exception {
		final String classPath = Arrays
				.stream(System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"))
						.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)))
				.filter(path -> !path.endsWith("test-classes"))
				.collect(Collectors.joining(java.io.File.pathSeparator, node + java.io.File.pathSeparator, ""));
		final Path log = node.resolve(label + ".log");
		final long start = System.nanoTime();
		final Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx512m",
				"-Duser.home=" + node, "-cp", classPath, "org.nem.deploy.CommonStarter").directory(node.toFile()).redirectErrorStream(true)
						.redirectOutput(log.toFile()).start();
		final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build();
		try {
			this.awaitResponse(client, process, log, port, "/chain/height", false, "\"height\":" + height);
			action.run(client);
			if (!delegates.isEmpty()) {
				for (final String delegate : delegates) {
					this.awaitResponse(client, process, log, port, "/account/get?address=" + delegate, false, "\"status\":\"UNLOCKED\"");
				}
				this.awaitResponse(client, process, log, port, "/account/unlocked/info", true, "\"num-unlocked\":" + delegates.size());
				final HttpResponse<String> block = client.send(HttpRequest
						.newBuilder(URI.create("http://127.0.0.1:" + port + "/local/block/at")).header("Content-Type", "application/json")
						.timeout(Duration.ofSeconds(3)).POST(HttpRequest.BodyPublishers.ofString("{\"height\":3}")).build(),
						HttpResponse.BodyHandlers.ofString());
				Assert.assertEquals(block.body(), 200, block.statusCode());
				Assert.assertTrue(block.body(), block.body().contains("\"name\":\"test\""));
			}
			final long ready = System.nanoTime();
			final long cpuMillis = process.info().totalCpuDuration().map(Duration::toMillis).orElse(-1L);
			final String peakRss = peakRss(process);
			final String score = send(client, port, "/chain/score", false).body();
			final String account = send(client, port, "/account/get?address=TANPK2RGLCOXYNGLGEY2JYPWVJIDFMAEUAKRVPKU", false).body();
			final long stopStart = System.nanoTime();
			switch (stop) {
				case SIGNAL:
					process.destroy();
					break;
				case FORCE:
					process.destroyForcibly();
					break;
				default :
					Assert.assertEquals(200, send(client, port, "/shutdown", false).statusCode());
					break;
			}
			Assert.assertTrue("NIS did not stop: " + log, process.waitFor(40, TimeUnit.SECONDS));
			System.out.printf("checkpoint fixture mode=%s, height=%d, startupMs=%d, shutdownMs=%d, startupCpuMs=%d, peakRss=%s%n", label,
					height, TimeUnit.NANOSECONDS.toMillis(ready - start), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart),
					cpuMillis, peakRss);
			final String output = Files.readString(log);
			output.lines().filter(line -> line.contains("checkpoint startup timings") || line.contains("checkpoint staged"))
					.forEach(System.out::println);
			return new Run(output, score, account);
		} finally {
			if (process.isAlive()) {
				process.destroyForcibly();
				process.waitFor(10, TimeUnit.SECONDS);
			}
		}
	}

	private static void requestHarvester(final HttpClient client, final int port, final String operation, final PrivateKey key)
			throws Exception {
		final HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/account/" + operation))
				.header("Content-Type", "application/json").timeout(Duration.ofSeconds(4))
				.POST(HttpRequest.BodyPublishers.ofString("{\"value\":\"" + key + "\"}")).build();
		final HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
		Assert.assertEquals("harvester " + operation + " failed", 200, response.statusCode());
	}

	private static String peakRss(final Process process) {
		final Path status = Path.of("/proc", Long.toString(process.pid()), "status");
		try (final Stream<String> lines = Files.lines(status)) {
			return lines.filter(line -> line.startsWith("VmHWM:")).map(line -> line.substring(6).trim()).findFirst().orElse("unavailable");
		} catch (IOException e) {
			return "unavailable";
		}
	}

	private void awaitResponse(final HttpClient client, final Process process, final Path log, final int port, final String path,
			final boolean post, final String expected) throws Exception {
		final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
		while (process.isAlive() && System.nanoTime() < deadline) {
			try {
				final HttpResponse<String> response = send(client, port, path, post);
				if (200 == response.statusCode() && response.body().contains(expected)) {
					return;
				}
			} catch (final IOException e) {
				// Jetty may still be starting.
			}
			Thread.sleep(100);
		}
		Assert.fail("did not observe " + expected + " on " + path + "\n" + Files.readString(log));
	}

	private static HttpResponse<String> send(final HttpClient client, final int port, final String path, final boolean post)
			throws IOException, InterruptedException {
		final HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
				.timeout(Duration.ofSeconds(2));
		if (post) {
			builder.POST(HttpRequest.BodyPublishers.noBody());
		}
		return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static List<Path> generationFiles(final Path directory) throws IOException {
		try (final Stream<Path> paths = Files.list(directory)) {
			return paths.filter(path -> path.getFileName().toString().endsWith(".dat"))
					.sorted(Comparator.comparing(path -> path.getFileName().toString().replaceFirst("^checkpoint-[0-9]+-", "")))
					.collect(Collectors.toList());
		}
	}

	private static int freePort() throws IOException {
		try (final ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			return socket.getLocalPort();
		}
	}

	private enum Stop {
		SIGNAL, FORCE, HTTP
	}

	@FunctionalInterface
	private interface NodeAction {
		void run(HttpClient client) throws Exception;
	}

	private static final class Run {
		private final String log;
		private final String score;
		private final String account;

		private Run(final String log, final String score, final String account) {
			this.log = log;
			this.score = score;
			this.account = account;
		}
	}
}
