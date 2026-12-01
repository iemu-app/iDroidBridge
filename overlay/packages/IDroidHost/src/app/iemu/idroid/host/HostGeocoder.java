// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.Context;
import android.location.Address;
import android.location.provider.ForwardGeocodeRequest;
import android.location.provider.GeocodeProviderBase;
import android.location.provider.ReverseGeocodeRequest;
import android.os.OutcomeReceiver;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Android's geocoder, answered by the device's (`geocode`). Requests go to the
 * host one at a time, off the binder thread; without a host that offers
 * `geocode` each one fails, which Geocoder reports as an IOException.
 */
final class HostGeocoder extends GeocodeProviderBase {
    private static final long TIMEOUT_MS = 20_000;
    private static final String[] FIELDS = {
        "name", "thoroughfare", "subThoroughfare", "locality", "subLocality",
        "adminArea", "subAdminArea", "postalCode", "countryCode", "countryName",
    };

    private final Context mContext;
    private final ExecutorService mWorker = Executors.newSingleThreadExecutor();

    HostGeocoder(Context context) {
        super(context, "IDroidGeocoder");
        mContext = context.getApplicationContext();
    }

    @Override
    public void onReverseGeocode(ReverseGeocodeRequest request,
            OutcomeReceiver<List<Address>, Throwable> callback) {
        ask(callback, request.getMaxResults(), request.getLocale(), header -> header
                .put("lat", request.getLatitude())
                .put("lon", request.getLongitude()));
    }

    @Override
    public void onForwardGeocode(ForwardGeocodeRequest request,
            OutcomeReceiver<List<Address>, Throwable> callback) {
        ask(callback, request.getMaxResults(), request.getLocale(), header -> {
            header.put("name", request.getLocationName());
            double south = request.getLowerLeftLatitude();
            double west = request.getLowerLeftLongitude();
            double north = request.getUpperRightLatitude();
            double east = request.getUpperRightLongitude();
            // Geocoder passes zeros for a request without bounds.
            if (south != 0 || west != 0 || north != 0 || east != 0) {
                header.put("bounds", new JSONArray().put(south).put(west).put(north).put(east));
            }
            return header;
        });
    }

    private interface Fields {
        JSONObject fill(JSONObject header) throws JSONException;
    }

    private void ask(OutcomeReceiver<List<Address>, Throwable> callback, int max, Locale locale,
            Fields fields) {
        mWorker.execute(() -> {
            try {
                HostLink link = HostLink.get(mContext);
                if (!link.offers("geocode")) throw new IOException("the device offers no geocoder");
                JSONObject header = fields.fill(Frame.header("geocode"))
                        .put("max", max).put("locale", locale.toLanguageTag());
                Frame reply = link.request(header, null, TIMEOUT_MS);
                callback.onResult(addresses(reply.header.optJSONArray("results"), locale, max));
            } catch (IOException | JSONException | RuntimeException e) {
                callback.onError(e);
            }
        });
    }

    private static List<Address> addresses(JSONArray results, Locale locale, int max) {
        List<Address> addresses = new ArrayList<>();
        for (int i = 0; results != null && i < results.length() && addresses.size() < max; i++) {
            JSONObject result = results.optJSONObject(i);
            if (result == null) continue;
            Address address = new Address(locale);
            if (result.has("lat") && result.has("lon")) {
                address.setLatitude(result.optDouble("lat"));
                address.setLongitude(result.optDouble("lon"));
            }
            String[] values = new String[FIELDS.length];
            for (int f = 0; f < FIELDS.length; f++) {
                String value = result.optString(FIELDS[f], "");
                values[f] = value.isEmpty() ? null : value;
            }
            address.setFeatureName(values[0]);
            address.setThoroughfare(values[1]);
            address.setSubThoroughfare(values[2]);
            address.setLocality(values[3]);
            address.setSubLocality(values[4]);
            address.setAdminArea(values[5]);
            address.setSubAdminArea(values[6]);
            address.setPostalCode(values[7]);
            address.setCountryCode(values[8]);
            address.setCountryName(values[9]);
            JSONArray lines = result.optJSONArray("lines");
            for (int line = 0; lines != null && line < lines.length(); line++) {
                address.setAddressLine(line, lines.optString(line));
            }
            addresses.add(address);
        }
        return addresses;
    }
}
