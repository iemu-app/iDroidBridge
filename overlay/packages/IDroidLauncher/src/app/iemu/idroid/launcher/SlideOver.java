// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.app.ActivityManager;
import android.app.WindowConfiguration;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.RemoteException;
import android.os.UserHandle;
import android.util.Log;
import android.view.Display;
import android.view.View;

import com.android.wm.shell.bubbles.IBubbles;
import com.android.wm.shell.bubbles.IBubblesListener;
import com.android.wm.shell.shared.bubbles.BubbleBarLocation;
import com.android.wm.shell.shared.bubbles.BubbleBarUpdate;
import com.android.wm.shell.shared.bubbles.BubbleInfo;
import com.android.wm.shell.shared.bubbles.RemovedBubble;
import com.android.wm.shell.shared.bubbles.logging.EntryPoint;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Slide Over (host services capability `launcher.slideover`): while the host
 * asks for it in tablet mode (`launcher.slideover`), the home screen is WM
 * Shell's bubble bar, as Launcher3's taskbar is, and the host draws its
 * handle. SystemUI hands WM Shell's bubbles to the recents component
 * (Shell); the listener hears every change of the bubbles, and Shell shows
 * the selected bubble as a panel at the bar's side of the screen, above the
 * room the host keeps under it for the handle (HANDLE_DP over the navigation
 * bar). Shell leaves showing that panel to its bubble bar: each expansion it
 * reports is answered with showExpandedView. The host hears the bubbles in
 * the bar's order, the one selected, whether the panel shows, its side and
 * its frame (`launcher.bubbles`), and its requests act on the bubbles listed
 * (`launcher.bubble`). Without the host's ask, and once it goes, Shell's own
 * floating bubbles show them. Everything runs on the handler's thread, but
 * the reading of the listener's parcel.
 */
final class SlideOver implements Shell.Listener {
    /** The room under the panel the host keeps for the handle, above the navigation bar, in dp. */
    static final int HANDLE_DP = 12;
    /** WM Shell keeps a handful of bubbles; the host hears at most this many. */
    static final int MAX_BUBBLES = 16;
    private static final int MAX_LABEL = 256;
    private static final int MAX_TASKS = 64;
    /** WM Shell lays the panel out after it shows or moves: its frame is read again a moment later. */
    private static final long[] SETTLE_MS = {150, 500, 1200};
    /** Shell lays its window out for a new screen on its own time: the bar's place is told again then. */
    private static final long SCREEN_SETTLE_MS = 500;

    interface Sink {
        /** Sends the message; false when no host takes it. */
        boolean send(JSONObject header);
    }

    /** A bubble of the bar, as the host hears it. */
    private static final class Bubble {
        final String key;
        final String packageName;
        final int user;
        final String label;
        /** An app's own bubble, not a conversation's. */
        final boolean app;

        Bubble(BubbleInfo info) {
            key = info.getKey();
            packageName = info.getPackageName() != null ? info.getPackageName() : "";
            user = info.getUserId();
            String name = info.isApp() || info.getTitle() == null ? info.getAppName() : info.getTitle();
            if (name == null || name.isEmpty()) name = packageName;
            label = name.length() > MAX_LABEL ? name.substring(0, MAX_LABEL) : name;
            app = info.isApp();
        }
    }

    private final Context mContext;
    private final Handler mHandler;
    private final Sink mSink;
    private final Runnable mMeasure = this::measure;
    private final Runnable mPlaceAgain = () -> place(true);
    /** The host asks for Slide Over, in tablet mode. */
    private boolean mWanted;
    /** The navigation bar's height at the bottom of the screen, in pixels; 0 while it does not show. */
    private int mNavigation;
    /** The bubbles the listener and the bubble bar are registered with; null while none is. */
    private IBubbles mBubbles;
    /** The bar's bubbles by key, in its order (the most recently used first). */
    private final LinkedHashMap<String, Bubble> mOrder = new LinkedHashMap<>();
    /** Bubbles Shell hides from the bar for now. */
    private final Set<String> mSuppressed = new HashSet<>();
    private String mSelected;
    private boolean mExpanded;
    private boolean mLeft;
    /** The root task of the app bubbles' tasks; INVALID_TASK_ID where Shell made none. */
    private int mRootTaskId = BubbleBarUpdate.INVALID_TASK_ID;
    /** The frame of the selected bubble's task while the panel shows, in pixels; null while unknown. */
    private Rect mPanel;
    private String mLastSent;
    /** Where Shell was last told its bar begins, and the screen it was told for. */
    private int mPlacedBottom = -1;
    private String mPlacedScreen;

