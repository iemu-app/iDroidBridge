// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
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
 * The way between iDroid's home screen (app.iemu.idroid.launcher), which
 * cannot reach the host, and the device's native launcher (host services
 * capability `launcher`). The home screen binds this service, which the
 * signature permission app.iemu.idroid.host.permission.LAUNCHER guards, and
 * registers a Messenger while it is Android's running HOME; the `launcher.*`
 * messages it sends go to the host, and the host's reach it, with the host's
 * state and the notification badge counts, on its main thread. Everything
 * here runs on the main thread.
 */
public final class LauncherRelay extends Service {
    static final String CAPABILITY = "launcher";
    static final String LAUNCHER_PACKAGE = "app.iemu.idroid.launcher";

    // Message.what, both ways (app.iemu.idroid.launcher.HostRelay mirrors them).
    /** Home screen → relay: replyTo is the home screen's Messenger. */
    static final int REGISTER = 1;
    /** Home screen → relay: "header" (a launcher.* header as JSON) and "body" go to the host. */
    static final int SEND = 2;
    /** Relay → home screen: "connected", and "launcher" when the host offers the capability. */
    static final int HOST = 3;
    /** Relay → home screen: the host's "header" (as JSON) and "body". */
    static final int RECEIVE = 4;
    /** Relay → home screen: "badges", the badge counts as JSON (NotificationBridge.badges). */
    static final int BADGES = 5;
    /** Home screen → relay: it stops; replyTo names it. */
    static final int UNREGISTER = 6;

    /**
     * The largest body the relay passes to the home screen: a Messenger's
     * oneway transaction waits in the receiver's binder buffer, half of 1 MiB.
     */
    static final int MAX_BODY = 256 * 1024;
    private static final long BADGE_DELAY_MS = 500;

    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static Context sContext;
    /** The registered home screen, null without one. */
    private static Messenger sClient;
    private static int sClientUid = -1;
    private static IBinder.DeathRecipient sDeath;
    /** The last launcher.home the home screen sent, so that its process's death can say Home went. */
    private static JSONObject sLastHome;
    /** The badge counts last given to the home screen. */
    private static String sLastBadges;
    private static final Runnable sBadges = LauncherRelay::sendBadges;

    private final Messenger mMessenger = new Messenger(new Handler(Looper.getMainLooper(), LauncherRelay::handle));

    @Override
    public void onCreate() {
        super.onCreate();
        sContext = getApplicationContext();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mMessenger.getBinder();
    }

    private static boolean handle(Message message) {
        try {
            switch (message.what) {
                case REGISTER:
                    register(message.replyTo, message.sendingUid);
                    break;
                case UNREGISTER:
                    if (sClient != null && message.replyTo != null
                            && message.replyTo.getBinder() == sClient.getBinder()) {
                        forget(false);
                    }
                    break;
                case SEND:
                    if (sClient != null && message.sendingUid == sClientUid) send(message.getData());
                    break;
                default:
                    break;
            }
        } catch (RuntimeException e) {
            Log.w(HostLink.TAG, "launcher: message " + message.what + ": " + e);
        }
        return true;
    }

    private static void register(Messenger client, int uid) {
        if (client == null) return;
        forget(false);
        IBinder.DeathRecipient death = () -> sMain.post(() -> {
            if (sClient == client) forget(true);
        });
        try {
            client.getBinder().linkToDeath(death, 0);
        } catch (RemoteException e) {
            return;
        }
        sClient = client;
        sClientUid = uid;
        sDeath = death;
        sLastBadges = null;
        tell();
        badgesChanged();
        Log.i(HostLink.TAG, "launcher: the home screen registered");
    }

    /** The home screen left: it stopped (it is no HOME any more), or its process died. */
    private static void forget(boolean died) {
        if (sClient == null) return;
        sClient.getBinder().unlinkToDeath(sDeath, 0);
        sClient = null;
        sClientUid = -1;
        sDeath = null;
        sMain.removeCallbacks(sBadges);
        JSONObject home = sLastHome;
        sLastHome = null;
        if (died && home != null && home.optBoolean("visible") && sContext != null) {
            // Its window went with it.
            try {
                HostLink link = HostLink.get(sContext);
                if (link.offers(CAPABILITY)) link.send(new JSONObject(home.toString()).put("visible", false), null);
            } catch (JSONException e) {
                Log.w(HostLink.TAG, "launcher: " + e);
            }
        }
    }

    private static void send(Bundle data) {
        try {
            JSONObject header = new JSONObject(data.getString("header", "{}"));
            String type = header.optString("t", "");
            if (!type.startsWith("launcher.")) return;
            if (type.equals("launcher.home")) sLastHome = header;
            HostLink link = HostLink.get(sContext);
            if (link.offers(CAPABILITY)) link.send(header, data.getByteArray("body"));
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "launcher: a message that is not JSON: " + e);
        }
    }

    /**
     * The host connected or went away. A registered home screen hears it and
     * tells a host that offers `launcher` its state; without one, the relay
     * says whether HOME is iDroid's home screen.
     */
    static void hostChanged(Context context) {
        HostLink link = HostLink.get(context);
        if (sClient != null) {
            tell();
            return;
        }
        if (!link.offers(CAPABILITY)) return;
        try {
            link.send(Frame.header("launcher.role").put("home", homeIsLauncher(context)), null);
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "launcher.role: " + e);
        }
    }

    /** Whether Android's HOME is iDroid's home screen (the ROLE_HOME holder's activity). */
    private static boolean homeIsLauncher(Context context) {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo info = context.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
        return info != null && info.activityInfo != null && LAUNCHER_PACKAGE.equals(info.activityInfo.packageName);
    }

    private static void tell() {
        if (sClient == null || sContext == null) return;
        HostLink link = HostLink.get(sContext);
        Message message = Message.obtain(null, HOST);
        Bundle data = new Bundle();
        data.putBoolean("connected", link.connected());
        data.putBoolean("launcher", link.offers(CAPABILITY));
        message.setData(data);
        post(message);
    }

    /** A host's launcher.* message, for the home screen; dropped without one. */
    static void deliver(Frame frame) {
        if (sClient == null) {
            Log.i(HostLink.TAG, frame.type() + ": no home screen is registered");
            return;
        }
        if (frame.body.length > MAX_BODY) {
            Log.w(HostLink.TAG, frame.type() + ": the body is larger than " + MAX_BODY + " bytes");
            return;
        }
        Message message = Message.obtain(null, RECEIVE);
        Bundle data = new Bundle();
        data.putString("header", frame.header.toString());
        if (frame.body.length > 0) data.putByteArray("body", frame.body);
        message.setData(data);
        post(message);
    }

    /** Android's notifications changed: the home screen's badges follow, at most twice a second. */
    static void badgesChanged() {
        if (sClient == null) return;
        sMain.removeCallbacks(sBadges);
        sMain.postDelayed(sBadges, BADGE_DELAY_MS);
    }

    private static void sendBadges() {
        if (sClient == null) return;
        String badges = NotificationBridge.badges().toString();
        if (badges.equals(sLastBadges)) return;
        sLastBadges = badges;
        Message message = Message.obtain(null, BADGES);
        Bundle data = new Bundle();
        data.putString("badges", badges);
        message.setData(data);
        post(message);
    }

    private static void post(Message message) {
        Messenger client = sClient;
        if (client == null) return;
        try {
            client.send(message);
        } catch (RemoteException e) {
            Log.w(HostLink.TAG, "launcher: the home screen is gone: " + e);
            forget(true);
        }
    }
}
