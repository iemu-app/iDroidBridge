// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * The home screen's way to the host: an application cannot reach it, so the
 * host services application (app.iemu.idroid.host) relays `launcher.*`
 * messages both ways (its LauncherRelay, which a signature permission
 * guards). The listener hears the host's messages, its state and the badge
 * counts on the main thread; send may be called on any thread.
 */
final class HostRelay {
    private static final ComponentName SERVICE =
            new ComponentName("app.iemu.idroid.host", "app.iemu.idroid.host.LauncherRelay");

    // Message.what, both ways (app.iemu.idroid.host.LauncherRelay).
    private static final int REGISTER = 1;
    private static final int SEND = 2;
    private static final int HOST = 3;
    private static final int RECEIVE = 4;
    private static final int BADGES = 5;
    private static final int UNREGISTER = 6;

    interface Listener {
        /** Whether a host is connected, and whether it shows the native launcher. */
        void hostChanged(boolean connected, boolean nativeLauncher);

        /** A host's launcher.* message. */
        void received(JSONObject header, byte[] body);

        /** The notification badge counts, by user and package ({"0": {"package": count}}). */
        void badges(JSONObject counts);
    }

    private final Context mContext;
    private final Listener mListener;
    private final Messenger mReplies = new Messenger(new Handler(Looper.getMainLooper(), this::handle));
    private volatile Messenger mRelay;
    /** The connected host offers `launcher`: messages go to it. */
    private volatile boolean mNativeLauncher;
    private boolean mBound;

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            Messenger relay = new Messenger(binder);
            Message register = Message.obtain(null, REGISTER);
            register.replyTo = mReplies;
            try {
                relay.send(register);
                mRelay = relay;
            } catch (RemoteException e) {
                Log.w(NativeHome.TAG, "relay: " + e);
            }
        }

        /** The host services process died; it is persistent, and the binding comes back with it. */
        @Override
        public void onServiceDisconnected(ComponentName name) {
            mRelay = null;
            mNativeLauncher = false;
            mListener.hostChanged(false, false);
        }

        @Override
        public void onBindingDied(ComponentName name) {
            unbind();
            bind();
        }
    };

    HostRelay(Context context, Listener listener) {
        mContext = context;
        mListener = listener;
    }

    void bind() {
        if (mBound) return;
        try {
            mBound = mContext.bindService(new Intent().setComponent(SERVICE), mConnection, Context.BIND_AUTO_CREATE);
        } catch (SecurityException e) {
            Log.w(NativeHome.TAG, "relay: " + e);
        }
        if (!mBound) Log.w(NativeHome.TAG, "relay: cannot bind " + SERVICE.flattenToShortString());
    }

    void unbind() {
        if (!mBound) return;
        Messenger relay = mRelay;
        if (relay != null) {
            Message unregister = Message.obtain(null, UNREGISTER);
            unregister.replyTo = mReplies;
            try {
                relay.send(unregister);
            } catch (RemoteException ignored) {
                // The relay is gone already.
            }
        }
        mContext.unbindService(mConnection);
        mBound = false;
        mRelay = null;
        mNativeLauncher = false;
    }

    /** Sends a launcher.* message; false when no host that shows the native launcher is connected. */
    boolean send(JSONObject header, byte[] body) {
        Messenger relay = mRelay;
        if (relay == null || !mNativeLauncher) return false;
        Message message = Message.obtain(null, SEND);
        Bundle data = new Bundle();
        data.putString("header", header.toString());
        if (body != null) data.putByteArray("body", body);
        message.setData(data);
        try {
            relay.send(message);
            return true;
        } catch (RemoteException e) {
            Log.w(NativeHome.TAG, "relay: " + e);
            return false;
        }
    }

    /** A message from the relay; one the home screen cannot follow is logged, never fatal. */
    private boolean handle(Message message) {
        Bundle data = message.getData();
        try {
            switch (message.what) {
                case HOST:
                    mNativeLauncher = data.getBoolean("connected") && data.getBoolean("launcher");
                    mListener.hostChanged(data.getBoolean("connected"), data.getBoolean("launcher"));
                    break;
                case RECEIVE:
                    mListener.received(new JSONObject(data.getString("header", "{}")), data.getByteArray("body"));
                    break;
                case BADGES:
                    mListener.badges(new JSONObject(data.getString("badges", "{}")));
                    break;
                default:
                    break;
            }
        } catch (JSONException | RuntimeException e) {
            Log.w(NativeHome.TAG, "relay: message " + message.what + ": " + e);
        }
        return true;
    }
}
