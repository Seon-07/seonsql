package com.seon.seonsql.jdbc;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import javax.sql.rowset.serial.SerialBlob;
import javax.sql.rowset.serial.SerialClob;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LobTest {
    private static final String KOREAN = "\uD55C\uAE00 text \uD83D\uDE00";

    /** Binds one value to parameter 1. */
    private interface Binder {
        void bind(PreparedStatement ps) throws Exception;
    }

    private String url;
    private Connection conn;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT AUTO_INCREMENT PRIMARY KEY, c CLOB, b BLOB)");
        }
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    private void insert(String column, Binder binder) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (" + column + ") VALUES (?)")) {
            binder.bind(ps);
            ps.executeUpdate();
        }
    }

    private String storedText(Binder binder) throws Exception {
        insert("c", binder);
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT c FROM t ORDER BY id DESC LIMIT 1")) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }

    private byte[] storedBytes(Binder binder) throws Exception {
        insert("b", binder);
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT b FROM t ORDER BY id DESC LIMIT 1")) {
            assertTrue(rs.next());
            return rs.getBytes(1);
        }
    }

    private static void assertRefused(String state, Executable call) {
        assertEquals(state, assertThrows(SQLException.class, call).getSQLState());
    }

    private static InputStream in(byte[] bytes) {
        return new ByteArrayInputStream(bytes);
    }

    @Test
    @DisplayName("Text and bytes of any size come back the same through every getter, by index and by label")
    void roundTrip() throws Exception {
        byte[] large = new byte[1_500_000];
        new Random(5).nextBytes(large);
        String largeText = KOREAN.repeat(120_000);
        byte[] sixteen = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);

        for (String text : List.of("", "a", KOREAN, largeText)) {
            for (byte[] bytes : List.of(new byte[0], new byte[] {0, -1, 127}, sixteen, large)) {
                // given
                Clob clob = conn.createClob();
                clob.setString(1, text);
                Blob blob = conn.createBlob();
                blob.setBytes(1, bytes);
                try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (c, b) VALUES (?, ?)")) {
                    ps.setClob(1, clob);
                    ps.setBlob(2, blob);
                    ps.executeUpdate();
                }

                // when
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT c, b FROM t ORDER BY id DESC LIMIT 1")) {
                    assertTrue(rs.next());

                    // then
                    assertEquals(text, rs.getString(1));
                    assertArrayEquals(bytes, rs.getBytes(2));
                    assertEquals(text, rs.getClob(1).getSubString(1, text.length()));
                    assertEquals(text, rs.getNClob("c").getSubString(1, Integer.MAX_VALUE));
                    assertEquals(text, readAll(rs.getCharacterStream("c")));
                    assertEquals(text, readAll(rs.getNCharacterStream(1)));
                    assertEquals(text, readAll(rs.getClob("c").getCharacterStream()));
                    assertEquals(text, new String(rs.getAsciiStream(1).readAllBytes(), StandardCharsets.UTF_8));
                    assertArrayEquals(bytes, rs.getBlob("b").getBytes(1, bytes.length));
                    assertArrayEquals(bytes, rs.getBlob(2).getBinaryStream().readAllBytes());
                    assertArrayEquals(bytes, rs.getBinaryStream("b").readAllBytes());
                    assertFalse(rs.wasNull());
                }
            }
        }
    }

    private static String readAll(Reader reader) throws IOException {
        StringBuilder text = new StringBuilder();
        char[] chunk = new char[4096];
        for (int count = reader.read(chunk); count >= 0; count = reader.read(chunk)) {
            text.append(chunk, 0, count);
        }
        return text.toString();
    }

    @Test
    @DisplayName("Every null Lob and null stream stores NULL, which every getter returns as null with wasNull")
    void nulls() throws Exception {
        // given
        List<Binder> texts = List.of(ps -> ps.setClob(1, (Clob) null), ps -> ps.setNClob(1, (NClob) null),
                ps -> ps.setClob(1, (Reader) null), ps -> ps.setCharacterStream(1, null, 5), ps -> ps.setNClob(1, null, 5L),
                ps -> ps.setAsciiStream(1, null), ps -> ps.setAsciiStream(1, null, 5L));
        List<Binder> binaries = List.of(ps -> ps.setBlob(1, (Blob) null), ps -> ps.setBlob(1, (InputStream) null),
                ps -> ps.setBinaryStream(1, null, 5), ps -> ps.setBinaryStream(1, null));

        // when
        for (Binder binder : texts) {
            assertNull(storedText(binder));
        }
        for (Binder binder : binaries) {
            assertNull(storedBytes(binder));
        }

        // then
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT 1, c, b FROM t")) {
            assertTrue(rs.next());
            List<Executable> getters = List.of(() -> assertNull(rs.getClob(2)), () -> assertNull(rs.getNClob(2)),
                    () -> assertNull(rs.getCharacterStream(2)), () -> assertNull(rs.getAsciiStream(2)),
                    () -> assertNull(rs.getBlob(3)), () -> assertNull(rs.getBinaryStream("b")));
            for (Executable getter : getters) {
                rs.getInt(1);
                assertFalse(rs.wasNull());
                try {
                    getter.execute();
                } catch (Throwable e) {
                    throw new AssertionError(e);
                }
                assertTrue(rs.wasNull());
            }
        }
    }

    @Test
    @DisplayName("A stream length stores only that much, a short stream what it has, and a negative length is refused")
    void streamLengths() throws Exception {
        // given
        byte[] bytes = {1, 2, 3, 4, 5};
        StringReader rest = new StringReader("abcdef");
        InputStream restBytes = in(bytes);

        // when, then
        assertEquals("abc", storedText(ps -> ps.setCharacterStream(1, rest, 3)));
        assertEquals("def", storedText(ps -> ps.setNCharacterStream(1, rest)));
        assertEquals("ab", storedText(ps -> ps.setClob(1, new StringReader("abcdef"), 2L)));
        assertEquals("abcdef", storedText(ps -> ps.setNClob(1, new StringReader("abcdef"), Long.MAX_VALUE)));
        assertEquals("", storedText(ps -> ps.setCharacterStream(1, new StringReader("abc"), 0)));
        assertEquals("ab", storedText(ps -> ps.setAsciiStream(1, in("abcdef".getBytes(StandardCharsets.US_ASCII)), 2)));
        assertEquals(KOREAN, storedText(ps -> ps.setAsciiStream(1, in(KOREAN.getBytes(StandardCharsets.UTF_8)))));
        assertArrayEquals(new byte[] {1, 2}, storedBytes(ps -> ps.setBinaryStream(1, restBytes, 2)));
        assertArrayEquals(new byte[] {3, 4, 5}, storedBytes(ps -> ps.setBlob(1, restBytes, 4_000_000_000L)));
        assertArrayEquals(new byte[0], storedBytes(ps -> ps.setBinaryStream(1, in(bytes), 0L)));
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (c) VALUES (?)")) {
            assertRefused("HY024", () -> ps.setCharacterStream(1, new StringReader("a"), -1));
            assertRefused("HY024", () -> ps.setBinaryStream(1, in(bytes), -1L));
            assertRefused("HY024", () -> ps.setBlob(1, (InputStream) null, -1));
        }
    }

    @Test
    @DisplayName("A failing stream is a SQLException with its cause, and the statement stays usable")
    void failingStream() throws Exception {
        // given
        Reader broken = new Reader() {
            @Override
            public int read(char[] target, int offset, int length) throws IOException {
                throw new IOException("broken");
            }

            @Override
            public void close() {
            }
        };
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (c) VALUES (?)")) {
            // when
            SQLException failure = assertThrows(SQLException.class, () -> ps.setCharacterStream(1, broken));

            // then
            assertEquals("broken", failure.getCause().getMessage());
            ps.setString(1, "fine");
            assertEquals(1, ps.executeUpdate());
        }
    }

    @Test
    @DisplayName("Lobs of another implementation are stored too")
    void foreignLobs() throws Exception {
        assertEquals(KOREAN, storedText(ps -> ps.setClob(1, new SerialClob(KOREAN.toCharArray()))));
        assertArrayEquals(new byte[] {9, 8}, storedBytes(ps -> ps.setBlob(1, new SerialBlob(new byte[] {9, 8}))));
    }

    @Test
    @DisplayName("Clob positions start at 1; writes overwrite, extend and never leave the text")
    void clobRules() throws Exception {
        // given
        Clob clob = conn.createClob();

        // when, then
        assertEquals(0, clob.length());
        assertEquals(6, clob.setString(1, "abcdef"));
        assertEquals(2, clob.setString(3, "XYZW", 1, 2));
        assertEquals("abYZef", clob.getSubString(1, 6));
        clob.setString(6, "123");
        assertEquals("abYZe123", clob.getSubString(1, 100));
        assertEquals("", clob.getSubString(9, 1));
        assertEquals("YZ", readAll(clob.getCharacterStream(3, 2)));
        assertEquals(3, clob.position("YZ", 1));
        assertEquals(-1, clob.position("YZ", 4));
        assertEquals(-1, clob.position("YZ", 1_000));
        Clob searched = conn.createNClob();
        searched.setString(1, "e1");
        assertEquals(5, clob.position(searched, 2));
        try (Writer writer = clob.setCharacterStream(9)) {
            writer.write("+tail");
        }
        try (OutputStream out = clob.setAsciiStream(1)) {
            out.write("AB".getBytes(StandardCharsets.US_ASCII));
        }
        assertEquals("ABYZe123+tail", clob.getSubString(1, 100));
        clob.truncate(2);
        assertEquals("AB", clob.getSubString(1, 100));
        for (Executable bad : List.<Executable>of(() -> clob.getSubString(0, 1), () -> clob.getSubString(4, 1),
                () -> clob.getSubString(1, -1), () -> clob.getCharacterStream(1, 3), () -> clob.setString(0, "a"),
                () -> clob.setString(4, "a"), () -> clob.setString(1, "a", 1, 1), () -> clob.position("a", 0),
                () -> clob.truncate(-1), () -> clob.truncate(3), () -> clob.setCharacterStream(0), () -> clob.setAsciiStream(4))) {
            assertRefused("HY024", bad);
        }
        assertEquals("AB", clob.getSubString(1, 100));
    }

    @Test
    @DisplayName("Blob positions start at 1; writes overwrite, extend and leave what a stream already reads alone")
    void blobRules() throws Exception {
        // given
        Blob blob = conn.createBlob();

        // when, then
        assertEquals(4, blob.setBytes(1, new byte[] {1, 2, 3, 4}));
        InputStream before = blob.getBinaryStream();
        assertEquals(2, blob.setBytes(4, new byte[] {0, -7, -8, 0}, 1, 2));
        assertArrayEquals(new byte[] {1, 2, 3, 4}, before.readAllBytes());
        assertArrayEquals(new byte[] {1, 2, 3, -7, -8}, blob.getBytes(1, 100));
        assertArrayEquals(new byte[] {3, -7}, blob.getBinaryStream(3, 2).readAllBytes());
        assertEquals(4, blob.position(new byte[] {-7, -8}, 1));
        assertEquals(-1, blob.position(new byte[] {-7, -8}, 5));
        Blob searched = conn.createBlob();
        searched.setBytes(1, new byte[] {2, 3});
        assertEquals(2, blob.position(searched, 1));
        try (OutputStream out = blob.setBinaryStream(6)) {
            out.write(new byte[] {6, 7});
        }
        assertArrayEquals(new byte[] {1, 2, 3, -7, -8, 6, 7}, blob.getBytes(1, 7));
        blob.truncate(1);
        assertEquals(1, blob.length());
        for (Executable bad : List.<Executable>of(() -> blob.getBytes(0, 1), () -> blob.getBytes(3, 1),
                () -> blob.getBytes(1, -1), () -> blob.getBinaryStream(1, 2), () -> blob.setBytes(3, new byte[1]),
                () -> blob.setBytes(1, new byte[1], 0, 2), () -> blob.truncate(-1), () -> blob.setBinaryStream(0))) {
            assertRefused("HY024", bad);
        }
    }

    @Test
    @DisplayName("A freed Lob refuses every use, may be freed again, and a closed connection makes no new one")
    void freed() throws Exception {
        // given
        Clob clob = conn.createClob();
        Blob blob = conn.createBlob();

        // when
        clob.free();
        clob.free();
        blob.free();
        blob.free();

        // then
        for (Executable use : List.<Executable>of(clob::length, () -> clob.getSubString(1, 0), clob::getCharacterStream,
                clob::getAsciiStream, () -> clob.setString(1, "a"), () -> clob.truncate(0), () -> clob.position("a", 1),
                blob::length, () -> blob.getBytes(1, 0), blob::getBinaryStream, () -> blob.setBytes(1, new byte[1]),
                () -> blob.truncate(0), () -> storedText(ps -> ps.setClob(1, clob)), () -> storedBytes(ps -> ps.setBlob(1, blob)))) {
            assertThrows(SQLException.class, use);
        }
        conn.close();
        assertRefused("08003", conn::createClob);
        assertRefused("08003", conn::createBlob);
    }

    @Test
    @DisplayName("A Lob read from a row is a copy: the row changes only when it is bound again, as the metadata says")
    void readLobIsACopy() throws Exception {
        // given
        insert("c", ps -> ps.setString(1, "old"));
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT c FROM t")) {
            assertTrue(rs.next());
            Clob clob = rs.getClob(1);

            // when
            clob.setString(1, "new");

            // then
            assertEquals("old", rs.getString(1));
            assertEquals("new", storedText(ps -> ps.setClob(1, clob)));
        }
        assertTrue(conn.getMetaData().locatorsUpdateCopy());
    }
}
