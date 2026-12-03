// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserManager;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.VmSocketAddress;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The guest end of the host services channel: listens on vsock port 5562,
 * keeps the one connection the host has open, and hands each message to the
 * service it names on the main thread.
 */
final class HostLink {
    static final String TAG = "IDroidHost";
    static final int PORT = 5562;
    static final int VERSION = 1;
    private static final String[] CAPABILITIES = {"clipboard", "clipboard.offer", "share.receive", "config", "share", "sharesheet", "ime", "open", "media", "photos", "camera", "webview", "webview.edges", "nowplaying", "pip", "speech", "launcher", "launcher.info", "launcher.cards", "launcher.layout2", "launcher.layout3", "launcher.library", "launcher.search", "launcher.split", "launcher.bar", "launcher.desktop", "launcher.panels", "launcher.motion", "launcher.slideover", "launcher.split.open", "screen"};

    private static HostLink sInstance;

    private final Context mContext;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final ExecutorService mSender = Executors.newSingleThreadExecutor();
    private final ClipboardBridge mClipboard;
    private final ShareReceiver mShares;
    private volatile Connection mCurrent;
    private final AtomicInteger mNextRequest = new AtomicInteger(1);
    /** Requests waiting for the host's reply, by number. */
    private final ConcurrentHashMap<Integer, CompletableFuture<Frame>> mPending =
            new ConcurrentHashMap<>();
    /** What the connected host said it offers, empty without one. */
    private volatile Set<String> mHostCapabilities = Collections.emptySet();

    static synchronized HostLink get(Context context) {
        if (sInstance == null) {
            sInstance = new HostLink(context.getApplicationContext());
        }
        return sInstance;
    }

    private HostLink(Context context) {
        mContext = context;
        mClipboard = new ClipboardBridge(context, this);
        mShares = new ShareReceiver(context, this);
    }

    void start() {
        mClipboard.start();
        Thread listener = new Thread(this::listen, "idroid-host-listen");
        listener.setDaemon(true);
        listener.start();
    }

    ClipboardBridge clipboard() {
        return mClipboard;
    }

    boolean connected() {
        return mCurrent != null;
    }

    /** Whether a connected host offers `capability`. */
    boolean offers(String capability) {
        return mCurrent != null && mHostCapabilities.contains(capability);
    }

    /** Queues a message for the host; false when no host is connected. */
    boolean send(JSONObject header, byte[] body) {
        final Connection connection = mCurrent;
        if (connection == null) return false;
        final Frame frame = new Frame(header, body);
        mSender.execute(() -> {
            try {
                frame.write(connection.out);
            } catch (IOException e) {
                Log.w(TAG, "send failed: " + e.getMessage());
                drop(connection);
            }
        });
        return true;
    }

    /** Sends a message and waits until it is written; false when no host is connected. */
    boolean sendAndWait(JSONObject header, byte[] body) {
        final Connection connection = mCurrent;
        if (connection == null) return false;
        final Frame frame = new Frame(header, body);
        try {
            return mSender.submit(() -> {
                try {
                    frame.write(connection.out);
                    return true;
                } catch (IOException e) {
                    Log.w(TAG, "send failed: " + e.getMessage());
                    drop(connection);
                    return false;
                }
            }).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            return false;
        }
    }

