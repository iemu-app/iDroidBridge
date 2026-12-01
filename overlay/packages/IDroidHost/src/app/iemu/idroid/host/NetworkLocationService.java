// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** Android's "network" provider. */
public final class NetworkLocationService extends Service {
    @Override
    public IBinder onBind(Intent intent) {
        return LocationBridge.get().network(this).getBinder();
    }
}
