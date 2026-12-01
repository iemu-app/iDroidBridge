// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.net.Uri;

import java.util.Locale;

/**
 * The URLs the guest serves to the device's web view, which asks the guest
 * for a URL whose scheme has the prefix "guest-" (host services capability
 * `webview`). The application's file:///android_asset/a.html is
 * guest-file://localhost/android_asset/a.html there, its content: URLs are
 * guest-content:, and an origin the application serves itself
 * (WebViewClient.shouldInterceptRequest) is guest-https: or guest-http:. A
 * page resolves its relative URLs within its scheme, so they come back the
 * same way; the application only ever sees its own URLs.
 */
final class Local {
    private static final String PREFIX = "guest-";
    private static final String FILE = "file:///";
    private static final String FILE_LOCALHOST = "file://localhost/";
    private static final String DEVICE_FILE = "guest-file://localhost/";

    private Local() {}

    private static boolean starts(String url, String prefix) {
        return url.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    /** The device's URL for a file: or content: URL; null for any other. */
    static String served(String url) {
        if (starts(url, FILE)) return DEVICE_FILE + url.substring(FILE.length());
        if (starts(url, FILE_LOCALHOST)) return DEVICE_FILE + url.substring(FILE_LOCALHOST.length());
        if (starts(url, "content:")) return PREFIX + "content:" + url.substring("content:".length());
        return null;
    }

    /** The device's URL for an http: or https: URL that the application serves itself. */
    static String intercepted(String url) {
        return PREFIX + url.substring(0, url.indexOf(':')).toLowerCase(Locale.ROOT) + url.substring(url.indexOf(':'));
    }

    static boolean isWeb(String url) {
        return starts(url, "http:") || starts(url, "https:");
    }

    /** Whether the device reported a URL the guest serves. */
    static boolean isServed(String deviceUrl) {
        return deviceUrl != null && starts(deviceUrl, PREFIX);
    }

    /** The application's URL for a URL the device reports. */
    static String guest(String url) {
        if (!isServed(url)) return url;
        if (starts(url, DEVICE_FILE)) return FILE + url.substring(DEVICE_FILE.length());
        return url.substring(PREFIX.length());
    }

    /** The scheme, host and port of an http: or https: URL, in lower case; null for any other. */
    static String origin(String url) {
        if (url == null || !isWeb(url)) return null;
        Uri uri = Uri.parse(url);
        if (uri.getHost() == null) return null;
        String origin = uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getHost().toLowerCase(Locale.ROOT);
        return uri.getPort() == -1 ? origin : origin + ":" + uri.getPort();
    }
}
