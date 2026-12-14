package org.nem.nis.checkpoint;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.*;
import java.util.logging.Logger;
import org.nem.core.crypto.Hash;
import org.nem.core.model.primitive.*;
import org.nem.deploy.CommonStarter;
import org.nem.nis.BlockAnalyzer;
import org.nem.nis.BlockAnalyzer.ReplayResult;
import org.nem.nis.cache.*;
import org.nem.nis.cache.DefaultNisCache.DefaultNisCacheCopy;
import org.nem.nis.dao.BlockDao;
import org.nem.nis.dbmodel.DbBlock;
import org.nem.nis.secret.ObserverOption;
import org.nem.nis.service.BlockChainLastBlockLayer;
import org.nem.nis.sync.BlockChainUpdater;
import org.nem.specific.deploy.NisConfiguration;

/**
 * Coordinates a canonical startup replay and stores its state before the final importance calculation.
 */
public final class CheckpointManager {
	private static final Logger LOGGER = Logger.getLogger(CheckpointManager.class.getName());
	private final BlockDao blockDao;
	private final BlockAnalyzer blockAnalyzer;
	private final BlockChainUpdater blockChainUpdater;
	private final BlockChainLastBlockLayer blockChainLastBlockLayer;
	private final DefaultNisCache nisCache;
	private final SynchronizedMosaicIdCache mosaicIdCache;
	private final Supplier<DefaultNisCache> nisCacheSupplier;
	private final NisConfiguration nisConfiguration;

	private volatile boolean stopping;
	private volatile boolean started;
	private CheckpointStore store;
	private EnumSet<ObserverOption> options;
	private Path priorGeneration;
	private Path stagedFile;
	private CheckpointHeader stagedHeader;
	private CheckpointHeader restoredHeader;
	private Path pendingFile;
	private long pendingHeight;

	/**
	 * Creates a new checkpoint manager.
	 *
	 * @param blockDao The block dao.
	 * @param blockAnalyzer The block analyzer.
	 * @param blockChainUpdater The blockchain updater.
	 * @param blockChainLastBlockLayer The blockchain last block layer.
	 * @param nisCache The nis cache.
	 * @param mosaicIdCache The mosaic id cache.
	 * @param nisCacheSupplier The supplier of empty nis caches used for replays at shutdown.
	 * @param nisConfiguration The nis configuration.
	 */
	public CheckpointManager(final BlockDao blockDao, final BlockAnalyzer blockAnalyzer, final BlockChainUpdater blockChainUpdater,
			final BlockChainLastBlockLayer blockChainLastBlockLayer, final DefaultNisCache nisCache,
			final SynchronizedMosaicIdCache mosaicIdCache, final Supplier<DefaultNisCache> nisCacheSupplier,
			final NisConfiguration nisConfiguration) {
		this.blockDao = blockDao;
		this.blockAnalyzer = blockAnalyzer;
		this.blockChainUpdater = blockChainUpdater;
		this.blockChainLastBlockLayer = blockChainLastBlockLayer;
		this.nisCache = nisCache;
		this.mosaicIdCache = mosaicIdCache;
		this.nisCacheSupplier = nisCacheSupplier;
		this.nisConfiguration = nisConfiguration;
	}

	/**
	 * Analyzes all blocks in the database starting from the newest usable checkpoint, or from the nemesis block when no checkpoint is
	 * usable, and publishes the resulting state.
	 *
	 * @param options The observer options.
	 * @param nemesisBlockHash The nemesis block hash.
	 * @return true if the analysis succeeded.
	 */
	public boolean analyze(final EnumSet<ObserverOption> options, final Hash nemesisBlockHash) {
		this.options = options.clone();
		final DbBlock lastBlock;
		try {
			this.store = new CheckpointStore(this.nisConfiguration.getCheckpointDirectory(), this.nisConfiguration.getCheckpointKeepCount(),
					CheckpointFingerprint.calculate(this.nisConfiguration, this.options), CommonStarter.META_DATA.getVersion(),
					this.nisConfiguration.getNetworkName(), nemesisBlockHash.getRaw());
			lastBlock = Objects.requireNonNull(this.blockDao.findLastBlock());
		} catch (final IOException | RuntimeException e) {
			LOGGER.warning("checkpoint initialization failed: " + e);
			return false;
		}

		Attempt attempt = null;
		long restoredHeight = 0;
		for (final Path candidate : this.candidates()) {
			if (this.stopping) {
				return false;
			}

			try {
				final Attempt restored = this.replay(this.nisCache, candidate, lastBlock, this::isStopping);
				this.blockAnalyzer.recalculateImportancesAtHeight(restored.cache, new BlockHeight(lastBlock.getHeight()));
				attempt = restored;
				restoredHeight = restored.checkpointHeight;
				this.priorGeneration = candidate;
				break;
			} catch (final IOException | RuntimeException e) {
				this.deleteStagedFile();
				this.logRejected(candidate, e);
			}
		}

		if (null == attempt) {
			try {
				final Attempt full = this.replay(this.nisCache, null, lastBlock, this::isStopping);
				this.blockAnalyzer.recalculateImportancesAtHeight(full.cache, new BlockHeight(lastBlock.getHeight()));
				attempt = full;
			} catch (final IOException | RuntimeException e) {
				this.deleteStagedFile();
				LOGGER.warning("checkpoint startup replay failed: " + e);
				return false;
			}
		}

		synchronized (this.blockChainUpdater) {
			if (this.stopping) {
				this.deleteStagedFile();
				return false;
			}

			attempt.cache.commit();
			this.mosaicIdCache.replaceWith(attempt.mosaicIdCache);
			this.blockChainUpdater.restoreScore(attempt.result.score);
			this.blockChainLastBlockLayer.analyzeLastBlock(attempt.result.lastBlock);
			this.blockChainLastBlockLayer.setLoaded();
			this.started = true;
			if (restoredHeight == lastBlock.getHeight()) {
				this.restoredHeader = new CheckpointHeader(attempt.result.lastBlock, attempt.result.score);
			}
		}

		LOGGER.info(String.format("checkpoint startup: restored height %d, executed %d blocks, chain height %d", restoredHeight,
				lastBlock.getHeight() - restoredHeight, lastBlock.getHeight()));
		return true;
	}