    private final IBubblesListener.Stub mListener = new IBubblesListener.Stub() {
        @Override
        public void onBubbleStateChange(Bundle update) {
            BubbleBarUpdate parsed;
            try {
                update.setClassLoader(BubbleBarUpdate.class.getClassLoader());
                parsed = update.getParcelable(BubbleBarUpdate.BUNDLE_KEY, BubbleBarUpdate.class);
            } catch (RuntimeException e) {
                Log.w(NativeHome.TAG, "slide over: an update that cannot be read: " + e);
                return;
            }
            if (parsed != null) mHandler.post(() -> apply(parsed));
        }
    };

    SlideOver(Context context, Handler handler, Sink sink) {
        mContext = context;
        mHandler = handler;
        mSink = sink;
        mLeft = BubbleBarLocation.DEFAULT.isOnLeft(rtl());
    }

    void start() {
        Shell.addListener(this);
    }

    /** The home screen stops: Shell's own bubbles show them again. */
    void stop() {
        Shell.removeListener(this);
        mHandler.post(() -> {
            mWanted = false;
            refresh();
        });
    }

    /**
     * Whether the home screen is the bubble bar (the host asks in tablet
     * mode), and the navigation bar's height then.
     */
    void setWanted(boolean wanted, int navigation) {
        mHandler.post(() -> {
            mWanted = wanted;
            mNavigation = navigation;
            refresh();
        });
    }

    /** The navigation bar or the screen changed: Shell lays the panel out above the bar again. */
    void navigationChanged(int navigation) {
        mHandler.post(() -> {
            mNavigation = navigation;
            if (mBubbles == null) return;
            String screen = mPlacedScreen;
            if (!place(false)) return;
            if (!Objects.equals(screen, mPlacedScreen)) {
                mHandler.removeCallbacks(mPlaceAgain);
                mHandler.postDelayed(mPlaceAgain, SCREEN_SETTLE_MS);
            }
            measureSoon();
        });
    }

    /**
     * Tells Shell where its bar would begin: the panel stands above. Shell
     * holds the panel's frame after it lays its window out anew (a new
     * screen, its first bubble) until the bar says where it is, even
     * unchanged; otherwise only a change is told (`force` false). True
     * when it told.
     */
    private boolean place(boolean force) {
        IBubbles bubbles = mBubbles;
        if (bubbles == null) return false;
        int bottom = bottom();
        Configuration configuration = mContext.getResources().getConfiguration();
        String screen = configuration.screenWidthDp + "x" + configuration.screenHeightDp + "@"
                + configuration.densityDpi;
        if (!force && bottom == mPlacedBottom && screen.equals(mPlacedScreen)) return false;
        try {
            bubbles.updateBubbleBarTopToScreenBottom(bottom);
            mPlacedBottom = bottom;
            mPlacedScreen = screen;
            return true;
        } catch (RemoteException | RuntimeException e) {
            Shell.failed("updateBubbleBarTopToScreenBottom", e);
            return false;
        }
    }

    /** SystemUI handed new interfaces: the bubble bar is the new Shell's. */
    @Override
    public void shellChanged() {
        mHandler.post(this::refresh);
    }

    /** The bubble bar is registered with the bubbles it should be: the latest Shell's while wanted, none otherwise. */
    private void refresh() {
        IBubbles wanted = mWanted ? Shell.bubbles() : null;
        if (wanted == mBubbles) return;
        deactivate();
        if (wanted != null) activate(wanted);
    }

