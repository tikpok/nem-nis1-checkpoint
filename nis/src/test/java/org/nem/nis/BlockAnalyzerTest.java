package org.nem.nis;

import java.io.*;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.*;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.*;
import org.mockito.Mockito;
import org.nem.core.crypto.*;
import org.nem.core.model.*;
import org.nem.core.model.primitive.*;
import org.nem.core.test.Utils;
import org.nem.core.time.TimeInstant;
import org.nem.nis.cache.*;
import org.nem.nis.cache.DefaultNisCache.DefaultNisCacheCopy;
import org.nem.nis.dbmodel.DbBlock;
import org.nem.nis.mappers.*;
import org.nem.nis.pox.ImportanceCalculator;
import org.nem.nis.secret.ObserverOption;
import org.nem.nis.service.BlockChainLastBlockLayer;
import org.nem.nis.state.AccountState;
import org.nem.nis.state.ReadOnlyAccountImportance;
import org.nem.nis.state.ReadOnlyAccountState;
import org.nem.nis.state.RemoteLink;
import org.nem.nis.sync.BlockChainScoreManager;
import org.nem.nis.test.*;

public class BlockAnalyzerTest {
	private static final EnumSet<ObserverOption> DEFAULT_OPTIONS = EnumSet.of(ObserverOption.NoIncrementalPoi);
	private static final PrivateKey TEST_ADDRESS1_PK = PrivateKey
			.fromHexString("a19b6703da86ea9b09fba1d1f5be83f0f77dae11d946d4b4175845225e0254d0");
	private static final Address TEST_ADDRESS1 = Address.fromEncoded("TANPK2RGLCOXYNGLGEY2JYPWVJIDFMAEUAKRVPKU");
	private static final Address TEST_ADDRESS2 = Address.fromEncoded("TBL364GNFERPUN3BRYNHNLCHKRMHB2QQGOYG62ZG");

	@After
	public void resetNetwork() {
		NetworkInfos.setDefault(null);
	}

	// region loadNemesisBlock

	@Test
	public void loadNemesisBlockReturnsExpectedBlockForTestNetwork() {
		// Arrange:
		final TestContext context = new TestContext();
		final NemesisBlockInfo nemesisBlockInfo = NetworkInfos.getTestNetworkInfo().getNemesisBlockInfo();

		// Act:
		final Block nemesisBlock = context.blockAnalyzer.loadNemesisBlock();

		// Assert:
		MatcherAssert.assertThat(nemesisBlock.getGenerationHash(), IsEqual.equalTo(nemesisBlockInfo.getGenerationHash()));
		MatcherAssert.assertThat(nemesisBlock.getSigner().getAddress(), IsEqual.equalTo(nemesisBlockInfo.getAddress()));
		MatcherAssert.assertThat(nemesisBlock.getTransactions().size(), IsEqual.equalTo(20));
	}

	@Test
	public void loadNemesisBlockReturnsExpectedBlockForMainNetwork() {
		// Arrange:
		setNetwork(NetworkInfos.getMainNetworkInfo());
		final TestContext context = new TestContext();
		final NemesisBlockInfo nemesisBlockInfo = NetworkInfos.getMainNetworkInfo().getNemesisBlockInfo();

		// Act:
		final Block nemesisBlock = context.blockAnalyzer.loadNemesisBlock();

		// Assert:
		MatcherAssert.assertThat(nemesisBlock.getGenerationHash(), IsEqual.equalTo(nemesisBlockInfo.getGenerationHash()));
		MatcherAssert.assertThat(nemesisBlock.getSigner().getAddress(), IsEqual.equalTo(nemesisBlockInfo.getAddress()));
		MatcherAssert.assertThat(nemesisBlock.getTransactions().size(), IsEqual.equalTo(1353));
	}

	// endregion

