package com.seon.seonsql.net;

import com.seon.seonsql.engine.CatalogQueries;
import com.seon.seonsql.engine.QueryResult;
import com.seon.seonsql.engine.SqlSession;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.tx.StatementLimit;
import com.seon.seonsql.type.Value;
import com.seon.seonsql.type.ValueCodec;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/** Session on a database that another JVM serves over TCP. */
public final class RemoteSession implements SqlSession {
    private static final int DEFAULT_TIMEOUT_MS = 10_000;
    private static final WireProtocol.PayloadWriter NO_PAYLOAD = out -> {
    };

    private record ServerError(String sqlState, String message, boolean isFatal) {
        private static ServerError read(ByteBuffer in) {
            return new ServerError(WireProtocol.readNullableString(in), WireProtocol.readString(in),
                    ValueCodec.readBoolean(in));
        }

        private SQLException toSQLException() {
            return SeonSqlException.toSQLException(message, sqlState, null);
        }
    }

    private record Done(boolean isResultSet, int updateCount, List<Value> generatedKeys) {
    }

    private final Socket socket;
    private final WireChannel channel;
    private final boolean inMemory;
    // isValid may come from a pool thread while the connection runs a statement
    private final ReentrantLock requestLock = new ReentrantLock();
    private boolean autoCommit = true;
    private int transactionIsolation = Connection.TRANSACTION_READ_COMMITTED;
    private volatile int networkTimeoutMs;
    private volatile boolean disconnected;
    private volatile boolean closing;

    private RemoteSession(Socket socket, WireChannel channel, boolean inMemory) {
        this.socket = socket;
        this.channel = channel;
        this.inMemory = inMemory;
    }

