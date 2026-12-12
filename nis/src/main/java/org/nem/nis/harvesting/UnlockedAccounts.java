package org.nem.nis.harvesting;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.nem.core.crypto.PrivateKey;
import org.nem.core.model.*;
import org.nem.core.model.primitive.BlockHeight;
import org.nem.core.serialization.AccountLookup;
import org.nem.nis.cache.ReadOnlyAccountStateCache;
import org.nem.nis.service.BlockChainLastBlockLayer;
import org.nem.nis.state.*;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Manages a collection of accounts eligible for harvesting.
 */
public class UnlockedAccounts implements Iterable<Account>, AutoCloseable {
	private static final Logger LOGGER = Logger.getLogger(UnlockedAccounts.class.getName());
	private final AccountLookup accountLookup;
	private final ReadOnlyAccountStateCache accountStateCache;
	private final BlockChainLastBlockLayer blockChainLastBlockLayer;
	private final CanHarvestPredicate canHarvestPredicate;
	private final int maxUnlockedAccounts;
	private final Set<Account> unlocked;
	private final DelegatedHarvesterStore store;
	private Set<Address> allowedForRestore;
	private BlockHeight lastRestoreHeight;

	@Autowired(required = true)
	public UnlockedAccounts(final AccountLookup accountLookup, final ReadOnlyAccountStateCache accountStateCache,
			final BlockChainLastBlockLayer blockChainLastBlockLayer, final CanHarvestPredicate canHarvestPredicate,
			final int maxUnlockedAccounts) {
		this(accountLookup, accountStateCache, blockChainLastBlockLayer, canHarvestPredicate, maxUnlockedAccounts, null);
	}

	public UnlockedAccounts(final AccountLookup accountLookup, final ReadOnlyAccountStateCache accountStateCache,
			final BlockChainLastBlockLayer blockChainLastBlockLayer, final CanHarvestPredicate canHarvestPredicate,
			final int maxUnlockedAccounts, final DelegatedHarvesterStore store) {
		this.accountLookup = accountLookup;
		this.accountStateCache = accountStateCache;
		this.blockChainLastBlockLayer = blockChainLastBlockLayer;
		this.canHarvestPredicate = canHarvestPredicate;
		this.maxUnlockedAccounts = maxUnlockedAccounts;
		this.unlocked = ConcurrentHashMap.newKeySet();
		this.store = store;
	}

	private UnlockResult checkAccount(final Account account, final BlockHeight height) {
		if (!this.accountLookup.isKnownAddress(account.getAddress())) {
			return UnlockResult.FAILURE_UNKNOWN_ACCOUNT;
		}

		// use the latest forwarded state so that remote harvesters that aren't active yet can be unlocked
		final ReadOnlyAccountState accountState = this.accountStateCache.findLatestForwardedStateByAddress(account.getAddress());
		if (!this.canHarvestPredicate.canHarvest(accountState, height)) {
			return UnlockResult.FAILURE_HARVESTING_INELIGIBLE;
		}

		return UnlockResult.SUCCESS;
	}

	/**
	 * Unlocks the specified account for harvesting.
	 *
	 * @param account The account.
	 * @return The unlocking result.
	 */
	public synchronized UnlockResult addUnlockedAccount(final Account account) {
		return this.unlock(account, null);
	}

	/**
	 * Unlocks the specified account for harvesting. When the account is an active remote harvester, its private key is also stored so that
	 * the account can be unlocked again after a restart.
	 *
	 * @param account The account.
	 * @param privateKey The private key of the account.
	 * @return The unlocking result.
	 */
	public synchronized UnlockResult addUnlockedAccountAndStoreKey(final Account account, final PrivateKey privateKey) {
		final boolean shouldStore = null != this.store && this.accountLookup.isKnownAddress(account.getAddress())
				&& this.hasRemoteActivation(account);
		return this.unlock(account, shouldStore ? privateKey : null);
	}

	private UnlockResult unlock(final Account account, final PrivateKey privateKey) {
		if (this.unlocked.size() >= this.maxUnlockedAccounts && (null == privateKey || !this.unlocked.contains(account))) {
			return UnlockResult.FAILURE_SERVER_LIMIT;
		}

		if (BlockedHarvesterPublicKeys.contains(account.getAddress().getPublicKey())) {
			return UnlockResult.FAILURE_HARVESTING_BLOCKED;
		}

		final BlockHeight currentHeight = this.blockChainLastBlockLayer.getLastBlockHeight();
		final UnlockResult result = checkAccount(account, currentHeight);
		if (UnlockResult.SUCCESS == result) {
			if (null != privateKey) {
				try {
					this.store.put(account, privateKey);
				} catch (final IOException e) {
					LOGGER.warning("could not save delegated harvester registration");
					return UnlockResult.FAILURE_PERSISTENCE;
				}
			}

			this.unlocked.add(account);
		}

		return result;
	}

