// SPDX-License-Identifier: Apache-2.0
package org.idroid.host;

import android.app.LocaleManager;
import android.app.UiModeManager;
import android.content.ContentResolver;
import android.content.Context;
import android.os.LocaleList;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONObject;

/**
 * Applies the host's appearance and language. Each change restarts the
 * activities that do not handle it, so only a value that differs is set.
 */
final class ConfigBridge {
    private static final float MIN_FONT_SCALE = 0.85f;
    private static final float MAX_FONT_SCALE = 2.0f;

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
