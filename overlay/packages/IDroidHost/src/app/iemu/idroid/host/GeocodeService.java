// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** Android's geocoder. */
public final class GeocodeService extends Service {
    private HostGeocoder mGeocoder;

    @Override
    public void onCreate() {
        super.onCreate();
        mGeocoder = new HostGeocoder(this);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mGeocoder.getBinder();
    }
}
