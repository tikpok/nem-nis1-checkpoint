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

/** Coordinates a canonical startup replay and stores its state before the final importance calculation. */
public final class CheckpointManager {
	private static final Logger LOGGER = Logger.getLogger(CheckpointManager.class.getName());
	private final BlockDao dao;
	private final BlockAnalyzer analyzer;
	private final BlockChainUpdater updater;
	private final BlockChainLastBlockLayer lastBlock;
	private final DefaultNisCache liveCache;
	private final SynchronizedMosaicIdCache liveMosaicIds;
	private final Supplier<DefaultNisCache> newCache;
	private final NisConfiguration configuration;

	private volatile boolean stopping;
	private volatile boolean started;
	private CheckpointStore store;
	private EnumSet<ObserverOption> options;
	private Path priorGeneration;
	private Path startupSeed;
	private CheckpointHeader seedHeader;
	private CheckpointHeader publishedTip;
	private Path pending;
	private long pendingHeight;

	public CheckpointManager(final BlockDao dao, final BlockAnalyzer analyzer, final BlockChainUpdater updater,
			final BlockChainLastBlockLayer lastBlock, final DefaultNisCache liveCache, final SynchronizedMosaicIdCache liveMosaicIds,
			final Supplier<DefaultNisCache> newCache, final NisConfiguration configuration) {
		this.dao = dao;
		this.analyzer = analyzer;
		this.updater = updater;
		this.lastBlock = lastBlock;
		this.liveCache = liveCache;
		this.liveMosaicIds = liveMosaicIds;
		this.newCache = newCache;
		this.configuration = configuration;
	}

	public boolean load(final EnumSet<ObserverOption> observerOptions, final Hash nemesisHash) {
		this.options = observerOptions.clone();
		final DbBlock tip;
		try {
			this.store = new CheckpointStore(this.configuration.getCheckpointDirectory(), this.configuration.getCheckpointKeepCount(),
					CheckpointFingerprint.calculate(this.configuration, this.options), CommonStarter.META_DATA.getVersion(),
					this.configuration.getNetworkName(), nemesisHash.getRaw());
			tip = Objects.requireNonNull(this.dao.findTip());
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
				final Attempt restored = this.replay(this.liveCache, candidate, tip, this::isStopping);
				this.analyzer.recalculateImportancesAtHeight(restored.cache, new BlockHeight(tip.getHeight()));
				attempt = restored;
				restoredHeight = restored.anchorHeight;
				this.priorGeneration = candidate;
				break;
			} catch (final IOException | RuntimeException e) {
				this.deleteSeed();
				this.logRejected(candidate, e);
			}
		}
		if (null == attempt) {
			try {
				final Attempt full = this.replay(this.liveCache, null, tip, this::isStopping);
				this.analyzer.recalculateImportancesAtHeight(full.cache, new BlockHeight(tip.getHeight()));
				attempt = full;
			} catch (final IOException | RuntimeException e) {
				this.deleteSeed();
				LOGGER.warning("checkpoint startup replay failed: " + e);
				return false;
			}
		}

		synchronized (this.updater) {
			if (this.stopping) {
				this.deleteSeed();
				return false;
			}
			attempt.cache.commit();
			this.liveMosaicIds.replaceWith(attempt.mosaicIds);
			this.updater.restoreScore(attempt.result.score);
			this.lastBlock.analyzeLastBlock(attempt.result.tip);
			this.lastBlock.setLoaded();
			this.started = true;
			if (restoredHeight == tip.getHeight()) {
				this.publishedTip = new CheckpointHeader(attempt.result.tip, attempt.result.score);
			}
		}
		LOGGER.info(String.format("checkpoint startup: restored height %d, executed %d blocks, chain height %d", restoredHeight,
				tip.getHeight() - restoredHeight, tip.getHeight()));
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

