// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.Context;
import android.location.Location;
import android.location.provider.LocationProviderBase;
import android.location.provider.ProviderProperties;
import android.location.provider.ProviderRequest;
import android.os.Bundle;

/**
 * One of Android's location providers ("gps" or "network") whose locations
 * are the device's (LocationBridge). The framework binds it through
 * GnssLocationService or NetworkLocationService.
 */
final class HostLocationProvider extends LocationProviderBase {
    final String mName;
    private volatile ProviderRequest mRequest = ProviderRequest.EMPTY_REQUEST;

    HostLocationProvider(Context context, String name, ProviderProperties properties) {
        super(context, HostLink.TAG, properties);
        mName = name;
        setAllowed(true);
    }

    ProviderRequest request() {
        return mRequest;
    }

    @Override
    public void onSetRequest(ProviderRequest request) {
        mRequest = request;
        LocationBridge.get().requestChanged();
    }

    @Override
    public void onFlush(OnFlushCompleteCallback callback) {
        callback.onFlushComplete();
    }

    @Override
    public void onSendExtraCommand(String command, Bundle extras) {
    }

    void report(Location location) {
        if (mRequest.isActive()) reportLocation(location);
    }
}