    /**
     * Sends a request and waits up to `timeoutMs` for the host's reply with
     * the same "req". A reply with "error", no host, or no reply in time
     * throws.
     */
    Frame request(JSONObject header, byte[] body, long timeoutMs) throws IOException {
        int number = mNextRequest.getAndIncrement();
        CompletableFuture<Frame> reply = new CompletableFuture<>();
        mPending.put(number, reply);
        try {
            header.put("req", number);
            if (!send(header, body)) throw new IOException("no host");
            Frame answer = reply.get(timeoutMs, TimeUnit.MILLISECONDS);
            String error = answer.header.optString("error", "");
            if (!error.isEmpty()) throw new IOException(error);
            return answer;
        } catch (JSONException e) {
            throw new IOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (ExecutionException e) {
            throw new IOException(e.getCause());
        } catch (TimeoutException e) {
            throw new IOException("the host did not answer");
        } finally {
            mPending.remove(number);
        }
    }

    private void listen() {
        while (true) {
            FileDescriptor server = null;
            try {
                server = Os.socket(OsConstants.AF_VSOCK,
                        OsConstants.SOCK_STREAM | OsConstants.SOCK_CLOEXEC, 0);
                Os.bind(server, new VmSocketAddress(PORT, OsConstants.VMADDR_CID_ANY));
                Os.listen(server, 1);
                Log.i(TAG, "listening on vsock port " + PORT);
                // The policy lets only a few system domains use vsock at all (no
                // application may), so whoever connects is the host or one of them.
                while (true) {
                    open(Os.accept(server, (InetSocketAddress) null));
                }
            } catch (ErrnoException | SocketException | RuntimeException e) {
                // No vsock device (a launcher without one), or it was reset.
                Log.w(TAG, "vsock listener stopped: " + e);
                closeQuietly(server);
                SystemClock.sleep(5000);
            }
        }
    }

    /** Runs `work` on the main thread once the user's credential-encrypted storage is unlocked. */
    private void whenUnlocked(Runnable work) {
        if (mContext.getSystemService(UserManager.class).isUserUnlocked()) {
            work.run();
            return;
        }
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                context.unregisterReceiver(this);
                work.run();
            }
        }, new IntentFilter(Intent.ACTION_USER_UNLOCKED), Context.RECEIVER_NOT_EXPORTED);
    }

    private static void runQuietly(String what, Runnable work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            Log.w(TAG, what + ": " + e);
        }
    }

    private void open(FileDescriptor fd) {
        Connection connection = new Connection(fd);
        Connection previous = mCurrent;
        mCurrent = connection;
        if (previous != null) previous.close();
        Log.i(TAG, "host connected");
        Thread reader = new Thread(() -> read(connection), "idroid-host-read");
        reader.setDaemon(true);
        reader.start();
    }

    private void read(Connection connection) {
        try {
            while (true) {
                Frame frame = Frame.read(connection.in);
                if (frame.type().endsWith(".reply")) {
                    CompletableFuture<Frame> waiting = mPending.get(frame.header.optInt("req", 0));
                    if (waiting != null) waiting.complete(frame);
                    continue;
                }
                // The synthesis thread waits for these; the main thread need not pass them on.
                if (frame.type().equals("speech.data") || frame.type().equals("speech.done")) {
                    HostSpeech.deliver(frame);
                    continue;
                }
                mMain.post(() -> dispatch(frame));
            }
        } catch (IOException e) {
            Log.i(TAG, "host disconnected: " + e.getMessage());
        } finally {
            drop(connection);
        }
    }

    private void drop(Connection connection) {
        if (mCurrent == connection) {
            mCurrent = null;
            mHostCapabilities = Collections.emptySet();
            mMain.post(ChooserActivity::hostLost);
            LocationBridge.get().hostLost();
            DrawingBridge.hostDisconnected();
            HostSpeech.hostLost();
            mMain.post(() -> LauncherRelay.hostChanged(mContext));
            IOException gone = new IOException("the host went away");
            for (CompletableFuture<Frame> waiting : mPending.values()) waiting.completeExceptionally(gone);
        }
        connection.close();
    }

    private void dispatch(Frame frame) {
        try {
            switch (frame.type()) {
                case "hello": {
                    JSONArray caps = new JSONArray();
                    for (String cap : CAPABILITIES) caps.put(cap);
                    send(Frame.header("hello").put("v", VERSION).put("caps", caps), null);
                    JSONArray hostCaps = frame.header.optJSONArray("caps");
                    Set<String> offered = new HashSet<>();
                    for (int i = 0; hostCaps != null && i < hostCaps.length(); i++) {
                        offered.add(hostCaps.optString(i));
                    }
                    mHostCapabilities = Collections.unmodifiableSet(offered);
                    // A new host knows nothing of the location the providers want.
                    if (offered.contains("location")) LocationBridge.get().requestChanged();
                    if (offered.contains("notifications") || offered.contains("nowplaying"))
                        runQuietly("notifications", () -> NotificationBridge.ensureAccess(mContext));
                    if (offered.contains("notifications")) NotificationBridge.hostConnected();
                    if (offered.contains("share.receive")) mShares.hostConnected();
                    if (offered.contains("webview")) WebViewRelay.hostConnected(this);
                    if (offered.contains("speech")) SpeechVoices.get(mContext).refresh();
                    if (offered.contains("screen")) runQuietly("screen",
                            () -> ScreenBridge.hostConnected(mContext));
                    LauncherRelay.hostChanged(mContext);
                    // The host connects early in the boot, before the user's storage
                    // (preferences, MediaProvider) is there.
                    whenUnlocked(() -> {
                        if (offered.contains("ime")) runQuietly("keyboard",
                                () -> HostKeyboard.selectOnce(mContext));
                        if (offered.contains("photos")) runQuietly("photos",
                                () -> PhotosProvider.libraryChanged(mContext));
                        if (offered.contains("nowplaying")) runQuietly("nowplaying",
                                () -> NowPlayingBridge.hostConnected(mContext));
                    });
                    break;
                }
                case "clipboard":
                    mClipboard.applyFromHost(frame);
                    break;
                case "clipboard.offer":
                    mClipboard.offerFromHost(frame);
                    break;
                case "share.data":
                    mShares.data(frame);
                    break;
                case "share.receive":
                    mShares.receive(frame);
                    break;
                case "notification.open":
                    NotificationBridge.open(frame.header.optString("key"));
                    break;
                case "notification.dismiss":
                    NotificationBridge.dismiss(frame.header.optString("key"));
                    break;
                case "location.fix":
                    LocationBridge.get().applyFix(frame.header);
                    break;
                case "network.state":
                    NetworkBridge.apply(mContext, frame.header);
                    break;
                case "config":
                    ConfigBridge.apply(mContext, frame.header);
                    break;
                case "share.pick":
                case "share.cancel":
                    ChooserActivity.deliver(frame);
                    break;
                case "photos.changed":
                    PhotosProvider.libraryChanged(mContext);
                    break;
                case "pip":
                    DrawingBridge.pictureInPicture(frame.header.optBoolean("active"));
                    break;
                case "nowplaying.command":
                    NowPlayingBridge.command(frame.header);
                    break;
                case "media.scan":
                    MediaBridge.scan(mContext, frame.header.optJSONArray("paths"));
                    break;
                case "open.result":
                    BrowserActivity.deliver(mContext, frame.header.optString("url", ""));
                    break;
                case "speech.changed":
                    SpeechVoices.get(mContext).refresh();
                    break;
                default:
                    if (frame.type().startsWith("ime.")) HostKeyboard.apply(frame);
                    else if (frame.type().startsWith("webview.")) WebViewRelay.deliver(this, frame);
                    else if (frame.type().startsWith("launcher.")) LauncherRelay.deliver(frame);
                    break;
            }
        } catch (JSONException | RuntimeException e) {
            Log.w(TAG, "could not handle " + frame.type() + ": " + e);
        }
    }

    private static void closeQuietly(FileDescriptor fd) {
        if (fd == null) return;
        try {
            Os.close(fd);
        } catch (ErrnoException ignored) {
            // Already closed.
        }
    }

    private static final class Connection {
        final FileDescriptor fd;
        final DataInputStream in;
        final OutputStream out;
        private final AtomicBoolean mClosed = new AtomicBoolean();

        Connection(FileDescriptor fd) {
            this.fd = fd;
            // The streams share the descriptor and are never closed
            // themselves: close() releases it once.
            in = new DataInputStream(new BufferedInputStream(new FileInputStream(fd), 64 * 1024));
            out = new BufferedOutputStream(new FileOutputStream(fd), 64 * 1024);
        }

        void close() {
            if (!mClosed.compareAndSet(false, true)) return;
            try {
                Os.shutdown(fd, OsConstants.SHUT_RDWR);
            } catch (ErrnoException ignored) {
                // Not connected any more.
            }
            closeQuietly(fd);
        }
    }
}
