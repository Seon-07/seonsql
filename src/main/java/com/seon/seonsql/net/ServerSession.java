package com.seon.seonsql.net;

import com.seon.seonsql.engine.CatalogQueries;
import com.seon.seonsql.engine.EmbeddedSession;
import com.seon.seonsql.engine.QueryResult;
import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.engine.SqlSession;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.tx.StatementLimit;
import com.seon.seonsql.type.Value;
import com.seon.seonsql.type.ValueCodec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** One remote connection: a thread that logs the client in and runs its requests on an embedded session. */
final class ServerSession {
    private static final System.Logger LOG = System.getLogger(ServerSession.class.getName());
    private static final int ROWS_BYTES = 256 * 1024;

    private record Execute(SqlSession.Expect expect, int maxRows, long timeoutMs, String sql, List<Value> params) {
    }

    private record Metadata(CatalogQueries.Kind kind, List<String> args) {
    }

    private record Deadline(long atNanos, String reason) {
        private static Deadline in(long millis, String reason) {
            return new Deadline(System.nanoTime() + millis * 1_000_000, reason);
        }
    }

    /** Left behind by whoever ends the session from outside; the session thread must not go on after it. */
    private static final Deadline EXPIRED = new Deadline(0, "ended");

    private final SeonServer server;
    private final Socket socket;
    private final WireChannel channel;
    private final Thread thread;
    private final Deadline loginDeadline;
    private final AtomicReference<Deadline> deadline;
    /** Limit for all frames of the current answer; null until its first one. */
    private Deadline answerDeadline;
    private volatile boolean authenticated;
    private volatile SeonServer.Exposure exposure;
    private boolean loggedIn;
    private EmbeddedSession session;

    ServerSession(SeonServer server, Socket socket) throws IOException {
        this.server = server;
        this.socket = socket;
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        this.channel = new WireChannel(socket.getInputStream(), socket.getOutputStream());
        this.thread = SeonServer.newThread("seonsql-session-" + socket.getPort(), this::run);
        this.loginDeadline = Deadline.in(server.handshakeTimeoutMs, "no login in time");
        this.deadline = new AtomicReference<>(loginDeadline);
    }

    void start() {
        thread.start();
    }

    /** @return true until the password was checked or the session was ended */
    boolean isLoggingIn() {
        return deadline.get() == loginDeadline;
    }

    /** Ends this session unless its password was checked already. */
    void evict() {
        if (deadline.compareAndSet(loginDeadline, EXPIRED)) {
            disconnect();
            // it may wait for its turn to check the password instead of reading
            thread.interrupt();
        }
    }

    boolean isAuthenticated() {
        return authenticated;
    }

    void markAuthenticated() {
        authenticated = true;
    }

    SeonServer.Exposure exposure() {
        return exposure;
    }

    void attachTo(SeonServer.Exposure exposure) {
        this.exposure = exposure;
    }

    /** Unblocks the session thread, which then rolls back and ends. */
    void disconnect() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    void disconnectIfOverdue() {
        Deadline current = deadline.get();
        if (current != null && current != EXPIRED && System.nanoTime() - current.atNanos() >= 0
                && deadline.compareAndSet(current, EXPIRED)) {
            disconnect();
            LOG.log(System.Logger.Level.WARNING, "Remote connection closed: " + current.reason());
        }
    }

    /**
     * Replaces the current limit, null for none.
     * @throws IOException when the limit was up first and the connection is being closed
     */
    private void nextDeadline(Deadline next) throws IOException {
        Deadline current = deadline.get();
        if (current == EXPIRED || !deadline.compareAndSet(current, next)) {
            throw new IOException("The session was ended at its deadline");
        }
    }

    void interrupt() {
        thread.interrupt();
    }

    boolean awaitEnd(long timeoutMs) throws InterruptedException {
        thread.join(timeoutMs);
        return !thread.isAlive();
    }

    private void run() {
        try {
            logIn();
            boolean isOpen = true;
            while (isOpen) {
                isOpen = serveNext();
            }
        } catch (IOException e) {
            // the client is gone or the server disconnected it; the rollback below is all that is left to do
        } catch (RuntimeException | Error e) {
            if (e instanceof Error) {
                LOG.log(System.Logger.Level.WARNING, "Remote connection ended after " + e.getClass().getName());
            }
            SQLException failure = e instanceof RuntimeException r ? SeonSqlException.toSQLException(r)
                    : SeonSqlException.toSQLException(e.toString(), SqlState.INTERNAL_ERROR);
            try {
                sendError(failure.getSQLState(), failure.getMessage(), true);
            } catch (IOException ignored) {
            }
        } finally {
            deadline.set(null);
            try {
                if (session != null) {
                    session.close();
                }
            } catch (SQLException e) {
                LOG.log(System.Logger.Level.WARNING, "Rollback of a closed remote connection failed", e);
            } finally {
                disconnect();
                server.remove(this);
            }
        }
    }

