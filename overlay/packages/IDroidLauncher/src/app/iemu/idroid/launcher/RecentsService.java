// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.IRemoteCallback;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;

import com.android.systemui.shared.recents.ILauncherProxy;

/**
 * What SystemUI binds as the recents component's launcher proxy
 * (QUICKSTEP_SERVICE), in either navigation mode: a service of the recents
 * component that answers it is what Settings asks for before it offers
 * gesture navigation. The gestures themselves never reach Android: the host
 * recognises them at the bottom of the screen and sends their results
 * (NativeHome). The Recents button, and Alt+Tab, show the native launcher's
 * cards while it runs, Android's list (RecentsActivity) otherwise. The
 * interfaces SystemUI hands it at each binding (WM Shell's split screen) go to
 * Shell. Only these calls are answered, all of them oneway; SystemUI expects a
 * reply to its unbind, which it waits for before it binds again. It stays this
 * small, as SystemUI binds it whichever application is HOME.
 */
public final class RecentsService extends Service {
    private final Handler mMain = new Handler(Looper.getMainLooper());

    private final ILauncherProxy.Stub mProxy = new ILauncherProxy.Stub() {
        @Override
        public void onInitialize(Bundle params) {
            Shell.initialize(params);
        }

        @Override
        public void onOverviewToggle() {
            mMain.post(() -> {
                if (!NativeHome.overview("toggle")) RecentsActivity.toggle(RecentsService.this);
            });
        }

        @Override
        public void onOverviewShown(boolean triggeredFromAltTab) {
            mMain.post(() -> {
                if (!NativeHome.overview("show")) RecentsActivity.show(RecentsService.this);
            });
        }

        @Override
        public void onOverviewHidden(boolean triggeredFromAltTab, boolean triggeredFromHomeKey) {
            mMain.post(() -> {
                if (!NativeHome.overview("hide")) RecentsActivity.hide();
            });
        }

        @Override
        public void onUnbind(IRemoteCallback reply) {
            try {
                reply.sendResult(null);
            } catch (RemoteException e) {
                Log.w("IDroidLauncher", "unbind: " + e);
            }
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return mProxy;
    }
}
