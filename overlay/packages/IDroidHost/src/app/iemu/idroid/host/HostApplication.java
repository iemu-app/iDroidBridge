// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Application;

/** A persistent process: the system starts it at boot and keeps it running. */
public final class HostApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        NotificationBridge.requestBind(this);
        HostLink.get(this).start();
    }
}