    private void logIn() throws IOException {
        byte[] hello = read(WireProtocol.HELLO);
        String name = WireProtocol.decode(hello, in -> {
            if (in.getInt() != WireProtocol.MAGIC) {
                throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Not a SeonSQL client");
            }
            short version = in.getShort();
            if (version != WireProtocol.VERSION) {
                throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Client speaks protocol " + version
                        + ", server " + WireProtocol.VERSION + "; use the same seonsql jar on both sides");
            }
            String database = WireProtocol.readString(in);
            WireProtocol.readFixed(in, ScramSha256.NONCE_BYTES);
            return database;
        });
        byte[] nonce = ScramSha256.randomBytes(ScramSha256.NONCE_BYTES);
        byte[] challenge = WireProtocol.encode(out -> {
            out.writeShort(WireProtocol.VERSION);
            out.write(server.salt);
            out.writeInt(ScramSha256.ITERATIONS);
            out.write(nonce);
        });
        channel.write(WireProtocol.CHALLENGE, challenge);
        channel.flush();

        byte[] proof = read(WireProtocol.PROOF);
        byte[] authMessage = WireProtocol.authMessage(hello, challenge);
        try {
            server.passwordChecks.acquire();
        } catch (InterruptedException e) {
            throw new IOException("The session was ended before its password was checked", e);
        }
        try {
            boolean isValid = server.keys.isClientProof(authMessage, proof);
            nextDeadline(null);
            if (!isValid) {
                server.loginFailed(socket.getInetAddress());
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new SeonSqlException(SqlState.INVALID_PASSWORD, "Password authentication failed");
            }
        } finally {
            server.passwordChecks.release();
        }