    private void activate(IBubbles bubbles) {
        try {
            // Shell sends the whole state once both are there.
            bubbles.registerBubbleListener(mListener);
            bubbles.setHasBubbleBar(true);
            mBubbles = bubbles;
            place(true);
            Log.i(NativeHome.TAG, "slide over: the home screen is the bubble bar");
        } catch (RemoteException | RuntimeException e) {
            Shell.failed("setHasBubbleBar", e);
        }
    }

    private void deactivate() {
        IBubbles bubbles = mBubbles;
        mBubbles = null;
        mHandler.removeCallbacks(mMeasure);
        mHandler.removeCallbacks(mPlaceAgain);
        mPlacedBottom = -1;
        mPlacedScreen = null;
        mOrder.clear();
        mSuppressed.clear();
        mSelected = null;
        mExpanded = false;
        mPanel = null;
        mRootTaskId = BubbleBarUpdate.INVALID_TASK_ID;
        if (bubbles == null) return;
        Log.i(NativeHome.TAG, "slide over: Shell's own bubbles show them");
        try {
            bubbles.setHasBubbleBar(false);
            bubbles.unregisterBubbleListener(mListener);
        } catch (RemoteException | RuntimeException e) {
            // A Shell that went away took its bubble bar along.
            Shell.failed("setHasBubbleBar", e);
        }
        send();
    }

    /** What changed of Shell's bubbles; an expansion is the bubble bar's to show. */
    private void apply(BubbleBarUpdate update) {
        IBubbles bubbles = mBubbles;
        if (bubbles == null) return;
        if (update.initialState) {
            mOrder.clear();
            mSuppressed.clear();
            mSelected = null;
        }
        if (update.bubbleRootTaskId != BubbleBarUpdate.INVALID_TASK_ID) mRootTaskId = update.bubbleRootTaskId;
        for (RemovedBubble removed : update.removedBubbles) {
            mOrder.remove(removed.key);
            mSuppressed.remove(removed.key);
        }
        for (BubbleInfo info : update.currentBubbleList) put(info, false);
        // A new bubble is the most recent.
        if (update.addedBubble != null) put(update.addedBubble, true);
        if (update.updatedBubble != null) put(update.updatedBubble, false);
        if (!update.bubbleKeysInOrder.isEmpty()) reorder(update.bubbleKeysInOrder);
        if (update.suppressedBubbleKey != null) mSuppressed.add(update.suppressedBubbleKey);
        if (update.unsupressedBubbleKey != null) mSuppressed.remove(update.unsupressedBubbleKey);
        if (update.selectedBubbleKey != null) mSelected = update.selectedBubbleKey;
        if (update.initialState || update.expandedChanged) mExpanded = update.expanded;
        if (update.bubbleBarLocation != null) mLeft = update.bubbleBarLocation.isOnLeft(rtl());
        if (mOrder.isEmpty()) {
            mSelected = null;
            mExpanded = false;
        }
        if (!mExpanded) mPanel = null;
        boolean expanding = (update.initialState || update.expandedChanged) && update.expanded;
        // Shell lays its window out anew for its first bubble, and an
        // expansion waits for the bar.
        place(update.initialState || update.addedBubble != null || expanding);
        try {
            if (expanding) bubbles.showExpandedView();
        } catch (RemoteException | RuntimeException e) {
            Shell.failed("showExpandedView", e);
        }
        send();
        measureSoon();
    }

    private void put(BubbleInfo info, boolean first) {
        if (info.getKey() == null) return;
        Bubble bubble = new Bubble(info);
        if (!first && mOrder.containsKey(bubble.key)) {
            mOrder.put(bubble.key, bubble);
            return;
        }
        mOrder.remove(bubble.key);
        if (!first) {
            mOrder.put(bubble.key, bubble);
            return;
        }
        List<Bubble> rest = new ArrayList<>(mOrder.values());
        mOrder.clear();
        mOrder.put(bubble.key, bubble);
        for (Bubble other : rest) mOrder.put(other.key, other);
    }

