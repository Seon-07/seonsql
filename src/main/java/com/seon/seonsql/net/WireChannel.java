package com.seon.seonsql.net;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Frames of one connection: int32 length (type byte included), type byte, payload. Not thread safe. */
final class WireChannel {
    record Frame(byte type, byte[] payload) {
    }

    private final DataInputStream in;
    private final DataOutputStream out;
    private int maxFrame = WireProtocol.MAX_FRAME_BEFORE_AUTH;

    WireChannel(InputStream in, OutputStream out) {
        this.in = new DataInputStream(new BufferedInputStream(in));
        this.out = new DataOutputStream(new BufferedOutputStream(out));
    }

    /** Lifts the frame limit from 4 KiB to 16 MiB. */
    void authenticated() {
        maxFrame = WireProtocol.MAX_FRAME;
    }

    /**
     * @throws EOFException when the peer is gone, between two frames or inside one
     * @throws SeonSqlException 08P01 for a length below 1 or over the limit; the connection must then be closed
     */
    Frame read() throws IOException {
        int length = in.readInt();
        if (length < 1 || length > maxFrame) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Invalid frame length " + length);
        }
        byte type = in.readByte();
        // readNBytes grows with the bytes that arrive, so a length alone cannot claim 16 MiB
        byte[] payload = in.readNBytes(length - 1);
        if (payload.length < length - 1) {
            throw new EOFException("Connection closed inside a frame");
        }
        return new Frame(type, payload);
    }

    /**
     * Buffers one frame until {@link #flush()}.
     * @throws SeonSqlException 54000 over the frame limit; nothing is written and the connection stays usable
     */
    void write(byte type, byte[] payload) throws IOException {
        if (payload.length >= maxFrame) {
            throw new SeonSqlException(SqlState.PROGRAM_LIMIT_EXCEEDED,
                    "Message of " + payload.length + " bytes exceeds the limit of " + maxFrame);
        }
        out.writeInt(payload.length + 1);
        out.writeByte(type);
        out.write(payload);
    }

    void flush() throws IOException {
        out.flush();
    }
}
