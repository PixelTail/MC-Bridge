package cn.pixeltail.whitelist;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

/** RFC 6455 text messages and control frames. No extensions are negotiated. */
final class WsFrames {
    static final int TEXT = 1;
    static final int CLOSE = 8;
    static final int PING = 9;
    static final int PONG = 10;
    private static final int MAX_MESSAGE = 65_536;
    private static final int MAX_PARTS = 64;
    private ByteArrayOutputStream fragments;
    private int parts;

    static final class Failure extends IOException {
        private static final long serialVersionUID = 1L;
        final int code;
        Failure(int code) {
            this.code = code;
        }
    }

    static final class Frame {
        private final int opcode;
        private final byte[] payload;

        Frame(int opcode, byte[] payload) {
            this.opcode = opcode;
            this.payload = payload;
        }

        int opcode() { return opcode; }
        byte[] payload() { return payload; }

        static Frame text(byte[] payload) {
            return new Frame(TEXT, payload);
        }

        static Frame close(int code) {
            return new Frame(CLOSE, new byte[] {(byte) (code >>> 8), (byte) code});
        }

        String text() throws Failure {
            return utf8(payload, 0);
        }

        void write(OutputStream out) throws IOException {
            out.write(0x80 | opcode);
            int size = payload.length;
            if (size < 126) {
                out.write(size);
            } else if (size <= 65535) {
                out.write(126);
                out.write(size >>> 8);
                out.write(size);
            } else {
                out.write(127);
                for (int shift = 56; shift >= 0; shift -= 8) {
                    out.write((int) ((long) size >>> shift));
                }
            }
            out.write(payload);
            out.flush();
        }
    }

    private static String utf8(byte[] bytes, int from) throws Failure {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(bytes, from, bytes.length - from)).toString();
        } catch (CharacterCodingException invalid) {
            throw new Failure(1007);
        }
    }

    private static int octet(InputStream in) throws IOException {
        int next = in.read();
        if (next < 0) {
            throw new EOFException();
        }
        return next;
    }

    private static byte[] take(InputStream in, int count) throws IOException {
        byte[] bytes = BridgeCompat.readUpTo(in, count);
        if (bytes.length != count) {
            throw new EOFException();
        }
        return bytes;
    }

    private static long length(InputStream in, int tag) throws IOException {
        if (tag < 126) {
            return tag;
        }
        int size = tag == 126 ? 2 : 8;
        long length = 0;
        for (int i = 0; i < size; i++) {
            length = length << 8 | octet(in);
        }
        if (length < (tag == 126 ? 126 : 65536)) {
            throw new Failure(1002);
        }
        return length;
    }

    private static void validateClose(byte[] payload) throws Failure {
        if (payload.length == 0) {
            return;
        }
        if (payload.length == 1) {
            throw new Failure(1002);
        }
        int code = ((payload[0] & 255) << 8) | (payload[1] & 255);
        if (code < 1000 || code == 1004 || code == 1005 || code == 1006
                || (code > 1014 && code < 3000) || code >= 5000) {
            throw new Failure(1002);
        }
        utf8(payload, 2);
    }

    /** Return one complete message or a control frame interleaved with its fragments. */
    Frame read(InputStream in) throws IOException {
        while (true) {
            int first = octet(in);
            int second = octet(in);
            int opcode = first & 15;
            boolean fin = (first & 128) != 0;
            boolean control = (opcode & 8) != 0;
            int tag = second & 127;
            if ((first & 112) != 0 || (second & 128) == 0
                    || (control && (!fin || tag > 125 || opcode > PONG))
                    || (!control && opcode > 2)) {
                throw new Failure(1002);
            }
            if (opcode == 2) {
                throw new Failure(1003);
            }
            if (!control && ((opcode == 0) != (fragments != null))) {
                throw new Failure(1002);
            }
            long size = length(in, tag);
            int used = fragments == null ? 0 : fragments.size();
            if (!control && (size > MAX_MESSAGE - used || ++parts > MAX_PARTS)) {
                throw new Failure(1009);
            }
            byte[] mask = take(in, 4);
            byte[] bytes = take(in, (int) size);
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] ^= mask[i & 3];
            }
            if (control) {
                if (opcode == CLOSE) {
                    validateClose(bytes);
                }
                return new Frame(opcode, bytes);
            }
            if (!fin || fragments != null) {
                if (fragments == null) {
                    fragments = new ByteArrayOutputStream();
                }
                fragments.write(bytes, 0, bytes.length);
                if (!fin) {
                    continue;
                }
                bytes = fragments.toByteArray();
                fragments = null;
            }
            parts = 0;
            return Frame.text(bytes);
        }
    }
}