	@Test
	public void analyzeWithNullMaxHeightLoadsCompleteDb() {
		// Arrange:
		final TestContext context = new TestContext();
		final NisCache copy = context.nisCache.copy();
		final Block nemesisBlock = context.blockAnalyzer.loadNemesisBlock();
		context.fillDatabase(nemesisBlock, 345);

		// Act:
		final boolean success = context.blockAnalyzer.analyze(copy, DEFAULT_OPTIONS);

		// Assert:
		MatcherAssert.assertThat(success, IsEqual.equalTo(true));
		MatcherAssert.assertThat(context.blockChainLastBlockLayer.getLastBlockHeight(), IsEqual.equalTo(new BlockHeight(346)));
	}

	@Test
	public void analyzeWithMaxHeightLoadsBlocksUpToMaxHeight() {
		// Arrange:
		final TestContext context = new TestContext();
		final NisCache copy = context.nisCache.copy();
		final Block nemesisBlock = context.blockAnalyzer.loadNemesisBlock();
		context.fillDatabase(nemesisBlock, 345);

		// Act:
		final boolean success = context.blockAnalyzer.analyze(copy, DEFAULT_OPTIONS, 234L);

		// Assert:
		MatcherAssert.assertThat(success, IsEqual.equalTo(true));
		MatcherAssert.assertThat(context.blockChainLastBlockLayer.getLastBlockHeight(), IsEqual.equalTo(new BlockHeight(234)));
	}

	@Test
	public void analyzeDelegatesToMembers() {
		// Arrange:
		final TestContext context = new TestContext();
		final NisCache copy = context.nisCache.copy();
		final Block nemesisBlock = context.blockAnalyzer.loadNemesisBlock();
		context.fillDatabase(nemesisBlock, 567);

		// Act:
		final boolean success = context.blockAnalyzer.analyze(copy, DEFAULT_OPTIONS);

		// Assert:
		MatcherAssert.assertThat(success, IsEqual.equalTo(true));
		Mockito.verify(context.blockDao, Mockito.times(1)).findByHeight(BlockHeight.ONE);
		Mockito.verify(context.blockDao, Mockito.times(6 + 1)).getBlocksAfterAndUpdateCache(Mockito.any(), Mockito.eq(100));
		Mockito.verify(context.blockChainLastBlockLayer, Mockito.times(568)).analyzeLastBlock(Mockito.any());
		Mockito.verify(context.blockChainLastBlockLayer, Mockito.times(1)).setLoaded();
		Mockito.verify(context.scoreManager, Mockito.times(567)).updateScore(Mockito.any(), Mockito.any());
		Mockito.verify(context.nisMapperFactory, Mockito.only()).createDbModelToModelNisMapper(Mockito.any());
		Mockito.verify(context.importanceCalculator, Mockito.only()).recalculate(Mockito.any(), Mockito.any());
	}

	@Test
	public void analyzeWithNoHistoricalDataPruningRecalculatesImportancesEveryThreeHundredSixtyBlocks() {
		// Arrange:
		final TestContext context = new TestContext();
		final NisCache copy = context.nisCache.copy();
		final Block nemesisBlock = context.blockAnalyzer.loadNemesisBlock();
		context.fillDatabase(nemesisBlock, 750);
		final EnumSet<ObserverOption> options = EnumSet.of(ObserverOption.NoHistoricalDataPruning);

		// Act:
		final boolean success = context.blockAnalyzer.analyze(copy, options);

		// Assert:
		MatcherAssert.assertThat(success, IsEqual.equalTo(true));
		Mockito.verify(context.importanceCalculator, Mockito.times(3)).recalculate(Mockito.any(), Mockito.any());
	}

