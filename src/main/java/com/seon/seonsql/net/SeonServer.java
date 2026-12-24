package com.seon.seonsql.net;

import com.seon.seonsql.engine.DatabaseRegistry;
import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.security.LicensePayload;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;

/** The one TCP server of this JVM; it runs while at least one database is exposed. */
public final class SeonServer {
    static final int MAX_HANDSHAKES = 8;
    static final int MAX_SESSIONS = 16;
    /** Logged in, logging in, and waiting to be told about a wrong password. */
    private static final int MAX_CONNECTIONS = MAX_SESSIONS + 2 * MAX_HANDSHAKES;

    private static final System.Logger LOG = System.getLogger(SeonServer.class.getName());
    // guarded by the class lock
    private static SeonServer current;

    static {
        DatabaseRegistry.setCloseListener(new DatabaseRegistry.CloseListener() {
            @Override
            public void beforeClose(String canonicalKey) {
                withdraw(canonicalKey);
            }

            @Override
            public void beforeCloseAll() {
                withdraw(null);
            }
        });
    }

    final long handshakeTimeoutMs = Long.getLong("seonsql.serverHandshakeTimeoutMs", 10_000L);
    final long writeTimeoutMs = Long.getLong("seonsql.serverWriteTimeoutMs", 60_000L);
    final long answerTimeoutMs = Long.getLong("seonsql.serverAnswerTimeoutMs", 600_000L);
    final byte[] salt = ScramSha256.randomBytes(ScramSha256.SALT_BYTES);
    final ScramSha256 keys;
    /** Held through the delay after a wrong password, which limits guessing to 8 passwords per second. */
    final Semaphore passwordChecks = new Semaphore(MAX_HANDSHAKES, true);

    private final InetAddress host;
    private final int configuredPort;
    private final byte[] fingerprintKey = ScramSha256.randomBytes(ScramSha256.KEY_BYTES);
    private final byte[] passwordFingerprint;
    private final ServerSocket serverSocket;
    private final Map<String, Exposure> exposures = new ConcurrentHashMap<>();
    /** Oldest first. */
    private final List<ServerSession> sessions = new CopyOnWriteArrayList<>();
    private final WarningGate acceptWarnings = new WarningGate(60_000);
    private final WarningGate loginWarnings = new WarningGate(60_000);
    private final Thread reaper = newThread("seonsql-server-reaper", this::reap);
    private volatile boolean closed;

