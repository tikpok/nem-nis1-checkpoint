package org.nem.nis.harvesting;

import java.io.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;
import java.util.logging.Logger;
import javax.crypto.Cipher;
import javax.crypto.spec.*;
import org.nem.core.crypto.Hashes;
import org.nem.core.crypto.KeyPair;
import org.nem.core.crypto.PrivateKey;
import org.nem.core.model.Account;
import org.nem.core.utils.HexEncoder;

/**
 * Local encrypted registrations received from delegated harvesters.
 */
public final class DelegatedHarvesterStore implements AutoCloseable {
	private static final Logger LOGGER = Logger.getLogger(DelegatedHarvesterStore.class.getName());
	private static final int MAGIC = 0x4e485331;
	private static final int KEY_SIZE = 32;
	private static final int NONCE_SIZE = 12;
	private static final int TAG_SIZE = 16;
	private static final int HEADER_SIZE = Integer.BYTES + NONCE_SIZE;
	private static final int MAX_SIZE = 4 * 1024 * 1024;
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final Set<PosixFilePermission> DIRECTORY_PERMISSIONS = PosixFilePermissions.fromString("rwx------");
	private static final Set<PosixFilePermission> FILE_PERMISSIONS = PosixFilePermissions.fromString("rw-------");

	private final Path directory;
	private final Path file;
	private final Path stops;
	private final byte[] associatedData;
	private final Map<Account, PrivateKey> registrations = new LinkedHashMap<>();
	private FileChannel lockChannel;
	private FileLock lock;
	private SecretKeySpec key;
	private boolean needsDirectorySync;
	// A failed rewrite must never put the removed key back into the automatic restore list.
	private boolean pendingRemoval;

