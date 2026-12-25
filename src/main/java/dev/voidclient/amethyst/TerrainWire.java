package dev.voidclient.amethyst;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;

/**
 * The messages a client and a server exchange about distant terrain. The client says hello and the server answers
 * with an offer; the client then asks for tiles, with a hash of what it has, and the server answers each. A server
 * sends nothing to a client that has not said hello, so either side can be missing.
 */
final class TerrainWire {
    static final int PROTOCOL = 1;
    static final byte HELLO = 1;
    static final byte OFFER = 2;
    static final byte BIOMES = 3;
    static final byte WANT = 4;
    static final byte TILE = 5;

    /** What an offer says. Everything but {@link #OFFERED} means no terrain will come. */
    static final byte OFFERED = 0;
    static final byte NOT_HERE = 1;
    static final byte OTHER_VERSION = 2;
    static final byte OTHER_BLOCKS = 3;

    /** What a tile message holds. */
    static final byte DATA = 0;
    static final byte SAME = 1;
    static final byte NONE = 2;

    /** Fits the game's limit of 32,767 bytes for a message to the server. */
    static final int MAX_WANTS = 256;

    record Offer(int protocol, byte status, int session, int radius, int minY, int height, String dimension) {}

    record Want(int level, int x, int z, int hash) {}

    /** {@code unfinished} says the server is still reading its world, so the tile may soon have more. */
    record Tile(int session, int level, int x, int z, int hash, byte kind, boolean unfinished, byte[] data) {}

    private interface Writer {
        void write(DataOutputStream out) throws IOException;
    }

    private TerrainWire() {}