	private List<Path> candidates() {
		try {
			return this.store.candidates();
		} catch (final IOException | RuntimeException e) {
			LOGGER.warning("checkpoint candidates unavailable: " + e);
			return Collections.emptyList();
		}
	}

	private Attempt replay(final DefaultNisCache baseCache, final Path candidate, final DbBlock lastBlock,
			final BooleanSupplier isCancelled) throws IOException {
		final long start = System.nanoTime();
		final DefaultNisCacheCopy cache = baseCache.copyForCheckpoint();
		final DefaultMosaicIdCache mosaicIdCache = new DefaultMosaicIdCache();
		DbBlock checkpointBlock = null;
		BlockChainScore score = BlockChainScore.ZERO;
		if (null != candidate) {
			final CheckpointHeader header = this.store.read(candidate, (saved, in) -> {
				this.checkCheckpointBlock(saved, lastBlock);
				// A later block can fill in the public key on an older account row. Full replay reads
				// the updated account rows even for occurrences before the checkpoint.
				if (saved.height < lastBlock.getHeight()) {
					in.setPublicKeys(this.blockDao.getKnownPublicKeys());
				}

				cache.readCheckpoint(in);
				return saved;
			});
			final BlockHeight height = new BlockHeight(header.height);
			checkpointBlock = this.blockDao.findByHeight(height);
			CheckpointData.require(header.matches(checkpointBlock), "checkpoint block changed during load");
			this.blockDao.loadMosaicIdsThrough(height, mosaicIdCache);
			score = header.score;
		}

		final long restored = System.nanoTime();
		final ReplayResult result = this.blockAnalyzer.replay(cache, this.options, checkpointBlock, score, lastBlock, mosaicIdCache,
				isCancelled);
		final long checkpointHeight = null == checkpointBlock ? 0 : checkpointBlock.getHeight();
		if (baseCache == this.nisCache) {
			LOGGER.info(String.format("checkpoint startup timings: restore %d ms, replay %d ms",
					TimeUnit.NANOSECONDS.toMillis(restored - start), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - restored)));
			if (checkpointHeight != lastBlock.getHeight() && !this.stopping) {
				this.stage(cache, result);
			}
		}