    /** Shell's new order; a bubble it leaves out keeps its place after the ones it names. */
    private void reorder(List<String> keys) {
        LinkedHashMap<String, Bubble> ordered = new LinkedHashMap<>();
        for (String key : keys) {
            Bubble bubble = mOrder.get(key);
            if (bubble != null) ordered.put(key, bubble);
        }
        for (Bubble bubble : mOrder.values()) ordered.putIfAbsent(bubble.key, bubble);
        mOrder.clear();
        mOrder.putAll(ordered);
    }

    // ---- The host's requests (`launcher.bubble`) ----

    /**
     * Shows bubble `key` (show), puts the panel away (collapse), lifts it to
     * move it (drag) and puts it down at a side (drop), closes a bubble
     * (dismiss) or opens its app full screen (fullscreen): only for a bubble
     * the host heard of, while the home screen is the bubble bar.
     */
    void command(String action, String key, String side) {
        mHandler.post(() -> {
            IBubbles bubbles = mBubbles;
            if (bubbles == null) {
                Log.w(NativeHome.TAG, "launcher.bubble " + action + ": the home screen is no bubble bar");
                return;
            }
            boolean listed = key != null && mOrder.containsKey(key) && !mSuppressed.contains(key);
            try {
                switch (action) {
                    case "show":
                        if (!listed) break;
                        mPlacedBottom = bottom();
                        bubbles.showBubble(key, mPlacedBottom);
                        // Shell tells its bar nothing of an expansion the bar asked for.
                        mSelected = key;
                        mExpanded = true;
                        mPanel = null;
                        send();
                        measureSoon();
                        break;
                    case "collapse":
                        bubbles.collapseBubbles();
                        break;
                    case "drag":
                        if (listed) bubbles.startBubbleDrag(key);
                        break;
                    case "drop":
                        BubbleBarLocation location = location(side);
                        if (location == null) break;
                        // Shell takes the side without telling its bar.
                        mLeft = location == BubbleBarLocation.LEFT;
                        mPanel = null;
                        mPlacedBottom = bottom();
                        bubbles.stopBubbleDrag(location, mPlacedBottom);
                        send();
                        measureSoon();
                        break;
                    case "dismiss":
                        if (listed) bubbles.dragBubbleToDismiss(key, System.currentTimeMillis());
                        break;
                    case "fullscreen":
                        if (!listed) break;
                        // As a bubble dragged off Launcher3's bar onto the screen.
                        bubbles.startBubbleDrag(key);
                        bubbles.moveDraggedBubbleToFullscreen(key, center());
                        break;
                    default:
                        Log.w(NativeHome.TAG, "launcher.bubble: no action " + action);
                        return;
                }
                if (!listed && !action.equals("collapse") && !action.equals("drop")) {
                    Log.w(NativeHome.TAG, "launcher.bubble " + action + ": " + key + " is not one of the bubbles");
                }
            } catch (RemoteException | RuntimeException e) {
                Shell.failed("bubbles " + action, e);
            }
        });
    }

    /**
     * Opens a launcher activity in Slide Over: Shell's app bubble of its
     * package, made or brought back, shown at `side` ("left", "right") or
     * the bar's.
     */
    void open(ComponentName component, UserHandle user, String side) {
        mHandler.post(() -> {
            IBubbles bubbles = mBubbles;
            if (bubbles == null) {
                Log.w(NativeHome.TAG, "launcher.bubble open: the home screen is no bubble bar");
                return;
            }
            Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(component).setPackage(component.getPackageName())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            BubbleBarLocation location = location(side);
            if (location != null) mLeft = location == BubbleBarLocation.LEFT;
            place(true);
            try {
                bubbles.showAppBubble(intent, user, EntryPoint.LAUNCHER_ICON_MENU, location);
            } catch (RemoteException | RuntimeException e) {
                Shell.failed("showAppBubble", e);
            }
        });
    }

    private static BubbleBarLocation location(String side) {
        if ("left".equals(side)) return BubbleBarLocation.LEFT;
        if ("right".equals(side)) return BubbleBarLocation.RIGHT;
        return null;
    }

