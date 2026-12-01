// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.LocaleManager;
import android.app.UiModeManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.os.LocaleList;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONObject;

/**
 * Applies the host's appearance, language, text size and clock format, which
 * is why the guest has no setup wizard asking for them. Each change restarts
 * the activities that do not handle it, so only a value that differs is set.
 */
final class ConfigBridge {
    private static final float MIN_FONT_SCALE = 0.85f;
    private static final float MAX_FONT_SCALE = 2.0f;
    // Intent.EXTRA_TIME_PREF_24_HOUR_FORMAT and its values, as Settings sends them.
    private static final String EXTRA_HOUR_FORMAT = "android.intent.extra.TIME_PREF_24_HOUR_FORMAT";
    private static final int HOUR_FORMAT_12 = 0;
    private static final int HOUR_FORMAT_24 = 1;

    private ConfigBridge() {
    }

    static void apply(Context context, JSONObject config) {
        if (config.has("night")) {
            UiModeManager uiMode = context.getSystemService(UiModeManager.class);
            int mode = config.optBoolean("night")
                    ? UiModeManager.MODE_NIGHT_YES : UiModeManager.MODE_NIGHT_NO;
            if (uiMode.getNightMode() != mode) {
                uiMode.setNightMode(mode);
                Log.i(HostLink.TAG, "night mode " + mode);
            }
        }
        String tags = config.optString("locales", "");
        if (!tags.isEmpty()) {
            LocaleList wanted = LocaleList.forLanguageTags(tags);
            LocaleManager locales = context.getSystemService(LocaleManager.class);
            if (!wanted.isEmpty() && !wanted.equals(locales.getSystemLocales())) {
                locales.setSystemLocales(wanted);
                Log.i(HostLink.TAG, "locales " + wanted.toLanguageTags());
            }
        }
        if (config.has("hour24")) {
            boolean hour24 = config.optBoolean("hour24");
            String value = hour24 ? "24" : "12";
            ContentResolver resolver = context.getContentResolver();
            if (!value.equals(Settings.System.getString(resolver, Settings.System.TIME_12_24))) {
                Settings.System.putString(resolver, Settings.System.TIME_12_24, value);
                // The status bar's clock and the other clocks reformat on this
                // broadcast, which a persistent application may send.
                Intent changed = new Intent(Intent.ACTION_TIME_CHANGED)
                        .addFlags(Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND)
                        .putExtra(EXTRA_HOUR_FORMAT, hour24 ? HOUR_FORMAT_24 : HOUR_FORMAT_12);
                context.sendBroadcast(changed);
                Log.i(HostLink.TAG, "clock " + value + "-hour");
            }
        }
        if (config.has("fontScale")) {
            float scale = (float) config.optDouble("fontScale", 1.0);
            if (Float.isFinite(scale)) {
                scale = Math.max(MIN_FONT_SCALE, Math.min(MAX_FONT_SCALE, scale));
                ContentResolver resolver = context.getContentResolver();
                float current = Settings.System.getFloat(resolver, Settings.System.FONT_SCALE, 1.0f);
                if (Math.abs(current - scale) > 0.001f) {
                    Settings.System.putFloat(resolver, Settings.System.FONT_SCALE, scale);
                    Log.i(HostLink.TAG, "font scale " + scale);
                }
            }
        }
    }
}
