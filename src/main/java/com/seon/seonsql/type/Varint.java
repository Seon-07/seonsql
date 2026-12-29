package com.seon.seonsql.type;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Unsigned 64-bit numbers with seven bits a byte, lowest first; the top bit says that another byte follows. */
public final class Varint {
    /** The most bytes write uses for a number. */
    public static final int MAX_SIZE = 10;

    private Varint() {
    }

    /** @return the number of bytes write uses for n */
    public static int size(long n) {
        return Math.max(1, (Long.SIZE - Long.numberOfLeadingZeros(n) + 6) / 7);
    }

    /** Maps numbers close to zero, negative ones included, to small ones. */
    public static long zigzag(long n) {
        return n << 1 ^ n >> 63;
    }

    public static long unzigzag(long n) {
        return n >>> 1 ^ -(n & 1);
    }

    public static void write(ByteBuffer out, long n) {
        long rest = n;
        while (rest >>> 7 != 0) {
            out.put((byte) (rest | 0x80));
            rest >>>= 7;
        }
        out.put((byte) rest);
    }

    public static void write(DataOutput out, long n) throws IOException {
        byte[] bytes = new byte[size(n)];
        write(ByteBuffer.wrap(bytes), n);
        out.write(bytes);
    }

    /** @throws IllegalArgumentException for a number over 64 bits or not in its shortest form */
    public static long read(ByteBuffer in) {
        long n = 0;
        int shift = 0;
        byte b;
        do {
            b = in.get();
            if ((shift == 63 && b != 1) || (b == 0 && shift > 0)) {
                throw new IllegalArgumentException("Malformed varint");
            }
            n |= (long) (b & 0x7F) << shift;
            shift += 7;
        } while (b < 0);
        return n;
    }

    /** @throws IllegalArgumentException for a number over 64 bits or not in its shortest form */
    public static long read(DataInput in) throws IOException {
        byte[] bytes = new byte[MAX_SIZE];
        int length = 0;
        do {
            bytes[length] = in.readByte();
        } while (bytes[length++] < 0 && length < MAX_SIZE);
        return read(ByteBuffer.wrap(bytes, 0, length));
    }
}
