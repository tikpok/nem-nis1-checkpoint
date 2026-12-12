package org.nem.nis.checkpoint;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.*;
import org.nem.nis.cache.DefaultNisCache.DefaultNisCacheCopy;

/**
 * Reads, writes and rotates checkpoint files.
 */
final class CheckpointStore {
	private static final int MAGIC = 0x4E495343;
	private static final int VERSION = 2;
	private static final int DIGEST_SIZE = 32;
	private static final long MAX_BYTES = 64L * 1024 * 1024 * 1024;
	private static final Pattern FILE_NAME = Pattern.compile("checkpoint-[0-9]{1,19}-([0-9]{19})\\.dat");
	private static final Set<PosixFilePermission> DIRECTORY_PERMISSIONS = PosixFilePermissions.fromString("rwx------");
	private static final Set<PosixFilePermission> FILE_PERMISSIONS = PosixFilePermissions.fromString("rw-------");

	private final Path directory;
	private final int keepCount;
	private final String fingerprint;
	private final String version;
	private final String network;
	private final byte[] nemesisHash;

	CheckpointStore(final Path directory, final int keepCount, final String fingerprint, final String version, final String network,
			final byte[] nemesisHash) {
		this.directory = directory;
		this.keepCount = keepCount;
		this.fingerprint = fingerprint;
		this.version = version;
		this.network = network;
		this.nemesisHash = nemesisHash.clone();
	}

	List<Path> candidates() throws IOException {
		if (Files.notExists(this.directory, LinkOption.NOFOLLOW_LINKS)) {
			return Collections.emptyList();
		}
		this.verifyDirectory();
		try (final Stream<Path> files = Files.list(this.directory)) {
			return files.filter(path -> 0 < generation(path)).sorted(Comparator.comparingLong(CheckpointStore::generation).reversed())
					.collect(Collectors.toList());
		}
	}

	private static long generation(final Path path) {
		final Matcher match = FILE_NAME.matcher(path.getFileName().toString());
		if (match.matches()) {
			try {
				return Long.parseLong(match.group(1));
			} catch (final NumberFormatException e) {
				return -1;
			}
		}
		return -1;
	}

	private void verifyDirectory() throws IOException {
		CheckpointData.require(
				Files.isDirectory(this.directory, LinkOption.NOFOLLOW_LINKS)
						&& DIRECTORY_PERMISSIONS.equals(Files.getPosixFilePermissions(this.directory, LinkOption.NOFOLLOW_LINKS)),
				"checkpoint directory must be a private directory");
	}

	private void verifyFile(final Path path) throws IOException {
		CheckpointData.require(
				Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= MAX_BYTES
						&& FILE_PERMISSIONS.equals(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS))
						&& Files.getOwner(this.directory).equals(Files.getOwner(path, LinkOption.NOFOLLOW_LINKS)),
				"invalid checkpoint file");
	}

	<T> T read(final Path path, final Reader<T> reader) throws IOException {
		this.verifyFile(path);
		final MessageDigest digest = CheckpointData.newDigest();
		try (final FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
				final DigestInputStream digested = new DigestInputStream(new BufferedInputStream(Channels.newInputStream(channel)), digest);
				final CheckpointData.Input in = new CheckpointData.Input(digested)) {
			CheckpointData.require(in.readInt() == MAGIC && in.readInt() == VERSION, "unsupported checkpoint format");
			CheckpointData.require(
					this.version.equals(in.readUTF()) && this.network.equals(in.readUTF()) && this.fingerprint.equals(in.readUTF())
							&& MessageDigest.isEqual(this.nemesisHash, CheckpointData.readBytes(in, DIGEST_SIZE)),
					"incompatible checkpoint");
			final T restored = reader.read(new CheckpointHeader(in), in);
			digested.on(false);
			CheckpointData.require(MessageDigest.isEqual(digest.digest(), CheckpointData.readBytes(in, DIGEST_SIZE)) && -1 == in.read(),
					"invalid checkpoint checksum or trailing data");
			return restored;
		}
	}

	Path prepare(final CheckpointHeader header, final DefaultNisCacheCopy cache) throws IOException {
		Files.createDirectories(this.directory, PosixFilePermissions.asFileAttribute(DIRECTORY_PERMISSIONS));
		this.verifyDirectory();
		final Path temporary = Files.createTempFile(this.directory, ".checkpoint-", ".tmp",
				PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS));
		boolean success = false;
		try {
			final MessageDigest digest = CheckpointData.newDigest();
			try (final FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE);
					final DigestOutputStream digested = new DigestOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel)),
							digest);
					final DataOutputStream out = new DataOutputStream(digested)) {
				out.writeInt(MAGIC);
				out.writeInt(VERSION);
				out.writeUTF(this.version);
				out.writeUTF(this.network);
				out.writeUTF(this.fingerprint);
				out.write(this.nemesisHash);
				header.write(out);
				cache.writeCheckpoint(out);
				digested.on(false);
				out.write(digest.digest());
				out.flush();
				CheckpointData.require(channel.size() <= MAX_BYTES, "checkpoint is too large");
				channel.force(true);
			}
			success = true;
			return temporary;
		} finally {
			if (!success) {
				Files.deleteIfExists(temporary);
			}
		}
	}

	void publish(final Path temporary, final long height, final Path previous) throws IOException {
		try (final FileChannel channel = FileChannel.open(this.directory.resolve(".checkpoint.lock"),
				Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
				PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS)); final FileLock lock = channel.tryLock()) {
			CheckpointData.require(null != lock, "checkpoint directory is busy");
			final List<Path> candidates = this.candidates();
			final long next = candidates.isEmpty() ? 1 : Math.incrementExact(generation(candidates.get(0)));
			final Path file = this.directory.resolve(String.format(Locale.ROOT, "checkpoint-%d-%019d.dat", height, next));
			Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
			this.forceDirectory();
			int remaining = this.keepCount - 1 - (null == previous || !candidates.contains(previous) ? 0 : 1);
			for (final Path old : candidates) {
				if (!old.equals(previous) && remaining-- <= 0 && Files.isRegularFile(old, LinkOption.NOFOLLOW_LINKS)) {
					Files.deleteIfExists(old);
				}
			}
			this.forceDirectory();
		}
	}

	private void forceDirectory() throws IOException {
		try (final FileChannel channel = FileChannel.open(this.directory, StandardOpenOption.READ)) {
			channel.force(true);
		}
	}

	@FunctionalInterface
	interface Reader<T> {
		T read(CheckpointHeader header, CheckpointData.Input in) throws IOException;
	}
}
