package org.nem.nis.checkpoint;

import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.nem.core.crypto.*;
import org.nem.core.model.*;
import org.nem.core.model.mosaic.*;
import org.nem.core.model.namespace.NamespaceId;
import org.nem.core.model.primitive.*;

/**
 * Value encodings shared by the checkpoint sections.
 */
public final class CheckpointData {
	private static final int HASH_SIZE = 32;
	private static final int MAX_ENTRIES = 20_000_000;

	private CheckpointData() {
	}

	public static MessageDigest newDigest() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (final NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	public static int readCount(final DataInput in) throws IOException {
		final int count = in.readInt();
		require(0 <= count && count <= MAX_ENTRIES, "invalid checkpoint entry count");
		return count;
	}

	public static void writeCount(final DataOutput out, final int count) throws IOException {
		require(0 <= count && count <= MAX_ENTRIES, "invalid checkpoint entry count");
		out.writeInt(count);
	}

	public static void require(final boolean condition, final String message) throws IOException {
		if (!condition) {
			throw new IOException(message);
		}
	}

	public static void writeAddress(final DataOutput out, final Address address) throws IOException {
		out.writeUTF(address.getEncoded());
		final PublicKey publicKey = address.getPublicKey();
		out.writeBoolean(null != publicKey);
		if (null != publicKey) {
			out.write(publicKey.getRaw());
		}
	}

	public static Address readAddress(final DataInput in) throws IOException {
		final Address address = Address.fromEncoded(in.readUTF());
		require(address.isValid() && address.getVersion() == NetworkInfos.getDefault().getVersion(), "invalid checkpoint address");
		if (!in.readBoolean()) {
			return in instanceof Input ? ((Input) in).withDatabaseKey(address) : address;
		}

		final Address withKey = Address.fromPublicKey(new PublicKey(readBytes(in, HASH_SIZE)));
		require(address.equals(withKey), "checkpoint public key does not match its address");
		return withKey;
	}

	public static byte[] readBytes(final DataInput in, final int size) throws IOException {
		final byte[] data = new byte[size];
		in.readFully(data);
		return data;
	}

	public static Hash readHash(final DataInput in) throws IOException {
		return new Hash(readBytes(in, HASH_SIZE));
	}

	public static BlockHeight readOptionalHeight(final DataInput in) throws IOException {
		final long height = in.readLong();
		require(0 <= height, "invalid checkpoint height");
		return 0 == height ? null : new BlockHeight(height);
	}

	public static void writeOptionalHeight(final DataOutput out, final BlockHeight height) throws IOException {
		out.writeLong(null == height ? 0 : height.getRaw());
	}

	public static <T extends Enum<T>> T readEnum(final DataInput in, final Class<T> type) throws IOException {
		return Enum.valueOf(type, in.readUTF());
	}

	public static void writeMosaicId(final DataOutput out, final MosaicId id) throws IOException {
		out.writeUTF(id.getNamespaceId().toString());
		out.writeUTF(id.getName());
	}

	public static MosaicId readMosaicId(final DataInput in) throws IOException {
		return new MosaicId(new NamespaceId(in.readUTF()), in.readUTF());
	}

	public static void writeDefinition(final DataOutput out, final MosaicDefinition definition) throws IOException {
		writeAddress(out, definition.getCreator().getAddress());
		writeMosaicId(out, definition.getId());
		out.writeUTF(definition.getDescriptor().toString());
		final Collection<NemProperty> properties = definition.getProperties().asCollection();
		out.writeInt(properties.size());
		for (final NemProperty property : properties) {
			out.writeUTF(property.getName());
			out.writeUTF(property.getValue());
		}

		final MosaicLevy levy = definition.getMosaicLevy();
		out.writeBoolean(null != levy);
		if (null != levy) {
			out.writeInt(levy.getType().value());
			writeAddress(out, levy.getRecipient().getAddress());
			writeMosaicId(out, levy.getMosaicId());
			out.writeLong(levy.getFee().getRaw());
		}
	}

	public static MosaicDefinition readDefinition(final DataInput in) throws IOException {
		final Account creator = new Account(readAddress(in));
		final MosaicId id = readMosaicId(in);
		final MosaicDescriptor descriptor = new MosaicDescriptor(in.readUTF());
		final int count = readCount(in);
		require(count <= 4, "invalid number of mosaic properties");
		final List<NemProperty> properties = new ArrayList<>(count);
		for (int i = 0; i < count; ++i) {
			properties.add(new NemProperty(in.readUTF(), in.readUTF()));
		}

		final MosaicLevy levy = in.readBoolean()
				? new MosaicLevy(MosaicTransferFeeType.fromValue(in.readInt()), new Account(readAddress(in)), readMosaicId(in),
						Quantity.fromValue(in.readLong()))
				: null;
		return new MosaicDefinition(creator, id, descriptor, new DefaultMosaicProperties(properties), levy);
	}

	static final class Input extends DataInputStream {
		private Map<String, PublicKey> publicKeys = Collections.emptyMap();

		Input(final InputStream source) {
			super(source);
		}

		void setPublicKeys(final Map<String, PublicKey> publicKeys) {
			this.publicKeys = publicKeys;
		}

		private Address withDatabaseKey(final Address address) throws IOException {
			final PublicKey key = this.publicKeys.get(address.getEncoded());
			if (null == key) {
				return address;
			}
			final Address withKey = Address.fromPublicKey(key);
			require(address.equals(withKey), "database public key does not match its address");
			return withKey;
		}
	}
}