    /**
     * Connects to {@code host[:port]/name} and checks the password on both sides.
     * @param timeoutSeconds limit for the connect and for each login answer, 0 for 10 seconds
     * @throws SQLException 08001 unreachable or malformed target, 08004 server full, 28P01 wrong password
     */
    public static RemoteSession connect(String target, String password, int timeoutSeconds) throws SQLException {
        int slash = target.indexOf('/');
        String address = slash < 0 ? target : target.substring(0, slash);
        String database = slash < 0 ? "" : target.substring(slash + 1).trim();
        int colon = address.lastIndexOf(':');
        // the colons of an IPv6 address are inside its brackets
        boolean hasPort = colon > address.indexOf(']');
        String host = hasPort ? address.substring(0, colon) : address;
        int port = ServerConfig.DEFAULT_PORT;
        if (hasPort) {
            try {
                port = Integer.parseInt(address.substring(colon + 1).trim());
            } catch (NumberFormatException e) {
                port = -1;
            }
        }
        if (host.isBlank() || database.isEmpty() || port < 1 || port > 65_535) {
            throw SeonSqlException.toSQLException("Invalid remote URL, expected jdbc:seonsql:tcp://host:port/name",
                    SqlState.UNABLE_TO_CONNECT);
        }
        if (password == null || password.isEmpty()) {
            throw SeonSqlException.toSQLException("A remote connection needs the server password",
                    SqlState.INVALID_PASSWORD);
        }

        int timeoutMs = timeoutSeconds > 0 ? (int) Math.min(timeoutSeconds * 1_000L, Integer.MAX_VALUE) : DEFAULT_TIMEOUT_MS;
        Socket socket = new Socket();
        RemoteSession session = null;
        try {
            socket.connect(new InetSocketAddress(host.trim(), port), timeoutMs);
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setSoTimeout(timeoutMs);
            session = logIn(socket, database, password);
            return session;
        } catch (IOException e) {
            throw SeonSqlException.toSQLException("Cannot connect to the SeonSQL server at " + address + ": "
                    + (e.getMessage() == null ? "connection closed during the login" : e.getMessage()),
                    SqlState.UNABLE_TO_CONNECT.getCode(), e);
        } catch (SeonSqlException e) {
            throw e.toSQLException();
        } finally {
            if (session == null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static RemoteSession logIn(Socket socket, String database, String password) throws IOException, SQLException {
        WireChannel channel = new WireChannel(socket.getInputStream(), socket.getOutputStream());
        byte[] hello = WireProtocol.encode(out -> {
            out.writeInt(WireProtocol.MAGIC);
            out.writeShort(WireProtocol.VERSION);
            WireProtocol.writeString(out, database);
            out.write(ScramSha256.randomBytes(ScramSha256.NONCE_BYTES));
        });
        byte[] challenge = exchange(channel, WireProtocol.HELLO, hello, WireProtocol.CHALLENGE);
        ScramSha256 keys = WireProtocol.decode(challenge, in -> {
            short version = in.getShort();
            if (version != WireProtocol.VERSION) {
                throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Server speaks protocol " + version + ", client "
                        + WireProtocol.VERSION + "; use the same seonsql jar on both sides");
            }
            byte[] salt = WireProtocol.readFixed(in, ScramSha256.SALT_BYTES);
            int iterations = in.getInt();
            WireProtocol.readFixed(in, ScramSha256.NONCE_BYTES);
            return ScramSha256.forClient(password.toCharArray(), salt, iterations);
        });
        byte[] authMessage = WireProtocol.authMessage(hello, challenge);
        byte[] accepted = exchange(channel, WireProtocol.PROOF, keys.clientProof(authMessage), WireProtocol.AUTH_OK);
        boolean isInMemory = WireProtocol.decode(accepted, in -> {
            if (!keys.isServerSignature(authMessage, WireProtocol.readFixed(in, ScramSha256.KEY_BYTES))) {
                throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION,
                        "The server could not prove that it knows the password");
            }
            return ValueCodec.readBoolean(in);
        });
        channel.authenticated();
        return new RemoteSession(socket, channel, isInMemory);
    }

    private static byte[] exchange(WireChannel channel, byte type, byte[] payload, byte expectedType)
            throws IOException, SQLException {
        channel.write(type, payload);
        channel.flush();
        WireChannel.Frame answer = channel.read();
        if (answer.type() == WireProtocol.ERROR) {
            throw WireProtocol.decode(answer.payload(), ServerError::read).toSQLException();
        }
        if (answer.type() != expectedType) {
            throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Unexpected answer during login");
        }
        return answer.payload();
    }

    /**
     * Sends one request and collects its whole answer.
     * @throws SQLException 08006 once the connection is lost; any failure inside an answer also disconnects
     */
    private QueryResult request(byte type, WireProtocol.PayloadWriter payload, int timeoutMs) throws SQLException {
        requestLock.lock();
        boolean isInSync = false;
        try {
            if (disconnected) {
                throw SeonSqlException.toSQLException("The connection to the server was lost earlier",
                        SqlState.CONNECTION_FAILURE);
            }
            if (closing && type != WireProtocol.CLOSE) {
                isInSync = true;
                throw SeonSqlException.toSQLException("Connection is closed", SqlState.CONNECTION_CLOSED);
            }
            byte[] bytes;
            try {
                bytes = WireProtocol.encode(payload);
                channel.write(type, bytes);
            } catch (RuntimeException e) {
                // an oversized or unencodable request has sent nothing
                isInSync = true;
                throw SeonSqlException.toSQLException(e);
            }
            socket.setSoTimeout(timeoutMs);
            channel.flush();

            List<QueryResult.ResultColumn> columns = new ArrayList<>();
            List<Value[]> rows = new ArrayList<>();
            while (true) {
                WireChannel.Frame frame = channel.read();
                switch (frame.type()) {
                    case WireProtocol.COLUMNS -> columns = WireProtocol.decode(frame.payload(), RemoteSession::readColumns);
                    case WireProtocol.ROWS -> {
                        int width = columns.size();
                        rows.addAll(WireProtocol.decode(frame.payload(), in -> readRows(in, width)));
                    }
                    case WireProtocol.DONE -> {
                        Done done = WireProtocol.decode(frame.payload(), RemoteSession::readDone);
                        isInSync = true;
                        return done.isResultSet() ? QueryResult.ofResultSet(columns, rows)
                                : QueryResult.ofUpdate(done.updateCount(), done.generatedKeys());
                    }
                    case WireProtocol.ERROR -> {
                        ServerError error = WireProtocol.decode(frame.payload(), ServerError::read);
                        isInSync = !error.isFatal();
                        throw error.toSQLException();
                    }
                    default -> throw new SeonSqlException(SqlState.PROTOCOL_VIOLATION, "Unknown answer type");
                }
            }
        } catch (IOException e) {
            String reason = e instanceof SocketTimeoutException ? "No answer from the server within " + timeoutMs + " ms"
                    : "The connection to the server was lost";
            throw SeonSqlException.toSQLException(reason + "; the result of the last statement is unknown",
                    SqlState.CONNECTION_FAILURE.getCode(), e);
        } catch (SeonSqlException e) {
            throw e.toSQLException();
        } finally {
            if (!isInSync) {
                disconnect();
            }
            requestLock.unlock();
        }
    }

    private static List<QueryResult.ResultColumn> readColumns(ByteBuffer in) {
        // three string lengths, a type code and a boolean
        int count = WireProtocol.readCount(in, 14);
        List<QueryResult.ResultColumn> columns = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            columns.add(new QueryResult.ResultColumn(WireProtocol.readString(in), WireProtocol.readString(in),
                    WireProtocol.readString(in), ValueCodec.typeOf(in.get()), ValueCodec.readBoolean(in)));
        }
        return columns;
    }

