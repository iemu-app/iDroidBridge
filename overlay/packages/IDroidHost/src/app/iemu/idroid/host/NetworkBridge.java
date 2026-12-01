// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.Context;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.util.Log;

import org.json.JSONObject;

/**
 * The device's network as Android's: the guest's one network is the virtual
 * Wi-Fi station, which is metered while the device is on a cellular,
 * expensive or constrained (Low Data Mode) path, so applications hold large
 * transfers back as they would on the device.
 */
final class NetworkBridge {
    private NetworkBridge() {
    }

    static void apply(Context context, JSONObject state) {
        int override = state.optBoolean("metered", false)
                ? WifiConfiguration.METERED_OVERRIDE_METERED : WifiConfiguration.METERED_OVERRIDE_NONE;
        WifiManager wifi = context.getSystemService(WifiManager.class);
        try {
            WifiInfo info = wifi.getConnectionInfo();
            int id = info == null ? -1 : info.getNetworkId();
            for (WifiConfiguration config : wifi.getConfiguredNetworks()) {
                if (config.networkId != id || config.meteredOverride == override) continue;
                config.meteredOverride = override;
                if (wifi.updateNetwork(config) == -1) Log.w(HostLink.TAG, "could not mark the network metered");
                else Log.i(HostLink.TAG, "network metered " + (override == WifiConfiguration.METERED_OVERRIDE_METERED));
            }
        } catch (RuntimeException e) {
            Log.w(HostLink.TAG, "network state: " + e);
        }
    }
}
