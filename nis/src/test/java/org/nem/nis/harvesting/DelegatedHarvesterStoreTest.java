package org.nem.nis.harvesting;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.nem.core.crypto.KeyPair;
import org.nem.core.model.Account;

public class DelegatedHarvesterStoreTest {
	@Rule
	public final TemporaryFolder temporary = new TemporaryFolder();

	@Test
	public void registrationsSurviveRestartAndRemoval() throws IOException {
		final Path root = this.temporary.getRoot().toPath();
		final Path directory = root.resolve("registrations");
		final Path key = this.createKey(root.resolve("key"));
		final KeyPair first = new KeyPair();
		final KeyPair other = new KeyPair();
		final Account account = new Account(first);
		final Account otherAccount = new Account(other);
		try (final DelegatedHarvesterStore store = new DelegatedHarvesterStore(directory, key, "testnet")) {
			store.put(account, first.getPrivateKey());
			store.put(otherAccount, other.getPrivateKey());
			try (final DelegatedHarvesterStore competing = new DelegatedHarvesterStore(directory, key, "testnet")) {
				Assert.assertFalse(competing.isAvailable());
			}
		}

		try (final DelegatedHarvesterStore store = new DelegatedHarvesterStore(directory, key, "testnet")) {
			Assert.assertEquals(List.of(account, otherAccount), store.accounts());
			store.remove(account);
		}
		try (final DelegatedHarvesterStore store = new DelegatedHarvesterStore(directory, key, "testnet")) {
			Assert.assertEquals(List.of(otherAccount), store.accounts());
		}
	}

	@Test
	public void wrongKeyAndDamagedFileLeaveTheStoreUnavailable() throws IOException {
		final Path root = this.temporary.getRoot().toPath();
		final Path directory = root.resolve("registrations");
		final Path firstKey = this.createKey(root.resolve("key"));
		final Path wrongKey = this.createKey(root.resolve("other-key"));
		final KeyPair pair = new KeyPair();
		final Account account = new Account(pair);
		try (final DelegatedHarvesterStore store = new DelegatedHarvesterStore(directory, firstKey, "testnet")) {
			store.put(account, pair.getPrivateKey());
		}
		final Path file = directory.resolve("delegates.dat");
		final byte[] original = Files.readAllBytes(file);
		try (final DelegatedHarvesterStore store = new DelegatedHarvesterStore(directory, wrongKey, "testnet")) {
			Assert.assertFalse(store.isAvailable());
			Assert.assertTrue(store.accounts().isEmpty());
			Assert.assertThrows(IOException.class, () -> store.put(account, pair.getPrivateKey()));
		}
		Assert.assertArrayEquals(original, Files.readAllBytes(file));
		try (final DelegatedHarvesterStore store = new DelegatedHarvesterStore(directory, firstKey, "mainnet")) {
			Assert.assertFalse(store.isAvailable());
		}
		final byte[] damaged = original.clone();
		damaged[damaged.length - 1] ^= 1;
		Files.write(file, damaged);
		try (final DelegatedHarvesterStore store = new DelegatedHarvesterStore(directory, firstKey, "testnet")) {
			Assert.assertFalse(store.isAvailable());
			Assert.assertTrue(store.accounts().isEmpty());
		}
		Assert.assertArrayEquals(damaged, Files.readAllBytes(file));
	}

	private Path createKey(final Path key) throws IOException {
		final byte[] bytes = new byte[32];
		new SecureRandom().nextBytes(bytes);
		Files.createFile(key, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		return Files.write(key, bytes);
	}
}
