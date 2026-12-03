package git.artdeell.mojo.game.platform.dialog;

import android.util.Log;

import androidx.annotation.Keep;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;

/**
 * Loopback bridge between the game JVM and the launcher file manager.
 *
 * The game runs on its own JVM inside this process. The patched tinyfd classes there used to
 * reach the launcher through JNI, which breaks whenever the native library cannot be bound from
 * the game's class loader (Forge, Fabric, Java 8) and leaves the dialog silently cancelled. This
 * server needs no native code on the game side: the patched TinyFileDialogs just opens a socket
 * to 127.0.0.1 and exchanges plain strings, which works on every Java version and class loader.
 *
 * Wire format, all via DataInput/DataOutput: token (UTF), op (UTF), argument count (int) and
 * that many nullable strings, pattern count (int) and that many nullable strings. A nullable
 * string is a boolean followed by a UTF string when true. The reply is one nullable string.
 */
@Keep
public final class DialogSocketServer {
    private static final String TAG = "DialogSocketServer";

    private static ServerSocket sServer;
    private static String sToken;

    private DialogSocketServer() {
    }

    /** Starts the server once per process and returns its port. */
    public static synchronized int ensureStarted() throws IOException {
        if (sServer != null && !sServer.isClosed()) return sServer.getLocalPort();
        byte[] random = new byte[16];
        new SecureRandom().nextBytes(random);
        StringBuilder token = new StringBuilder();
        for (byte b : random) token.append(String.format("%02x", b));
        sToken = token.toString();
        final ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        sServer = server;
        Thread acceptor = new Thread(() -> acceptLoop(server), "DialogSocketServer");
        acceptor.setDaemon(true);
        acceptor.start();
        Log.i(TAG, "Listening on port " + server.getLocalPort());
        return server.getLocalPort();
    }

    public static synchronized String getToken() {
        return sToken;
    }

    private static void acceptLoop(ServerSocket server) {
        while (!server.isClosed()) {
            try {
                final Socket socket = server.accept();
                Thread worker = new Thread(() -> handle(socket), "DialogSocketServer-client");
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                if (!server.isClosed()) Log.w(TAG, "accept failed", e);
            }
        }
    }

    private static String readNullable(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }

    private static String[] readStrings(DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > 4096) throw new IOException("Bad string count " + count);
        String[] values = new String[count];
        for (int i = 0; i < count; i++) values[i] = readNullable(in);
        return values;
    }

    private static String arg(String[] args, int index) {
        return index < args.length ? args[index] : null;
    }

    private static void handle(Socket socket) {
        try (Socket s = socket) {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
            String token = in.readUTF();
            if (!token.equals(getToken())) {
                Log.w(TAG, "Rejected a connection with a bad token");
                return;
            }
            String op = in.readUTF();
            String[] args = readStrings(in);
            String[] patterns = readStrings(in);
            String result = null;
            try {
                result = dispatch(op, args, patterns);
            } catch (Throwable t) {
                Log.e(TAG, "Dialog request '" + op + "' failed", t);
            }
            out.writeBoolean(result != null);
            if (result != null) out.writeUTF(result);
            out.flush();
        } catch (IOException e) {
            Log.w(TAG, "Dialog connection ended", e);
        }
    }

    private static String dispatch(String op, String[] args, String[] patterns) {
        switch (op) {
            case "open":
                return FileDialogBridge.openFileDialog(arg(args, 0), arg(args, 1), patterns,
                        arg(args, 2), "1".equals(arg(args, 3)));
            case "save":
                return FileDialogBridge.saveFileDialog(arg(args, 0), arg(args, 1), patterns,
                        arg(args, 2));
            case "folder":
                return FileDialogBridge.selectFolderDialog(arg(args, 0), arg(args, 1));
            case "message": {
                int button;
                try {
                    button = Integer.parseInt(arg(args, 4));
                } catch (NumberFormatException e) {
                    button = 0;
                }
                return String.valueOf(FileDialogBridge.messageBox(arg(args, 0), arg(args, 1),
                        arg(args, 2), arg(args, 3), button));
            }
            case "input":
                return FileDialogBridge.inputBox(arg(args, 0), arg(args, 1), arg(args, 2),
                        "1".equals(arg(args, 3)));
            case "color":
                return FileDialogBridge.colorPicker(arg(args, 0), arg(args, 1));
            case "notify":
                FileDialogBridge.notifyPopup(arg(args, 0), arg(args, 1), arg(args, 2));
                return "";
            case "beep":
                FileDialogBridge.beep();
                return "";
            default:
                Log.w(TAG, "Unknown dialog op " + op);
                return null;
        }
    }
}
