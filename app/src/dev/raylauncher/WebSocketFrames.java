package dev.raylauncher;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** RFC 6455 framing as RaySocket needs it: masked client frames in, unmasked server frames out. */
final class WebSocketFrames {
    private static final int LIMIT = 32768;

    private WebSocketFrames() { }

    static byte[] readFrame(InputStream in, OutputStream out, int[] opcodeOut) throws IOException {
        int a = in.read();
        if (a < 0) return null;
        int b = in.read();
        if (b < 0) throw new EOFException();
        int opcode = a & 15;
        long length = b & 127;
        if (length == 126) {
            int x = in.read(), y = in.read();
            if (x < 0 || y < 0) throw new EOFException();
            length = (x << 8) | y;
            if (length < 126) { close(out, 1002); return null; }
        } else if (length == 127) { close(out, 1009); return null; }
        boolean masked = (b & 128) != 0;
        if ((a & 128) == 0 || (a & 112) != 0 || !masked || length > LIMIT
                || (opcode != 1 && opcode != 8 && opcode != 9 && opcode != 10)
                || (opcode >= 8 && length > 125) || (opcode == 8 && length == 1)) { close(out, 1002); return null; }
        byte[] mask = readExact(in, 4);
        byte[] payload = readExact(in, (int) length);
        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
        opcodeOut[0] = opcode;
        return payload;
    }

    private static byte[] readExact(InputStream in, int count) throws IOException {
        byte[] bytes = new byte[count];
        int offset = 0;
        while (offset < count) {
            int n = in.read(bytes, offset, count - offset);
            if (n < 0) throw new EOFException();
            offset += n;
        }
        return bytes;
    }

    static void close(OutputStream out, int code) throws IOException {
        frame(out, 8, new byte[]{(byte) (code >> 8), (byte) code});
    }

    static void frame(OutputStream out, int opcode, byte[] data) throws IOException {
        synchronized (out) {
            out.write(0x80 | opcode);
            if (data.length < 126) out.write(data.length);
            else { out.write(126); out.write(data.length >> 8); out.write(data.length); }
            out.write(data);
            out.flush();
        }
    }
}