        server.admit(this);
        SeonServer.Exposure target = server.find(name);
        if (target == null) {
            throw new SeonSqlException(SqlState.UNABLE_TO_CONNECT,
                    "Database '" + name + "' is not served here; check the serverName of the application");
        }
        SeonDatabase database = target.attach(this);
        session = new EmbeddedSession(database);
        send(WireProtocol.AUTH_OK, WireProtocol.encode(out -> {
            out.write(server.keys.serverSignature(authMessage));
            out.writeBoolean(database.isInMemory());
        }));
        flush();
        channel.authenticated();
        loggedIn = true;
    }

    /** @throws SeonSqlException 08P01 for any other message type */
    private byte[] read(byte expectedType) throws IOException {
        WireChannel.Frame frame = channel.read();
        if (frame.type() != expectedType) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Unexpected message during login");
        }
        return frame.payload();
    }

    /**
     * Runs one request; its failure is the answer and the session goes on.
     * @return false after CLOSE
     * @throws SeonSqlException 08P01 when the stream can no longer be trusted, 08006 after the database was reopened
     */
    private boolean serveNext() throws IOException {
        boolean holdsWriter = session.holdsWriter();
        long idleLimitMs = holdsWriter ? exposure.idleTxTimeoutMs() : exposure.idleTimeoutMs();
        if (idleLimitMs > 0) {
            nextDeadline(Deadline.in(idleLimitMs, holdsWriter
                    ? "its idle transaction blocked other writers for " + idleLimitMs + " ms and is rolled back"
                    : "it sent nothing for " + idleLimitMs + " ms"));
        }
        WireChannel.Frame request = channel.read();
        nextDeadline(null);
        answerDeadline = null;
        if (session.getDatabase().isClosed()) {
            throw new SeonSqlException(SqlState.CONNECTION_FAILURE, "The database was closed or reopened; connect again");
        }
        try {
            byte[] payload = request.payload();
            QueryResult result = QueryResult.ofUpdate(0);
            int maxRows = 0;
            switch (request.type()) {
                case WireProtocol.EXECUTE -> {
                    Execute execute = WireProtocol.decode(payload, ServerSession::readExecute);
                    maxRows = execute.maxRows();
                    result = session.execute(execute.sql(), execute.params(), execute.expect(), maxRows,
                            new StatementLimit(execute.timeoutMs()));
                }
                case WireProtocol.METADATA -> {
                    Metadata metadata = WireProtocol.decode(payload, ServerSession::readMetadata);
                    result = session.metadata(metadata.kind(), metadata.args());
                }
                case WireProtocol.SET_AUTOCOMMIT ->
                        session.setAutoCommit(WireProtocol.decode(payload, ValueCodec::readBoolean));
                case WireProtocol.SET_ISOLATION ->
                        session.setTransactionIsolation(WireProtocol.decode(payload, ByteBuffer::getInt));
                case WireProtocol.COMMIT -> session.commit();
                case WireProtocol.ROLLBACK -> session.rollback();
                case WireProtocol.CLOSE -> session.close();
                case WireProtocol.PING -> {
                    if (!session.isValid(0)) {
                        throw new SeonSqlException(SqlState.DATABASE_POISONED);
                    }
                }
                default -> throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Unknown message type");
            }
            sendResult(result, maxRows);
        } catch (SQLException e) {
            sendError(e.getSQLState(), e.getMessage(), false);
        } catch (RuntimeException e) {
            if (e instanceof SeonSqlException seon && seon.getSqlState() == SqlState.PROTOCOL_VIOLATION) {
                throw e;
            }
            SQLException failure = SeonSqlException.toSQLException(e);
            sendError(failure.getSQLState(), failure.getMessage(), false);
        }
        flush();
        return request.type() != WireProtocol.CLOSE;
    }

    private static Execute readExecute(ByteBuffer in) {
        SqlSession.Expect[] expects = SqlSession.Expect.values();
        int expect = in.get();
        if (expect < 0 || expect >= expects.length) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Unknown statement kind in message");
        }
        int maxRows = in.getInt();
        long timeoutMs = in.getLong();
        if (timeoutMs < 0) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Negative time limit in message");
        }
        String sql = WireProtocol.readString(in);
        int count = WireProtocol.readCount(in, 1);
        List<Value> params = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            params.add(ValueCodec.read(in, true));
        }
        return new Execute(expects[expect], maxRows, timeoutMs, sql, params);
    }

    private static Metadata readMetadata(ByteBuffer in) {
        CatalogQueries.Kind[] kinds = CatalogQueries.Kind.values();
        int kind = in.get();
        int count = in.getShort();
        if (kind < 0 || kind >= kinds.length || count < 0) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Unknown metadata request in message");
        }
        List<String> args = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            args.add(WireProtocol.readNullableString(in));
        }
        return new Metadata(kinds[kind], args);
    }

    /** Streams the rows in pieces of about 256 KiB, so nothing of the result outlives the answer. */
    private void sendResult(QueryResult result, int maxRows) throws IOException {
        if (result.isResultSet()) {
            List<QueryResult.ResultColumn> columns = result.getColumns();
            send(WireProtocol.COLUMNS, WireProtocol.encode(out -> {
                out.writeInt(columns.size());
                for (QueryResult.ResultColumn column : columns) {
                    WireProtocol.writeString(out, column.tableName());
                    WireProtocol.writeString(out, column.columnName());
                    WireProtocol.writeString(out, column.label());
                    out.writeByte(column.type().getCode());
                    out.writeBoolean(column.nullable());
                }
            }));
            List<Value[]> rows = result.getRows();
            int rowCount = maxRows > 0 ? Math.min(maxRows, rows.size()) : rows.size();
            ByteArrayOutputStream piece = new ByteArrayOutputStream();
            int pieceRows = 0;
            for (Value[] row : rows.subList(0, rowCount)) {
                byte[] bytes = WireProtocol.encode(out -> {
                    for (Value value : row) {
                        ValueCodec.write(out, value);
                    }
                });
                if (pieceRows > 0 && piece.size() + bytes.length > ROWS_BYTES) {
                    sendRows(pieceRows, piece);
                    pieceRows = 0;
                }
                piece.write(bytes);
                pieceRows++;
            }
            if (pieceRows > 0) {
                sendRows(pieceRows, piece);
            }
        }
        send(WireProtocol.DONE, WireProtocol.encode(out -> {
            out.writeBoolean(result.isResultSet());
            out.writeInt(result.getUpdateCount());
            out.writeInt(result.getGeneratedKeys().size());
            for (Value key : result.getGeneratedKeys()) {
                ValueCodec.write(out, key);
            }
        }));
    }

    private void sendRows(int count, ByteArrayOutputStream rows) throws IOException {
        send(WireProtocol.ROWS, WireProtocol.encode(out -> {
            out.writeInt(count);
            rows.writeTo(out);
        }));
        rows.reset();
    }

    private void sendError(String sqlState, String message, boolean isFatal) throws IOException {
        byte[] text = String.valueOf(message).getBytes(StandardCharsets.UTF_8);
        // a client that is not logged in yet only accepts frames up to 4 KiB
        int end = Math.min(text.length, loggedIn ? 8 * 1024 : 2 * 1024);
        while (end < text.length && (text[end] & 0xC0) == 0x80) {
            end--;
        }
        String shortened = new String(text, 0, end, StandardCharsets.UTF_8);
        send(WireProtocol.ERROR, WireProtocol.encode(out -> {
            WireProtocol.writeString(out, sqlState);
            WireProtocol.writeString(out, shortened);
            out.writeBoolean(isFatal);
        }));
        if (isFatal) {
            flush();
        }
    }

    private void send(byte type, byte[] payload) throws IOException {
        nextDeadline(writeDeadline());
        channel.write(type, payload);
        nextDeadline(null);
    }

    private void flush() throws IOException {
        nextDeadline(writeDeadline());
        channel.flush();
        nextDeadline(null);
    }

    /** The nearer of the limit for one write and the limit for the whole answer. */
    private Deadline writeDeadline() {
        if (answerDeadline == null) {
            answerDeadline = Deadline.in(server.answerTimeoutMs, "it read its answer too slowly");
        }
        Deadline write = Deadline.in(server.writeTimeoutMs, "it did not read its answer");
        return answerDeadline.atNanos() - write.atNanos() < 0 ? answerDeadline : write;
    }
}