		return new Attempt(cache, mosaicIdCache, result, checkpointHeight);
	}

	private void checkCheckpointBlock(final CheckpointHeader header, final DbBlock lastBlock) throws IOException {
		CheckpointData.require(
				header.height <= lastBlock.getHeight() && header.matches(this.blockDao.findByHeight(new BlockHeight(header.height))),
				"checkpoint block is outside the current chain");
		if (1 < header.height) {
			final DbBlock parent = this.blockDao.findByHeight(new BlockHeight(header.height - 1));
			CheckpointData.require(null != parent && header.parentHash.equals(parent.getBlockHash()), "checkpoint parent is missing");
		}
	}

	private void stage(final DefaultNisCacheCopy cache, final ReplayResult result) {
		final long start = System.nanoTime();
		try {
			final CheckpointHeader header = new CheckpointHeader(result.lastBlock, result.score);
			this.stagedFile = this.store.prepare(header, cache);
			this.stagedHeader = header;
			LOGGER.info(String.format("checkpoint staged: %d bytes in %d ms", Files.size(this.stagedFile),
					TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)));
		} catch (final IOException | RuntimeException e) {
			LOGGER.warning("could not stage startup state for checkpoint: " + e);
		}
	}

	/**
	 * Gets a value indicating whether or not shutdown has started.
	 *
	 * @return true if shutdown has started.
	 */
	public boolean isStopping() {
		return this.stopping;
	}

	/**
	 * Stops accepting blockchain updates so that the last block does not change during shutdown.
	 */
	public void stopAcceptingUpdates() {
		this.stopping = true;
		this.blockChainUpdater.stopAcceptingUpdates();
	}

	/**
	 * Prepares a temporary checkpoint at the last block. The checkpoint is published by finishShutdown after the database is closed.
	 */
	public void prepareShutdown() {
		if (!this.started || !this.blockChainUpdater.canSaveCheckpoint()) {
			return;
		}

		try {
			final DbBlock lastBlock = Objects.requireNonNull(this.blockDao.findLastBlock());
			final DbBlock lastDbBlock = this.blockChainLastBlockLayer.getLastDbBlock();
			final BlockChainScore score = this.blockChainUpdater.getScore();
			CheckpointData.require(null != lastDbBlock && new CheckpointHeader(lastDbBlock, score).matches(lastBlock),
					"DB and memory last blocks differ");
			if (null != this.restoredHeader && this.restoredHeader.matches(lastBlock) && this.restoredHeader.score.equals(score)
					&& Files.isRegularFile(this.priorGeneration, LinkOption.NOFOLLOW_LINKS)) {
				return;
			}

			if (null != this.stagedHeader && this.stagedHeader.matches(lastBlock) && this.stagedHeader.score.equals(score)) {
				this.pendingFile = this.stagedFile;
				this.stagedFile = null;
			} else {
				this.pendingFile = this.prepareAtLastBlock(lastBlock, score);
			}

			this.pendingHeight = lastBlock.getHeight();
		} catch (final IOException | RuntimeException e) {
			logShutdown("checkpoint save skipped: " + e);
		}
	}

	private Path prepareAtLastBlock(final DbBlock lastBlock, final BlockChainScore score) throws IOException {
		final List<Path> candidates = new ArrayList<>(this.candidates());
		if (null != this.stagedFile) {
			candidates.add(0, this.stagedFile);
		}

		candidates.add(null);
		final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
		for (final Path candidate : candidates) {
			try {
				final Attempt attempt = this.replay(this.nisCacheSupplier.get(), candidate, lastBlock,
						() -> 0 <= System.nanoTime() - deadline);
				CheckpointData.require(score.equals(attempt.result.score), "DB and memory scores differ");
				if (null != candidate && !candidate.equals(this.stagedFile)) {
					this.priorGeneration = candidate;
					if (attempt.checkpointHeight == lastBlock.getHeight()) {
						return null;
					}
				}

				return this.store.prepare(new CheckpointHeader(lastBlock, score), attempt.cache);
			} catch (final CancellationException e) {
				throw e;
			} catch (final IOException | RuntimeException e) {
				if (null == candidate) {
					throw e;
				}

				this.logRejected(candidate, e);
			}
		}

		throw new IllegalStateException("checkpoint replay did not run");
	}

	/**
	 * Publishes the checkpoint prepared by prepareShutdown when the database closed cleanly and removes temporary files.
	 *
	 * @param databaseClosed true if the database closed cleanly.
	 */
	public void finishShutdown(final boolean databaseClosed) {
		try {
			if (databaseClosed && null != this.pendingFile) {
				this.store.publish(this.pendingFile, this.pendingHeight, this.priorGeneration);
				logShutdown("checkpoint saved at height " + this.pendingHeight);
			} else if (!databaseClosed && null != this.pendingFile) {
				logShutdown("checkpoint save skipped because H2 did not close cleanly");
			}
		} catch (final IOException | RuntimeException e) {
			logShutdown("checkpoint publication failed: " + e);
		} finally {
			this.deleteStagedFile();
			deleteTemporary(this.pendingFile);
		}
	}

	private static void logShutdown(final String message) {
		// The JVM can close java.util.logging handlers while its other shutdown hooks are still running.
		System.err.println("NIS " + message);
	}

	private void deleteStagedFile() {
		deleteTemporary(this.stagedFile);
		this.stagedFile = null;
		this.stagedHeader = null;
	}

	private static void deleteTemporary(final Path path) {
		if (null != path) {
			try {
				Files.deleteIfExists(path);
			} catch (final IOException e) {
				LOGGER.warning("could not clean up temporary checkpoint: " + e);
			}
		}
	}

	private void logRejected(final Path candidate, final Exception e) {
		LOGGER.warning("checkpoint " + candidate.getFileName() + " rejected: " + e);
	}

	private static final class Attempt {
		private final DefaultNisCacheCopy cache;
		private final DefaultMosaicIdCache mosaicIdCache;
		private final ReplayResult result;
		private final long checkpointHeight;

		private Attempt(final DefaultNisCacheCopy cache, final DefaultMosaicIdCache mosaicIdCache, final ReplayResult result,
				final long checkpointHeight) {
			this.cache = cache;
			this.mosaicIdCache = mosaicIdCache;
			this.result = result;
			this.checkpointHeight = checkpointHeight;
		}
	}
}
