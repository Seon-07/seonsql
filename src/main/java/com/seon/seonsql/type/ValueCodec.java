package com.seon.seonsql.type;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.io.DataOutput;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Network form of a Value: a tag byte and a payload whose integers and lengths are zigzag varints, seven bits a byte, lowest first. */
public final class ValueCodec {
    private static final int NULL_FLAG = 0x80;
    /** On a TIMESTAMP: the nanoseconds after its last microsecond follow. */
    private static final int NANOS_FLAG = 0x40;

    private ValueCodec() {
    }

    public static void write(DataOutput out, Value v) throws IOException {
        DataType type = v.getType();
        if (v.isNull()) {
            out.writeByte(type == null ? 0 : type.getCode() | NULL_FLAG);
            return;
        }
        boolean hasNanos = v instanceof Value.TimestampValue t && t.rest != 0;
        out.writeByte(hasNanos ? type.getCode() | NANOS_FLAG : type.getCode());
        switch (type) {
            case INT -> writeVarint(out, v.asInt());
            case BIGINT -> writeVarint(out, v.asLong());
            case DOUBLE -> out.writeLong(Double.doubleToRawLongBits(v.asDouble()));
            case BOOLEAN -> out.writeBoolean(v.asBoolean());
            case VARCHAR -> {
                byte[] bytes = v.asString().getBytes(StandardCharsets.UTF_8);
                writeVarint(out, bytes.length);
                out.write(bytes);
            }
            case DECIMAL -> {
                BigDecimal d = v.asBigDecimal();
                byte[] unscaled = d.unscaledValue().toByteArray();
                writeVarint(out, d.scale());
                writeVarint(out, unscaled.length);
                out.write(unscaled);
            }
            case DATE -> writeVarint(out, ((Value.DateValue) v).days);
            case TIMESTAMP -> {
                Value.TimestampValue at = (Value.TimestampValue) v;
                writeVarint(out, at.micros);
                if (hasNanos) {
                    writeVarint(out, at.rest);
                }
            }
        }
    }

    private static void writeVarint(DataOutput out, long n) throws IOException {
        byte[] bytes = new byte[10];
        int length = 0;
        long rest = n << 1 ^ n >> 63;
        while (rest >>> 7 != 0) {
            bytes[length++] = (byte) (rest | 0x80);
            rest >>>= 7;
        }
        bytes[length++] = (byte) rest;
        out.write(bytes, 0, length);
    }

    /**
     * Reads one value and leaves the rest of the buffer alone.
     * @param isDecimalChecked true for input to the engine; false accepts whatever the engine itself stored
     * @throws SeonSqlException 08P01 for malformed or truncated bytes, 22003 for a checked DECIMAL out of range
     */
    public static Value read(ByteBuffer in, boolean isDecimalChecked) {
        try {
            int tag = in.get() & 0xFF;
            if (tag == 0) {
                return Value.NULL;
            }
            boolean hasNanos = tag == (DataType.TIMESTAMP.getCode() | NANOS_FLAG);
            DataType type = hasNanos ? DataType.TIMESTAMP : typeOf(tag & ~NULL_FLAG);
            if ((tag & NULL_FLAG) != 0) {
                return Value.ofNull(type);
            }
            return switch (type) {
                case INT -> Value.ofInt((int) readVarint(in, Integer.MIN_VALUE, Integer.MAX_VALUE));
                case BIGINT -> Value.ofBigInt(readVarint(in, Long.MIN_VALUE, Long.MAX_VALUE));
                case DOUBLE -> Value.ofDouble(Double.longBitsToDouble(in.getLong()));
                case BOOLEAN -> Value.ofBoolean(readBoolean(in));
                case VARCHAR -> Value.ofVarchar(new String(readBytes(in, readVarint(in, 0, Long.MAX_VALUE)), StandardCharsets.UTF_8));
                case DECIMAL -> {
                    int scale = (int) readVarint(in, Integer.MIN_VALUE, Integer.MAX_VALUE);
                    byte[] unscaled = readBytes(in, readVarint(in, 1, Long.MAX_VALUE));
                    // 1000 bytes are over 2400 digits; counting the digits of a 15 MiB number takes 20 s
                    if (isDecimalChecked && unscaled.length > 1000) {
                        throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "DECIMAL value out of range");
                    }
                    Value d = Value.ofStoredDecimal(unscaled, scale);
                    yield isDecimalChecked ? Value.ofDecimal(d.asBigDecimal()) : d;
                }
                case DATE -> Value.ofEpochDay(readVarint(in, -Value.MAX_EPOCH_DAY, Value.MAX_EPOCH_DAY));
                case TIMESTAMP -> Value.ofEpochMicros(readVarint(in, -Value.MAX_EPOCH_DAY * Value.MICROS_PER_DAY, Long.MAX_VALUE),
                        hasNanos ? (int) readVarint(in, 1, 999) : 0);
            };
        } catch (BufferUnderflowException e) {
            throw malformed(e);
        }
    }

    /** @throws SeonSqlException 08P01 for a number outside [min, max], over 64 bits, or not in its shortest form */
    private static long readVarint(ByteBuffer in, long min, long max) {
        long raw = 0;
        int shift = 0;
        byte b;
        do {
            b = in.get();
            if ((shift == 63 && b != 1) || (b == 0 && shift > 0)) {
                throw malformed(null);
            }
            raw |= (long) (b & 0x7F) << shift;
            shift += 7;
        } while (b < 0);
        long n = raw >>> 1 ^ -(raw & 1);
        if (n < min || n > max) {
            throw malformed(null);
        }
        return n;
    }

    private static SeonSqlException malformed(Throwable cause) {
        return new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Malformed value in message", cause);
    }

    /** @throws SeonSqlException 08P01 for an unknown type code */
    public static DataType typeOf(int code) {
        for (DataType type : DataType.values()) {
            if (type.getCode() == code) {
                return type;
            }
        }
        throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Unknown type code in message");
    }

    /** @throws SeonSqlException 08P01 for a byte other than 0 and 1 */
    public static boolean readBoolean(ByteBuffer in) {
        byte b = in.get();
        if (b != 0 && b != 1) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Malformed boolean in message");
        }
        return b == 1;
    }

    public static void writeBytes(DataOutput out, byte[] bytes) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    /** @throws SeonSqlException 08P01 when the length prefix is negative or longer than the rest of the buffer */
    public static byte[] readBytes(ByteBuffer in) {
        return readBytes(in, in.getInt());
    }

    private static byte[] readBytes(ByteBuffer in, long length) {
        if (length < 0 || length > in.remaining()) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Invalid length in message");
        }
        byte[] bytes = new byte[(int) length];
        in.get(bytes);
        return bytes;
    }
}
