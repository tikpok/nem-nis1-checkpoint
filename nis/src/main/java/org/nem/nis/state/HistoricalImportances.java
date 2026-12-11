package org.nem.nis.state;

import java.io.*;
import java.util.HashMap;
import org.nem.core.model.primitive.BlockHeight;
import org.nem.nis.checkpoint.CheckpointData;

/**
 * Container for historical account importance information.
 */
public class HistoricalImportances implements ReadOnlyHistoricalImportances {
	private final HashMap<BlockHeight, AccountImportance> importances = new HashMap<>();

	/**
	 * Creates a deep copy of this historical importances instance.
	 *
	 * @return A copy of this historical importances instance.
	 */
	public HistoricalImportances copy() {
		final HistoricalImportances copy = new HistoricalImportances();
		this.importances.values().stream().forEach(importance -> copy.addHistoricalImportance(importance.copy()));
		return copy;
	}

	@Override
	public double getHistoricalImportance(final BlockHeight height) {
		final AccountImportance importance = this.importances.get(height);
		return null == importance ? 0.0 : importance.getImportance(height);
	}

	@Override
	public double getHistoricalPageRank(final BlockHeight height) {
		final AccountImportance importance = this.importances.get(height);
		return null == importance ? 0.0 : importance.getLastPageRank();
	}

	@Override
	public int size() {
		return this.importances.size();
	}

	/**
	 * Adds an account importance to the historical importances.
	 *
	 * @param importance The account importance.
	 */
	public void addHistoricalImportance(final AccountImportance importance) {
		// It can happen that the importance is already set at this height.
		// (if due to a chain rollback a recalculation is necessary)
		this.importances.put(importance.getHeight(), importance);
	}

	/**
	 * Clears the historical importances.
	 */
	public void prune() {
		this.importances.clear();
	}

	void writeCheckpoint(final DataOutput out) throws IOException {
		CheckpointData.writeCount(out, this.importances.size());
		for (final AccountImportance importance : this.importances.values()) {
			importance.writeCheckpoint(out);
		}
	}

	static HistoricalImportances readCheckpoint(final DataInput in) throws IOException {
		final HistoricalImportances result = new HistoricalImportances();
		final int count = CheckpointData.readCount(in);
		for (int i = 0; i < count; ++i) {
			final AccountImportance importance = AccountImportance.readCheckpoint(in);
			CheckpointData.require(importance.isSet() && null == result.importances.put(importance.getHeight(), importance),
					"invalid historical importance");
		}
		return result;
	}
}
