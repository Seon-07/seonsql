package com.seon.seonsql.net;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.ValueCodec;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;

/** Message types, limits and field encodings of remote protocol v3. */
final class WireProtocol {
    static final int MAGIC = 0x53454F4E;
    static final short VERSION = 3;

    static final int MAX_FRAME_BEFORE_AUTH = 4 * 1024;
    static final int MAX_FRAME = 16 * 1024 * 1024;

    static final byte HELLO = 0x01;
    static final byte PROOF = 0x02;
    static final byte EXECUTE = 0x10;
    static final byte SET_AUTOCOMMIT = 0x11;
    static final byte COMMIT = 0x12;
    static final byte ROLLBACK = 0x13;
    static final byte METADATA = 0x14;
    static final byte PING = 0x15;
    static final byte CLOSE = 0x16;
    static final byte SET_ISOLATION = 0x17;

    static final byte CHALLENGE = (byte) 0x81;
    static final byte AUTH_OK = (byte) 0x82;
    static final byte COLUMNS = (byte) 0x90;
    static final byte ROWS = (byte) 0x91;
    static final byte DONE = (byte) 0x92;
    static final byte ERROR = (byte) 0xFF;

    /** Writes the fields of one message. */
    interface PayloadWriter {
        void writeTo(DataOutputStream out) throws IOException;
    }

    private WireProtocol() {
    }

    static byte[] encode(PayloadWriter writer) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        writer.writeTo(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    /** What both password proofs sign: the whole HELLO and CHALLENGE payloads, database name and version included. */
    static byte[] authMessage(byte[] hello, byte[] challenge) {
        return ByteBuffer.allocate(hello.length + challenge.length).put(hello).put(challenge).array();
    }

    static byte[] readFixed(ByteBuffer in, int length) {
        byte[] bytes = new byte[length];
        in.get(bytes);
        return bytes;
    }

    /**
     * Parses a whole payload.
     * @throws SeonSqlException 08P01 when the parser runs past the end or leaves bytes over
     */
    static <T> T decode(byte[] payload, Function<ByteBuffer, T> parser) {
        ByteBuffer in = ByteBuffer.wrap(payload);
        T message;
        try {
            message = parser.apply(in);
        } catch (BufferUnderflowException e) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Truncated message", e);
        }
        if (in.hasRemaining()) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Unexpected bytes at the end of a message");
        }
        return message;
    }

    static void writeString(DataOutputStream out, String s) throws IOException {
        if (s == null) {
            out.writeInt(-1);
        } else {
            ValueCodec.writeBytes(out, s.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** @return null for the length -1 */
    static String readNullableString(ByteBuffer in) {
        int start = in.position();
        if (in.getInt() == -1) {
            return null;
        }
        in.position(start);
        return readString(in);
    }

    static String readString(ByteBuffer in) {
        return new String(ValueCodec.readBytes(in), StandardCharsets.UTF_8);
    }

    /**
     * Reads an element count that is safe to allocate for.
     * @param minElementBytes smallest encoding of one element, at least 1
     * @throws SeonSqlException 08P01 when the rest of the buffer cannot hold that many elements
     */
    static int readCount(ByteBuffer in, int minElementBytes) {
        int count = in.getInt();
        if (count < 0 || count > in.remaining() / minElementBytes) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Invalid count in message");
        }
        return count;
    }
}
