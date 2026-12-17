package com.seonsql.type;

import com.seonsql.catalog.ColumnDefinition;
import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;

public final class RowCodec {
    private RowCodec() {
    }

    public static byte[] encode(Value[] values, List<ColumnDefinition> columns) {
        int colCount = columns.size();
        int bitmapSize = (colCount + 7) / 8;
        byte[] bitmap = new byte[bitmapSize];
        for (int i = 0; i < colCount; i++) {
            if (i >= values.length || values[i] == null || values[i].isNull()) {
                bitmap[i / 8] |= (byte) (1 << (i % 8));
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            dos.writeShort(colCount);
            dos.write(bitmap);
            for (int i = 0; i < colCount; i++) {
                if ((bitmap[i / 8] & (1 << (i % 8))) != 0) {
                    continue;
                }
                DataType type = columns.get(i).getType();
                Value val = Value.coerce(values[i], type);
                switch (type) {
                    case INT -> dos.writeInt(val.asInt());
                    case BIGINT -> dos.writeLong(val.asLong());
                    case DOUBLE -> dos.writeLong(Double.doubleToLongBits(val.asDouble()));
                    case BOOLEAN -> dos.writeByte(val.asBoolean() ? 1 : 0);
                    case DATE -> dos.writeLong(val.asDate().toLocalDate().toEpochDay());
                    case TIMESTAMP -> {
                        Timestamp ts = val.asTimestamp();
                        dos.writeLong(ts.getTime());
                        dos.writeInt(ts.getNanos());
                    }
                    case DECIMAL -> {
                        BigDecimal bd = val.asBigDecimal();
                        byte[] unscaled = bd.unscaledValue().toByteArray();
                        dos.writeInt(bd.scale());
                        dos.writeInt(unscaled.length);
                        dos.write(unscaled);
                    }
                    case VARCHAR -> {
                        byte[] bytes = val.asString().getBytes(StandardCharsets.UTF_8);
                        dos.writeInt(bytes.length);
                        dos.write(bytes);
                    }
                }
            }
            dos.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to encode row", e);
        }
    }

    public static Value[] decode(byte[] data, List<ColumnDefinition> columns) {
        ByteBuffer buf = ByteBuffer.wrap(data);
        int storedColCount = Short.toUnsignedInt(buf.getShort());
        int bitmapSize = (storedColCount + 7) / 8;
        byte[] bitmap = new byte[bitmapSize];
        buf.get(bitmap);

        Value[] values = new Value[columns.size()];
        for (int i = 0; i < columns.size(); i++) {
            DataType type = columns.get(i).getType();
            if (i >= storedColCount || (bitmap[i / 8] & (1 << (i % 8))) != 0) {
                values[i] = Value.ofNull(type);
                continue;
            }
            values[i] = switch (type) {
                case INT -> Value.ofInt(buf.getInt());
                case BIGINT -> Value.ofBigInt(buf.getLong());
                case DOUBLE -> Value.ofDouble(Double.longBitsToDouble(buf.getLong()));
                case BOOLEAN -> Value.ofBoolean(buf.get() != 0);
                case DATE -> Value.ofDate(Date.valueOf(LocalDate.ofEpochDay(buf.getLong())));
                case TIMESTAMP -> {
                    long millis = buf.getLong();
                    int nanos = buf.getInt();
                    Timestamp ts = new Timestamp(millis);
                    ts.setNanos(nanos);
                    yield Value.ofTimestamp(ts);
                }
                case DECIMAL -> {
                    int scale = buf.getInt();
                    int len = buf.getInt();
                    byte[] unscaled = new byte[len];
                    buf.get(unscaled);
                    yield Value.ofStoredDecimal(new BigDecimal(new BigInteger(unscaled), scale));
                }
                case VARCHAR -> {
                    int len = buf.getInt();
                    byte[] bytes = new byte[len];
                    buf.get(bytes);
                    yield Value.ofVarchar(new String(bytes, StandardCharsets.UTF_8));
                }
            };
        }
        return values;
    }
}
