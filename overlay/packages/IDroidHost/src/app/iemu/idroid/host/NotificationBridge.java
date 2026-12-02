// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.ActivityOptions;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

/**
 * Android's notifications as the device's: each one an application posts
 * goes to the host (`notification.post`) and leaves it when Android removes
 * it; the person opening one on the device opens it here, and clearing it
 * there clears it here. Ongoing and foreground-service notifications and
 * group summaries stay Android's own. The framework grants this listener
 * access as it first sets notifications up (config_defaultListenerAccessPackages);
 * data older than the listener has none, so it grants itself as the host
 * connects. The framework binds it only when this process asks: binding it
 * itself, as the system server starts its services, would start this
 * persistent process before storage can say how to mount its storage, and
 * the start would fail. It also counts the badges of iDroid's home screen
 * (LauncherRelay) while one is registered.
 */
public final class NotificationBridge extends NotificationListenerService {
    private static final int ICON_PIXELS = 96;
    private static volatile NotificationBridge sConnected;

    @Override
    public void onListenerConnected() {
        sConnected = this;
        repost();
        NowPlayingBridge.listenerConnected();
        LauncherRelay.badgesChanged();
    }

    @Override
    public void onListenerDisconnected() {
        sConnected = null;
    }

    /**
     * Grants this listener its access where the framework's default did not.
     * It is no choice of the person's, so the framework keeps one the person
     * made: access they turned off stays off.
     */
    static void ensureAccess(Context context) {
        ComponentName listener = new ComponentName(context, NotificationBridge.class);
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (!manager.isNotificationListenerAccessGranted(listener)) {
            manager.setNotificationListenerAccessGranted(listener, true, false);
            Log.i(HostLink.TAG, "notifications: listener access granted");
        }
        requestBind(context);
    }

    /**
     * Asks the framework to bind this listener (the manifest turns its own
     * binding off). It binds one with access and does nothing for one it has
     * bound already.
     */
    static void requestBind(Context context) {
        try {
            requestRebind(new ComponentName(context, NotificationBridge.class));
        } catch (RuntimeException e) {
            Log.w(HostLink.TAG, "notifications: " + e);
        }
    }

    /** The host connected: it hears every notification Android shows. */
    static void hostConnected() {
        NotificationBridge bridge = sConnected;
        if (bridge != null) bridge.repost();
    }

    private void repost() {
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active != null) for (StatusBarNotification sbn : active) onNotificationPosted(sbn);
        } catch (RuntimeException e) {
            Log.w(HostLink.TAG, "notifications: " + e);
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        LauncherRelay.badgesChanged();
        Notification notification = sbn.getNotification();
        if (getPackageName().equals(sbn.getPackageName()) || sbn.isOngoing()
                || (notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0
                || (notification.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0) {
            return;
        }
        Bundle extras = notification.extras;
        CharSequence title = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        if (text == null) text = extras.getCharSequence(Notification.EXTRA_TEXT);
        if (title == null && text == null) return;
        try {
            JSONObject header = Frame.header("notification.post").put("key", sbn.getKey())
                    .put("package", sbn.getPackageName()).put("app", label(this, sbn.getPackageName()))
                    .put("title", title == null ? "" : title.toString())
                    .put("text", text == null ? "" : text.toString())
                    .put("when", notification.when);
            HostLink.get(this).send(header, icon(sbn.getPackageName()));
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "notification.post: " + e);
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        LauncherRelay.badgesChanged();
        try {
            HostLink.get(this).send(Frame.header("notification.remove").put("key", sbn.getKey()), null);
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "notification.remove: " + e);
        }
    }

    /** The person opened a notification on the device: what tapping it here does. */
    static void open(String key) {
        NotificationBridge bridge = sConnected;
        if (bridge == null) return;
        try {
            StatusBarNotification[] found = bridge.getActiveNotifications(new String[] {key});
            if (found == null || found.length == 0) return;
            Notification notification = found[0].getNotification();
            PendingIntent intent = notification.contentIntent;
            if (intent != null) {
                ActivityOptions options = ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
                intent.send(bridge, 0, null, null, null, null, options.toBundle());
            }
            if ((notification.flags & Notification.FLAG_AUTO_CANCEL) != 0) bridge.cancelNotification(key);
        } catch (PendingIntent.CanceledException | RuntimeException e) {
            Log.w(HostLink.TAG, "notification.open: " + e);
        }
    }

    /** The person cleared a notification on the device. */
    static void dismiss(String key) {
        NotificationBridge bridge = sConnected;
        if (bridge == null) return;
        try {
            bridge.cancelNotification(key);
        } catch (RuntimeException e) {
            Log.w(HostLink.TAG, "notification.dismiss: " + e);
        }
    }

    /**
     * The badge counts of the home screen's icons, by user and package
     * ({"0": {"package": count}}), as Launcher3 counts them: every
     * notification whose channel shows badges and that has a title or text,
     * group summaries and the default channel's ongoing ones left out, each
     * counting its number, or one.
     */
    static JSONObject badges() {
        JSONObject counts = new JSONObject();
        NotificationBridge bridge = sConnected;
        if (bridge == null) return counts;
        try {
            StatusBarNotification[] active = bridge.getActiveNotifications();
            RankingMap rankings = bridge.getCurrentRanking();
            Ranking ranking = new Ranking();
            for (StatusBarNotification sbn : active == null ? new StatusBarNotification[0] : active) {
                Notification notification = sbn.getNotification();
                if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) continue;
                if (rankings != null && rankings.getRanking(sbn.getKey(), ranking) && !ranking.canShowBadge()) continue;
                if ((notification.flags & Notification.FLAG_ONGOING_EVENT) != 0
                        && NotificationChannel.DEFAULT_CHANNEL_ID.equals(notification.getChannelId())) continue;
                Bundle extras = notification.extras;
                if (TextUtils.isEmpty(extras.getCharSequence(Notification.EXTRA_TITLE))
                        && TextUtils.isEmpty(extras.getCharSequence(Notification.EXTRA_TEXT))) continue;
                String user = Integer.toString(sbn.getUser().getIdentifier());
                JSONObject packages = counts.optJSONObject(user);
                if (packages == null) {
                    packages = new JSONObject();
                    counts.put(user, packages);
                }
                packages.put(sbn.getPackageName(),
                        packages.optInt(sbn.getPackageName()) + Math.max(1, notification.number));
            }
        } catch (JSONException | RuntimeException e) {
            Log.w(HostLink.TAG, "badges: " + e);
        }
        return counts;
    }

    /** The application's label, or its package name when it has none. */
    static String label(Context context, String packageName) {
        PackageManager manager = context.getPackageManager();
        try {
            ApplicationInfo info = manager.getApplicationInfo(packageName, 0);
            return manager.getApplicationLabel(info).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return packageName;
        }
    }

    /** The application's icon as a PNG, for the device's notification. */
    private byte[] icon(String packageName) {
        try {
            Drawable drawable = getPackageManager().getApplicationIcon(packageName);
            Bitmap bitmap = Bitmap.createBitmap(ICON_PIXELS, ICON_PIXELS, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            drawable.setBounds(0, 0, ICON_PIXELS, ICON_PIXELS);
            drawable.draw(canvas);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            return out.toByteArray();
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return null;
        }
    }
}
