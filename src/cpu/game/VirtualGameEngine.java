// Adapted from SiliconCraft aa94f8c. See LICENSE in this directory.
package games.jvrcruz.siliconcraft.vm;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Software-accelerated 2D/3D game engine backing {@code GSPRITE}, {@code G2D}, {@code G3D},
 * {@code GMATH}, and {@code GFRAME} instructions inside {@link VirtualCpu}.
 *
 * <p>Provides a Kaboom.js-style 2D entity/AABB physics/camera runtime and a Three.js-style
 * 3D scene graph + Z-buffered triangle rasterizer with Wavefront {@code .obj} mesh loading
 * and sprite sheet decoding from {@code romfs} or guest RAM. All mutations run on the CPU's
 * {@code executionLock}; presented frames copy cleanly to {@link VirtualCpu#getFramebuffer()}
 * or {@link VirtualGpu#submitPresentFrame(int[])}.
 */
public final class VirtualGameEngine {

    public static final int WIDTH = 960;
    public static final int HEIGHT = 540;
    public static final int PIXELS = WIDTH * HEIGHT;

    public static final int SCSP_MAGIC = 0x50534353; // "SCSP" little-endian

    public static final int MAX_SPRITES = 256;
    public static final int MAX_SPRITE_DIM = 2048;
    public static final int MAX_SPRITE_PIXELS = 4_194_304;
    public static final int MAX_2D_ENTITIES = 1024;
    public static final int MAX_3D_OBJECTS = 256;
    public static final int MAX_OBJ_VERTICES = 65_536;
    public static final int MAX_OBJ_TRIS = 65_536;

    // 2D / Sprite visual flags
    public static final int FLAG_FLIP_X = 1;
    public static final int FLAG_FLIP_Y = 2;
    public static final int FLAG_CENTER = 4;
    public static final int ENT_FLAG_HIDDEN = 4;

    // 3D material flags
    public static final int MAT_UNLIT = 1;
    public static final int MAT_WIREFRAME = 2;
    public static final int MAT_DOUBLE_SIDED = 4;
    public static final int MAT_HIDDEN = 8;

    private final int[] canvas = new int[PIXELS];
    private final float[] zBuffer = new float[PIXELS];

    // Sprites
    private static final class Sprite {
        final int id;
        final int width;
        final int height;
        final int[] pixels;
        int frameW;
        int frameH;
        int cols = 1;
        int rows = 1;
        int frameCount = 1;

        Sprite(int id, int width, int height, int[] pixels) {
            this.id = id;
            this.width = width;
            this.height = height;
            this.pixels = pixels;
            this.frameW = width;
            this.frameH = height;
        }
    }

    private final Map<Integer, Sprite> sprites = new LinkedHashMap<>();
    private int nextSpriteId = 1;

    // 2D Kaboom-style entities
    private static final class Entity2D {
        final int id;
        String tag = "";
        float x;
        float y;
        int w;
        int h;
        float vx;
        float vy;
        boolean solid;
        float gravityScale = 0f;
        float bounce = 0f;
        float drag = 0f;
        int spriteId = 0;
        int frame = 0;
        int color = 0xFFFFFFFF;
        int flags = 0;
        int layer = 0;
        boolean grounded = false;
        int lastHitId = 0;

        Entity2D(int id) {
            this.id = id;
        }
    }

    private final Map<Integer, Entity2D> entities2D = new LinkedHashMap<>();
    private int nextEntity2DId = 1;
    private float gravity2D = 1200f;
    private float cam2DX = 0f;
    private float cam2DY = 0f;
    private float cam2DZoom = 1f;
    private int cam2DFollowId = 0;
    private float cam2DFollowLerp = 1f;
    private float cam2DShakeIntensity = 0f;
    private int cam2DShakeRemainingMs = 0;
    private final Random random = new Random();

    // 3D Three.js-style scene
    private static final class Object3D {
        final int id;
        final float[] vx;
        final float[] vy;
        final float[] vz;
        final int[] i0;
        final int[] i1;
        final int[] i2;
        float x;
        float y;
        float z;
        float rxDeg;
        float ryDeg;
        float rzDeg;
        float sx = 1f;
        float sy = 1f;
        float sz = 1f;
        int color;
        int flags;

        Object3D(int id, float[] vx, float[] vy, float[] vz, int[] i0, int[] i1, int[] i2, int color) {
            this.id = id;
            this.vx = vx;
            this.vy = vy;
            this.vz = vz;
            this.i0 = i0;
            this.i1 = i1;
            this.i2 = i2;
            this.color = color == 0 ? 0xFFCCCCCC : normalizeOpaque(color);
        }
    }

    private final Map<Integer, Object3D> objects3D = new LinkedHashMap<>();
    private int nextObject3DId = 1;
    private float cam3DX = 0f;
    private float cam3DY = 1.5f;
    private float cam3DZ = 4.5f;
    private float look3DX = 0f;
    private float look3DY = 0f;
    private float look3DZ = 0f;
    private float fovDeg = 60f;
    private float nearPlane = 0.1f;
    private float farPlane = 200f;
    private int ambientColor = 0xFFFFFFFF;
    private float ambientIntensity = 0.35f;
    private float dirLightX = 0.45f;
    private float dirLightY = 0.80f;
    private float dirLightZ = 0.40f;
    private int dirLightColor = 0xFFFFFFFF;
    private float dirLightIntensity = 0.75f;

    // Frame timing
    private long lastBeginMs = 0L;
    private int lastDtMs = 16;
    private int smoothedFps = 60;
    private int frameCounter = 0;

    // Temp triangle clip scratch buffers for 3D rasterization
    private final float[] clipX = new float[8];
    private final float[] clipY = new float[8];
    private final float[] clipZ = new float[8];

    public VirtualGameEngine() {
        Arrays.fill(canvas, 0xFF051009);
        normalizeDirLight();
    }

    public void reset() {
        Arrays.fill(canvas, 0xFF051009);
        sprites.clear();
        nextSpriteId = 1;
        reset2D();
        reset3D();
        lastBeginMs = 0L;
        lastDtMs = 16;
        smoothedFps = 60;
        frameCounter = 0;
    }

    public void reset2D() {
        entities2D.clear();
        nextEntity2DId = 1;
        gravity2D = 1200f;
        cam2DX = 0f;
        cam2DY = 0f;
        cam2DZoom = 1f;
        cam2DFollowId = 0;
        cam2DFollowLerp = 1f;
        cam2DShakeIntensity = 0f;
        cam2DShakeRemainingMs = 0;
    }

    public void reset3D() {
        objects3D.clear();
        nextObject3DId = 1;
        cam3DX = 0f;
        cam3DY = 1.5f;
        cam3DZ = 4.5f;
        look3DX = 0f;
        look3DY = 0f;
        look3DZ = 0f;
        fovDeg = 60f;
        nearPlane = 0.1f;
        farPlane = 200f;
        ambientColor = 0xFFFFFFFF;
        ambientIntensity = 0.35f;
        dirLightX = 0.45f;
        dirLightY = 0.80f;
        dirLightZ = 0.40f;
        normalizeDirLight();
        dirLightColor = 0xFFFFFFFF;
        dirLightIntensity = 0.75f;
    }

    public int[] getCanvas() {
        return canvas;
    }

    // -------------------------------------------------------------------------
    // Frame timing & direct canvas operations (GFRAME)
    // -------------------------------------------------------------------------

    public int beginFrame(long wallMillis, int targetFps) {
        int dt;
        if (lastBeginMs == 0L) {
            dt = targetFps > 0 ? Math.max(1, 1000 / targetFps) : 16;
        } else {
            long raw = wallMillis - lastBeginMs;
            dt = (int) Math.max(1L, Math.min(100L, raw));
        }
        lastBeginMs = wallMillis;
        lastDtMs = dt;
        int instFps = Math.max(1, Math.min(999, 1000 / dt));
        smoothedFps = (smoothedFps * 3 + instFps) / 4;
        return dt;
    }

    public int getLastDtMs() {
        return lastDtMs;
    }

    public int getFps() {
        return smoothedFps;
    }

    public int incrementFrameCount() {
        return ++frameCounter;
    }

    public void clear(int color) {
        Arrays.fill(canvas, normalizeOpaque(color));
    }

    public void fillRect(int rx, int ry, int rw, int rh, int color) {
        if (rw <= 0 || rh <= 0) return;
        int xStart = Math.max(0, rx);
        int xEnd = Math.min(WIDTH, rx + rw);
        int yStart = Math.max(0, ry);
        int yEnd = Math.min(HEIGHT, ry + rh);
        if (xStart >= xEnd || yStart >= yEnd) return;

        int alpha = (color >>> 24) & 0xFF;
        if (alpha == 0 || alpha == 255) {
            int opaque = normalizeOpaque(color);
            for (int y = yStart; y < yEnd; y++) {
                int row = y * WIDTH;
                Arrays.fill(canvas, row + xStart, row + xEnd, opaque);
            }
            return;
        }
        for (int y = yStart; y < yEnd; y++) {
            int row = y * WIDTH;
            for (int x = xStart; x < xEnd; x++) {
                blendPixel(row + x, color);
            }
        }
    }

    public void drawLine(int x0, int y0, int x1, int y1, int color) {
        int c = normalizeOpaque(color);
        long dx = Math.abs((long) x1 - x0);
        long dy = Math.abs((long) y1 - y0);
        boolean xMajor = dx >= dy;
        long majorLen = xMajor ? dx : dy;
        long minorLen = xMajor ? dy : dx;
        long majorStart = xMajor ? x0 : y0;
        long minorStart = xMajor ? y0 : x0;
        int majorDir = (xMajor ? x0 <= x1 : y0 <= y1) ? 1 : -1;
        int minorDir = (xMajor ? y0 <= y1 : x0 <= x1) ? 1 : -1;
        int majorLimit = (xMajor ? WIDTH : HEIGHT) - 1;

        long firstStep = Math.max(0, majorDir > 0 ? -majorStart : majorStart - majorLimit);
        long lastStep = Math.min(majorLen, majorDir > 0 ? majorLimit - majorStart : majorStart);
        for (long step = firstStep; step <= lastStep; step++) {
            long minorStep = majorLen == 0 ? 0
                    : Long.divideUnsigned(step * minorLen + (majorLen - 1) / 2, majorLen);
            long major = majorStart + step * majorDir;
            long minor = minorStart + minorStep * minorDir;
            long x = xMajor ? major : minor;
            long y = xMajor ? minor : major;
            if (x >= 0 && x < WIDTH && y >= 0 && y < HEIGHT) {
                canvas[(int) y * WIDTH + (int) x] = c;
            }
        }
    }

    public void drawCircle(int cx, int cy, int r, int color, boolean filled) {
        if (r < 0) return;
        int c = normalizeOpaque(color);
        if (r == 0) {
            plotOpaque(cx, cy, c);
            return;
        }
        int x = 0;
        int y = r;
        int d = 3 - 2 * r;
        while (y >= x) {
            if (filled) {
                drawHSpan(cx - y, cx + y, cy + x, c);
                drawHSpan(cx - y, cx + y, cy - x, c);
                drawHSpan(cx - x, cx + x, cy + y, c);
                drawHSpan(cx - x, cx + x, cy - y, c);
            } else {
                plotOpaque(cx + x, cy + y, c);
                plotOpaque(cx - x, cy + y, c);
                plotOpaque(cx + x, cy - y, c);
                plotOpaque(cx - x, cy - y, c);
                plotOpaque(cx + y, cy + x, c);
                plotOpaque(cx - y, cy + x, c);
                plotOpaque(cx + y, cy - x, c);
                plotOpaque(cx - y, cy - x, c);
            }
            if (d < 0) {
                d += 4 * x + 6;
            } else {
                d += 4 * (x - y) + 10;
                y--;
            }
            x++;
        }
    }

    public int drawText(int x, int y, String text, int color, int scale) {
        if (text == null || text.isEmpty()) return 0;
        int s = Math.max(1, Math.min(16, scale));
        int opaque = normalizeOpaque(color);
        int cursorX = x;
        int cursorY = y;
        int maxWidth = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\n') {
                maxWidth = Math.max(maxWidth, cursorX - x);
                cursorX = x;
                cursorY += 8 * s;
                continue;
            }
            if (ch == '\r') continue;
            byte[] glyph = glyph5x7(ch);
            for (int row = 0; row < 7; row++) {
                int bits = glyph[row] & 0x1F;
                for (int col = 0; col < 5; col++) {
                    if ((bits & (1 << (4 - col))) != 0) {
                        fillRectOpaque(cursorX + col * s, cursorY + row * s, s, s, opaque);
                    }
                }
            }
            cursorX += 6 * s;
        }
        return Math.max(maxWidth, cursorX - x);
    }

    // -------------------------------------------------------------------------
    // Sprite Subsystem (GSPRITE)
    // -------------------------------------------------------------------------

    public int loadSpriteFromBytes(byte[] raw) {
        if (raw == null || raw.length == 0 || sprites.size() >= MAX_SPRITES) {
            return -1;
        }
        // Check raw SCSP container first (guaranteed dependency-free & headless-safe)
        if (raw.length >= 16) {
            ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            if (bb.getInt(0) == SCSP_MAGIC) {
                int w = bb.getInt(4);
                int h = bb.getInt(8);
                if (w <= 0 || h <= 0 || w > MAX_SPRITE_DIM || h > MAX_SPRITE_DIM) {
                    return -1;
                }
                long total = (long) w * h;
                if (total > MAX_SPRITE_PIXELS || 16L + total * 4L > raw.length) {
                    return -1;
                }
                int[] px = new int[(int) total];
                bb.position(16);
                for (int i = 0; i < px.length; i++) {
                    px[i] = bb.getInt();
                }
                return registerSprite(w, h, px);
            }
        }
        // Standard PNG / BMP / JPG / GIF via ImageIO
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(raw));
            if (img == null) {
                return -1;
            }
            int w = img.getWidth();
            int h = img.getHeight();
            if (w <= 0 || h <= 0 || w > MAX_SPRITE_DIM || h > MAX_SPRITE_DIM || (long) w * h > MAX_SPRITE_PIXELS) {
                return -1;
            }
            int[] px = img.getRGB(0, 0, w, h, null, 0, w);
            return registerSprite(w, h, px);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public int loadSpriteFromRam(int[] ram, int ptr, int w, int h) {
        if (ram == null || w <= 0 || h <= 0 || w > MAX_SPRITE_DIM || h > MAX_SPRITE_DIM || sprites.size() >= MAX_SPRITES) {
            return -1;
        }
        long total = (long) w * h;
        if (total > MAX_SPRITE_PIXELS || ptr < 0 || ptr + total > ram.length) {
            return -1;
        }
        int[] px = new int[(int) total];
        System.arraycopy(ram, ptr, px, 0, px.length);
        return registerSprite(w, h, px);
    }

    private int registerSprite(int w, int h, int[] px) {
        int id = nextSpriteId++;
        sprites.put(id, new Sprite(id, w, h, px));
        return id;
    }

    public int sliceSprite(int spriteId, int frameW, int frameH) {
        Sprite s = sprites.get(spriteId);
        if (s == null || frameW <= 0 || frameH <= 0 || frameW > s.width || frameH > s.height) {
            return -1;
        }
        s.frameW = frameW;
        s.frameH = frameH;
        s.cols = Math.max(1, s.width / frameW);
        s.rows = Math.max(1, s.height / frameH);
        s.frameCount = s.cols * s.rows;
        return s.frameCount;
    }

    public int drawSprite(int spriteId, int x, int y, int frame, int scaleXMilli, int scaleYMilli, int rotDeg, int tint, int flags) {
        Sprite s = sprites.get(spriteId);
        if (s == null) return 0;

        int sxM = scaleXMilli == 0 ? 1000 : scaleXMilli;
        int syM = scaleYMilli == 0 ? 1000 : scaleYMilli;
        boolean flipX = (flags & FLAG_FLIP_X) != 0;
        boolean flipY = (flags & FLAG_FLIP_Y) != 0;
        if (sxM < 0) {
            flipX = !flipX;
            sxM = -sxM;
        }
        if (syM < 0) {
            flipY = !flipY;
            syM = -syM;
        }
        float scaleX = sxM / 1000f;
        float scaleY = syM / 1000f;
        if (scaleX <= 0f || scaleY <= 0f) return 0;

        int frameIdx = ((frame % s.frameCount) + s.frameCount) % s.frameCount;
        int srcOriginX = (frameIdx % s.cols) * s.frameW;
        int srcOriginY = (frameIdx / s.cols) * s.frameH;
        int fw = s.frameW;
        int fh = s.frameH;
        boolean centered = (flags & FLAG_CENTER) != 0;
        boolean applyTint = tint != 0 && tint != -1;
        int tintR = (tint >>> 16) & 0xFF;
        int tintG = (tint >>> 8) & 0xFF;
        int tintB = tint & 0xFF;

        int angleMod = ((rotDeg % 360) + 360) % 360;
        if (angleMod == 0 && Math.abs(scaleX - 1f) < 1e-4f && Math.abs(scaleY - 1f) < 1e-4f) {
            int dx = centered ? x - fw / 2 : x;
            int dy = centered ? y - fh / 2 : y;
            int xStart = Math.max(0, -dx);
            int xEnd = Math.min(fw, WIDTH - dx);
            int yStart = Math.max(0, -dy);
            int yEnd = Math.min(fh, HEIGHT - dy);
            if (xStart >= xEnd || yStart >= yEnd) return 0;

            for (int py = yStart; py < yEnd; py++) {
                int sy = srcOriginY + (flipY ? (fh - 1 - py) : py);
                int srcRow = sy * s.width + srcOriginX;
                int dstRow = (dy + py) * WIDTH + dx;
                for (int px = xStart; px < xEnd; px++) {
                    int sx = flipX ? (fw - 1 - px) : px;
                    int c = s.pixels[srcRow + sx];
                    if (applyTint) c = applyTint(c, tintR, tintG, tintB);
                    blendPixel(dstRow + px, c);
                }
            }
            return 1;
        }

        float dstW = fw * scaleX;
        float dstH = fh * scaleY;
        float cx = centered ? x : (x + dstW * 0.5f);
        float cy = centered ? y : (y + dstH * 0.5f);
        double rad = Math.toRadians(rotDeg);
        float cos = (float) Math.cos(rad);
        float sin = (float) Math.sin(rad);

        float halfW = dstW * 0.5f;
        float halfH = dstH * 0.5f;
        float boundX = Math.abs(halfW * cos) + Math.abs(halfH * sin) + 1f;
        float boundY = Math.abs(halfW * sin) + Math.abs(halfH * cos) + 1f;

        int minX = Math.max(0, (int) Math.floor(cx - boundX));
        int maxX = Math.min(WIDTH - 1, (int) Math.ceil(cx + boundX));
        int minY = Math.max(0, (int) Math.floor(cy - boundY));
        int maxY = Math.min(HEIGHT - 1, (int) Math.ceil(cy + boundY));
        if (minX > maxX || minY > maxY) return 0;

        float invSx = 1f / scaleX;
        float invSy = 1f / scaleY;
        float srcCenterX = fw * 0.5f;
        float srcCenterY = fh * 0.5f;

        for (int py = minY; py <= maxY; py++) {
            float ry = py + 0.5f - cy;
            int dstRow = py * WIDTH;
            for (int px = minX; px <= maxX; px++) {
                float rx = px + 0.5f - cx;
                float lx = (rx * cos + ry * sin) * invSx + srcCenterX;
                float ly = (-rx * sin + ry * cos) * invSy + srcCenterY;
                int ix = (int) Math.floor(lx);
                int iy = (int) Math.floor(ly);
                if (ix < 0 || ix >= fw || iy < 0 || iy >= fh) continue;
                int sx = srcOriginX + (flipX ? (fw - 1 - ix) : ix);
                int sy = srcOriginY + (flipY ? (fh - 1 - iy) : iy);
                int c = s.pixels[sy * s.width + sx];
                if (applyTint) c = applyTint(c, tintR, tintG, tintB);
                blendPixel(dstRow + px, c);
            }
        }
        return 1;
    }

    public int querySprite(int spriteId, int prop) {
        Sprite s = sprites.get(spriteId);
        if (prop == 0) {
            return s != null ? 1 : 0;
        }
        if (s == null) return -1;
        return switch (prop) {
            case 1 -> s.width;
            case 2 -> s.height;
            case 3 -> s.frameCount;
            case 4 -> s.frameW;
            case 5 -> s.frameH;
            default -> -1;
        };
    }

    public int freeSprite(int spriteId) {
        return sprites.remove(spriteId) != null ? 1 : 0;
    }

    public int clearSprites() {
        int count = sprites.size();
        sprites.clear();
        return count;
    }

    // -------------------------------------------------------------------------
    // Kaboom.js 2D Entity, Physics & Camera Engine (G2D)
    // -------------------------------------------------------------------------

    public int spawn2DRect(int x, int y, int w, int h, int color, String tag) {
        if (entities2D.size() >= MAX_2D_ENTITIES) return -1;
        Entity2D e = new Entity2D(nextEntity2DId++);
        e.x = x;
        e.y = y;
        e.w = Math.max(1, w);
        e.h = Math.max(1, h);
        e.color = color == 0 ? 0xFFFFFFFF : color;
        e.tag = tag == null ? "" : tag;
        entities2D.put(e.id, e);
        return e.id;
    }

    public int spawn2DSprite(int x, int y, int spriteId, int w, int h, String tag) {
        if (entities2D.size() >= MAX_2D_ENTITIES) return -1;
        Sprite s = sprites.get(spriteId);
        if (s == null) return -1;
        Entity2D e = new Entity2D(nextEntity2DId++);
        e.x = x;
        e.y = y;
        e.spriteId = spriteId;
        e.w = w > 0 ? w : s.frameW;
        e.h = h > 0 ? h : s.frameH;
        e.color = -1;
        e.tag = tag == null ? "" : tag;
        entities2D.put(e.id, e);
        return e.id;
    }

    public int destroy2D(int id) {
        if (cam2DFollowId == id) cam2DFollowId = 0;
        return entities2D.remove(id) != null ? 1 : 0;
    }

    public int set2DPos(int id, int x, int y) {
        Entity2D e = entities2D.get(id);
        if (e == null) return 0;
        e.x = x;
        e.y = y;
        return 1;
    }

    public int set2DVel(int id, int vx, int vy) {
        Entity2D e = entities2D.get(id);
        if (e == null) return 0;
        e.vx = vx;
        e.vy = vy;
        return 1;
    }

    public int set2DBody(int id, int solid, int gravityScaleMilli, int bounceMilli, int dragMilli) {
        Entity2D e = entities2D.get(id);
        if (e == null) return 0;
        e.solid = solid != 0;
        e.gravityScale = gravityScaleMilli / 1000f;
        e.bounce = Math.max(0f, Math.min(1f, bounceMilli / 1000f));
        e.drag = Math.max(0f, dragMilli / 1000f);
        return 1;
    }

    public int set2DVisual(int id, int spriteId, int frame, int color, int flags, int layer) {
        Entity2D e = entities2D.get(id);
        if (e == null) return 0;
        e.spriteId = Math.max(0, spriteId);
        e.frame = frame;
        e.color = color;
        e.flags = flags;
        e.layer = layer;
        return 1;
    }

    public int set2DTag(int id, String tag) {
        Entity2D e = entities2D.get(id);
        if (e == null) return 0;
        e.tag = tag == null ? "" : tag;
        return 1;
    }

    public int get2DProp(int id, int prop) {
        if (prop == 10) return entities2D.size();
        Entity2D e = entities2D.get(id);
        if (prop == 0) return e != null ? 1 : 0;
        if (e == null) return 0;
        return switch (prop) {
            case 1 -> Math.round(e.x);
            case 2 -> Math.round(e.y);
            case 3 -> Math.round(e.vx);
            case 4 -> Math.round(e.vy);
            case 5 -> e.w;
            case 6 -> e.h;
            case 7 -> e.grounded ? 1 : 0;
            case 8 -> e.lastHitId;
            case 9 -> e.frame;
            default -> 0;
        };
    }

    public void set2DGravity(int gravityPxSec2) {
        this.gravity2D = gravityPxSec2;
    }

    public int step2D(int dtMs) {
        int clampedMs = Math.max(0, Math.min(100, dtMs));
        float dt = clampedMs / 1000f;
        if (cam2DShakeRemainingMs > 0) {
            cam2DShakeRemainingMs = Math.max(0, cam2DShakeRemainingMs - clampedMs);
        }

        if (dt > 0f && !entities2D.isEmpty()) {
            List<Entity2D> list = new ArrayList<>(entities2D.values());
            for (Entity2D e : list) {
                e.lastHitId = 0;
                e.vy += gravity2D * e.gravityScale * dt;
                if (e.drag > 0f) {
                    float factor = Math.max(0f, 1f - e.drag * dt);
                    e.vx *= factor;
                }

                // Integrate & resolve X
                if (e.vx != 0f) {
                    e.x += e.vx * dt;
                    if (e.solid) {
                        for (Entity2D other : list) {
                            if (other == e || !other.solid) continue;
                            if (overlaps(e, other)) {
                                if (e.vx > 0f) {
                                    e.x = other.x - e.w;
                                } else {
                                    e.x = other.x + other.w;
                                }
                                e.lastHitId = other.id;
                                other.lastHitId = e.id;
                                e.vx = e.bounce > 0f ? -e.vx * e.bounce : 0f;
                            }
                        }
                    }
                }

                // Integrate & resolve Y
                boolean wasFalling = e.vy >= 0f;
                if (e.gravityScale == 0f && e.vy == 0f) {
                    continue;
                }
                e.grounded = false;
                e.y += e.vy * dt;
                if (e.solid) {
                    for (Entity2D other : list) {
                        if (other == e || !other.solid) continue;
                        if (overlaps(e, other)) {
                            if (wasFalling) {
                                e.y = other.y - e.h;
                                e.grounded = true;
                            } else {
                                e.y = other.y + other.h;
                            }
                            e.lastHitId = other.id;
                            other.lastHitId = e.id;
                            if (e.bounce > 0.05f && Math.abs(e.vy) > 25f) {
                                e.vy = -e.vy * e.bounce;
                                e.grounded = false;
                            } else {
                                e.vy = 0f;
                            }
                        }
                    }
                }
            }
        }

        if (cam2DFollowId != 0) {
            Entity2D target = entities2D.get(cam2DFollowId);
            if (target != null) {
                float viewW = WIDTH / Math.max(0.1f, cam2DZoom);
                float viewH = HEIGHT / Math.max(0.1f, cam2DZoom);
                float tx = target.x + target.w * 0.5f - viewW * 0.5f;
                float ty = target.y + target.h * 0.5f - viewH * 0.5f;
                cam2DX += (tx - cam2DX) * cam2DFollowLerp;
                cam2DY += (ty - cam2DY) * cam2DFollowLerp;
            }
        }

        return entities2D.size();
    }

    public int collides2D(int idA, int idB) {
        Entity2D a = entities2D.get(idA);
        Entity2D b = entities2D.get(idB);
        if (a == null || b == null || a == b) return 0;
        return overlaps(a, b) ? 1 : 0;
    }

    public int collidesTag2D(int id, String tag) {
        Entity2D a = entities2D.get(id);
        if (a == null) return -1;
        if (tag == null) return 0;
        for (Entity2D other : entities2D.values()) {
            if (other != a && tag.equals(other.tag) && overlaps(a, other)) {
                a.lastHitId = other.id;
                return other.id;
            }
        }
        return 0;
    }

    public int findTag2D(String tag, int nth) {
        if (tag == null || nth < 0) return 0;
        int seen = 0;
        for (Entity2D e : entities2D.values()) {
            if (tag.equals(e.tag)) {
                if (seen == nth) return e.id;
                seen++;
            }
        }
        return 0;
    }

    public void set2DCam(int camOp, int arg0, int arg1, int arg2) {
        switch (camOp) {
            case 0 -> {
                cam2DFollowId = 0;
                cam2DX = arg0;
                cam2DY = arg1;
            }
            case 1 -> {
                cam2DFollowId = arg0;
                cam2DFollowLerp = arg1 <= 0 ? 1f : Math.max(0.01f, Math.min(1f, arg1 / 1000f));
            }
            case 2 -> {
                cam2DShakeIntensity = Math.max(0f, arg0);
                cam2DShakeRemainingMs = Math.max(0, arg1);
            }
            case 3 -> {
                cam2DZoom = arg0 <= 0 ? 1f : Math.max(0.1f, Math.min(8f, arg0 / 1000f));
            }
            default -> {
            }
        }
    }

    public int draw2D(int bgColor) {
        if (bgColor != 0) {
            clear(bgColor);
        }
        if (entities2D.isEmpty()) return 0;

        float shakeX = 0f;
        float shakeY = 0f;
        if (cam2DShakeRemainingMs > 0 && cam2DShakeIntensity > 0f) {
            shakeX = (random.nextFloat() * 2f - 1f) * cam2DShakeIntensity;
            shakeY = (random.nextFloat() * 2f - 1f) * cam2DShakeIntensity;
        }
        float cx = cam2DX + shakeX;
        float cy = cam2DY + shakeY;

        List<Entity2D> sorted = new ArrayList<>(entities2D.values());
        sorted.sort(Comparator.comparingInt((Entity2D e) -> e.layer).thenComparingInt(e -> e.id));

        int drawn = 0;
        for (Entity2D e : sorted) {
            if ((e.flags & ENT_FLAG_HIDDEN) != 0) continue;
            int sx = Math.round((e.x - cx) * cam2DZoom);
            int sy = Math.round((e.y - cy) * cam2DZoom);
            int sw = Math.max(1, Math.round(e.w * cam2DZoom));
            int sh = Math.max(1, Math.round(e.h * cam2DZoom));
            if (sx >= WIDTH || sy >= HEIGHT || sx + sw <= 0 || sy + sh <= 0) continue;

            Sprite sp = e.spriteId > 0 ? sprites.get(e.spriteId) : null;
            if (sp != null) {
                int scaleXM = Math.max(1, Math.round(sw * 1000f / sp.frameW));
                int scaleYM = Math.max(1, Math.round(sh * 1000f / sp.frameH));
                drawSprite(sp.id, sx, sy, e.frame, scaleXM, scaleYM, 0, e.color, e.flags & (FLAG_FLIP_X | FLAG_FLIP_Y));
            } else {
                fillRect(sx, sy, sw, sh, e.color);
            }
            drawn++;
        }
        return drawn;
    }

    private static boolean overlaps(Entity2D a, Entity2D b) {
        return a.x < b.x + b.w
                && a.x + a.w > b.x
                && a.y < b.y + b.h
                && a.y + a.h > b.y;
    }

    // -------------------------------------------------------------------------
    // Three.js 3D Scene Graph & Z-Buffered Rasterizer (G3D)
    // -------------------------------------------------------------------------

    public int add3DMesh(int type, int a0, int a1, int a2, int color) {
        if (objects3D.size() >= MAX_3D_OBJECTS) return -1;
        return switch (type) {
            case 0 -> createBoxMesh(a0, a1, a2, color);
            case 1 -> createPlaneMesh(a0, a1, color);
            case 2 -> createSphereMesh(a0, a1, a2, color);
            default -> -1;
        };
    }

    private int createBoxMesh(int wMilli, int hMilli, int dMilli, int color) {
        float hw = Math.max(0.01f, (wMilli == 0 ? 1000 : wMilli) / 2000f);
        float hh = Math.max(0.01f, (hMilli == 0 ? 1000 : hMilli) / 2000f);
        float hd = Math.max(0.01f, (dMilli == 0 ? 1000 : dMilli) / 2000f);

        float[] vx = {-hw, hw, hw, -hw, -hw, hw, hw, -hw};
        float[] vy = {-hh, -hh, hh, hh, -hh, -hh, hh, hh};
        float[] vz = {hd, hd, hd, hd, -hd, -hd, -hd, -hd};
        int[] i0 = {0, 0, 1, 1, 5, 5, 4, 4, 3, 3, 4, 4};
        int[] i1 = {1, 2, 5, 6, 4, 7, 0, 3, 2, 6, 0, 1};
        int[] i2 = {2, 3, 6, 2, 7, 6, 3, 7, 6, 7, 1, 5};
        return registerObject3D(vx, vy, vz, i0, i1, i2, color);
    }

    private int createPlaneMesh(int wMilli, int dMilli, int color) {
        float hw = Math.max(0.01f, (wMilli == 0 ? 2000 : wMilli) / 2000f);
        float hd = Math.max(0.01f, (dMilli == 0 ? 2000 : dMilli) / 2000f);

        float[] vx = {-hw, hw, hw, -hw};
        float[] vy = {0f, 0f, 0f, 0f};
        float[] vz = {hd, hd, -hd, -hd};
        int[] i0 = {0, 0};
        int[] i1 = {1, 2};
        int[] i2 = {2, 3};
        Object3D obj = new Object3D(nextObject3DId++, vx, vy, vz, i0, i1, i2, color);
        obj.flags = MAT_DOUBLE_SIDED;
        objects3D.put(obj.id, obj);
        return obj.id;
    }

    private int createSphereMesh(int rMilli, int segsArg, int ringsArg, int color) {
        float r = Math.max(0.01f, (rMilli == 0 ? 1000 : rMilli) / 1000f);
        int segs = segsArg <= 0 ? 12 : Math.max(6, Math.min(24, segsArg));
        int rings = ringsArg <= 0 ? 8 : Math.max(4, Math.min(16, ringsArg));

        int vCount = (rings + 1) * (segs + 1);
        float[] vx = new float[vCount];
        float[] vy = new float[vCount];
        float[] vz = new float[vCount];
        int vi = 0;
        for (int lat = 0; lat <= rings; lat++) {
            double theta = Math.PI * lat / rings;
            float sinT = (float) Math.sin(theta);
            float cosT = (float) Math.cos(theta);
            for (int lon = 0; lon <= segs; lon++) {
                double phi = 2.0 * Math.PI * lon / segs;
                vx[vi] = r * sinT * (float) Math.cos(phi);
                vy[vi] = r * cosT;
                vz[vi] = r * sinT * (float) Math.sin(phi);
                vi++;
            }
        }

        int tCount = rings * segs * 2;
        int[] i0 = new int[tCount];
        int[] i1 = new int[tCount];
        int[] i2 = new int[tCount];
        int ti = 0;
        int stride = segs + 1;
        for (int lat = 0; lat < rings; lat++) {
            for (int lon = 0; lon < segs; lon++) {
                int a = lat * stride + lon;
                int b = a + stride;
                i0[ti] = a; i1[ti] = a + 1; i2[ti] = b; ti++;
                i0[ti] = b; i1[ti] = a + 1; i2[ti] = b + 1; ti++;
            }
        }
        return registerObject3D(vx, vy, vz, i0, i1, i2, color);
    }

    public int loadObjMesh(byte[] objBytes, int scaleMilli, int color) {
        if (objBytes == null || objBytes.length == 0 || objects3D.size() >= MAX_3D_OBJECTS) {
            return -1;
        }
        float scale = (scaleMilli == 0 ? 1000 : scaleMilli) / 1000f;
        String text = new String(objBytes, StandardCharsets.UTF_8);
        List<Float> xs = new ArrayList<>();
        List<Float> ys = new ArrayList<>();
        List<Float> zs = new ArrayList<>();
        List<Integer> t0 = new ArrayList<>();
        List<Integer> t1 = new ArrayList<>();
        List<Integer> t2 = new ArrayList<>();

        String[] lines = text.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.startsWith("v ") || line.startsWith("v\t")) {
                if (xs.size() >= MAX_OBJ_VERTICES) break;
                String[] parts = line.split("\\s+");
                if (parts.length >= 4) {
                    try {
                        xs.add(Float.parseFloat(parts[1]) * scale);
                        ys.add(Float.parseFloat(parts[2]) * scale);
                        zs.add(Float.parseFloat(parts[3]) * scale);
                    } catch (NumberFormatException ignored) {
                    }
                }
            } else if (line.startsWith("f ") || line.startsWith("f\t")) {
                String[] parts = line.split("\\s+");
                if (parts.length >= 4) {
                    int[] poly = new int[parts.length - 1];
                    boolean ok = true;
                    for (int k = 1; k < parts.length; k++) {
                        int idx = parseObjVertexIndex(parts[k], xs.size());
                        if (idx < 0 || idx >= xs.size()) {
                            ok = false;
                            break;
                        }
                        poly[k - 1] = idx;
                    }
                    if (ok && poly.length >= 3) {
                        for (int k = 1; k < poly.length - 1; k++) {
                            if (t0.size() >= MAX_OBJ_TRIS) break;
                            t0.add(poly[0]);
                            t1.add(poly[k]);
                            t2.add(poly[k + 1]);
                        }
                    }
                }
            }
        }

        if (xs.isEmpty() || t0.isEmpty()) {
            return -1;
        }
        float[] vx = new float[xs.size()];
        float[] vy = new float[ys.size()];
        float[] vz = new float[zs.size()];
        for (int i = 0; i < xs.size(); i++) {
            vx[i] = xs.get(i);
            vy[i] = ys.get(i);
            vz[i] = zs.get(i);
        }
        int[] i0 = new int[t0.size()];
        int[] i1 = new int[t1.size()];
        int[] i2 = new int[t2.size()];
        for (int i = 0; i < t0.size(); i++) {
            i0[i] = t0.get(i);
            i1[i] = t1.get(i);
            i2[i] = t2.get(i);
        }
        return registerObject3D(vx, vy, vz, i0, i1, i2, color);
    }

    private static int parseObjVertexIndex(String token, int vertCount) {
        int slash = token.indexOf('/');
        String num = slash >= 0 ? token.substring(0, slash) : token;
        try {
            int raw = Integer.parseInt(num);
            if (raw > 0) return raw - 1;
            if (raw < 0) return vertCount + raw;
        } catch (NumberFormatException ignored) {
        }
        return -1;
    }

    private int registerObject3D(float[] vx, float[] vy, float[] vz, int[] i0, int[] i1, int[] i2, int color) {
        int id = nextObject3DId++;
        objects3D.put(id, new Object3D(id, vx, vy, vz, i0, i1, i2, color));
        return id;
    }

    public int set3DPos(int id, int xMilli, int yMilli, int zMilli) {
        Object3D o = objects3D.get(id);
        if (o == null) return 0;
        o.x = xMilli / 1000f;
        o.y = yMilli / 1000f;
        o.z = zMilli / 1000f;
        return 1;
    }

    public int set3DRot(int id, int rxDeg, int ryDeg, int rzDeg) {
        Object3D o = objects3D.get(id);
        if (o == null) return 0;
        o.rxDeg = rxDeg;
        o.ryDeg = ryDeg;
        o.rzDeg = rzDeg;
        return 1;
    }

    public int set3DScale(int id, int sxMilli, int syMilli, int szMilli) {
        Object3D o = objects3D.get(id);
        if (o == null) return 0;
        o.sx = sxMilli / 1000f;
        o.sy = syMilli / 1000f;
        o.sz = szMilli / 1000f;
        return 1;
    }

    public int set3DMaterial(int id, int color, int flags) {
        Object3D o = objects3D.get(id);
        if (o == null) return 0;
        if (color != 0) o.color = normalizeOpaque(color);
        o.flags = flags;
        return 1;
    }

    public int remove3D(int id) {
        return objects3D.remove(id) != null ? 1 : 0;
    }

    public void set3DCamPos(int xMilli, int yMilli, int zMilli) {
        cam3DX = xMilli / 1000f;
        cam3DY = yMilli / 1000f;
        cam3DZ = zMilli / 1000f;
    }

    public void set3DCamLookAt(int txMilli, int tyMilli, int tzMilli) {
        look3DX = txMilli / 1000f;
        look3DY = tyMilli / 1000f;
        look3DZ = tzMilli / 1000f;
    }

    public void set3DCamProj(int fovDegArg, int nearMilli, int farMilli) {
        this.fovDeg = Math.max(15f, Math.min(140f, fovDegArg <= 0 ? 60f : fovDegArg));
        this.nearPlane = Math.max(0.02f, nearMilli <= 0 ? 0.1f : nearMilli / 1000f);
        this.farPlane = Math.max(this.nearPlane + 1f, farMilli <= 0 ? 200f : farMilli / 1000f);
    }

    public void set3DAmbientLight(int color, int intensityMilli) {
        this.ambientColor = color == 0 ? 0xFFFFFFFF : normalizeOpaque(color);
        this.ambientIntensity = Math.max(0f, Math.min(2f, intensityMilli / 1000f));
    }

    public void set3DDirLight(int dxMilli, int dyMilli, int dzMilli, int color, int intensityMilli) {
        float lx = dxMilli / 1000f;
        float ly = dyMilli / 1000f;
        float lz = dzMilli / 1000f;
        if (lx != 0f || ly != 0f || lz != 0f) {
            dirLightX = lx;
            dirLightY = ly;
            dirLightZ = lz;
            normalizeDirLight();
        }
        this.dirLightColor = color == 0 ? 0xFFFFFFFF : normalizeOpaque(color);
        this.dirLightIntensity = Math.max(0f, Math.min(2f, intensityMilli / 1000f));
    }

    private void normalizeDirLight() {
        float len = (float) Math.sqrt(dirLightX * dirLightX + dirLightY * dirLightY + dirLightZ * dirLightZ);
        if (len > 1e-6f) {
            dirLightX /= len;
            dirLightY /= len;
            dirLightZ /= len;
        }
    }

    public int get3DProp(int id, int prop) {
        if (prop == 8) return objects3D.size();
        Object3D o = objects3D.get(id);
        if (prop == 0) return o != null ? 1 : 0;
        if (o == null) return 0;
        return switch (prop) {
            case 1 -> Math.round(o.x * 1000f);
            case 2 -> Math.round(o.y * 1000f);
            case 3 -> Math.round(o.z * 1000f);
            case 4 -> Math.round(o.rxDeg);
            case 5 -> Math.round(o.ryDeg);
            case 6 -> Math.round(o.rzDeg);
            case 7 -> o.i0.length;
            default -> 0;
        };
    }

    public int render3D(int bgColor) {
        if (bgColor != 0) {
            clear(bgColor);
        }
        Arrays.fill(zBuffer, Float.POSITIVE_INFINITY);
        if (objects3D.isEmpty()) return 0;

        // Build lookAt view basis (forward vector f = normalize(look - cam), right r = f x up, trueUp u = r x f)
        float fx = look3DX - cam3DX;
        float fy = look3DY - cam3DY;
        float fz = look3DZ - cam3DZ;
        float fLen = (float) Math.sqrt(fx * fx + fy * fy + fz * fz);
        if (fLen < 1e-6f) {
            fx = 0f; fy = 0f; fz = -1f;
        } else {
            fx /= fLen; fy /= fLen; fz /= fLen;
        }
        float upRefX = 0f, upRefY = 1f, upRefZ = 0f;
        if (Math.abs(fy) > 0.999f) {
            upRefX = 0f; upRefY = 0f; upRefZ = 1f;
        }
        float rx = fy * upRefZ - fz * upRefY;
        float ry = fz * upRefX - fx * upRefZ;
        float rz = fx * upRefY - fy * upRefX;
        float rLen = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
        rx /= rLen; ry /= rLen; rz /= rLen;

        float ux = ry * fz - rz * fy;
        float uy = rz * fx - rx * fz;
        float uz = rx * fy - ry * fx;

        float aspect = (float) WIDTH / HEIGHT;
        float tanHalfFov = (float) Math.tan(Math.toRadians(fovDeg * 0.5));
        float focalY = 1f / tanHalfFov;
        float focalX = focalY / aspect;
        float halfW = WIDTH * 0.5f;
        float halfH = HEIGHT * 0.5f;

        float ambR = ((ambientColor >>> 16) & 0xFF) / 255f * ambientIntensity;
        float ambG = ((ambientColor >>> 8) & 0xFF) / 255f * ambientIntensity;
        float ambB = (ambientColor & 0xFF) / 255f * ambientIntensity;
        float dirR = ((dirLightColor >>> 16) & 0xFF) / 255f * dirLightIntensity;
        float dirG = ((dirLightColor >>> 8) & 0xFF) / 255f * dirLightIntensity;
        float dirB = (dirLightColor & 0xFF) / 255f * dirLightIntensity;

        int renderedTris = 0;

        for (Object3D obj : objects3D.values()) {
            if ((obj.flags & MAT_HIDDEN) != 0) continue;

            // Euler XYZ model rotation matrix
            double ax = Math.toRadians(obj.rxDeg);
            double ay = Math.toRadians(obj.ryDeg);
            double az = Math.toRadians(obj.rzDeg);
            float cx = (float) Math.cos(ax), sx = (float) Math.sin(ax);
            float cy = (float) Math.cos(ay), sy = (float) Math.sin(ay);
            float cz = (float) Math.cos(az), sz = (float) Math.sin(az);

            float m00 = cy * cz;
            float m01 = sx * sy * cz - cx * sz;
            float m02 = cx * sy * cz + sx * sz;
            float m10 = cy * sz;
            float m11 = sx * sy * sz + cx * cz;
            float m12 = cx * sy * sz - sx * cz;
            float m20 = -sy;
            float m21 = sx * cy;
            float m22 = cx * cy;

            int vCount = obj.vx.length;
            float[] wx = new float[vCount];
            float[] wy = new float[vCount];
            float[] wz = new float[vCount];
            float[] cxArr = new float[vCount];
            float[] cyArr = new float[vCount];
            float[] czArr = new float[vCount];

            for (int v = 0; v < vCount; v++) {
                float lx = obj.vx[v] * obj.sx;
                float ly = obj.vy[v] * obj.sy;
                float lz = obj.vz[v] * obj.sz;
                float worldX = m00 * lx + m01 * ly + m02 * lz + obj.x;
                float worldY = m10 * lx + m11 * ly + m12 * lz + obj.y;
                float worldZ = m20 * lx + m21 * ly + m22 * lz + obj.z;
                wx[v] = worldX;
                wy[v] = worldY;
                wz[v] = worldZ;

                float dx = worldX - cam3DX;
                float dy = worldY - cam3DY;
                float dz = worldZ - cam3DZ;
                cxArr[v] = dx * rx + dy * ry + dz * rz;
                cyArr[v] = dx * ux + dy * uy + dz * uz;
                czArr[v] = dx * fx + dy * fy + dz * fz; // +z forward into screen
            }

            boolean unlit = (obj.flags & MAT_UNLIT) != 0;
            boolean wireframe = (obj.flags & MAT_WIREFRAME) != 0;
            boolean doubleSided = (obj.flags & MAT_DOUBLE_SIDED) != 0;
            int baseR = (obj.color >>> 16) & 0xFF;
            int baseG = (obj.color >>> 8) & 0xFF;
            int baseB = obj.color & 0xFF;

            for (int t = 0; t < obj.i0.length; t++) {
                int ia = obj.i0[t];
                int ib = obj.i1[t];
                int ic = obj.i2[t];

                // World-space face normal for culling & lighting
                float e1x = wx[ib] - wx[ia], e1y = wy[ib] - wy[ia], e1z = wz[ib] - wz[ia];
                float e2x = wx[ic] - wx[ia], e2y = wy[ic] - wy[ia], e2z = wz[ic] - wz[ia];
                float nx = e1y * e2z - e1z * e2y;
                float ny = e1z * e2x - e1x * e2z;
                float nz = e1x * e2y - e1y * e2x;

                if (!doubleSided && !wireframe) {
                    float vx = wx[ia] - cam3DX;
                    float vy = wy[ia] - cam3DY;
                    float vz = wz[ia] - cam3DZ;
                    if (nx * vx + ny * vy + nz * vz >= 0f) {
                        continue;
                    }
                }

                // Clip against nearPlane (cz >= nearPlane) and farPlane rejection
                float za = czArr[ia], zb = czArr[ib], zc = czArr[ic];
                if (za > farPlane && zb > farPlane && zc > farPlane) continue;
                int polyVerts = clipNearPlane(
                        cxArr[ia], cyArr[ia], za,
                        cxArr[ib], cyArr[ib], zb,
                        cxArr[ic], cyArr[ic], zc,
                        nearPlane
                );
                if (polyVerts < 3) continue;

                int triColor;
                if (unlit) {
                    triColor = obj.color;
                } else {
                    float nLen = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                    float nDotL = 0f;
                    if (nLen > 1e-6f) {
                        float inv = 1f / nLen;
                        nDotL = (nx * dirLightX + ny * dirLightY + nz * dirLightZ) * inv;
                        if (doubleSided) nDotL = Math.abs(nDotL);
                        else nDotL = Math.max(0f, nDotL);
                    }
                    int rCol = Math.min(255, Math.round(baseR * (ambR + dirR * nDotL)));
                    int gCol = Math.min(255, Math.round(baseG * (ambG + dirG * nDotL)));
                    int bCol = Math.min(255, Math.round(baseB * (ambB + dirB * nDotL)));
                    triColor = 0xFF000000 | (rCol << 16) | (gCol << 8) | bCol;
                }

                // Project clipped polygon (3 or 4 vertices) and rasterize as fan
                float p0x = halfW + (clipX[0] / clipZ[0]) * focalX * halfW;
                float p0y = halfH - (clipY[0] / clipZ[0]) * focalY * halfH;
                float p0z = clipZ[0];
                for (int k = 1; k < polyVerts - 1; k++) {
                    float p1x = halfW + (clipX[k] / clipZ[k]) * focalX * halfW;
                    float p1y = halfH - (clipY[k] / clipZ[k]) * focalY * halfH;
                    float p1z = clipZ[k];
                    float p2x = halfW + (clipX[k + 1] / clipZ[k + 1]) * focalX * halfW;
                    float p2y = halfH - (clipY[k + 1] / clipZ[k + 1]) * focalY * halfH;
                    float p2z = clipZ[k + 1];

                    if (wireframe) {
                        drawLineZ(Math.round(p0x), Math.round(p0y), p0z, Math.round(p1x), Math.round(p1y), p1z, triColor);
                        drawLineZ(Math.round(p1x), Math.round(p1y), p1z, Math.round(p2x), Math.round(p2y), p2z, triColor);
                        drawLineZ(Math.round(p2x), Math.round(p2y), p2z, Math.round(p0x), Math.round(p0y), p0z, triColor);
                    } else {
                        rasterizeTriangleZ(p0x, p0y, p0z, p1x, p1y, p1z, p2x, p2y, p2z, triColor);
                    }
                    renderedTris++;
                }
            }
        }
        return renderedTris;
    }

    private int clipNearPlane(
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float near
    ) {
        float[] sx = {x0, x1, x2};
        float[] sy = {y0, y1, y2};
        float[] sz = {z0, z1, z2};
        int out = 0;
        for (int i = 0; i < 3; i++) {
            int j = (i + 1) % 3;
            boolean inA = sz[i] >= near;
            boolean inB = sz[j] >= near;
            if (inA) {
                clipX[out] = sx[i];
                clipY[out] = sy[i];
                clipZ[out] = sz[i];
                out++;
                if (!inB) {
                    float t = (near - sz[i]) / (sz[j] - sz[i]);
                    clipX[out] = sx[i] + t * (sx[j] - sx[i]);
                    clipY[out] = sy[i] + t * (sy[j] - sy[i]);
                    clipZ[out] = near;
                    out++;
                }
            } else if (inB) {
                float t = (near - sz[i]) / (sz[j] - sz[i]);
                clipX[out] = sx[i] + t * (sx[j] - sx[i]);
                clipY[out] = sy[i] + t * (sy[j] - sy[i]);
                clipZ[out] = near;
                out++;
            }
        }
        return out;
    }

    private void rasterizeTriangleZ(
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            int color
    ) {
        int minX = Math.max(0, (int) Math.floor(Math.min(x0, Math.min(x1, x2))));
        int maxX = Math.min(WIDTH - 1, (int) Math.ceil(Math.max(x0, Math.max(x1, x2))));
        int minY = Math.max(0, (int) Math.floor(Math.min(y0, Math.min(y1, y2))));
        int maxY = Math.min(HEIGHT - 1, (int) Math.ceil(Math.max(y0, Math.max(y1, y2))));
        if (minX > maxX || minY > maxY) return;

        float area = (x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0);
        if (Math.abs(area) < 1e-4f) return;
        float invArea = 1f / area;

        for (int py = minY; py <= maxY; py++) {
            float cy = py + 0.5f;
            int row = py * WIDTH;
            for (int px = minX; px <= maxX; px++) {
                float cx = px + 0.5f;
                float w0 = ((x1 - cx) * (y2 - cy) - (y1 - cy) * (x2 - cx)) * invArea;
                float w1 = ((x2 - cx) * (y0 - cy) - (y2 - cy) * (x0 - cx)) * invArea;
                float w2 = 1f - w0 - w1;
                if (w0 < -1e-4f || w1 < -1e-4f || w2 < -1e-4f) continue;
                float z = w0 * z0 + w1 * z1 + w2 * z2;
                int idx = row + px;
                if (z < zBuffer[idx]) {
                    zBuffer[idx] = z;
                    canvas[idx] = color;
                }
            }
        }
    }

    private void drawLineZ(int x0, int y0, float z0, int x1, int y1, float z1, int color) {
        int steps = Math.max(Math.abs(x1 - x0), Math.abs(y1 - y0));
        if (steps == 0) {
            if (x0 >= 0 && x0 < WIDTH && y0 >= 0 && y0 < HEIGHT) {
                int idx = y0 * WIDTH + x0;
                if (z0 <= zBuffer[idx]) {
                    zBuffer[idx] = z0;
                    canvas[idx] = color;
                }
            }
            return;
        }
        if (steps > 4096) steps = 4096;
        for (int s = 0; s <= steps; s++) {
            float t = (float) s / steps;
            int x = Math.round(x0 + (x1 - x0) * t);
            int y = Math.round(y0 + (y1 - y0) * t);
            if (x < 0 || x >= WIDTH || y < 0 || y >= HEIGHT) continue;
            float z = z0 + (z1 - z0) * t - 0.01f;
            int idx = y * WIDTH + x;
            if (z <= zBuffer[idx]) {
                zBuffer[idx] = z;
                canvas[idx] = color;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Math helpers (GMATH)
    // -------------------------------------------------------------------------

    public static int mathOp(int subOp, int a0, int a1, int a2, int a3) {
        return switch (subOp) {
            case 0 -> (int) Math.round(Math.sin(Math.toRadians(a0)) * 1000.0);
            case 1 -> (int) Math.round(Math.cos(Math.toRadians(a0)) * 1000.0);
            case 2 -> (int) Math.round(Math.toDegrees(Math.atan2(a0, a1)));
            case 3 -> {
                long dx = (long) a2 - a0;
                long dy = (long) a3 - a1;
                yield (int) Math.round(Math.hypot(dx, dy));
            }
            case 4 -> a0 + (int) Math.round((a1 - a0) * (a2 / 1000.0));
            case 5 -> Math.max(a1, Math.min(a2, a0));
            case 6 -> a0 <= 0 ? 0 : (int) Math.sqrt(a0);
            default -> 0;
        };
    }

    // -------------------------------------------------------------------------
    // Pixel & Font Utilities
    // -------------------------------------------------------------------------

    private static int normalizeOpaque(int color) {
        return (color & 0xFF000000) == 0 ? (color | 0xFF000000) : color;
    }

    private static int applyTint(int c, int tr, int tg, int tb) {
        int a = (c >>> 24) & 0xFF;
        int r = (((c >>> 16) & 0xFF) * tr) / 255;
        int g = (((c >>> 8) & 0xFF) * tg) / 255;
        int b = ((c & 0xFF) * tb) / 255;
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private void blendPixel(int dstIdx, int c) {
        int a = (c >>> 24) & 0xFF;
        if (a == 0) return;
        if (a == 255) {
            canvas[dstIdx] = c;
            return;
        }
        int dst = canvas[dstIdx];
        int inv = 255 - a;
        int r = (((c >>> 16) & 0xFF) * a + ((dst >>> 16) & 0xFF) * inv) / 255;
        int g = (((c >>> 8) & 0xFF) * a + ((dst >>> 8) & 0xFF) * inv) / 255;
        int b = ((c & 0xFF) * a + (dst & 0xFF) * inv) / 255;
        canvas[dstIdx] = 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private void fillRectOpaque(int rx, int ry, int rw, int rh, int opaqueColor) {
        int xStart = Math.max(0, rx);
        int xEnd = Math.min(WIDTH, rx + rw);
        int yStart = Math.max(0, ry);
        int yEnd = Math.min(HEIGHT, ry + rh);
        if (xStart >= xEnd || yStart >= yEnd) return;
        for (int y = yStart; y < yEnd; y++) {
            int row = y * WIDTH;
            Arrays.fill(canvas, row + xStart, row + xEnd, opaqueColor);
        }
    }

    private void plotOpaque(int x, int y, int c) {
        if (x >= 0 && x < WIDTH && y >= 0 && y < HEIGHT) {
            canvas[y * WIDTH + x] = c;
        }
    }

    private void drawHSpan(int xStart, int xEnd, int y, int c) {
        if (y < 0 || y >= HEIGHT) return;
        int xs = Math.max(0, xStart);
        int xe = Math.min(WIDTH - 1, xEnd);
        if (xs <= xe) {
            int row = y * WIDTH;
            Arrays.fill(canvas, row + xs, row + xe + 1, c);
        }
    }

    // Minimal 5x7 ASCII bitmap font (32..126)
    private static final byte[][] FONT_5X7 = {
            {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00}, // ' '
            {0x04, 0x04, 0x04, 0x04, 0x04, 0x00, 0x04}, // '!'
            {0x0A, 0x0A, 0x00, 0x00, 0x00, 0x00, 0x00}, // '"'
            {0x0A, 0x1F, 0x0A, 0x0A, 0x1F, 0x0A, 0x00}, // '#'
            {0x04, 0x0F, 0x14, 0x0E, 0x05, 0x1E, 0x04}, // '$'
            {0x18, 0x19, 0x02, 0x04, 0x08, 0x13, 0x03}, // '%'
            {0x0C, 0x12, 0x14, 0x08, 0x15, 0x12, 0x0D}, // '&'
            {0x04, 0x04, 0x08, 0x00, 0x00, 0x00, 0x00}, // '''
            {0x02, 0x04, 0x08, 0x08, 0x08, 0x04, 0x02}, // '('
            {0x08, 0x04, 0x02, 0x02, 0x02, 0x04, 0x08}, // ')'
            {0x00, 0x04, 0x15, 0x0E, 0x15, 0x04, 0x00}, // '*'
            {0x00, 0x04, 0x04, 0x1F, 0x04, 0x04, 0x00}, // '+'
            {0x00, 0x00, 0x00, 0x00, 0x04, 0x04, 0x08}, // ','
            {0x00, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x00}, // '-'
            {0x00, 0x00, 0x00, 0x00, 0x00, 0x04, 0x00}, // '.'
            {0x01, 0x01, 0x02, 0x04, 0x08, 0x10, 0x10}, // '/'
            {0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E}, // '0'
            {0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E}, // '1'
            {0x0E, 0x11, 0x01, 0x02, 0x04, 0x08, 0x1F}, // '2'
            {0x1F, 0x02, 0x04, 0x02, 0x01, 0x11, 0x0E}, // '3'
            {0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02}, // '4'
            {0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E}, // '5'
            {0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E}, // '6'
            {0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08}, // '7'
            {0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E}, // '8'
            {0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C}, // '9'
            {0x00, 0x04, 0x00, 0x00, 0x04, 0x00, 0x00}, // ':'
            {0x00, 0x04, 0x00, 0x00, 0x04, 0x04, 0x08}, // ';'
            {0x02, 0x04, 0x08, 0x10, 0x08, 0x04, 0x02}, // '<'
            {0x00, 0x00, 0x1F, 0x00, 0x1F, 0x00, 0x00}, // '='
            {0x08, 0x04, 0x02, 0x01, 0x02, 0x04, 0x08}, // '>'
            {0x0E, 0x11, 0x01, 0x02, 0x04, 0x00, 0x04}, // '?'
            {0x0E, 0x11, 0x17, 0x15, 0x17, 0x10, 0x0E}, // '@'
            {0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11}, // 'A'
            {0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E}, // 'B'
            {0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E}, // 'C'
            {0x1C, 0x12, 0x11, 0x11, 0x11, 0x12, 0x1C}, // 'D'
            {0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F}, // 'E'
            {0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10}, // 'F'
            {0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0F}, // 'G'
            {0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11}, // 'H'
            {0x0E, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E}, // 'I'
            {0x07, 0x02, 0x02, 0x02, 0x02, 0x12, 0x0C}, // 'J'
            {0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11}, // 'K'
            {0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F}, // 'L'
            {0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11}, // 'M'
            {0x11, 0x19, 0x15, 0x13, 0x11, 0x11, 0x11}, // 'N'
            {0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E}, // 'O'
            {0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10}, // 'P'
            {0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D}, // 'Q'
            {0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11}, // 'R'
            {0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E}, // 'S'
            {0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04}, // 'T'
            {0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E}, // 'U'
            {0x11, 0x11, 0x11, 0x11, 0x11, 0x0A, 0x04}, // 'V'
            {0x11, 0x11, 0x11, 0x15, 0x15, 0x1B, 0x11}, // 'W'
            {0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11}, // 'X'
            {0x11, 0x11, 0x0A, 0x04, 0x04, 0x04, 0x04}, // 'Y'
            {0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F}, // 'Z'
            {0x0E, 0x08, 0x08, 0x08, 0x08, 0x08, 0x0E}, // '['
            {0x10, 0x10, 0x08, 0x04, 0x02, 0x01, 0x01}, // '\'
            {0x0E, 0x02, 0x02, 0x02, 0x02, 0x02, 0x0E}, // ']'
            {0x04, 0x0A, 0x11, 0x00, 0x00, 0x00, 0x00}, // '^'
            {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x1F}, // '_'
            {0x08, 0x04, 0x02, 0x00, 0x00, 0x00, 0x00}, // '`'
            {0x00, 0x00, 0x0E, 0x01, 0x0F, 0x11, 0x0F}, // 'a'
            {0x10, 0x10, 0x16, 0x19, 0x11, 0x11, 0x1E}, // 'b'
            {0x00, 0x00, 0x0E, 0x10, 0x10, 0x11, 0x0E}, // 'c'
            {0x01, 0x01, 0x0D, 0x13, 0x11, 0x11, 0x0F}, // 'd'
            {0x00, 0x00, 0x0E, 0x11, 0x1F, 0x10, 0x0E}, // 'e'
            {0x06, 0x09, 0x08, 0x1C, 0x08, 0x08, 0x08}, // 'f'
            {0x00, 0x00, 0x0F, 0x11, 0x0F, 0x01, 0x0E}, // 'g'
            {0x10, 0x10, 0x16, 0x19, 0x11, 0x11, 0x11}, // 'h'
            {0x04, 0x00, 0x0C, 0x04, 0x04, 0x04, 0x0E}, // 'i'
            {0x02, 0x00, 0x06, 0x02, 0x02, 0x12, 0x0C}, // 'j'
            {0x10, 0x10, 0x12, 0x14, 0x18, 0x14, 0x12}, // 'k'
            {0x0C, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E}, // 'l'
            {0x00, 0x00, 0x1A, 0x15, 0x15, 0x11, 0x11}, // 'm'
            {0x00, 0x00, 0x16, 0x19, 0x11, 0x11, 0x11}, // 'n'
            {0x00, 0x00, 0x0E, 0x11, 0x11, 0x11, 0x0E}, // 'o'
            {0x00, 0x00, 0x1E, 0x11, 0x1E, 0x10, 0x10}, // 'p'
            {0x00, 0x00, 0x0D, 0x13, 0x0F, 0x01, 0x01}, // 'q'
            {0x00, 0x00, 0x16, 0x19, 0x10, 0x10, 0x10}, // 'r'
            {0x00, 0x00, 0x0F, 0x10, 0x0E, 0x01, 0x1E}, // 's'
            {0x08, 0x08, 0x1C, 0x08, 0x08, 0x09, 0x06}, // 't'
            {0x00, 0x00, 0x11, 0x11, 0x11, 0x13, 0x0D}, // 'u'
            {0x00, 0x00, 0x11, 0x11, 0x11, 0x0A, 0x04}, // 'v'
            {0x00, 0x00, 0x11, 0x11, 0x15, 0x15, 0x0A}, // 'w'
            {0x00, 0x00, 0x11, 0x0A, 0x04, 0x0A, 0x11}, // 'x'
            {0x00, 0x00, 0x11, 0x11, 0x0F, 0x01, 0x0E}, // 'y'
            {0x00, 0x00, 0x1F, 0x02, 0x04, 0x08, 0x1F}, // 'z'
            {0x02, 0x04, 0x04, 0x08, 0x04, 0x04, 0x02}, // '{'
            {0x04, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04}, // '|'
            {0x08, 0x04, 0x04, 0x02, 0x04, 0x04, 0x08}, // '}'
            {0x00, 0x08, 0x15, 0x02, 0x00, 0x00, 0x00}  // '~'
    };

    private static byte[] glyph5x7(char c) {
        int idx = c - 32;
        if (idx >= 0 && idx < FONT_5X7.length) {
            return FONT_5X7[idx];
        }
        return FONT_5X7['?' - 32];
    }
}
