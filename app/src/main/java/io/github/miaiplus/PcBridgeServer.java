package io.github.miaiplus;

import android.content.Context;
import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.Closeable;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.json.JSONException;
import org.json.JSONObject;

/** ADB forwards a local stream; the app never listens on a network interface. */
final class PcBridgeServer implements AutoCloseable {
    private static final String SOCKET = BuildConfig.APPLICATION_ID + ".phone_use";
    private static final int MAX_CLIENTS = 4;
    private final Context context;
    private final BooleanSupplier authorized;
    private KeyPair identity;
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private volatile LocalServerSocket listener;

    PcBridgeServer(Context context, BooleanSupplier authorized) {
        this.context = context.getApplicationContext();
        this.authorized = authorized;
    }

    synchronized void start() throws IOException, GeneralSecurityException {
        identity = PcIdentity.load();
        PcPairing.INSTANCE.load(context);
        if (!authorized.getAsBoolean()) return;
        listener = new LocalServerSocket(SOCKET);
        workers.execute(this::accept);
    }

    boolean running() { return listener != null; }

    boolean connected() {
        for (Connection client : connections) if (client.authenticated) return true;
        return false;
    }

    String taskId() {
        for (Connection client : connections) {
            String task = client.session.taskId();
            if (!task.isEmpty()) return task;
        }
        return "";
    }

    void cancel(String task) {
        if (task.isEmpty()) return;
        for (Connection client : connections) {
            if (task.equals(client.session.taskId())) client.close();
        }
    }

    private void accept() {
        LocalServerSocket server = listener;
        if (server == null) return;
        while (listener != null) {
            LocalSocket socket;
            try { socket = server.accept(); }
            catch (IOException failure) { close(); return; }
            synchronized (this) {
                if (listener == null || connections.size() >= MAX_CLIENTS) {
                    closeQuietly(socket);
                    continue;
                }
                Connection client = new Connection(socket);
                connections.add(client);
                workers.execute(client::read);
            }
        }
    }

    @Override public synchronized void close() {
        LocalServerSocket server = listener;
        if (server == null) return;
        listener = null;
        // Wake a blocked accept before releasing the abstract name for the next grant.
        shutdown(server.getFileDescriptor());
        closeQuietly(server);
        for (Connection client : connections) client.close();
        workers.shutdown();
    }

    private static void shutdown(java.io.FileDescriptor fd) {
        try { Os.shutdown(fd, OsConstants.SHUT_RDWR); }
        catch (ErrnoException ignored) { }
    }

    private static void closeQuietly(Closeable channel) {
        try { channel.close(); } catch (IOException ignored) { }
    }

    private final class Connection implements AutoCloseable {
        private final LocalSocket socket;
        private final PcSession session = new PcSession(context, this::available);
        private final Runnable disconnect = this::close;
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile boolean authenticated;
        private boolean processing;

        Connection(LocalSocket socket) { this.socket = socket; }

        private boolean available() {
            return !closed.get() && listener != null && authorized.getAsBoolean();
        }

        // The new peer waits silently for the phone's proof. Retire a prompt on EOF or early data.
        private boolean waitingForProof() {
            if (!available()) return false;
            StructPollfd poll = new StructPollfd();
            poll.fd = socket.getFileDescriptor();
            poll.events = (short) OsConstants.POLLIN;
            try {
                return poll.fd != null && Os.poll(new StructPollfd[]{poll}, 0) == 0;
            } catch (ErrnoException ignored) { return false; }
        }

        void read() {
            try {
                Credentials peer = socket.getPeerCredentials();
                // adbd forwards connections under the shell UID (or root on developer builds).
                if (peer == null || (peer.getUid() != 2000 && peer.getUid() != 0) || !authorized.getAsBoolean()) return;
                socket.setSoTimeout(5000);
                PcWire wire = new PcWire(socket.getInputStream(), socket.getOutputStream());
                String fingerprint = wire.authenticate(identity, android.os.Build.VERSION.SDK_INT,
                    (id, code, pair) -> PcPairing.authorize(context, id, code, pair, this::waitingForProof, disconnect));
                if (fingerprint.isEmpty() || !available()) return;
                authenticated = true;
                socket.setSoTimeout((int) RunState.STEP_BUDGET_MS + 10_000);
                while (!closed.get()) {
                    JSONObject request = wire.read();
                    synchronized (this) {
                        // Each socket is strictly sequential. Keep reading during execution so EOF stops the task.
                        if (processing || !available()) return;
                        processing = true;
                    }
                    workers.execute(() -> respond(wire, request));
                }
            } catch (IOException | GeneralSecurityException | JSONException | RejectedExecutionException disconnected) {
                // Invalid authentication, a broken stream and shutdown all retire only this connection.
            } finally {
                close();
                PcPairing.detach(disconnect);
            }
        }

        private void respond(PcWire wire, JSONObject request) {
            try {
                JSONObject reply = session.request(request);
                synchronized (this) {
                    if (!closed.get() && authorized.getAsBoolean()) wire.write(reply);
                    processing = false;
                }
            } catch (IOException | JSONException | RuntimeException failure) { close(); }
        }

        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            session.close();
            connections.remove(this);
            // Closing a descriptor alone can leave the other thread blocked in native read().
            shutdown(socket.getFileDescriptor());
            closeQuietly(socket);
        }
    }
}