	private boolean hasRemoteActivation(final Account account) {
		final ReadOnlyRemoteLinks links = this.accountStateCache.findStateByAddress(account.getAddress()).getRemoteLinks();
		return links.isRemoteHarvester() && ImportanceTransferMode.Activate == links.getCurrent().getMode();
	}

	/**
	 * Unlocks the stored delegated accounts that are eligible for harvesting and enables later restores.
	 *
	 * @param allowedAddresses The addresses allowed to harvest or an empty array if all addresses are allowed.
	 */
	public synchronized void restoreDelegatedAccounts(final Address[] allowedAddresses) {
		if (null != this.store && this.store.isAvailable()) {
			this.allowedForRestore = new HashSet<>(Arrays.asList(allowedAddresses));
			this.restoreAt(this.blockChainLastBlockLayer.getLastBlockHeight());
		}
	}

	/**
	 * Unlocks the stored delegated accounts that became eligible for harvesting since the last restore. This has no effect until
	 * restoreDelegatedAccounts(Address[]) has been called.
	 */
	public synchronized void restoreDelegatedAccounts() {
		if (null == this.allowedForRestore) {
			return;
		}

		final BlockHeight height = this.blockChainLastBlockLayer.getLastBlockHeight();
		if (!height.equals(this.lastRestoreHeight)) {
			this.restoreAt(height);
		}
	}

	private void restoreAt(final BlockHeight height) {
		this.lastRestoreHeight = height;
		for (final Account account : this.store.accounts()) {
			final Address address = account.getAddress();
			if (!this.accountLookup.isKnownAddress(address)) {
				continue;
			}

			final RemoteStatus status = this.accountStateCache.findStateByAddress(address).getRemoteLinks().getRemoteStatus(height);
			if (RemoteStatus.REMOTE_INACTIVE == status) {
				try {
					this.store.remove(account);
				} catch (final IOException e) {
					LOGGER.warning("could not remove expired delegated harvester registration");
				}
			} else if (!this.unlocked.contains(account) && RemoteStatus.REMOTE_ACTIVE == status && this.hasRemoteActivation(account)
					&& (this.allowedForRestore.isEmpty() || this.allowedForRestore.contains(address))) {
				if (UnlockResult.SUCCESS == this.unlock(account, null)) {
					LOGGER.info("restored delegated harvesting for " + address);
				}
			}
		}
	}

	/**
	 * Removes the specified account from the list of active harvesting accounts. The account stops harvesting even when its stored
	 * delegated registration cannot be removed.
	 *
	 * @param account The account.
	 */
	public synchronized void removeUnlockedAccount(final Account account) {
		if (this.accountLookup.isKnownAddress(account.getAddress())) {
			this.unlocked.remove(account);
		}

		if (null != this.store) {
			this.removeStoredAccount(account);
		}
	}

	private void removeStoredAccount(final Account account) {
		// harvesting is already stopped, so a failure here only affects the restore after a restart
		try {
			if (this.store.isAvailable()) {
				this.store.remove(account);
			} else if (this.hasRemoteActivation(account)) {
				throw new IOException("harvester store is unavailable");
			}
		} catch (final IOException e) {
			LOGGER.warning(String.format(
					"could not remove delegated harvester registration for %s: %s; it can be restored after a restart until delegates.dat is removed",
					account.getAddress(), e.getMessage()));
		}
	}

	/**
	 * Determines if a given account is unlocked.
	 *
	 * @param account The account.
	 * @return true if the account is unlocked, false otherwise.
	 */
	public boolean isAccountUnlocked(final Account account) {
		return this.unlocked.contains(account);
	}

	/**
	 * Prunes all accounts that are not eligible for harvesting at the specified height. This can happen if an account is unlocked and then
	 * the balance of the account or the importance changes.
	 *
	 * @param height The height at which to check the accounts.
	 */
	public synchronized void prune(final BlockHeight height) {
		final Set<Account> accountsToRemove = this.unlocked.stream()
				.filter(account -> UnlockResult.SUCCESS != this.checkAccount(account, height)).collect(Collectors.toSet());
		this.unlocked.removeAll(accountsToRemove);
	}

	/**
	 * Determines if a given account is unlocked.
	 *
	 * @param address The account address.
	 * @return true if the account is unlocked, false otherwise.
	 */
	public boolean isAccountUnlocked(final Address address) {
		for (final Account account : this.unlocked) {
			if (account.getAddress().equals(address)) {
				return true;
			}
		}

		return false;
	}

	@Override
	public Iterator<Account> iterator() {
		return this.unlocked.iterator();
	}

	/**
	 * Gets the number of unlocked accounts.
	 *
	 * @return The number of unlocked accounts.
	 */
	public int size() {
		return this.unlocked.size();
	}

	/**
	 * Gets the maximum number of unlocked accounts.
	 *
	 * @return The maximum number of unlocked accounts.
	 */
	public int maxSize() {
		return this.maxUnlockedAccounts;
	}

	@Override
	public synchronized void close() {
		if (null != this.store) {
			this.store.close();
		}
	}
}