    // ---- What the host hears (`launcher.bubbles`) ----

    private void send() {
        // A host that never asked hears nothing.
        if (mBubbles == null && mLastSent == null) return;
        JSONObject header;
        try {
            JSONArray bubbles = new JSONArray();
            for (Bubble bubble : mOrder.values()) {
                if (mSuppressed.contains(bubble.key)) continue;
                if (bubbles.length() == MAX_BUBBLES) break;
                bubbles.put(new JSONObject().put("key", bubble.key).put("package", bubble.packageName)
                        .put("user", bubble.user).put("label", bubble.label).put("app", bubble.app));
            }
            boolean selected = mSelected != null && mOrder.containsKey(mSelected) && !mSuppressed.contains(mSelected);
            header = new JSONObject().put("t", "launcher.bubbles").put("bubbles", bubbles)
                    .put("selected", selected ? mSelected : JSONObject.NULL)
                    .put("expanded", mExpanded).put("side", mLeft ? "left" : "right");
            if (mExpanded && mPanel != null) {
                header.put("panel", new JSONArray().put(mPanel.left).put(mPanel.top).put(mPanel.right)
                        .put(mPanel.bottom));
            }
        } catch (JSONException e) {
            Log.w(NativeHome.TAG, "launcher.bubbles: " + e);
            return;
        }
        String text = header.toString();
        if (text.equals(mLastSent)) return;
        if (mBubbles == null) {
            // The last word to the host: there is no bubble bar.
            mSink.send(header);
            mLastSent = null;
            return;
        }
        if (mSink.send(header)) mLastSent = text;
    }

    private void measureSoon() {
        mHandler.removeCallbacks(mMeasure);
        if (mBubbles == null || !mExpanded) return;
        for (long delay : SETTLE_MS) mHandler.postDelayed(mMeasure, delay);
    }

    /**
     * The panel's frame: the frame of the selected bubble's task, a visible
     * task of Shell's bubble root task (or, without one, of the multi-window
     * mode) of the bubble's package and user.
     */
    private void measure() {
        if (mBubbles == null || !mExpanded) return;
        Bubble selected = mSelected != null ? mOrder.get(mSelected) : null;
        Rect panel = null;
        if (selected != null) {
            try {
                for (ActivityManager.RunningTaskInfo info :
                        mContext.getSystemService(ActivityManager.class).getRunningTasks(MAX_TASKS)) {
                    if (!info.isVisible || info.userId != selected.user) continue;
                    boolean bubbled = mRootTaskId != BubbleBarUpdate.INVALID_TASK_ID
                            ? info.parentTaskId == mRootTaskId
                            : info.getWindowingMode() == WindowConfiguration.WINDOWING_MODE_MULTI_WINDOW;
                    ComponentName base = info.baseActivity != null ? info.baseActivity : info.topActivity;
                    if (!bubbled || base == null || !selected.packageName.equals(base.getPackageName())) continue;
                    Rect bounds = info.configuration.windowConfiguration.getBounds();
                    if (!bounds.isEmpty()) panel = new Rect(bounds);
                    break;
                }
            } catch (RuntimeException e) {
                Log.w(NativeHome.TAG, "slide over: " + e);
                return;
            }
        }
        if (Objects.equals(panel, mPanel)) return;
        mPanel = panel;
        send();
    }

    /** How far up from the bottom of the screen Shell's bubble bar would begin: the panel stands above. */
    private int bottom() {
        float density = mContext.getResources().getDisplayMetrics().density;
        return mNavigation + Math.round(HANDLE_DP * density);
    }

    /** Where a bubble goes full screen from: the panel's middle, or the screen's. */
    private Point center() {
        if (mPanel != null) return new Point(mPanel.centerX(), mPanel.centerY());
        Point size = new Point();
        mContext.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size);
        return new Point(size.x / 2, size.y / 2);
    }

    private boolean rtl() {
        return mContext.getResources().getConfiguration().getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
    }
}
