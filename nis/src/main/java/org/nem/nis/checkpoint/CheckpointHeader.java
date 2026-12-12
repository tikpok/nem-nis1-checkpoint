package org.nem.nis.checkpoint;

import java.io.*;
import java.math.BigInteger;
import java.util.Objects;
import org.nem.core.crypto.Hash;
import org.nem.core.model.primitive.BlockChainScore;
import org.nem.nis.dbmodel.*;

/**
 * The block and score at which a checkpoint was saved.
 */
final class CheckpointHeader {
	final long height;
	final BlockChainScore score;
	final Hash blockHash;
	final Hash parentHash;
	private final Hash generationHash;
	private final int time;
	private final long difficulty;
	private final long totalFee;
	private final String lessor;

	CheckpointHeader(final DbBlock block, final BlockChainScore score) {
		this.height = block.getHeight();
		this.score = score;
		this.blockHash = block.getBlockHash();
		this.parentHash = block.getPrevBlockHash();
		this.generationHash = block.getGenerationHash();
		this.time = block.getTimeStamp();
		this.difficulty = Objects.requireNonNullElse(block.getDifficulty(), 0L);
		this.totalFee = Objects.requireNonNullElse(block.getTotalFee(), 0L);
		this.lessor = null == block.getLessor() ? "" : block.getLessor().getPrintableKey();
	}

	CheckpointHeader(final DataInput in) throws IOException {
		this.height = in.readLong();
		CheckpointData.require(0 < this.height, "invalid checkpoint block height");
		this.blockHash = CheckpointData.readHash(in);
		this.parentHash = CheckpointData.readHash(in);
		this.generationHash = CheckpointData.readHash(in);
		this.time = in.readInt();
		this.difficulty = in.readLong();
		this.totalFee = in.readLong();
		this.lessor = in.readUTF();
		final int scoreSize = in.readUnsignedByte();
		CheckpointData.require(0 < scoreSize && scoreSize <= 32, "invalid checkpoint score size");
		this.score = new BlockChainScore(new BigInteger(CheckpointData.readBytes(in, scoreSize)));
		CheckpointData.require(1 != this.height || BlockChainScore.ZERO.equals(this.score), "invalid nemesis score");
	}

	void write(final DataOutput out) throws IOException {
		out.writeLong(this.height);
		out.write(this.blockHash.getRaw());
		out.write(this.parentHash.getRaw());
		out.write(this.generationHash.getRaw());
		out.writeInt(this.time);
		out.writeLong(this.difficulty);
		out.writeLong(this.totalFee);
		out.writeUTF(this.lessor);
		final byte[] scoreBytes = this.score.getRaw().toByteArray();
		CheckpointData.require(scoreBytes.length <= 32, "checkpoint score is too large");
		out.writeByte(scoreBytes.length);
		out.write(scoreBytes);
	}

	boolean matches(final DbBlock block) {
		return null != block && this.height == block.getHeight() && this.blockHash.equals(block.getBlockHash())
				&& this.parentHash.equals(block.getPrevBlockHash()) && this.generationHash.equals(block.getGenerationHash())
				&& this.time == block.getTimeStamp() && this.difficulty == Objects.requireNonNullElse(block.getDifficulty(), 0L)
				&& this.totalFee == Objects.requireNonNullElse(block.getTotalFee(), 0L)
				&& this.lessor.equals(null == block.getLessor() ? "" : block.getLessor().getPrintableKey());
	}
}
