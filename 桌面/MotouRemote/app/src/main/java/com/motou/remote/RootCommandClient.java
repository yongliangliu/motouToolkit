package com.motou.remote;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;

/** Connects MotouRemote to the UID-authenticated root daemon started by Android init. */
final class RootCommandClient {

    private static final String SOCKET_NAME = "motou.rootd.v1";
    private static final int REQUEST_MAGIC = 0x4d545231;   // MTR1
    private static final int RESPONSE_MAGIC = 0x4d545232;  // MTR2
    private static final int MAX_COMMAND_BYTES = 128 * 1024;
    private static final int MAX_OUTPUT_BYTES = 200 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 20_000;
    private static final Charset UTF_8 = Charset.forName("UTF-8");

    private RootCommandClient() {}

    // rootd processes one command at a time; serialize callers from HTTP and background guards.
    static synchronized Result execute(String command) {
        if (command == null || command.trim().isEmpty()) {
            return Result.transportError("empty command");
        }
        byte[] commandBytes = command.getBytes(UTF_8);
        if (commandBytes.length == 0 || commandBytes.length > MAX_COMMAND_BYTES) {
            return Result.transportError("command is too large");
        }

        LocalSocket socket = new LocalSocket();
        try {
            socket.connect(new LocalSocketAddress(
                    SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);

            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            output.writeInt(REQUEST_MAGIC);
            output.writeInt(commandBytes.length);
            output.write(commandBytes);
            output.flush();

            DataInputStream input = new DataInputStream(socket.getInputStream());
            int magic = input.readInt();
            int exitCode = input.readInt();
            int flags = input.readInt();
            int outputLength = input.readInt();
            if (magic != RESPONSE_MAGIC) throw new IOException("bad root daemon response");
            if (outputLength < 0 || outputLength > MAX_OUTPUT_BYTES) {
                throw new IOException("invalid root daemon output length");
            }
            byte[] response = new byte[outputLength];
            input.readFully(response);
            return new Result(true, exitCode, flags, new String(response, UTF_8), null);
        } catch (IOException e) {
            return Result.transportError(String.valueOf(e.getMessage()));
        } finally {
            try { socket.close(); } catch (IOException ignore) {}
        }
    }

    static final class Result {
        final boolean rootTransport;
        final int exitCode;
        final int flags;
        final String output;
        final String error;

        Result(boolean rootTransport, int exitCode, int flags, String output, String error) {
            this.rootTransport = rootTransport;
            this.exitCode = exitCode;
            this.flags = flags;
            this.output = output == null ? "" : output;
            this.error = error;
        }

        static Result transportError(String message) {
            return new Result(false, 127, 0, "", message == null ? "unknown error" : message);
        }

        boolean timedOut() {
            return (flags & 1) != 0;
        }

        boolean truncated() {
            return (flags & 2) != 0;
        }
    }
}
