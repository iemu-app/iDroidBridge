// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;

import com.android.wm.shell.splitscreen.ISplitScreen;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The interfaces SystemUI hands the recents component in
 * ILauncherProxy.onInitialize (RecentsService), each under its descriptor:
 * WM Shell's and SystemUI's own. SystemUI hands new ones whenever it binds
 * again (its restart, the user's), and the old ones stop answering; the
 * listeners hear each new set on the thread that handed it.
 */
final class Shell {
    interface Listener {
        void shellChanged();
    }

    private static volatile ISplitScreen sSplitScreen;
    private static final CopyOnWriteArrayList<Listener> sListeners = new CopyOnWriteArrayList<>();

    private Shell() {}

    static void initialize(Bundle params) {
        sSplitScreen = ISplitScreen.Stub.asInterface(binder(params, ISplitScreen.DESCRIPTOR));
        Log.i(NativeHome.TAG, "shell: split screen " + (sSplitScreen != null ? "offered" : "not offered"));
        for (Listener listener : sListeners) listener.shellChanged();
    }

    private static IBinder binder(Bundle params, String descriptor) {
        return params != null ? params.getBinder(descriptor) : null;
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

    /** A call to an interface of a SystemUI that went away fails: it is logged, never fatal. */
    static void failed(String call, Exception e) {
        Log.w(NativeHome.TAG, "shell: " + call + ": " + e);
    }
}
