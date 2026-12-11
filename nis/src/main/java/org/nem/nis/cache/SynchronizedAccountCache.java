package org.nem.nis.cache;

import java.io.*;

/**
 * A synchronized AccountCache implementation.
 */
public class SynchronizedAccountCache extends BasicSynchronizedAccountCache implements ExtendedAccountCache<SynchronizedAccountCache> {
	private final DefaultAccountCache accountCache;

	/**
	 * Creates a new cache.
	 *
	 * @param accountCache The account cache.
	 */
	public SynchronizedAccountCache(final DefaultAccountCache accountCache) {
		super(accountCache);
		this.accountCache = accountCache;
	}

	@Override
	public void shallowCopyTo(final SynchronizedAccountCache rhs) {
		synchronized (rhs.lock) {
			this.accountCache.shallowCopyTo(rhs.accountCache);
		}
	}

	@Override
	public SynchronizedAccountCache copy() {
		synchronized (this.lock) {
			return new SynchronizedAccountCache(this.accountCache.copy());
		}
	}

	@Override
	public void commit() {
		synchronized (this.lock) {
			this.accountCache.commit();
		}
	}

	// TODO 20151013 J-J add to some interface
	public SynchronizedAccountCache deepCopy() {
		synchronized (this.lock) {
			return new SynchronizedAccountCache(this.accountCache.deepCopy());
		}
	}

	void writeCheckpoint(final DataOutput out) throws IOException {
		synchronized (this.lock) {
			this.accountCache.writeCheckpoint(out);
		}
	}

	void readCheckpoint(final DataInput in) throws IOException {
		synchronized (this.lock) {
			this.accountCache.readCheckpoint(in);
		}
	}
}
