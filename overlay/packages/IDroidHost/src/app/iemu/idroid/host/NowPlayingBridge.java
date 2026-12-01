// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;

/**
 * The media session the device's Now Playing and picture in picture show
 * ("nowplaying"): the first of Android's active sessions that plays, or else
 * the first that is paused. Its state, metadata and artwork go to the host
 * whenever they change, and the host's controls ("nowplaying.command") go to
 * its transport controls. Listing the sessions needs no permission of its
 * own: NotificationBridge is an enabled notification listener.
 */
final class NowPlayingBridge {
    private static final int ART_PIXELS = 512;
    /** How often, a second apart, a refused start is tried again. */
    private static final int START_RETRIES = 30;
    private static NowPlayingBridge sInstance;

    private final Context mContext;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ComponentName mListener;
    private MediaSessionManager mManager;
    /** Whether a host that shows Now Playing connected. */
    private boolean mWanted;
    private int mRetries;
    private final Runnable mStart = this::start;
    private MediaController mController;
    /** The id of the artwork the host has, 0 for none. */
    private int mArtSent;
    private final MediaSessionManager.OnActiveSessionsChangedListener mSessions = this::choose;
    private final MediaController.Callback mCallback = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            // A session that starts or stops playing may change which one is shown.
            choose(null);
        }

        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            send();
        }

        @Override
        public void onSessionDestroyed() {
            choose(null);
        }
    };

    private NowPlayingBridge(Context context) {
        mContext = context;
        mListener = new ComponentName(context, NotificationBridge.class);
    }

    /** A host that shows Now Playing connected: it hears the session from scratch. */
    static synchronized void hostConnected(Context context) {
        if (sInstance == null) sInstance = new NowPlayingBridge(context.getApplicationContext());
        NowPlayingBridge bridge = sInstance;
        bridge.mHandler.post(() -> {
            bridge.mWanted = true;
            bridge.mRetries = 0;
            bridge.start();
        });
    }

    /**
     * NotificationBridge became a connected listener: the sessions it lists
     * may have been refused until now, while it had no access.
     */
    static synchronized void listenerConnected() {
        NowPlayingBridge bridge = sInstance;
        if (bridge != null) bridge.mHandler.post(() -> {
            if (bridge.mWanted && bridge.mManager == null) bridge.start();
        });
    }

    /** A control the person used on the device. */
    static synchronized void command(JSONObject header) {
        NowPlayingBridge bridge = sInstance;
        if (bridge != null) bridge.mHandler.post(() -> bridge.perform(header));
    }

    private void start() {
        mHandler.removeCallbacks(mStart);
        mArtSent = 0;
        if (mManager == null) {
            try {
                MediaSessionManager manager = mContext.getSystemService(MediaSessionManager.class);
                manager.addOnActiveSessionsChangedListener(mSessions, mListener, mHandler);
                mManager = manager;
            } catch (SecurityException e) {
                // The session service refuses a listener without access, as
                // when the person turned it off; it is tried again a while,
                // and whenever the listener connects, as it does once it has
                // access again.
                if (mRetries++ < START_RETRIES) mHandler.postDelayed(mStart, 1000);
                else Log.w(HostLink.TAG, "nowplaying: " + e);
                return;
            } catch (RuntimeException e) {
                Log.w(HostLink.TAG, "nowplaying: " + e);
                return;
            }
        }
        choose(null);
    }

    /** Picks the session to show from `sessions`, or from the active ones when null. */
    private void choose(List<MediaController> sessions) {
        if (mManager == null) return;
        if (sessions == null) {
            try {
                sessions = mManager.getActiveSessions(mListener);
            } catch (RuntimeException e) {
                Log.w(HostLink.TAG, "nowplaying: " + e);
                return;
            }
        }
        MediaController chosen = null;
        for (MediaController session : sessions) {
            int state = stateOf(session);
            if (state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING) {
                chosen = session;
                break;
            }
            if (chosen == null && state == PlaybackState.STATE_PAUSED) chosen = session;
        }
        if (!same(chosen, mController)) {
            if (mController != null) mController.unregisterCallback(mCallback);
            mController = chosen;
            if (chosen != null) chosen.registerCallback(mCallback, mHandler);
        }
        send();
    }

    private static boolean same(MediaController a, MediaController b) {
        if (a == null || b == null) return a == b;
        return a.getSessionToken().equals(b.getSessionToken());
    }

    private static int stateOf(MediaController session) {
        PlaybackState state = session.getPlaybackState();
        return state == null ? PlaybackState.STATE_NONE : state.getState();
    }

    private void send() {
        HostLink link = HostLink.get(mContext);
        if (!link.offers("nowplaying")) return;
        try {
            JSONObject header = Frame.header("nowplaying");
            MediaController session = mController;
            PlaybackState state = session == null ? null : session.getPlaybackState();
            String name = state == null ? "none" : stateName(state.getState());
            if (name.equals("none")) {
                link.send(header.put("state", "none"), null);
                mArtSent = 0;
                return;
            }
            MediaMetadata metadata = session.getMetadata();
            long position = state.getPosition();
            if (state.getState() == PlaybackState.STATE_PLAYING && state.getLastPositionUpdateTime() > 0) {
                position += (long) ((SystemClock.elapsedRealtime() - state.getLastPositionUpdateTime())
                        * state.getPlaybackSpeed());
            }
            long duration = metadata == null ? 0 : metadata.getLong(MediaMetadata.METADATA_KEY_DURATION);
            if (duration > 0) position = Math.min(position, duration);
            header.put("state", name).put("package", session.getPackageName())
                    .put("app", NotificationBridge.label(mContext, session.getPackageName()))
                    .put("title", text(metadata, MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE))
                    .put("artist", text(metadata, MediaMetadata.METADATA_KEY_ARTIST,
                            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, MediaMetadata.METADATA_KEY_ALBUM_ARTIST))
                    .put("album", text(metadata, MediaMetadata.METADATA_KEY_ALBUM))
                    .put("duration", Math.max(0, duration)).put("position", Math.max(0, position))
                    .put("speed", (double) state.getPlaybackSpeed()).put("actions", actions(state.getActions()));
            byte[] art = artwork(metadata);
            int id = art == null ? 0 : Math.max(1, Arrays.hashCode(art) & 0x7fffffff);
            header.put("art", id);
            link.send(header, id != 0 && id != mArtSent ? art : null);
            mArtSent = id;
        } catch (JSONException | RuntimeException e) {
            Log.w(HostLink.TAG, "nowplaying: " + e);
        }
    }

    private static String stateName(int state) {
        switch (state) {
            case PlaybackState.STATE_PLAYING:
            case PlaybackState.STATE_FAST_FORWARDING:
            case PlaybackState.STATE_REWINDING:
                return "playing";
            case PlaybackState.STATE_PAUSED:
                return "paused";
            case PlaybackState.STATE_BUFFERING:
            case PlaybackState.STATE_CONNECTING:
                return "buffering";
            case PlaybackState.STATE_STOPPED:
                return "stopped";
            default:
                return "none";
        }
    }

    private static JSONArray actions(long actions) {
        JSONArray list = new JSONArray();
        if ((actions & PlaybackState.ACTION_PLAY) != 0) list.put("play");
        if ((actions & PlaybackState.ACTION_PAUSE) != 0) list.put("pause");
        if ((actions & PlaybackState.ACTION_PLAY_PAUSE) != 0) list.put("toggle");
        if ((actions & PlaybackState.ACTION_SEEK_TO) != 0) list.put("seek");
        if ((actions & PlaybackState.ACTION_SKIP_TO_NEXT) != 0) list.put("next");
        if ((actions & PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0) list.put("previous");
        if ((actions & PlaybackState.ACTION_STOP) != 0) list.put("stop");
        return list;
    }

    private static String text(MediaMetadata metadata, String... keys) {
        if (metadata == null) return "";
        for (String key : keys) {
            CharSequence value = metadata.getText(key);
            if (value != null && value.length() > 0) return value.toString();
        }
        return "";
    }

    /** The session's artwork as PNG, at most ART_PIXELS on its longer side; null for none. */
    private static byte[] artwork(MediaMetadata metadata) {
        if (metadata == null) return null;
        Bitmap bitmap = null;
        for (String key : new String[] {MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_ALBUM_ART,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON}) {
            bitmap = metadata.getBitmap(key);
            if (bitmap != null) break;
        }
        if (bitmap == null || bitmap.getWidth() <= 0 || bitmap.getHeight() <= 0) return null;
        int longer = Math.max(bitmap.getWidth(), bitmap.getHeight());
        if (longer > ART_PIXELS) {
            float scale = (float) ART_PIXELS / longer;
            bitmap = Bitmap.createScaledBitmap(bitmap, Math.max(1, Math.round(bitmap.getWidth() * scale)),
                    Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, png);
        return png.toByteArray();
    }

    private void perform(JSONObject header) {
        MediaController session = mController;
        if (session == null) return;
        MediaController.TransportControls controls = session.getTransportControls();
        switch (header.optString("action")) {
            case "play":
                controls.play();
                break;
            case "pause":
                controls.pause();
                break;
            case "toggle":
                if (stateOf(session) == PlaybackState.STATE_PLAYING) controls.pause();
                else controls.play();
                break;
            case "next":
                controls.skipToNext();
                break;
            case "previous":
                controls.skipToPrevious();
                break;
            case "stop":
                controls.stop();
                break;
            case "seek":
                controls.seekTo(Math.max(0, header.optLong("position")));
                break;
            default:
                break;
        }
    }
}