    private static List<Value[]> readRows(ByteBuffer in, int width) {
        int count = WireProtocol.readCount(in, Math.max(1, width));
        List<Value[]> rows = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Value[] row = new Value[width];
            for (int c = 0; c < width; c++) {
                row[c] = ValueCodec.read(in, false);
            }
            rows.add(row);
        }
        return rows;
    }

    private static Done readDone(ByteBuffer in) {
        boolean isResultSet = ValueCodec.readBoolean(in);
        int updateCount = in.getInt();
        int count = WireProtocol.readCount(in, 1);
        List<Value> generatedKeys = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            generatedKeys.add(ValueCodec.read(in, false));
        }
        return new Done(isResultSet, updateCount, generatedKeys);
    }

    @Override
    public QueryResult execute(String sql, List<Value> params, Expect expect, int maxRows, StatementLimit limit)
            throws SQLException {
        try {
            limit.check();
        } catch (SeonSqlException e) {
            throw e.toSQLException();
        }
        List<Value> values = params == null ? List.of() : params;
        return request(WireProtocol.EXECUTE, out -> {
            out.writeByte(expect.ordinal());
            out.writeInt(maxRows);
            out.writeLong(limit.remainingMillis());
            WireProtocol.writeString(out, Objects.requireNonNull(sql, "sql"));
            out.writeInt(values.size());
            for (Value value : values) {
                ValueCodec.write(out, value);
            }
        }, networkTimeoutMs);
    }

    @Override
    public void setAutoCommit(boolean autoCommit) throws SQLException {
        if (this.autoCommit != autoCommit) {
            request(WireProtocol.SET_AUTOCOMMIT, out -> out.writeBoolean(autoCommit), networkTimeoutMs);
            this.autoCommit = autoCommit;
        }
    }

    @Override
    public boolean isAutoCommit() {
        return autoCommit;
    }

    @Override
    public void commit() throws SQLException {
        request(WireProtocol.COMMIT, NO_PAYLOAD, networkTimeoutMs);
    }

    @Override
    public void rollback() throws SQLException {
        request(WireProtocol.ROLLBACK, NO_PAYLOAD, networkTimeoutMs);
    }

    @Override
    public void setTransactionIsolation(int level) throws SQLException {
        if (this.transactionIsolation != level) {
            request(WireProtocol.SET_ISOLATION, out -> out.writeInt(level), networkTimeoutMs);
            this.transactionIsolation = level;
        }
    }

    @Override
    public int getTransactionIsolation() {
        return transactionIsolation;
    }

    @Override
    public QueryResult metadata(CatalogQueries.Kind kind, List<String> args) throws SQLException {
        return request(WireProtocol.METADATA, out -> {
            out.writeByte(kind.ordinal());
            out.writeShort(args.size());
            for (String arg : args) {
                WireProtocol.writeString(out, arg);
            }
        }, networkTimeoutMs);
    }

    /** Asks the server; a connection that is busy with a statement counts as valid without asking. */
    @Override
    public boolean isValid(int timeoutSeconds) {
        if (!requestLock.tryLock()) {
            return !disconnected;
        }
        try {
            int timeoutMs = (int) Math.min(timeoutSeconds * 1_000L, Integer.MAX_VALUE);
            if (timeoutMs == 0 || (networkTimeoutMs > 0 && networkTimeoutMs < timeoutMs)) {
                timeoutMs = networkTimeoutMs;
            }
            request(WireProtocol.PING, NO_PAYLOAD, timeoutMs);
            return true;
        } catch (SQLException e) {
            return false;
        } finally {
            requestLock.unlock();
        }
    }

    @Override
    public boolean isInMemory() {
        return inMemory;
    }

    /** Applies from the next request on; after a timeout the connection is lost, as its answer may still arrive. */
    @Override
    public void setNetworkTimeout(int milliseconds) {
        networkTimeoutMs = Math.max(0, milliseconds);
    }

    @Override
    public int getNetworkTimeout() {
        return networkTimeoutMs;
    }

    @Override
    public void abort() {
        disconnect();
    }

    /** The server rolls back once it sees the socket closed, even while it still runs the statement. */
    @Override
    public void beginClose() {
        closing = true;
        if (requestLock.tryLock()) {
            requestLock.unlock();
        } else {
            disconnect();
        }
    }

    @Override
    public void close() throws SQLException {
        if (disconnected) {
            return;
        }
        try {
            request(WireProtocol.CLOSE, NO_PAYLOAD, networkTimeoutMs > 0 ? networkTimeoutMs : DEFAULT_TIMEOUT_MS);
        } catch (SQLException e) {
            // without an answer the server still rolls back as soon as it sees the socket closed
            if (!SqlState.CONNECTION_FAILURE.getCode().equals(e.getSQLState())) {
                throw e;
            }
        } finally {
            disconnect();
        }
    }

    private void disconnect() {
        disconnected = true;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
