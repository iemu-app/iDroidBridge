// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** Android's "gps" provider, which the framework binds in place of a GNSS HAL. */
public final class GnssLocationService extends Service {
    @Override
    public IBinder onBind(Intent intent) {
        return LocationBridge.get().gps(this).getBinder();
    }
}
