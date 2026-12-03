// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.app.StatusBarManager;
import android.content.Context;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;
import android.view.Display;

import com.android.systemui.shared.recents.ISystemUiProxy;
import com.android.wm.shell.bubbles.IBubbles;
import com.android.wm.shell.desktopmode.api.IDesktopMode;
import com.android.wm.shell.splitscreen.ISplitScreen;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The interfaces SystemUI hands the recents component in
 * ILauncherProxy.onInitialize (RecentsService), each under its descriptor:
 * WM Shell's (split screen, desktop windows, bubbles) and SystemUI's own
 * (ISystemUiProxy). SystemUI hands new ones whenever it binds again (its
 * restart, the user's), and the old ones stop answering; the listeners hear
 * each new set on the thread that handed it.
 */
final class Shell {
    interface Listener {
        void shellChanged();
    }

    /** QuickStepContract.SYSUI_STATE_*: the shade is fully open on its notifications, on its quick settings, and its two halves are panels of their own (Dual Shade). */
    private static final long STATE_NOTIFICATIONS_EXPANDED = 1L << 2;
    private static final long STATE_SETTINGS_EXPANDED = 1L << 11;
    private static final long STATE_DUAL_SHADE = 1L << 38;

    private static volatile ISystemUiProxy sSystemUi;
    private static volatile ISplitScreen sSplitScreen;
    private static volatile IDesktopMode sDesktopMode;
    private static volatile IBubbles sBubbles;
    /** SystemUI's state on the default display, as ILauncherProxy.onSystemUiStateChanged gives it. */
    private static volatile long sSystemUiState;
    private static final CopyOnWriteArrayList<Listener> sListeners = new CopyOnWriteArrayList<>();

    private Shell() {}

    static void initialize(Bundle params) {
        sSystemUi = ISystemUiProxy.Stub.asInterface(binder(params, ISystemUiProxy.DESCRIPTOR));
        sSplitScreen = ISplitScreen.Stub.asInterface(binder(params, ISplitScreen.DESCRIPTOR));
        sDesktopMode = IDesktopMode.Stub.asInterface(binder(params, IDesktopMode.DESCRIPTOR));
        sBubbles = IBubbles.Stub.asInterface(binder(params, IBubbles.DESCRIPTOR));
        Log.i(NativeHome.TAG, "shell: split screen " + (sSplitScreen != null ? "offered" : "not offered")
                + ", desktop windows " + (sDesktopMode != null ? "offered" : "not offered")
                + ", bubbles " + (sBubbles != null ? "offered" : "not offered"));
        for (Listener listener : sListeners) listener.shellChanged();
    }

    private static IBinder binder(Bundle params, String descriptor) {
        return params != null ? params.getBinder(descriptor) : null;
    }

    static void systemUiState(long stateFlags) {
        sSystemUiState = stateFlags;
    }

    static void addListener(Listener listener) {
        sListeners.addIfAbsent(listener);
    }

    static void removeListener(Listener listener) {
        sListeners.remove(listener);
    }

    /** WM Shell's split screen; null before SystemUI bound the recents service, or without one. */
    static ISplitScreen splitScreen() {
        return sSplitScreen;
    }

    /** WM Shell's desktop windows; null where the device cannot enter desktop mode. */
    static IDesktopMode desktopMode() {
        return sDesktopMode;
    }

    /** WM Shell's bubbles, for a bubble bar (SlideOver); null before SystemUI bound the recents service. */
    static IBubbles bubbles() {
        return sBubbles;
    }

    /**
     * Opens SystemUI's notifications ("notifications") or quick settings
     * ("settings"), or closes them; with Dual Shade, where they are two
     * panels, the other one's button switches to it.
     */
    static void panel(Context context, String panel) {
        ISystemUiProxy systemUi = sSystemUi;
        if (systemUi == null) return;
        long state = sSystemUiState;
        boolean notifications = (state & STATE_NOTIFICATIONS_EXPANDED) != 0;
        boolean settings = (state & STATE_SETTINGS_EXPANDED) != 0;
        try {
            if ((state & STATE_DUAL_SHADE) != 0) {
                // StatusBarManager's expand calls replace the open panel;
                // SystemUI's toggles would close it.
                StatusBarManager statusBar = context.getSystemService(StatusBarManager.class);
                if ("notifications".equals(panel) && settings) {
                    statusBar.expandNotificationsPanel();
                    return;
                }
                if ("settings".equals(panel) && notifications) {
                    statusBar.expandSettingsPanel();
                    return;
                }
            }
            // An open shade closes: SystemUI's notifications toggle closes it
            // whatever it shows, its quick settings toggle only when it
            // thinks quick settings are open.
            if (notifications || settings) systemUi.toggleNotificationPanel();
            else if ("notifications".equals(panel)) systemUi.toggleNotificationPanel();
            else if ("settings".equals(panel)) systemUi.toggleQuickSettingsPanel();
        } catch (RemoteException | RuntimeException e) {
            failed("panel " + panel, e);
        }
    }

    /**
     * Android's Back, as SystemUI sends it for the taskbar's button (a key
     * press, or the predictive back of the window in front); false without a
     * SystemUI to send it.
     */
    static boolean back() {
        ISystemUiProxy systemUi = sSystemUi;
        if (systemUi == null) return false;
        try {
            systemUi.onBackEvent(null, Display.DEFAULT_DISPLAY);
            return true;
        } catch (RemoteException | RuntimeException e) {
            failed("onBackEvent", e);
            return false;
        }
    }

    /** A call to an interface of a SystemUI that went away fails: it is logged, never fatal. */
    static void failed(String call, Exception e) {
        Log.w(NativeHome.TAG, "shell: " + call + ": " + e);
    }
}