	@Test
	public void analyzeSetsUpNemesisAccountInformationInNisCache() {
		// Arrange:
		final TestContext context = new TestContext();
		final NisCache copy = context.nisCache.copy();
		final NemesisBlockInfo nemesisBlockInfo = NetworkInfos.getTestNetworkInfo().getNemesisBlockInfo();
		final Block nemesisBlock = context.blockAnalyzer.loadNemesisBlock();
		context.fillDatabase(nemesisBlock, 0);
		final Amount nemesisFees = BlockExtensions.streamDefault(nemesisBlock).map(Transaction::getFee).reduce(Amount.ZERO, Amount::add);

		// Act:
		final boolean success = context.blockAnalyzer.analyze(copy, DEFAULT_OPTIONS);

		// Assert:
		MatcherAssert.assertThat(success, IsEqual.equalTo(true));
		MatcherAssert.assertThat(copy.getAccountCache().isKnownAddress(nemesisBlockInfo.getAddress()), IsEqual.equalTo(true));
		final AccountState nemesisState = copy.getAccountStateCache().findStateByAddress(nemesisBlockInfo.getAddress());
		MatcherAssert.assertThat(nemesisState.getAccountInfo().getBalance(), IsEqual.equalTo(nemesisFees));
		MatcherAssert.assertThat(nemesisState.getWeightedBalances().getVested(BlockHeight.ONE), IsEqual.equalTo(Amount.ZERO));
		MatcherAssert.assertThat(nemesisState.getWeightedBalances().getUnvested(BlockHeight.ONE), IsEqual.equalTo(nemesisFees));
		MatcherAssert.assertThat(nemesisState.getHeight(), IsEqual.equalTo(BlockHeight.ONE));
	}

	@Test
	public void analyzeExecutesNemesisTransferChangesInNisCache() {
		// Arrange:
		final TestContext context = new TestContext();
		final NisCache copy = context.nisCache.copy();
		final Block nemesisBlock = context.blockAnalyzer.loadNemesisBlock();
		context.fillDatabase(nemesisBlock, 0);

		// Act:
		final boolean success = context.blockAnalyzer.analyze(copy, DEFAULT_OPTIONS);

		// Assert:
		// - just test the balances of two prototype accounts
		MatcherAssert.assertThat(success, IsEqual.equalTo(true));
		MatcherAssert.assertThat(getBalance(copy, TEST_ADDRESS1), IsEqual.equalTo(Amount.fromNem(50000000L)));
		MatcherAssert.assertThat(getBalance(copy, TEST_ADDRESS2), IsEqual.equalTo(Amount.fromNem(50000000L)));
	}

	@Test
	public void analyzeExecutesPostNemesisTransferChangesInNisCache() {
		// Arrange:
		final TestContext context = new TestContext();
		final NisCache copy = context.nisCache.copy();
		final Block nemesisBlock = context.blockAnalyzer.loadNemesisBlock();
		final Block block = NisUtils.createBlockList(nemesisBlock, 1).get(0);
		final Transaction transfer = new TransferTransaction(TimeInstant.ZERO, new Account(new KeyPair(TEST_ADDRESS1_PK)),
				new Account(TEST_ADDRESS2), Amount.fromNem(1_000_000), null);
		transfer.setFee(Amount.fromNem(100));
		transfer.sign();
		block.addTransaction(transfer);
		block.sign();
		context.fillDatabase(nemesisBlock, Collections.singletonList(block));

		// Act:
		final boolean success = context.blockAnalyzer.analyze(copy, DEFAULT_OPTIONS);

		// Assert:
		// - just test the balances of two prototype accounts
		MatcherAssert.assertThat(success, IsEqual.equalTo(true));
		MatcherAssert.assertThat(getBalance(copy, TEST_ADDRESS1), IsEqual.equalTo(Amount.fromNem(48_999_900L)));
		MatcherAssert.assertThat(getBalance(copy, TEST_ADDRESS2), IsEqual.equalTo(Amount.fromNem(51_000_000L)));
	}

	@Test
	public void analyzeFailsIfNemesisBlockIsInconsistentWithDbBlock() {
		// Arrange:
		final TestContext context = new TestContext();
		final NisCache copy = context.nisCache.copy();
		final Block nemesisBlock = context.blockAnalyzer.loadNemesisBlock();
		nemesisBlock.setPreviousGenerationHash(Utils.generateRandomHash());
		context.fillDatabase(nemesisBlock, 0);

		// Act:
		final boolean success = context.blockAnalyzer.analyze(copy, DEFAULT_OPTIONS);

		// Assert:
		MatcherAssert.assertThat(success, IsEqual.equalTo(false));
	}

