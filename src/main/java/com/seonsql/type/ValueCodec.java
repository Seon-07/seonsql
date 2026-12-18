package com.seonsql.type;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.io.DataOutput;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

/** Network form of a Value: a tag byte and a big-endian payload, independent of the JVM time zone. */
public final class ValueCodec {
    private static final int NULL_FLAG = 0x80;

    private ValueCodec() {
    }

    public static void write(DataOutput out, Value v) throws IOException {
        DataType type = v.getType();
        if (v.isNull()) {
            out.writeByte(type == null ? 0 : type.getCode() | NULL_FLAG);
            return;
        }
        out.writeByte(type.getCode());
        switch (type) {
            case INT -> out.writeInt((Integer) v.getRaw());
            case BIGINT -> out.writeLong((Long) v.getRaw());
            case DOUBLE -> out.writeLong(Double.doubleToRawLongBits((Double) v.getRaw()));
            case BOOLEAN -> out.writeBoolean((Boolean) v.getRaw());
            case VARCHAR -> writeBytes(out, ((String) v.getRaw()).getBytes(StandardCharsets.UTF_8));
            case DECIMAL -> {
                BigDecimal d = (BigDecimal) v.getRaw();
                out.writeInt(d.scale());
                writeBytes(out, d.unscaledValue().toByteArray());
            }
            case DATE -> out.writeLong(((Date) v.getRaw()).toLocalDate().toEpochDay());
            case TIMESTAMP -> {
                LocalDateTime wallClock = ((Timestamp) v.getRaw()).toLocalDateTime();
                out.writeLong(wallClock.toLocalDate().toEpochDay());
                out.writeLong(wallClock.toLocalTime().toNanoOfDay());
            }
        }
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
            DataType type = typeOf(tag & ~NULL_FLAG);
            if ((tag & NULL_FLAG) != 0) {
                return Value.ofNull(type);
            }
            return switch (type) {
                case INT -> Value.ofInt(in.getInt());
                case BIGINT -> Value.ofBigInt(in.getLong());
                case DOUBLE -> Value.ofDouble(Double.longBitsToDouble(in.getLong()));
                case BOOLEAN -> Value.ofBoolean(readBoolean(in));
                case VARCHAR -> Value.ofVarchar(new String(readBytes(in), StandardCharsets.UTF_8));
                case DECIMAL -> {
                    int scale = in.getInt();
                    byte[] unscaled = readBytes(in);
                    if (unscaled.length == 0) {
                        throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Invalid length in message");
                    }
                    // 1000 bytes are over 2400 digits; counting the digits of a 15 MiB number takes 20 s
                    if (isDecimalChecked && unscaled.length > 1000) {
                        throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "DECIMAL value out of range");
                    }
                    BigDecimal d = new BigDecimal(new BigInteger(unscaled), scale);
                    yield isDecimalChecked ? Value.ofDecimal(d) : Value.ofStoredDecimal(d);
                }
                case DATE -> Value.ofDate(Date.valueOf(LocalDate.ofEpochDay(in.getLong())));
                case TIMESTAMP -> Value.ofTimestamp(Timestamp.valueOf(
                        LocalDateTime.of(LocalDate.ofEpochDay(in.getLong()), LocalTime.ofNanoOfDay(in.getLong()))));
            };
        } catch (BufferUnderflowException | DateTimeException e) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Malformed value in message", e);
        }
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
        int length = in.getInt();
        if (length < 0 || length > in.remaining()) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Invalid length in message");
        }
        byte[] bytes = new byte[length];
        in.get(bytes);
        return bytes;
    }
}
