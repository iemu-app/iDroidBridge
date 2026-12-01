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
 * (QUICKSTEP_SERVICE): the Recents button toggles RecentsActivity. Only the
 * calls the button makes are answered; SystemUI expects a reply to its
 * unbind, which it waits for before it binds again.
 */
public final class RecentsService extends Service {
    private final Handler mMain = new Handler(Looper.getMainLooper());

    private final ILauncherProxy.Stub mProxy = new ILauncherProxy.Stub() {
        @Override
        public void onInitialize(Bundle params) {
        }

        @Override
        public void onOverviewToggle() {
            mMain.post(() -> RecentsActivity.toggle(RecentsService.this));
        }

        @Override
        public void onOverviewShown(boolean triggeredFromAltTab) {
            mMain.post(() -> RecentsActivity.show(RecentsService.this));
        }

        @Override
        public void onOverviewHidden(boolean triggeredFromAltTab, boolean triggeredFromHomeKey) {
            mMain.post(RecentsActivity::hide);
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
