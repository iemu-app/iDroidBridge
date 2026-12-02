// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.Context;
import android.location.Location;
import android.location.LocationManager;
import android.location.provider.ProviderProperties;
import android.location.provider.ProviderRequest;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.os.WorkSource;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * The device's location for Android's "gps" and "network" providers. The two
 * providers' requests become one `location.request` to the host, which runs
 * the device's location only while one is active; each `location.fix` goes
 * to the providers that asked.
 */
final class LocationBridge {
    private static final LocationBridge INSTANCE = new LocationBridge();

    private HostLocationProvider mGps;
    private HostLocationProvider mNetwork;
    private Context mContext;
    private JSONObject mSent;

    static LocationBridge get() {
        return INSTANCE;
    }

    synchronized HostLocationProvider gps(Context context) {
        if (mGps == null) {
            mContext = context.getApplicationContext();
            mGps = new HostLocationProvider(mContext, LocationManager.GPS_PROVIDER, new ProviderProperties.Builder()
                    .setHasAltitudeSupport(true).setHasSpeedSupport(true).setHasBearingSupport(true)
                    .setPowerUsage(ProviderProperties.POWER_USAGE_HIGH)
                    .setAccuracy(ProviderProperties.ACCURACY_FINE).build());
        }
        return mGps;
    }

    synchronized HostLocationProvider network(Context context) {
        if (mNetwork == null) {
            mContext = context.getApplicationContext();
            mNetwork = new HostLocationProvider(mContext, LocationManager.NETWORK_PROVIDER,
                    new ProviderProperties.Builder()
                            .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                            .setAccuracy(ProviderProperties.ACCURACY_COARSE).build());
        }
        return mNetwork;
    }

    /** A provider's request changed, or the host connected: tell the host what is wanted. */
    synchronized void requestChanged() {
        if (mContext == null) return;
        try {
            JSONObject header = Frame.header("location.request")
                    .put("gps", interval(mGps)).put("network", interval(mNetwork));
            if (mSent != null && mSent.toString().equals(header.toString())) return;
            if (HostLink.get(mContext).send(header, null)) mSent = header;
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "location.request: " + e);
        }
    }

    /** The host went away: what it was told is forgotten, to be told again. */
    synchronized void hostLost() {
        mSent = null;
    }

    /**
     * The milliseconds between fixes a provider wants for an application, 0 when none wants any.
     * A request on behalf of the system alone (twilight's sunrise and sunset, every boot) neither
     * starts the device's location nor makes it ask the person for access; an application's request,
     * directly or through the fused provider, does.
     */
    private static long interval(HostLocationProvider provider) {
        if (provider == null) return 0;
        ProviderRequest request = provider.request();
        return request.isActive() && forApplication(request.getWorkSource())
                ? Math.max(1, request.getIntervalMillis()) : 0;
    }

    private static boolean forApplication(WorkSource source) {
        for (int i = 0; i < source.size(); i++) {
            if (UserHandle.getAppId(source.getUid(i)) >= Process.FIRST_APPLICATION_UID) return true;
        }
        if (source.getWorkChains() != null) {
            for (WorkSource.WorkChain chain : source.getWorkChains()) {
                if (UserHandle.getAppId(chain.getAttributionUid()) >= Process.FIRST_APPLICATION_UID) {
                    return true;
                }
            }
        }
        return false;
    }

    void applyFix(JSONObject fix) {
        HostLocationProvider gps;
        HostLocationProvider network;
        synchronized (this) {
            gps = mGps;
            network = mNetwork;
        }
        if (gps != null) gps.report(location(LocationManager.GPS_PROVIDER, fix));
        if (network != null) network.report(location(LocationManager.NETWORK_PROVIDER, fix));
    }

    private static Location location(String provider, JSONObject fix) {
        Location location = new Location(provider);
        location.setLatitude(fix.optDouble("lat"));
        location.setLongitude(fix.optDouble("lon"));
        location.setAccuracy((float) fix.optDouble("acc", 50));
        if (fix.has("alt")) location.setAltitude(fix.optDouble("alt"));
        if (fix.has("vacc")) location.setVerticalAccuracyMeters((float) fix.optDouble("vacc"));
        if (fix.has("speed")) location.setSpeed((float) fix.optDouble("speed"));
        if (fix.has("sacc")) location.setSpeedAccuracyMetersPerSecond((float) fix.optDouble("sacc"));
        if (fix.has("course")) location.setBearing((float) fix.optDouble("course"));
        if (fix.has("cacc")) location.setBearingAccuracyDegrees((float) fix.optDouble("cacc"));
        location.setTime(fix.optLong("time", System.currentTimeMillis()));
        location.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        return location;
    }
}
