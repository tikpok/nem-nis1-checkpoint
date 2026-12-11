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
	DbBlock findTip();

	void loadMosaicIdsThrough(BlockHeight height, MosaicIdCache destination);

	Map<String, PublicKey> loadCheckpointPublicKeys();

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
