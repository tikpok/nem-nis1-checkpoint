package org.nem.nis.cache;

import java.io.*;

/**
 * A synchronized AccountStateCache implementation.
 */
public class SynchronizedAccountStateCache extends BasicSynchronizedAccountStateCache
		implements
			ExtendedAccountStateCache<SynchronizedAccountStateCache> {
	private final DefaultAccountStateCache accountStateCache;

	/**
	 * Creates a new cache.
	 *
	 * @param accountStateCache The account state cache.
	 */
	public SynchronizedAccountStateCache(final DefaultAccountStateCache accountStateCache) {
		super(accountStateCache);
		this.accountStateCache = accountStateCache;
	}

	@Override
	public void shallowCopyTo(final SynchronizedAccountStateCache rhs) {
		synchronized (rhs.lock) {
			this.accountStateCache.shallowCopyTo(rhs.accountStateCache);
		}
	}

	@Override
	public SynchronizedAccountStateCache copy() {
		synchronized (this.lock) {
			return new SynchronizedAccountStateCache(this.accountStateCache.copy());
		}
	}

	@Override
	public void commit() {
		synchronized (this.lock) {
			this.accountStateCache.commit();
		}
	}

	public SynchronizedAccountStateCache deepCopy() {
		synchronized (this.lock) {
			return new SynchronizedAccountStateCache(this.accountStateCache.deepCopy());
		}
	}

	void writeCheckpoint(final DataOutput out) throws IOException {
		synchronized (this.lock) {
			this.accountStateCache.writeCheckpoint(out);
		}
	}

	void readCheckpoint(final DataInput in) throws IOException {
		synchronized (this.lock) {
			this.accountStateCache.readCheckpoint(in);
		}
	}

	void trackCheckpointOrder() {
		this.accountStateCache.trackCheckpointOrder();
	}
}
