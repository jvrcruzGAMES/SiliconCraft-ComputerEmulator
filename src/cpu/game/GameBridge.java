package games.jvrcruz.siliconcraft.vm;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public final class GameBridge {
    private final VirtualGameEngine engine = new VirtualGameEngine();
    private final ByteBuffer frame = ByteBuffer.allocate(VirtualGameEngine.PIXELS * 4)
            .order(ByteOrder.LITTLE_ENDIAN);

    public static void main(String[] args) throws IOException {
        new GameBridge().run();
    }

    private void run() throws IOException {
        var input = new DataInputStream(new BufferedInputStream(System.in));
        var output = new DataOutputStream(new BufferedOutputStream(System.out));
        output.writeInt(0x5343474D); // SCGM handshake
        output.flush();
        int kind;
        while ((kind = input.read()) != -1) {
            int op = input.readUnsignedByte();
            int[] a = new int[9];
            for (int i = 0; i < a.length; i++) a[i] = input.readInt();
            byte[] payload = input.readNBytes(input.readInt());
            int result;
            try {
                result = switch (kind) {
                    case 0 -> sprite(op, a, payload);
                    case 1 -> scene2d(op, a, payload);
                    case 2 -> scene3d(op, a, payload);
                    case 3 -> frame(op, a, payload);
                    default -> throw new IllegalArgumentException("Unknown game command");
                };
            } catch (RuntimeException e) {
                output.writeBoolean(false);
                output.flush();
                continue;
            }
            output.writeBoolean(true);
            output.writeInt(result);
            if (kind == 3 && op == 6) {
                frame.asIntBuffer().put(engine.getCanvas());
                output.write(frame.array());
            }
            output.flush();
        }
    }

    private int sprite(int op, int[] a, byte[] payload) {
        return switch (op) {
            case 0 -> engine.loadSpriteFromBytes(payload);
            case 1 -> {
                int[] pixels = new int[payload.length / 4];
                ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels);
                yield engine.loadSpriteFromRam(pixels, 0, a[1], a[2]);
            }
            case 2 -> engine.sliceSprite(a[0], a[1], a[2]);
            case 3 -> engine.drawSprite(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7], a[8]);
            case 4 -> engine.querySprite(a[0], a[1]);
            case 5 -> engine.freeSprite(a[0]);
            case 6 -> engine.clearSprites();
            default -> -1;
        };
    }

    private int scene2d(int op, int[] a, byte[] payload) {
        String tag = new String(payload, StandardCharsets.UTF_8);
        return switch (op) {
            case 0 -> engine.spawn2DRect(a[0], a[1], a[2], a[3], a[4], tag);
            case 1 -> engine.spawn2DSprite(a[0], a[1], a[2], a[3], a[4], tag);
            case 2 -> engine.destroy2D(a[0]);
            case 3 -> engine.set2DPos(a[0], a[1], a[2]);
            case 4 -> engine.set2DVel(a[0], a[1], a[2]);
            case 5 -> engine.set2DBody(a[0], a[1], a[2], a[3], a[4]);
            case 6 -> engine.set2DVisual(a[0], a[1], a[2], a[3], a[4], a[5]);
            case 7 -> engine.set2DTag(a[0], tag);
            case 8 -> engine.get2DProp(a[0], a[1]);
            case 9 -> { engine.set2DGravity(a[0]); yield 1; }
            case 10 -> engine.step2D(a[0]);
            case 11 -> engine.collides2D(a[0], a[1]);
            case 12 -> engine.collidesTag2D(a[0], tag);
            case 13 -> { engine.set2DCam(a[0], a[1], a[2], a[3]); yield 1; }
            case 14 -> engine.draw2D(a[0]);
            case 15 -> { engine.reset2D(); yield 1; }
            case 16 -> engine.findTag2D(tag, a[1]);
            default -> -1;
        };
    }

    private int scene3d(int op, int[] a, byte[] payload) {
        return switch (op) {
            case 0 -> engine.add3DMesh(a[0], a[1], a[2], a[3], a[4]);
            case 1 -> engine.loadNativeMesh(payload, a[1], a[2]);
            case 2 -> engine.set3DPos(a[0], a[1], a[2], a[3]);
            case 3 -> engine.set3DRot(a[0], a[1], a[2], a[3]);
            case 4 -> engine.set3DScale(a[0], a[1], a[2], a[3]);
            case 5 -> engine.set3DMaterial(a[0], a[1], a[2]);
            case 6 -> engine.remove3D(a[0]);
            case 7 -> { engine.set3DCamPos(a[0], a[1], a[2]); yield 1; }
            case 8 -> { engine.set3DCamLookAt(a[0], a[1], a[2]); yield 1; }
            case 9 -> { engine.set3DCamProj(a[0], a[1], a[2]); yield 1; }
            case 10 -> { engine.set3DAmbientLight(a[0], a[1]); yield 1; }
            case 11 -> { engine.set3DDirLight(a[0], a[1], a[2], a[3], a[4]); yield 1; }
            case 12 -> engine.render3D(a[0]);
            case 13 -> engine.get3DProp(a[0], a[1]);
            case 14 -> { engine.reset3D(); yield 1; }
            default -> -1;
        };
    }

    private int beginFrame(int targetFps) {
        long now = System.nanoTime();
        return engine.beginFrame(now / 1_000_000L, targetFps, now);
    }

    private int frame(int op, int[] a, byte[] payload) {
        return switch (op) {
            case 0 -> beginFrame(a[0]);
            case 1 -> { engine.clear(a[0]); yield 1; }
            case 2 -> { engine.fillRect(a[0], a[1], a[2], a[3], a[4]); yield 1; }
            case 3 -> { engine.drawLine(a[0], a[1], a[2], a[3], a[4]); yield 1; }
            case 4 -> { engine.drawCircle(a[0], a[1], a[2], a[3], a[4] != 0); yield 1; }
            case 5 -> engine.drawText(a[0], a[1], new String(payload, StandardCharsets.UTF_8), a[3], a[4]);
            case 6 -> engine.incrementFrameCount();
            case 7 -> engine.getFps();
            case 8 -> engine.getLastDtMs();
            default -> 0;
        };
    }

}