    private SeonServer(ServerConfig config) {
        this.host = config.host();
        this.configuredPort = config.port();
        this.passwordFingerprint = ScramSha256.fingerprint(fingerprintKey, config.password());
        this.keys = ScramSha256.forServer(config.password(), salt, ScramSha256.ITERATIONS);
        try {
            this.serverSocket = new ServerSocket(configuredPort, 50, host);
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.UNABLE_TO_CONNECT, "Cannot start the SeonSQL server on "
                    + host.getHostAddress() + ":" + configuredPort + ": " + e.getMessage(), e);
        }
        newThread("seonsql-server-accept", this::accept).start();
        reaper.start();
        LOG.log(System.Logger.Level.INFO, "SeonSQL server listening on " + host.getHostAddress() + ":"
                + serverSocket.getLocalPort());
        if (!host.isLoopbackAddress()) {
            LOG.log(System.Logger.Level.WARNING, "SeonSQL server is reachable from other machines and sends data "
                    + "unencrypted; prefer the default loopback serverHost with an SSH tunnel");
        }
    }

    /**
     * Makes an open database reachable under its server name and starts the server for the first one.
     * @throws SeonSqlException 55000 for other server settings or a name clash, 08001 when the port cannot be opened
     */
    public static synchronized void expose(ServerConfig config, String canonicalKey, Path basePath, LicensePayload license) {
        if (join(config, canonicalKey, license)) {
            return;
        }
        String name = config.name().toLowerCase(Locale.ROOT);
        if (current == null) {
            current = new SeonServer(config);
        } else {
            current.checkSettings(config);
            if (current.exposures.containsKey(name)) {
                throw new SeonSqlException(SqlState.OBJECT_NOT_IN_PREREQUISITE_STATE, "Another database is already "
                        + "served as '" + name + "'; give this one its own name with the serverName option");
            }
        }
        current.exposures.put(name, new Exposure(name, canonicalKey, basePath, license, config));
    }

    public static synchronized boolean isServing(String canonicalKey) {
        return current != null
                && current.exposures.values().stream().anyMatch(each -> each.canonicalKey.equals(canonicalKey));
    }

    /**
     * Connects once more to a database that is served already, with a {@link ServerConfig#ofUrl} or a full config.
     * @return false when the database is not served
     * @throws SeonSqlException 55000 when a given setting differs from the running server
     */
    public static synchronized boolean join(ServerConfig config, String canonicalKey, LicensePayload license) {
        if (current == null) {
            return false;
        }
        for (Exposure exposure : current.exposures.values()) {
            if (exposure.canonicalKey.equals(canonicalKey)) {
                current.checkSettings(config);
                if (config.name() != null && !exposure.name.equals(config.name().toLowerCase(Locale.ROOT))) {
                    throw new SeonSqlException(SqlState.OBJECT_NOT_IN_PREREQUISITE_STATE, "This database is already "
                            + "served as '" + exposure.name + "', not as '" + config.name() + "'");
                }
                exposure.license = license;
                if (config.idleTxTimeoutMs() >= 0) {
                    exposure.idleTxTimeoutMs = config.idleTxTimeoutMs();
                }
                if (config.idleTimeoutMs() >= 0) {
                    exposure.idleTimeoutMs = config.idleTimeoutMs();
                }
                return true;
            }
        }
        return false;
    }

    private void checkSettings(ServerConfig config) {
        boolean isSame = (config.host() == null || host.equals(config.host()))
                && (config.port() < 0 || configuredPort == config.port())
                && (config.password() == null || MessageDigest.isEqual(passwordFingerprint,
                        ScramSha256.fingerprint(fingerprintKey, config.password())));
        if (!isSame) {
            throw new SeonSqlException(SqlState.OBJECT_NOT_IN_PREREQUISITE_STATE, "The SeonSQL server of this JVM "
                    + "already runs with a different serverHost, serverPort or serverPassword");
        }
    }

    /** @return the listening port, -1 while no server runs */
    public static synchronized int port() {
        return current == null ? -1 : current.serverSocket.getLocalPort();
    }

    static synchronized InetAddress boundAddress() {
        return current == null ? null : current.serverSocket.getInetAddress();
    }

    /** Takes a database (null for all) offline and waits until its sessions have rolled back, 4 seconds at most. */
    private static void withdraw(String canonicalKey) {
        SeonServer server;
        List<Exposure> gone = new ArrayList<>();
        boolean isLast;
        synchronized (SeonServer.class) {
            server = current;
            if (server == null) {
                return;
            }
            for (Exposure exposure : server.exposures.values()) {
                if (canonicalKey == null || exposure.canonicalKey.equals(canonicalKey)) {
                    gone.add(exposure);
                }
            }
            server.exposures.values().removeAll(gone);
            isLast = server.exposures.isEmpty();
            if (isLast) {
                current = null;
                server.closed = true;
                try {
                    server.serverSocket.close();
                } catch (IOException e) {
                    LOG.log(System.Logger.Level.WARNING, "Could not close the SeonSQL server port", e);
                }
                server.reaper.interrupt();
            }
        }
        gone.forEach(Exposure::withdraw);
        List<ServerSession> ending = new ArrayList<>();
        for (ServerSession session : server.sessions) {
            if (isLast || gone.contains(session.exposure())) {
                session.disconnect();
                ending.add(session);
            }
        }
        if (!awaitEnd(ending, 3_000)) {
            ending.forEach(ServerSession::interrupt);
            if (!awaitEnd(ending, 1_000)) {
                LOG.log(System.Logger.Level.WARNING, "A remote statement is still running while its database closes");
            }
        }
    }

    private static boolean awaitEnd(List<ServerSession> ending, long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000;
        boolean isEnded = true;
        for (ServerSession session : ending) {
            try {
                isEnded &= session.awaitEnd(Math.max(1, (deadline - System.nanoTime()) / 1_000_000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return isEnded;
    }

    /** Daemon platform thread without the class loader and the thread locals of the caller. */
    static Thread newThread(String name, Runnable task) {
        Thread thread = Thread.ofPlatform().name(name).daemon().inheritInheritableThreadLocals(false).unstarted(task);
        thread.setContextClassLoader(SeonServer.class.getClassLoader());
        return thread;
    }

    private void accept() {
        int failures = 0;
        while (!closed) {
            Socket socket;
            try {
                socket = serverSocket.accept();
                failures = 0;
            } catch (IOException e) {
                if (!closed) {
                    failures++;
                    String suffix = acceptWarnings.pass();
                    if (suffix != null) {
                        LOG.log(System.Logger.Level.WARNING, "SeonSQL server could not accept a connection" + suffix, e);
                    }
                    pause(Math.min(1_000, 100L * failures));
                }
                continue;
            }
            ServerSession session = null;
            try {
                session = new ServerSession(this, socket);
                if (!makeRoom()) {
                    socket.close();
                    continue;
                }
                sessions.add(session);
                session.start();
                if (closed) {
                    session.disconnect();
                }
            } catch (IOException | RuntimeException | Error e) {
                // an exhausted thread or heap limit must not end the accept loop; an IOException is a client that left
                String suffix = e instanceof IOException ? null : acceptWarnings.pass();
                if (suffix != null) {
                    LOG.log(System.Logger.Level.WARNING, "SeonSQL server could not start a session" + suffix, e);
                }
                if (session != null) {
                    sessions.remove(session);
                }
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * Ends the logins that have waited longest until a new connection has a place.
     * @return false when the ended sessions are not gone after half a second
     */
    private boolean makeRoom() {
        long deadline = System.nanoTime() + 500_000_000L;
        while (System.nanoTime() - deadline < 0) {
            List<ServerSession> waiting = sessions.stream().filter(ServerSession::isLoggingIn).toList();
            if (waiting.size() >= MAX_HANDSHAKES) {
                waiting.get(0).evict();
            } else if (sessions.size() < MAX_CONNECTIONS) {
                return true;
            } else {
                pause(5);
            }
        }
        return false;
    }

    private void reap() {
        while (!closed) {
            pause(1_000);
            for (ServerSession session : sessions) {
                try {
                    session.disconnectIfOverdue();
                } catch (RuntimeException | Error ignored) {
                    // only its logging can fail, after the socket is closed; the next sessions still need their check
                }
            }
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
            // only a closing server interrupts its threads, and both loops check closed next
        }
    }

    /** @throws SeonSqlException 08004 when 16 sessions are logged in already */
    synchronized void admit(ServerSession session) {
        if (sessions.stream().filter(ServerSession::isAuthenticated).count() >= MAX_SESSIONS) {
            throw new SeonSqlException(SqlState.CONNECTION_REJECTED,
                    "The server already has " + MAX_SESSIONS + " remote connections");
        }
        session.markAuthenticated();
    }

    void loginFailed(InetAddress from) {
        String suffix = loginWarnings.pass();
        if (suffix != null) {
            LOG.log(System.Logger.Level.WARNING, "Remote login failed from " + from.getHostAddress() + suffix);
        }
    }

    /** @return null for a name that is not served */
    Exposure find(String name) {
        return exposures.get(name.toLowerCase(Locale.ROOT));
    }

    void remove(ServerSession session) {
        sessions.remove(session);
    }

    /** A database remote clients may open by name. */
    static final class Exposure {
        private final String name;
        private final String canonicalKey;
        private final Path basePath;
        private volatile LicensePayload license;
        private volatile long idleTxTimeoutMs;
        private volatile long idleTimeoutMs;
        private boolean withdrawn;

        private Exposure(String name, String canonicalKey, Path basePath, LicensePayload license, ServerConfig config) {
            this.name = name;
            this.canonicalKey = canonicalKey;
            this.basePath = basePath;
            this.license = license;
            this.idleTxTimeoutMs = config.idleTxTimeoutMs();
            this.idleTimeoutMs = config.idleTimeoutMs();
        }

        String name() {
            return name;
        }

        long idleTxTimeoutMs() {
            return idleTxTimeoutMs;
        }

        long idleTimeoutMs() {
            return idleTimeoutMs;
        }

        /**
         * Opens the database like an embedded connect; the lock keeps a closing database from being reopened.
         * @throws SeonSqlException 28000 for an expired license, 08001 once the database was taken offline
         */
        synchronized SeonDatabase attach(ServerSession session) {
            if (withdrawn) {
                throw new SeonSqlException(SqlState.UNABLE_TO_CONNECT, "Database '" + name + "' is being closed");
            }
            if (license.isExpired(LocalDate.now())) {
                throw new SeonSqlException(SqlState.INVALID_AUTHORIZATION, "SeonSQL license expired on " + license.expiresAt());
            }
            SeonDatabase database = DatabaseRegistry.getOrOpen(canonicalKey, basePath);
            session.attachTo(this);
            return database;
        }

        private synchronized void withdraw() {
            withdrawn = true;
        }
    }
}
