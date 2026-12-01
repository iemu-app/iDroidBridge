// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.Context;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemProperties;
import android.util.Log;

/**
 * Picture in picture on the host ("pip"): while it shows the guest's video
 * alone, nothing shows the rest of the display and the host holds the GPU, so
 * every process stops drawing until the host says otherwise.
 * sys.idroid.drawing carries it, which frameworks/base's ActivityThread
 * follows in each process once told that properties changed. A host that goes
 * away lets drawing resume.
 */
final class DrawingBridge {
    private static final String PROPERTY = "sys.idroid.drawing";
    private static boolean sStopped;

    private DrawingBridge() {
    }

    static synchronized void pictureInPicture(boolean active) {
        if (active == sStopped) return;
        sStopped = active;
        try {
            SystemProperties.set(PROPERTY, active ? "0" : "1");
        } catch (RuntimeException e) {
            Log.w(HostLink.TAG, "pip: " + e);
            return;
        }
        // Every process reads its properties again: the activity manager
        // passes the transaction on to each application's thread.
        Parcel data = Parcel.obtain();
        try {
            IBinder activity = ServiceManager.getService(Context.ACTIVITY_SERVICE);
            if (activity != null) activity.transact(IBinder.SYSPROPS_TRANSACTION, data, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException | RuntimeException e) {
            Log.w(HostLink.TAG, "pip: " + e);
        } finally {
            data.recycle();
        }
        Log.i(HostLink.TAG, "pip: drawing " + (active ? "stopped" : "resumed"));
    }

    /** The host went away: nothing holds the display any more. */
    static void hostDisconnected() {
        pictureInPicture(false);
    }
}