	private Attempt replay(final DefaultNisCache base, final Path candidate, final DbBlock tip, final BooleanSupplier cancelled)
			throws IOException {
		final long start = System.nanoTime();
		final DefaultNisCacheCopy cache = base.copyForCheckpoint();
		final DefaultMosaicIdCache mosaicIds = new DefaultMosaicIdCache();
		DbBlock anchor = null;
		BlockChainScore score = BlockChainScore.ZERO;
		if (null != candidate) {
			final CheckpointHeader header = this.store.read(candidate, (saved, in) -> {
				this.checkAnchor(saved, tip);
				// A later block can fill in the public key on an older account row. Full replay reads
				// the updated account rows even for occurrences before the checkpoint.
				if (saved.height < tip.getHeight()) {
					in.setPublicKeys(this.dao.loadCheckpointPublicKeys());
				}
				cache.readCheckpoint(in);
				return saved;
			});
			final BlockHeight height = new BlockHeight(header.height);
			anchor = this.dao.findByHeight(height);
			CheckpointData.require(header.matches(anchor), "checkpoint anchor changed during load");
			this.dao.loadMosaicIdsThrough(height, mosaicIds);
			score = header.score;
		}

		final long restored = System.nanoTime();
		final ReplayResult result = this.analyzer.replay(cache, this.options, anchor, score, tip, mosaicIds, cancelled);
		final long anchorHeight = null == anchor ? 0 : anchor.getHeight();
		if (base == this.liveCache) {
			LOGGER.info(String.format("checkpoint startup timings: restore %d ms, replay %d ms",
					TimeUnit.NANOSECONDS.toMillis(restored - start), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - restored)));
			if (anchorHeight != tip.getHeight() && !this.stopping) {
				this.stageSeed(cache, result);
			}
		}
		return new Attempt(cache, mosaicIds, result, anchorHeight);
	}

	private void checkAnchor(final CheckpointHeader header, final DbBlock tip) throws IOException {
		CheckpointData.require(header.height <= tip.getHeight() && header.matches(this.dao.findByHeight(new BlockHeight(header.height))),
				"checkpoint anchor is outside the current chain");
		if (1 < header.height) {
			final DbBlock parent = this.dao.findByHeight(new BlockHeight(header.height - 1));
			CheckpointData.require(null != parent && header.parentHash.equals(parent.getBlockHash()), "checkpoint parent is missing");
		}
	}

	private void stageSeed(final DefaultNisCacheCopy cache, final ReplayResult result) {
		final long start = System.nanoTime();
		try {
			final CheckpointHeader header = new CheckpointHeader(result.tip, result.score);
			this.startupSeed = this.store.prepare(header, cache);
			this.seedHeader = header;
			LOGGER.info(String.format("checkpoint staged: %d bytes in %d ms", Files.size(this.startupSeed),
					TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)));
		} catch (final IOException | RuntimeException e) {
			LOGGER.warning("could not stage startup state for checkpoint: " + e);
		}
	}

	public boolean isStopping() {
		return this.stopping;
	}

	public void stopAcceptingUpdates() {
		this.stopping = true;
		this.updater.stopAcceptingUpdates();
	}

	public void prepareShutdown() {
		if (!this.started || !this.updater.canSaveCheckpoint()) {
			return;
		}
		try {
			final DbBlock tip = Objects.requireNonNull(this.dao.findTip());
			final DbBlock live = this.lastBlock.getLastDbBlock();
			final BlockChainScore score = this.updater.getScore();
			CheckpointData.require(null != live && new CheckpointHeader(live, score).matches(tip), "DB and memory tips differ");
			if (null != this.publishedTip && this.publishedTip.matches(tip) && this.publishedTip.score.equals(score)
					&& Files.isRegularFile(this.priorGeneration, LinkOption.NOFOLLOW_LINKS)) {
				return;
			}
			if (null != this.seedHeader && this.seedHeader.matches(tip) && this.seedHeader.score.equals(score)) {
				this.pending = this.startupSeed;
				this.startupSeed = null;
			} else {
				this.pending = this.prepareAtTip(tip, score);
			}
			this.pendingHeight = tip.getHeight();
		} catch (final IOException | RuntimeException e) {
			logShutdown("checkpoint save skipped: " + e);
		}
	}

	private Path prepareAtTip(final DbBlock tip, final BlockChainScore score) throws IOException {
		final List<Path> candidates = new ArrayList<>(this.candidates());
		if (null != this.startupSeed) {
			candidates.add(0, this.startupSeed);
		}
		candidates.add(null);
		final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
		for (final Path candidate : candidates) {
			try {
				final Attempt attempt = this.replay(this.newCache.get(), candidate, tip, () -> 0 <= System.nanoTime() - deadline);
				CheckpointData.require(score.equals(attempt.result.score), "DB and memory scores differ");
				if (null != candidate && !candidate.equals(this.startupSeed)) {
					this.priorGeneration = candidate;
					if (attempt.anchorHeight == tip.getHeight()) {
						return null;
					}
				}
				return this.store.prepare(new CheckpointHeader(tip, score), attempt.cache);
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

	public void finishShutdown(final boolean databaseClosed) {
		try {
			if (databaseClosed && null != this.pending) {
				this.store.publish(this.pending, this.pendingHeight, this.priorGeneration);
				logShutdown("checkpoint saved at height " + this.pendingHeight);
			} else if (!databaseClosed && null != this.pending) {
				logShutdown("checkpoint save skipped because H2 did not close cleanly");
			}
		} catch (final IOException | RuntimeException e) {
			logShutdown("checkpoint publication failed: " + e);
		} finally {
			this.deleteSeed();
			deleteTemporary(this.pending);
		}
	}

	private static void logShutdown(final String message) {
		// The JVM can close java.util.logging handlers while its other shutdown hooks are still running.
		System.err.println("NIS " + message);
	}

	private void deleteSeed() {
		deleteTemporary(this.startupSeed);
		this.startupSeed = null;
		this.seedHeader = null;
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
		private final DefaultMosaicIdCache mosaicIds;
		private final ReplayResult result;
		private final long anchorHeight;

		private Attempt(final DefaultNisCacheCopy cache, final DefaultMosaicIdCache mosaicIds, final ReplayResult result,
				final long anchorHeight) {
			this.cache = cache;
			this.mosaicIds = mosaicIds;
			this.result = result;
			this.anchorHeight = anchorHeight;
		}
	}
}
