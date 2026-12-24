package com.seon.seonsql.net;

import com.seon.seonsql.type.ValueCodec;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;

/** Speaks the wire protocol frame by frame, so a test can also break its rules. */
final class RawClient implements AutoCloseable {
    record ServerError(String sqlState, String message, boolean isFatal) {
    }

    final Socket socket;
    final WireChannel channel;

    RawClient() throws IOException {
        this(SeonServer.port());
    }

    RawClient(int port) throws IOException {
        socket = new Socket(InetAddress.getLoopbackAddress(), port);
        socket.setSoTimeout(20_000);
        channel = new WireChannel(socket.getInputStream(), socket.getOutputStream());
    }

    static RawClient loggedIn(String database, String password) throws IOException {
        RawClient client = new RawClient();
        WireChannel.Frame answer = client.logIn(database, password);
        if (answer.type() != WireProtocol.AUTH_OK) {
            client.close();
            throw new IOException("login failed: " + error(answer));
        }
        return client;
    }

    static byte[] hello(int magic, int version, String database) throws IOException {
        return WireProtocol.encode(out -> {
            out.writeInt(magic);
            out.writeShort(version);
            WireProtocol.writeString(out, database);
            out.write(ScramSha256.randomBytes(ScramSha256.NONCE_BYTES));
        });
    }

    /** @return AUTH_OK or ERROR */
    WireChannel.Frame logIn(String database, String password) throws IOException {
        byte[] hello = hello(WireProtocol.MAGIC, WireProtocol.VERSION, database);
        WireChannel.Frame challenge = send(WireProtocol.HELLO, hello);
        if (challenge.type() != WireProtocol.CHALLENGE) {
            return challenge;
        }
        WireChannel.Frame answer = send(WireProtocol.PROOF, proof(hello, challenge.payload(), password));
        if (answer.type() == WireProtocol.AUTH_OK) {
            channel.authenticated();
        }
        return answer;
    }

    /** Sends a login with the given password and leaves its answer unread. */
    void startLogIn(String database, String password) throws IOException {
        byte[] hello = hello(WireProtocol.MAGIC, WireProtocol.VERSION, database);
        channel.write(WireProtocol.PROOF, proof(hello, send(WireProtocol.HELLO, hello).payload(), password));
        channel.flush();
    }

    private static byte[] proof(byte[] hello, byte[] challenge, String password) {
        return WireProtocol.decode(challenge, in -> {
            in.getShort();
            byte[] salt = WireProtocol.readFixed(in, ScramSha256.SALT_BYTES);
            int iterations = in.getInt();
            WireProtocol.readFixed(in, ScramSha256.NONCE_BYTES);
            return ScramSha256.forClient(password.toCharArray(), salt, iterations)
                    .clientProof(WireProtocol.authMessage(hello, challenge));
        });
    }

    /** Sends one frame and reads one. */
    WireChannel.Frame send(byte type, byte[] payload) throws IOException {
        channel.write(type, payload);
        channel.flush();
        return channel.read();
    }

    WireChannel.Frame execute(String sql, int maxRows) throws IOException {
        return send(WireProtocol.EXECUTE, WireProtocol.encode(out -> {
            out.writeByte(0);
            out.writeInt(maxRows);
            out.writeLong(0);
            WireProtocol.writeString(out, sql);
            out.writeInt(0);
        }));
    }

    static ServerError error(WireChannel.Frame frame) {
        if (frame.type() != WireProtocol.ERROR) {
            throw new AssertionError("expected ERROR, got type " + frame.type());
        }
        return WireProtocol.decode(frame.payload(), in -> new ServerError(WireProtocol.readString(in),
                WireProtocol.readString(in), ValueCodec.readBoolean(in)));
    }

    /** @return true when the server has closed the connection instead of sending another frame */
    boolean isEnded() throws IOException {
        try {
            channel.read();
            return false;
        } catch (EOFException | SocketException e) {
            return true;
        }
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