	@Test
	public void checkpointReplayMatchesFullAnalysisAcrossImportanceAndPruningBoundaries() throws Exception {
		final TestContext context = new TestContext(NisUtils.createImportanceCalculator());
		final Block nemesisBlock = context.blockAnalyzer.loadNemesisBlock();
		final Account owner = new Account(new KeyPair(TEST_ADDRESS1_PK));
		final Account delegate = Utils.generateRandomAccount();
		final EnumSet<ObserverOption> options = EnumSet.of(ObserverOption.NoHistoricalDataPruning);
		final List<Block> blocks = new ArrayList<>();
		Block parent = nemesisBlock;
		for (int i = 2; i <= 730; ++i) {
			final TimeInstant time = new TimeInstant(i * 60);
			final Block block = new Block(owner, parent, time);
			if (2 == i || 361 == i) {
				final Transaction transfer = new TransferTransaction(time, owner, new Account(TEST_ADDRESS2), Amount.fromNem(123), null);
				transfer.setFee(Amount.fromNem(1));
				transfer.setDeadline(time.addMinutes(10));
				transfer.sign();
				block.addTransaction(transfer);
			}
			if (360 == i) {
				final Transaction link = new ImportanceTransferTransaction(time, owner, ImportanceTransferMode.Activate, delegate);
				link.setFee(Amount.fromNem(1));
				link.setDeadline(time.addMinutes(10));
				link.sign();
				block.addTransaction(link);
			}
			block.sign();
			blocks.add(block);
			parent = block;
		}
		context.fillDatabase(nemesisBlock, blocks);

		final NisCache baseline = context.nisCache.copy();
		Assert.assertTrue(context.blockAnalyzer.analyze(baseline, options));
		final DbBlock checkpointBlock = context.blockDao.findByHeight(new BlockHeight(358));
		final DefaultMosaicIdCache mosaicIdCache = new DefaultMosaicIdCache();
		final DefaultNisCacheCopy prefix = ((DefaultNisCache) context.nisCache).copyForCheckpoint();
		final BlockAnalyzer.ReplayResult prefixResult = context.blockAnalyzer.replay(prefix, options, null, BlockChainScore.ZERO,
				checkpointBlock, mosaicIdCache, () -> false);
		final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		prefix.writeCheckpoint(new DataOutputStream(bytes));

		final DefaultNisCacheCopy restored = ((DefaultNisCache) context.nisCache).copyForCheckpoint();
		restored.readCheckpoint(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
		final DbBlock lastBlock = context.blockDao.findLastBlock();
		final BlockAnalyzer.ReplayResult result = context.blockAnalyzer.replay(restored, options, checkpointBlock, prefixResult.score,
				lastBlock, mosaicIdCache, () -> false);
		final BlockHeight lastBlockHeight = new BlockHeight(lastBlock.getHeight());
		context.blockAnalyzer.recalculateImportancesAtHeight(restored, lastBlockHeight);
		Assert.assertEquals(context.scoreManager.getScore(), result.score);
		Assert.assertEquals(context.blockChainLastBlockLayer.getLastDbBlock().getBlockHash(), result.lastBlock.getBlockHash());
		Assert.assertArrayEquals(accountDigest(baseline, lastBlockHeight), accountDigest(restored, lastBlockHeight));
		for (final Block block : blocks) {
			for (final Transaction transfer : block.getTransactions()) {
				final Hash hash = HashUtils.calculateHash(transfer);
				Assert.assertEquals(baseline.getTransactionHashCache().hashExists(hash),
						restored.getTransactionHashCache().hashExists(hash));
			}
		}
	}

	private static byte[] accountDigest(final ReadOnlyNisCache cache, final BlockHeight lastBlockHeight) throws Exception {
		final MessageDigest digest = MessageDigest.getInstance("SHA-256");
		try (final DataOutputStream out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
			final List<ReadOnlyAccountState> states = new ArrayList<>(cache.getAccountStateCache().contents().asCollection());
			states.sort(Comparator.comparing(ReadOnlyAccountState::getAddress));
			for (final ReadOnlyAccountState state : states) {
				out.writeUTF(state.getAddress().getEncoded());
				out.writeLong(state.getAccountInfo().getBalance().getNumMicroNem());
				out.writeLong(state.getAccountInfo().getHarvestedBlocks().getRaw());
				out.writeLong(state.getAccountInfo().getReferenceCount().getRaw());
				final ReadOnlyAccountImportance importance = state.getImportanceInfo();
				out.writeLong(importance.isSet() ? importance.getHeight().getRaw() : 0);
				out.writeDouble(importance.isSet() ? importance.getImportance(importance.getHeight()) : 0);
				out.writeDouble(state.getImportanceInfo().getLastPageRank());
				for (long raw = 1; raw <= lastBlockHeight.getRaw(); ++raw) {
					final BlockHeight height = new BlockHeight(raw);
					out.writeDouble(state.getHistoricalImportances().getHistoricalImportance(height));
					out.writeDouble(state.getHistoricalImportances().getHistoricalPageRank(height));
					out.writeLong(state.getWeightedBalances().getVested(height).getNumMicroNem());
					out.writeLong(state.getWeightedBalances().getUnvested(height).getNumMicroNem());
					final RemoteLink link = state.getRemoteLinks().getActive(height);
					out.writeUTF(null == link ? "" : link.getLinkedAddress().getEncoded() + link.getMode());
				}
			}
		}
		return digest.digest();
	}

	private static Amount getBalance(final ReadOnlyNisCache cache, final Address address) {
		return cache.getAccountStateCache().findStateByAddress(address).getAccountInfo().getBalance();
	}

	private static void setNetwork(final NetworkInfo info) {
		NetworkInfos.setDefault(null);
		NetworkInfos.setDefault(info);
	}

	private class TestContext {
		private static final int ESTIMATED_BLOCKS_PER_YEAR = 1234;
		private final ImportanceCalculator importanceCalculator;
		private final ReadOnlyNisCache nisCache;
		private final MockAccountDao accountDao = Mockito.spy(new MockAccountDao());
		private final MockBlockDao blockDao = Mockito.spy(new MockBlockDao(MockBlockDao.MockBlockDaoMode.MultipleBlocks, this.accountDao));
		private final NisModelToDbModelMapper mapper = MapperUtils.createModelToDbModelNisMapperAccountDao(this.accountDao);
		private final BlockChainLastBlockLayer blockChainLastBlockLayer = Mockito
				.spy(new BlockChainLastBlockLayer(this.blockDao, this.mapper));
		private final BlockChainScoreManager scoreManager;
		private final NisMapperFactory nisMapperFactory;
		private final BlockAnalyzer blockAnalyzer;

		private TestContext() {
			this(new MockImportanceCalculator());
		}

		private TestContext(final ImportanceCalculator calculator) {
			this.importanceCalculator = Mockito.spy(calculator);
			final DefaultPoxFacade poxFacade = new DefaultPoxFacade(this.importanceCalculator);
			final ForkConfiguration forkConfiguration = new ForkConfiguration.Builder().build();
			this.nisCache = NisCacheFactory.createReal(poxFacade, forkConfiguration.getMosaicRedefinitionForkHeight());
			this.scoreManager = Mockito.spy(new MockBlockChainScoreManager(this.nisCache.getAccountStateCache()));
			final MapperFactory mapperFactory = MapperUtils.createMapperFactory();
			this.nisMapperFactory = Mockito.spy(new NisMapperFactory(mapperFactory));
			this.blockAnalyzer = new BlockAnalyzer(this.blockDao, this.scoreManager, this.blockChainLastBlockLayer, this.nisMapperFactory,
					ESTIMATED_BLOCKS_PER_YEAR, forkConfiguration);
		}

		private void fillDatabase(final Block nemesisBlock, final int numBlocks) {
			final List<Block> blocks = NisUtils.createBlockList(nemesisBlock, numBlocks);
			this.fillDatabase(nemesisBlock, blocks);
		}

		private void fillDatabase(final Block nemesisBlock, final List<Block> blocks) {
			this.blockDao.save(MapperUtils.toDbModel(nemesisBlock, new AccountDaoLookupAdapter(this.accountDao)));
			blocks.forEach(b -> this.blockDao.save(MapperUtils.toDbModel(b, new AccountDaoLookupAdapter(this.accountDao))));
		}
	}
}