	/**
	 * Creates a new store and reads the existing registrations. The store is unavailable when the key or the registrations cannot be read.
	 *
	 * @param directory The directory containing the registrations.
	 * @param keyFile The file containing the encryption key.
	 * @param network The network name.
	 */
	public DelegatedHarvesterStore(final Path directory, final Path keyFile, final String network) {
		this.directory = directory;
		this.file = directory.resolve("delegates.dat");
		this.stops = directory.resolve("stopped");
		this.associatedData = ("NIS harvester store v1/" + network).getBytes(StandardCharsets.UTF_8);
		try {
			Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(DIRECTORY_PERMISSIONS));
			require(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
					&& DIRECTORY_PERMISSIONS.equals(Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS)),
					"harvester store directory must have mode 0700");
			this.lockChannel = FileChannel.open(directory.resolve("delegates.lock"),
					Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
					PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS));
			this.lock = this.lockChannel.tryLock();
			require(null != this.lock, "harvester store is in use");
			Files.createDirectories(this.stops, PosixFilePermissions.asFileAttribute(DIRECTORY_PERMISSIONS));
			this.verifyStopsDirectory();
			forceDirectory(directory);
		} catch (final IOException | RuntimeException e) {
			LOGGER.warning("delegated harvester store is unavailable: " + e.getClass().getSimpleName());
			this.close();
			return;
		}

		// Keep the exclusive lock so Stop can still be recorded when the key or registrations cannot be read.
		try {
			this.key = readKey(keyFile);
			if (!Files.notExists(this.file, LinkOption.NOFOLLOW_LINKS)) {
				this.readRegistrations();
			}
		} catch (final IOException | GeneralSecurityException | RuntimeException e) {
			LOGGER.warning("delegated harvester store is unavailable: " + e.getClass().getSimpleName());
			this.registrations.clear();
			this.key = null;
		}
	}

	private void verifyStopsDirectory() throws IOException {
		require(Files.isDirectory(this.stops, LinkOption.NOFOLLOW_LINKS)
				&& DIRECTORY_PERMISSIONS.equals(Files.getPosixFilePermissions(this.stops, LinkOption.NOFOLLOW_LINKS))
				&& Files.getOwner(this.directory).equals(Files.getOwner(this.stops, LinkOption.NOFOLLOW_LINKS)), "invalid stop directory");
	}

	private Path stopMarker(final Account account) {
		final byte[] address = account.getAddress().getEncoded().getBytes(StandardCharsets.US_ASCII);
		return this.stops.resolve(HexEncoder.getString(Hashes.sha3_256(address)));
	}

	private static SecretKeySpec readKey(final Path path) throws IOException {
		final byte[] raw = readPrivateFile(path, KEY_SIZE);
		try {
			require(KEY_SIZE == raw.length, "harvester encryption key must contain 32 bytes");
			return new SecretKeySpec(raw, "AES");
		} finally {
			Arrays.fill(raw, (byte) 0);
		}
	}

	private void readRegistrations() throws IOException, GeneralSecurityException {
		require(Files.getOwner(this.directory).equals(Files.getOwner(this.file, LinkOption.NOFOLLOW_LINKS)),
				"harvester store owner does not match its directory");
		final ByteBuffer input = ByteBuffer.wrap(readPrivateFile(this.file, MAX_SIZE));
		require(input.remaining() >= HEADER_SIZE + TAG_SIZE && MAGIC == input.getInt(), "invalid harvester store format");
		final byte[] nonce = new byte[NONCE_SIZE];
		input.get(nonce);
		final byte[] plain = this.cipher(Cipher.DECRYPT_MODE, nonce).doFinal(input.array(), HEADER_SIZE, input.remaining());
		final byte[] raw = new byte[KEY_SIZE];
		try {
			require(0 == plain.length % KEY_SIZE, "invalid harvester record size");
			for (int i = 0; i < plain.length; i += KEY_SIZE) {
				System.arraycopy(plain, i, raw, 0, raw.length);
				final PrivateKey privateKey = new PrivateKey(new BigInteger(1, raw));
				final Account account = new Account(new KeyPair(privateKey));
				final Path marker = this.stopMarker(account);
				if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
					this.pendingRemoval = true;
					continue;
				}
				require(Files.notExists(marker, LinkOption.NOFOLLOW_LINKS), "cannot determine delegated harvester stop status");
				require(null == this.registrations.putIfAbsent(account, privateKey), "duplicate harvester registration");
			}
		} finally {
			Arrays.fill(plain, (byte) 0);
			Arrays.fill(raw, (byte) 0);
		}
	}

	private static byte[] readPrivateFile(final Path path, final int limit) throws IOException {
		require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
				&& FILE_PERMISSIONS.equals(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)),
				"harvester store files must have mode 0600");
		try (final InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
			final byte[] data = input.readNBytes(limit + 1);
			require(data.length <= limit, "harvester store file is too large");
			return data;
		}
	}

	List<Account> accounts() {
		return List.copyOf(this.registrations.keySet());
	}

	boolean isAvailable() {
		return null != this.key && null != this.lock && this.lock.isValid();
	}

	void put(final Account account, final PrivateKey remoteKey) throws IOException {
		this.verifyStopsDirectory();
		final Map<Account, PrivateKey> updated = new LinkedHashMap<>(this.registrations);
		final boolean isNew = !remoteKey.equals(updated.put(account, remoteKey));
		try {
			if (isNew || this.pendingRemoval) {
				this.replace(updated);
			}
			this.syncDirectory();
			// Only an explicit Start can clear a stop, and only after the updated registrations are durable.
			if (Files.deleteIfExists(this.stopMarker(account))) {
				forceDirectory(this.stops);
			}
		} catch (final IOException e) {
			if (isNew && null != this.registrations.remove(account)) {
				this.pendingRemoval = true;
				this.recordStop(account);
			}
			throw e;
		}
	}

	void remove(final Account account) throws IOException {
		if (null != this.registrations.remove(account)) {
			this.pendingRemoval = true;
		}
		if (this.pendingRemoval) {
			this.replace(new LinkedHashMap<>(this.registrations));
		}
		this.syncDirectory();
	}

	void stop(final Account account) throws IOException {
		if (this.isAvailable()) {
			try {
				this.remove(account);
				return;
			} catch (final IOException e) {
				LOGGER.warning("could not update delegated harvester registrations, recording stop separately");
			}
		}

		this.recordStop(account);
	}

	private void recordStop(final Account account) throws IOException {
		require(null != this.lock && this.lock.isValid(), "harvester store is not locked");
		this.verifyStopsDirectory();
		try (final FileChannel marker = FileChannel.open(this.stopMarker(account),
				Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
				PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS))) {
			marker.force(true);
		}
		forceDirectory(this.stops);
	}

	private void replace(final Map<Account, PrivateKey> updated) throws IOException {
		require(this.isAvailable(), "harvester store is unavailable");
		require(updated.size() <= (MAX_SIZE - HEADER_SIZE - TAG_SIZE) / KEY_SIZE, "too many harvester records");
		final byte[] plain = new byte[updated.size() * KEY_SIZE];
		final byte[] nonce = new byte[NONCE_SIZE];
		RANDOM.nextBytes(nonce);
		final byte[] encrypted;
		try {
			int offset = 0;
			for (final PrivateKey privateKey : updated.values()) {
				final byte[] raw = privateKey.getRaw().toByteArray();
				try {
					require(privateKey.getRaw().signum() > 0 && privateKey.getRaw().bitLength() <= 8 * KEY_SIZE,
							"invalid delegated harvester key length");
					final int size = Math.min(KEY_SIZE, raw.length);
					System.arraycopy(raw, raw.length - size, plain, offset + KEY_SIZE - size, size);
					offset += KEY_SIZE;
				} finally {
					Arrays.fill(raw, (byte) 0);
				}
			}
			encrypted = this.cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(plain);
		} catch (final GeneralSecurityException e) {
			throw new IOException("could not encrypt delegated harvester registrations", e);
		} finally {
			Arrays.fill(plain, (byte) 0);
		}
		final ByteBuffer output = ByteBuffer.allocate(HEADER_SIZE + encrypted.length).putInt(MAGIC).put(nonce).put(encrypted);
		output.flip();
		final Path temporary = Files.createTempFile(this.directory, ".delegates-", ".tmp",
				PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS));
		try {
			try (final FileChannel data = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
				while (output.hasRemaining()) {
					data.write(output);
				}
				data.force(true);
			}
			Files.move(temporary, this.file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			this.registrations.clear();
			this.registrations.putAll(updated);
			this.pendingRemoval = false;
			this.needsDirectorySync = true;
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private void syncDirectory() throws IOException {
		if (this.needsDirectorySync) {
			forceDirectory(this.directory);
			this.needsDirectorySync = false;
		}
	}

	private static void forceDirectory(final Path directory) throws IOException {
		try (final FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
			channel.force(true);
		}
	}

	private Cipher cipher(final int mode, final byte[] nonce) throws GeneralSecurityException {
		final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(mode, this.key, new GCMParameterSpec(8 * TAG_SIZE, nonce));
		cipher.updateAAD(this.associatedData);
		return cipher;
	}

	private static void require(final boolean condition, final String message) throws IOException {
		if (!condition) {
			throw new IOException(message);
		}
	}

	@Override
	public void close() {
		this.registrations.clear();
		this.key = null;
		if (null != this.lockChannel) {
			try {
				this.lockChannel.close();
			} catch (final IOException e) {
				LOGGER.warning("could not close delegated harvester store");
			}
		}
		this.lock = null;
	}
}