    private static byte[] message(byte kind, Writer writer) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeByte(kind);
            writer.write(out);
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return bytes.toByteArray();
    }

    /** Opens a message; the first byte says its kind. */
    static DataInputStream open(byte[] data) {
        return new DataInputStream(new ByteArrayInputStream(data));
    }

    static byte[] hello(int blocks) {
        return message(HELLO, out -> {
            out.writeInt(PROTOCOL);
            out.writeInt(blocks);
        });
    }

    static byte[] offer(Offer offer) {
        return message(OFFER, out -> {
            out.writeInt(offer.protocol);
            out.writeByte(offer.status);
            out.writeInt(offer.session);
            out.writeInt(offer.radius);
            out.writeInt(offer.minY);
            out.writeInt(offer.height);
            out.writeUTF(offer.dimension);
        });
    }

    static Offer readOffer(DataInputStream in) throws IOException {
        return new Offer(in.readInt(), in.readByte(), in.readInt(), in.readInt(), in.readInt(), in.readInt(),
            in.readUTF());
    }

    /** The names of biome numbers from {@code first} on. */
    static byte[] biomes(int session, int first, List<String> names) {
        return message(BIOMES, out -> {
            out.writeInt(session);
            out.writeShort(first);
            out.writeShort(names.size());
            for (var name : names) out.writeUTF(name);
        });
    }

    static byte[] want(int session, List<Want> wants) {
        return message(WANT, out -> {
            out.writeInt(session);
            out.writeShort(wants.size());
            for (var want : wants) {
                out.writeByte(want.level);
                out.writeInt(want.x);
                out.writeInt(want.z);
                out.writeInt(want.hash);
            }
        });
    }

    /** Reads what follows the session of a {@link #WANT}. */
    static List<Want> readWants(DataInputStream in) throws IOException {
        int count = in.readUnsignedShort();
        if (count > MAX_WANTS) throw new IOException("Asked for " + count + " tiles at once");
        var wants = new ArrayList<Want>(count);
        for (int i = 0; i < count; i++) {
            var want = new Want(in.readByte(), in.readInt(), in.readInt(), in.readInt());
            if (want.level < 0 || want.level >= VoxelData.LEVELS) throw new IOException("No level " + want.level);
            wants.add(want);
        }
        return wants;
    }

    static byte[] tile(Tile tile) {
        return message(TILE, out -> {
            out.writeInt(tile.session);
            out.writeByte(tile.level);
            out.writeInt(tile.x);
            out.writeInt(tile.z);
            out.writeInt(tile.hash);
            out.writeByte(tile.kind);
            out.writeBoolean(tile.unfinished);
            if (tile.kind == DATA) out.write(tile.data);
        });
    }

    static Tile readTile(DataInputStream in) throws IOException {
        var tile = new Tile(in.readInt(), in.readByte(), in.readInt(), in.readInt(), in.readInt(), in.readByte(),
            in.readBoolean(), in.readAllBytes());
        if (tile.level < 0 || tile.level >= VoxelData.LEVELS) throw new IOException("No level " + tile.level);
        return tile;
    }

    /** Names the content of a stored tile. Never zero, which stands for having none. */
    static int hash(byte[] stored) {
        var crc = new CRC32();
        crc.update(stored);
        int hash = (int) crc.getValue();
        return hash == 0 ? 1 : hash;
    }

    /** Packs voxels for sending, about half the size they are stored in: the palette, then deflated indexes. */
    static byte[] pack(int[] voxels) {
        var palette = new Int2IntOpenHashMap();
        palette.defaultReturnValue(-1);
        var raw = new byte[voxels.length * 2];
        var values = ByteBuffer.allocate(4 * Math.min(voxels.length, 65536));
        for (int i = 0, last = 0, index = -1; i < voxels.length; i++) {
            if (index < 0 || voxels[i] != last) {
                last = voxels[i];
                index = palette.get(last);
                if (index < 0) {
                    index = palette.size();
                    palette.put(last, index);
                    values.putInt(last);
                }
            }
            // Low bytes first, then all high bytes, which are left out when none is needed.
            raw[i] = (byte) index;
            raw[voxels.length + i] = (byte) (index >> 8);
        }
        var deflater = new Deflater(6, true);
        try {
            deflater.setInput(raw, 0, palette.size() > 256 ? raw.length : voxels.length);
            deflater.finish();
            var out = new ByteArrayOutputStream();
            out.writeBytes(ByteBuffer.allocate(4).putInt(palette.size()).array());
            out.write(values.array(), 0, values.position());
            var buffer = new byte[1 << 14];
            while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer));
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    /** Unpacks a tile of {@code volume} voxels. The data comes from a server, so nothing in it is trusted. */
    static int[] unpack(byte[] data, int volume) throws IOException {
        if (data.length < 8) throw new IOException("Short tile");
        var in = ByteBuffer.wrap(data);
        int size = in.getInt();
        if (size < 1 || size > 65536 || size > volume || in.remaining() < 4 * size) throw new IOException("Bad palette");
        var values = new int[size];
        for (int i = 0; i < size; i++) values[i] = in.getInt();
        var raw = new byte[size > 256 ? volume * 2 : volume];
        var inflater = new Inflater(true);
        try {
            inflater.setInput(data, in.position(), in.remaining());
            int filled = 0;
            while (filled < raw.length) {
                int read = inflater.inflate(raw, filled, raw.length - filled);
                if (read == 0) throw new IOException("Tile cut short");
                filled += read;
            }
        } catch (DataFormatException exception) {
            throw new IOException(exception);
        } finally {
            inflater.end();
        }
        var voxels = new int[volume];
        for (int i = 0; i < volume; i++) {
            int index = raw[i] & 0xff | (size > 256 ? (raw[volume + i] & 0xff) << 8 : 0);
            if (index >= size) throw new IOException("Bad index");
            voxels[i] = values[index];
        }
        return voxels;
    }

    /** Differs when the numbers of block states do: another game version, or other mods. */
    static int blocks() {
        var crc = new CRC32();
        for (var block : BuiltInRegistries.BLOCK) {
            var line = BuiltInRegistries.BLOCK.getKey(block) + "=" + Block.getId(block.defaultBlockState()) + ";";
            crc.update(line.getBytes(StandardCharsets.UTF_8));
        }
        crc.update(ByteBuffer.allocate(4).putInt(Block.BLOCK_STATE_REGISTRY.size()).flip());
        return (int) crc.getValue();
    }
}
