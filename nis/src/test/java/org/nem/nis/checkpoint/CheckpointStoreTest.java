package org.nem.nis.checkpoint;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.nem.core.crypto.*;
import org.nem.core.model.*;
import org.nem.core.model.mosaic.*;
import org.nem.core.model.namespace.*;
import org.nem.core.model.primitive.*;
import org.nem.core.time.TimeInstant;
import org.nem.nis.cache.DefaultNisCache;
import org.nem.nis.cache.DefaultNisCache.DefaultNisCacheCopy;
import org.nem.nis.cache.NamespaceCache;
import org.nem.nis.dbmodel.DbBlock;
import org.nem.nis.state.*;
import org.nem.nis.test.NisCacheFactory;

public class CheckpointStoreTest {
	private static final BlockHeight HEIGHT = new BlockHeight(300);
	private static final BlockHeight RENEWAL_HEIGHT = new BlockHeight(200);
	private static final NamespaceId NAMESPACE = new NamespaceId("checkpoint");
	private static final MosaicId MOSAIC = new MosaicId(NAMESPACE, "test");

	@Rule
	public final TemporaryFolder folder = new TemporaryFolder();

	@Test
	public void retainsAccountHistoryAndSharedNamespaceState() throws IOException {
		final DefaultNisCacheCopy source = newCache();
		final Account owner = new Account(new KeyPair());
		final Address address = owner.getAddress();
		final Address remote = new Account(new KeyPair()).getAddress();
		source.getAccountCache().addAccountToCache(address);
		final AccountState state = source.getAccountStateCache().findStateByAddress(address);
		state.setHeight(BlockHeight.ONE);
		state.getAccountInfo().setLabel("example");
		state.getAccountInfo().incrementBalance(Amount.fromNem(20_000));
		state.getAccountInfo().incrementHarvestedBlocks();
		state.getAccountInfo().incrementReferenceCount();
		state.getAccountInfo().addMosaicId(MOSAIC);
		state.getWeightedBalances().addFullyVested(BlockHeight.ONE, Amount.fromNem(20_000));
		state.getWeightedBalances().addReceive(RENEWAL_HEIGHT, Amount.fromNem(40));
		state.getImportanceInfo().setImportance(BlockHeight.ONE, 0.125);
		state.getImportanceInfo().setLastPageRank(0.75);
		state.getImportanceInfo().addOutlink(new AccountLink(RENEWAL_HEIGHT, Amount.fromNem(7), remote));
		state.getHistoricalImportances().addHistoricalImportance(new AccountImportance(BlockHeight.ONE, 0.125, 0.75));
		state.getRemoteLinks()
				.addLink(new RemoteLink(remote, RENEWAL_HEIGHT, ImportanceTransferMode.Activate, RemoteLink.Owner.HarvestingRemotely));
		state.getMultisigLinks().addCosignatory(remote);
		state.getMultisigLinks().incrementMinCosignatoriesBy(1);

		final NamespaceCache namespaces = source.getNamespaceCache();
		namespaces.add(new Namespace(NAMESPACE, owner, BlockHeight.ONE));
		final MosaicEntry mosaic = namespaces.get(NAMESPACE).getMosaics().add(new MosaicDefinition(owner, MOSAIC,
				new MosaicDescriptor("checkpoint test"), new DefaultMosaicProperties(new Properties()), null));
		namespaces.add(new Namespace(NAMESPACE, owner, RENEWAL_HEIGHT));
		final MosaicBalances historical = new MosaicBalances();
		historical.incrementBalance(address, Quantity.fromValue(9));
		source.getExpiredMosaicCache().addExpiration(HEIGHT, MOSAIC, historical, ExpiredMosaicType.Expired);
		source.getTransactionHashCache().put(new HashMetaDataPair(Hash.ZERO, new HashMetaData(RENEWAL_HEIGHT, new TimeInstant(1000))));

		final CheckpointStore store = this.store("fingerprint");
		final Path temp = store.prepare(header(), source);
		Assert.assertTrue(store.candidates().isEmpty());
		store.publish(temp, HEIGHT.getRaw(), null);
		final Path file = store.candidates().get(0);
		Assert.assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));

		final DefaultNisCacheCopy restored = newCache();
		final CheckpointHeader loaded = store.read(file, (saved, in) -> {
			restored.readCheckpoint(in);
			return saved;
		});
		Assert.assertEquals(HEIGHT.getRaw(), loaded.height);
		Assert.assertEquals(new BlockChainScore(50), loaded.score);
		final AccountState actual = restored.getAccountStateCache().findStateByAddress(address);
		Assert.assertEquals(address.getPublicKey(), restored.getAccountCache().findByAddress(address).getAddress().getPublicKey());
		Assert.assertEquals("example", actual.getAccountInfo().getLabel());
		Assert.assertEquals(state.getAccountInfo().getBalance(), actual.getAccountInfo().getBalance());
		Assert.assertEquals(state.getAccountInfo().getHarvestedBlocks(), actual.getAccountInfo().getHarvestedBlocks());
		Assert.assertEquals(state.getAccountInfo().getReferenceCount(), actual.getAccountInfo().getReferenceCount());
		Assert.assertEquals(state.getAccountInfo().getMosaicIds(), actual.getAccountInfo().getMosaicIds());
		Assert.assertEquals(state.getWeightedBalances().getVested(HEIGHT), actual.getWeightedBalances().getVested(HEIGHT));
		Assert.assertEquals(state.getWeightedBalances().getUnvested(HEIGHT), actual.getWeightedBalances().getUnvested(HEIGHT));
		Assert.assertEquals(0.125, actual.getHistoricalImportances().getHistoricalImportance(BlockHeight.ONE), 0);
		Assert.assertEquals(0.75, actual.getImportanceInfo().getLastPageRank(), 0);
		Assert.assertEquals(remote,
				actual.getImportanceInfo().getOutlinksIterator(BlockHeight.ONE, HEIGHT).next().getOtherAccountAddress());
		Assert.assertEquals(state.getRemoteLinks().getCurrent(), actual.getRemoteLinks().getCurrent());
		Assert.assertEquals(1, actual.getMultisigLinks().minCosignatories());
		Assert.assertTrue(actual.getMultisigLinks().getCosignatories().contains(remote));
		Assert.assertEquals(RENEWAL_HEIGHT, restored.getTransactionHashCache().get(Hash.ZERO).getHeight());
		Assert.assertEquals(Quantity.fromValue(9),
				restored.getExpiredMosaicCache().findExpirationsAtHeight(HEIGHT).iterator().next().getBalances().getBalance(address));

		final NamespaceCache restoredNamespaces = restored.getNamespaceCache();
		final MosaicEntry current = restoredNamespaces.get(NAMESPACE).getMosaics().get(MOSAIC);
		Assert.assertEquals(mosaic.getSupply(), current.getSupply());
		current.increaseSupply(Supply.fromValue(5));
		restoredNamespaces.remove(NAMESPACE);
		Assert.assertSame(current, restoredNamespaces.get(NAMESPACE).getMosaics().get(MOSAIC));
	}

	@Test
	public void rejectsDamagedAndIncompatibleFilesAndKeepsPreviousGeneration() throws IOException {
		final CheckpointStore store = this.store("fingerprint");
		final DefaultNisCacheCopy source = newCache();
		store.publish(store.prepare(header(), source), HEIGHT.getRaw(), null);
		final Path first = store.candidates().get(0);
		store.publish(store.prepare(header(), source), HEIGHT.getRaw(), first);
		final Path second = store.candidates().get(0);
		Files.write(second, new byte[]{
				1
		}, StandardOpenOption.APPEND);
		Assert.assertThrows(IOException.class, () -> read(store, second));
		Assert.assertThrows(IOException.class, () -> read(this.store("other settings"), first));
		Assert.assertEquals(HEIGHT.getRaw(), read(store, first).height);
		store.publish(store.prepare(header(), source), HEIGHT.getRaw(), first);
		Assert.assertEquals(2, store.candidates().size());
		Assert.assertTrue(store.candidates().contains(first));
		Assert.assertFalse(Files.exists(second));
	}

	private CheckpointStore store(final String fingerprint) {
		return new CheckpointStore(this.folder.getRoot().toPath().resolve("checkpoints"), 2, fingerprint, "test", "testnet",
				Hash.ZERO.getRaw());
	}

	private static DefaultNisCacheCopy newCache() {
		return ((DefaultNisCache) NisCacheFactory.createReal()).copyForCheckpoint();
	}

	private static CheckpointHeader read(final CheckpointStore store, final Path path) throws IOException {
		return store.read(path, (saved, in) -> {
			newCache().readCheckpoint(in);
			return saved;
		});
	}

	private static CheckpointHeader header() {
		final DbBlock block = new DbBlock();
		block.setHeight(HEIGHT.getRaw());
		block.setBlockHash(Hash.ZERO);
		block.setPrevBlockHash(Hash.ZERO);
		block.setGenerationHash(Hash.ZERO);
		block.setTimeStamp(100);
		return new CheckpointHeader(block, new BlockChainScore(50));
	}
}
