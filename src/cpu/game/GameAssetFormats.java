// From SiliconCraft aba1b00. See LICENSE in this directory.
package games.jvrcruz.siliconcraft.vm;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Native, uncompressed Game assets. See engine/game/formatmaster/README.md for the wire layout. */
public final class GameAssetFormats {
    public static final int TEXTURE_MAGIC = 0x58544353; // SCTX
    public static final int MESH_MAGIC = 0x334d4353; // SCM3
    public static final int VERSION = 1;
    public static final int HEADER_BYTES = 32;

    public record Texture(int width, int height, int frameWidth, int frameHeight, int[] pixels) {}
    public record Mesh(float[] x, float[] y, float[] z, int[] i0, int[] i1, int[] i2) {}

    private GameAssetFormats() {}

    private static ByteBuffer header(byte[] raw, int magic) {
        if (raw == null || raw.length < HEADER_BYTES) return null;
        ByteBuffer data = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        if (data.getInt() != magic || Short.toUnsignedInt(data.getShort()) != VERSION
                || Short.toUnsignedInt(data.getShort()) != HEADER_BYTES) return null;
        return data;
    }

    public static Texture decodeTexture(byte[] raw) {
        ByteBuffer data = header(raw, TEXTURE_MAGIC);
        if (data == null) return null;
        int width = data.getInt(), height = data.getInt();
        int frameWidth = data.getInt(), frameHeight = data.getInt();
        int pixelFormat = data.getInt(), flags = data.getInt();
        if (width <= 0 || height <= 0 || width > VirtualGameEngine.MAX_SPRITE_DIM
                || height > VirtualGameEngine.MAX_SPRITE_DIM || frameWidth <= 0 || frameHeight <= 0
                || width % frameWidth != 0 || height % frameHeight != 0 || pixelFormat != 1 || flags != 0) return null;
        long count = (long) width * height;
        if (count > VirtualGameEngine.MAX_SPRITE_PIXELS || HEADER_BYTES + count * 4 != raw.length) return null;
        int[] pixels = new int[(int) count];
        data.asIntBuffer().get(pixels);
        return new Texture(width, height, frameWidth, frameHeight, pixels);
    }

    public static Mesh decodeMesh(byte[] raw) {
        ByteBuffer data = header(raw, MESH_MAGIC);
        if (data == null) return null;
        int vertices = data.getInt(), triangles = data.getInt();
        int vertexFormat = data.getInt(), indexFormat = data.getInt();
        int flags = data.getInt(), reserved = data.getInt();
        if (vertices <= 0 || vertices > VirtualGameEngine.MAX_OBJ_VERTICES
                || triangles <= 0 || triangles > VirtualGameEngine.MAX_OBJ_TRIS
                || vertexFormat != 1 || indexFormat != 1 || flags != 0 || reserved != 0
                || HEADER_BYTES + 12L * vertices + 12L * triangles != raw.length) return null;
        float[] x = new float[vertices], y = new float[vertices], z = new float[vertices];
        var floats = data.asFloatBuffer();
        floats.get(x).get(y).get(z);
        for (int i = 0; i < vertices; i++) {
            if (!Float.isFinite(x[i]) || !Float.isFinite(y[i]) || !Float.isFinite(z[i])) return null;
        }
        data.position(HEADER_BYTES + vertices * 12);
        int[] i0 = new int[triangles], i1 = new int[triangles], i2 = new int[triangles];
        var indices = data.asIntBuffer();
        indices.get(i0).get(i1).get(i2);
        for (int i = 0; i < triangles; i++) {
            if (i0[i] < 0 || i0[i] >= vertices || i1[i] < 0 || i1[i] >= vertices
                    || i2[i] < 0 || i2[i] >= vertices) return null;
        }
        return new Mesh(x, y, z, i0, i1, i2);
    }
}
