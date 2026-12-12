package org.nem.nis.checkpoint;

import java.io.*;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.*;
import org.nem.core.model.*;
import org.nem.core.node.NodeFeature;
import org.nem.deploy.CommonStarter;
import org.nem.nis.ForkConfiguration;
import org.nem.nis.secret.ObserverOption;
import org.nem.peer.PeerNetwork;
import org.nem.specific.deploy.NisConfiguration;

/**
 * Calculates a fingerprint of the configuration and build that a checkpoint depends on.
 */
final class CheckpointFingerprint {
	private CheckpointFingerprint() {
	}

	static String calculate(final NisConfiguration configuration, final EnumSet<ObserverOption> options) throws IOException {
		final ForkConfiguration forks = configuration.getForkConfiguration();
		final BlockChainConfiguration chain = configuration.getBlockChainConfiguration();
		final MessageDigest digest = CheckpointData.newDigest();
		final List<Object> values = Arrays.asList(configuration.getNetworkInfo().getVersion(),
				configuration.getNetworkInfo().getNemesisBlockInfo().getGenerationHash(), forks.getTreasuryReissuanceForkHeight(),
				forks.getTreasuryReissuanceForkTransactionHashes(), forks.getTreasuryReissuanceForkFallbackTransactionHashes(),
				forks.getMultisigMOfNForkHeight(), forks.getMosaicsForkHeight(), forks.getRemoteAccountForkHeight(),
				forks.getMosaicRedefinitionForkHeight(), forks.getFeeFork().getFirstHeight(), forks.getFeeFork().getSecondHeight(),
				EnumSet.copyOf(Arrays.asList(chain.getBlockChainFeatures())), chain.getBlockGenerationTargetTime(),
				chain.getBlockChainRewriteLimit(), chain.getMaxTransactionsPerBlock(), chain.getMaxTransactionsPerSyncAttempt(),
				configuration.ignoreFees(), configuration.getTransactionHashRetentionTime(), options,
				configuration.isFeatureSupported(NodeFeature.TRACK_EXPIRED_MOSAICS),
				configuration.isFeatureSupported(NodeFeature.HISTORICAL_ACCOUNT_DATA), System.getProperty("java.runtime.version"),
				System.getProperty("java.vm.vendor"));
		for (final Object value : values) {
			digest.update(value.toString().getBytes(StandardCharsets.UTF_8));
			digest.update((byte) 0);
		}
		for (final Class<?> module : Arrays.asList(Block.class, CommonStarter.class, PeerNetwork.class, CheckpointManager.class)) {
			updateBuild(digest, module);
		}
		return Base64.getEncoder().encodeToString(digest.digest());
	}

	private static void updateBuild(final MessageDigest digest, final Class<?> module) throws IOException {
		final Path source;
		try {
			source = Paths.get(module.getProtectionDomain().getCodeSource().getLocation().toURI());
		} catch (final URISyntaxException | RuntimeException e) {
			throw new IOException("cannot identify checkpoint build", e);
		}
		if (Files.isRegularFile(source)) {
			updateFile(digest, source);
			return;
		}
		try (final Stream<Path> paths = Files.walk(source)) {
			final List<Path> classes = paths.filter(path -> path.toString().endsWith(".class")).sorted().collect(Collectors.toList());
			for (final Path path : classes) {
				digest.update(source.relativize(path).toString().getBytes(StandardCharsets.UTF_8));
				updateFile(digest, path);
			}
		}
	}

	private static void updateFile(final MessageDigest digest, final Path path) throws IOException {
		try (final InputStream in = Files.newInputStream(path)) {
			final byte[] buffer = new byte[8192];
			int count;
			while ((count = in.read(buffer)) != -1) {
				digest.update(buffer, 0, count);
			}
		}
	}
}
