package org.nem.nis.dao;

import java.util.Collection;
import java.util.Map;
import org.nem.core.crypto.PublicKey;
import org.nem.core.model.primitive.BlockHeight;
import org.nem.nis.cache.MosaicIdCache;
import org.nem.nis.dbmodel.DbBlock;

/**
 * DAO for accessing DbBlock objects.
 */
public interface BlockDao extends ReadOnlyBlockDao {
	/**
	 * Retrieves the DbBlock with the greatest height from the db.
	 *
	 * @return The last DbBlock or null.
	 */
	DbBlock findLastBlock();

	/**
	 * Gets at most limit blocks after height. This function adds the mosaic ids created in the returned blocks to the specified mosaic id
	 * cache instead of the cache used by this dao.
	 *
	 * @param height The height of the block before the first desired block.
	 * @param limit The maximum number of blocks to return.
	 * @param mosaicIdCache The mosaic id cache to update.
	 * @return The blocks.
	 */
	Collection<DbBlock> getBlocksAfterAndUpdateCache(final BlockHeight height, int limit, final MosaicIdCache mosaicIdCache);

	/**
	 * Adds the mosaic ids created in blocks up to and including the given height to the specified mosaic id cache.
	 *
	 * @param height The height of the last block to include.
	 * @param mosaicIdCache The mosaic id cache to update.
	 */
	void loadMosaicIdsThrough(final BlockHeight height, final MosaicIdCache mosaicIdCache);

	/**
	 * Gets the public keys of all accounts with a known public key.
	 *
	 * @return The public keys keyed by encoded address.
	 */
	Map<String, PublicKey> getKnownPublicKeys();

	/**
	 * Saves full block in the database, along with associated transactions, signers, etc.
	 *
	 * @param block DbBlock to save.
	 */
	void save(DbBlock block);

	/**
	 * Saves all blocks in the database, along with associated transactions, signers, etc.
	 *
	 * @param blocks Blocks to save.
	 */
	void save(final Collection<DbBlock> blocks);

	/**
	 * Deletes blocks after given block.
	 *
	 * @param height The height of the reference block.
	 */
	void deleteBlocksAfterHeight(final BlockHeight height);
}
