package com.seon.seonsql.net;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WireChannelTest {
    private static WireChannel reading(byte[] bytes) {
        return new WireChannel(new ByteArrayInputStream(bytes), new ByteArrayOutputStream());
    }

    private static byte[] frameHeader(int length) {
        return ByteBuffer.allocate(5).putInt(length).put(WireProtocol.PING).array();
    }

    private static void assertState(SqlState expected, Executable action) {
        assertEquals(expected, assertThrows(SeonSqlException.class, action).getSqlState());
    }

    @Test
    @DisplayName("frames come back in order with their type and payload")
    void roundTrip() throws IOException {
        // given
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        WireChannel writer = new WireChannel(InputStream.nullInputStream(), bytes);

        // when
        writer.write(WireProtocol.PING, new byte[0]);
        writer.write(WireProtocol.ERROR, new byte[]{1, 2, 3});
        assertEquals(0, bytes.size());
        writer.flush();

        // then
        assertArrayEquals(new byte[]{0, 0, 0, 1, 0x15, 0, 0, 0, 4, (byte) 0xFF, 1, 2, 3}, bytes.toByteArray());
        WireChannel reader = reading(bytes.toByteArray());
        WireChannel.Frame ping = reader.read();
        assertEquals(WireProtocol.PING, ping.type());
        assertEquals(0, ping.payload().length);
        WireChannel.Frame error = reader.read();
        assertEquals(WireProtocol.ERROR, error.type());
        assertArrayEquals(new byte[]{1, 2, 3}, error.payload());
        assertThrows(EOFException.class, reader::read);
    }

    @Test
    @DisplayName("a length below 1 is 08P01 before and after authentication")
    void lengthTooSmall() {
        for (int length : new int[]{0, -1, Integer.MIN_VALUE}) {
            assertState(SqlState.PROTOCOL_VIOLATION, () -> reading(frameHeader(length)).read());
            WireChannel authenticated = reading(frameHeader(length));
            authenticated.authenticated();
            assertState(SqlState.PROTOCOL_VIOLATION, authenticated::read);
        }
    }

    @Test
    @DisplayName("the limit is 4 KiB before authentication and 16 MiB after it")
    void lengthLimits() throws IOException {
        for (boolean isAuthenticated : new boolean[]{false, true}) {
            int limit = isAuthenticated ? 16 * 1024 * 1024 : 4 * 1024;
            WireChannel atLimit = reading(Arrays.copyOf(frameHeader(limit), 4 + limit));
            WireChannel overLimit = reading(Arrays.copyOf(frameHeader(limit + 1), 5 + limit));
            if (isAuthenticated) {
                atLimit.authenticated();
                overLimit.authenticated();
            }

            assertEquals(limit - 1, atLimit.read().payload().length);
            assertState(SqlState.PROTOCOL_VIOLATION, overLimit::read);
        }
    }

    @Test
    @DisplayName("a frame cut off at any byte is an EOFException")
    void truncatedFrame() {
        byte[] frame = {0, 0, 0, 4, WireProtocol.EXECUTE, 1, 2, 3};
        for (int length = 0; length < frame.length; length++) {
            byte[] cut = Arrays.copyOf(frame, length);
            assertThrows(EOFException.class, () -> reading(cut).read());
        }
    }

    @Test
    @DisplayName("a declared length of 16 MiB does not allocate 16 MiB before the bytes arrive")
    void declaredLengthIsNotTrusted() {
        // given
        int[] largestRequest = {0};
        InputStream source = new ByteArrayInputStream(Arrays.copyOf(frameHeader(WireProtocol.MAX_FRAME), 100)) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                largestRequest[0] = Math.max(largestRequest[0], b.length);
                return super.read(b, off, len);
            }
        };
        WireChannel channel = new WireChannel(source, new ByteArrayOutputStream());
        channel.authenticated();

        // when / then
        assertThrows(EOFException.class, channel::read);
        assertTrue(largestRequest[0] > 0 && largestRequest[0] <= 64 * 1024, "largest buffer " + largestRequest[0]);
    }

    @Test
    @DisplayName("writing over the limit is 54000, sends nothing and leaves the channel usable")
    void writeOverLimit() throws IOException {
        // given
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        WireChannel channel = new WireChannel(InputStream.nullInputStream(), bytes);

        // when / then
        assertState(SqlState.PROGRAM_LIMIT_EXCEEDED, () -> channel.write(WireProtocol.HELLO, new byte[4 * 1024]));
        channel.write(WireProtocol.HELLO, new byte[4 * 1024 - 1]);
        channel.flush();
        assertEquals(4 + 4 * 1024, bytes.size());
        assertEquals(4 * 1024 - 1, reading(bytes.toByteArray()).read().payload().length);

        channel.authenticated();
        assertState(SqlState.PROGRAM_LIMIT_EXCEEDED, () -> channel.write(WireProtocol.ROWS, new byte[16 * 1024 * 1024]));
        channel.write(WireProtocol.ROWS, new byte[4 * 1024]);
    }

    @Test
    @DisplayName("strings keep null and empty apart, and bad lengths or counts are 08P01")
    void payloadFields() throws IOException {
        // given
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        WireProtocol.writeString(out, null);
        WireProtocol.writeString(out, "");
        WireProtocol.writeString(out, "\ud55c\uae00");

        // when / then
        WireProtocol.decode(bytes.toByteArray(), in -> {
            assertNull(WireProtocol.readNullableString(in));
            assertEquals("", WireProtocol.readNullableString(in));
            assertEquals("\ud55c\uae00", WireProtocol.readNullableString(in));
            return null;
        });
        byte[] minusOne = {-1, -1, -1, -1};
        byte[] tooLong = {0, 0, 0, 2, 'a'};
        for (byte[] payload : List.of(minusOne, tooLong, new byte[3])) {
            assertState(SqlState.PROTOCOL_VIOLATION, () -> WireProtocol.decode(payload, WireProtocol::readString));
        }
        for (byte[] payload : List.of(tooLong, new byte[3])) {
            assertState(SqlState.PROTOCOL_VIOLATION, () -> WireProtocol.decode(payload, WireProtocol::readNullableString));
        }
        byte[] threeOfEight = ByteBuffer.allocate(12).putInt(3).array();
        assertState(SqlState.PROTOCOL_VIOLATION, () -> WireProtocol.readCount(ByteBuffer.wrap(minusOne), 1));
        assertState(SqlState.PROTOCOL_VIOLATION, () -> WireProtocol.readCount(ByteBuffer.wrap(threeOfEight), 4));
        assertEquals(3, WireProtocol.readCount(ByteBuffer.wrap(threeOfEight), 2));
    }

    @Test
    @DisplayName("a payload with missing or left over bytes is 08P01")
    void payloadLength() {
        int decoded = WireProtocol.decode(new byte[]{0, 0, 0, 7}, ByteBuffer::getInt);
        assertEquals(7, decoded);
        assertState(SqlState.PROTOCOL_VIOLATION, () -> WireProtocol.decode(new byte[]{0, 0, 0}, ByteBuffer::getInt));
        assertState(SqlState.PROTOCOL_VIOLATION, () -> WireProtocol.decode(new byte[]{0, 0, 0, 7, 0}, ByteBuffer::getInt));
    }
}
