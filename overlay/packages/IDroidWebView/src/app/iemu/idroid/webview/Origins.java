// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.net.InetAddresses;

import java.net.IDN;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Locale;

/**
 * The origin rules of AndroidX WebKit's addWebMessageListener and
 * addDocumentStartJavaScript, read as Chromium's WebView reads them:
 * `*`, or `SCHEME "://" [HOSTNAME_PATTERN [":" PORT]]`, where only http and
 * https take a host (a leading `*.` for its subdomains only, the port the
 * scheme's by default) and a custom scheme takes none. The device gets them
 * normalized: `*`, `scheme://`, or `scheme://[*.]host:port` with the host in
 * ASCII lower case and an IPv6 literal compressed.
 */
final class Origins {
    private Origins() {}

    /** The rules for the device; IllegalArgumentException, as Chromium's, for one it refuses. */
    static String[] normalize(String[] rules) {
        if (rules == null) throw new NullPointerException("allowedOriginRules shouldn't be null");
        String[] normalized = new String[rules.length];
        for (int i = 0; i < rules.length; i++) {
            String rule = rules[i];
            if (rule == null || rule.isEmpty()) {
                throw new IllegalArgumentException("allowedOriginRules[" + i + "] shouldn't be null or empty");
            }
            normalized[i] = rule(rule.trim());
            if (normalized[i] == null) throw new IllegalArgumentException("allowedOriginRules " + rule + " is invalid");
        }
        return normalized;
    }

    /** One rule normalized; null for an invalid one. */
    static String rule(String rule) {
        if (rule.equals("*")) return rule;
        int separator = rule.indexOf("://");
        if (separator <= 0) return null;
        String scheme = rule.substring(0, separator).toLowerCase(Locale.ROOT);
        if (!scheme.matches("[a-z][a-z0-9+.-]*")) return null;
        String rest = rule.substring(separator + 3);
        boolean web = scheme.equals("http") || scheme.equals("https");
        if (!web) return rest.isEmpty() ? scheme + "://" : null;
        boolean subdomains = rest.startsWith("*.");
        if (subdomains) rest = rest.substring(2);
        String host;
        String port = null;
        if (rest.startsWith("[")) {
            int close = rest.indexOf(']');
            if (close < 0 || subdomains) return null;
            host = ipv6(rest.substring(1, close));
            String after = rest.substring(close + 1);
            if (!after.isEmpty()) {
                if (!after.startsWith(":")) return null;
                port = after.substring(1);
            }
        } else {
            int colon = rest.indexOf(':');
            host = hostName(colon < 0 ? rest : rest.substring(0, colon));
            if (colon >= 0) port = rest.substring(colon + 1);
            if (host != null && subdomains && host.matches("[0-9.]+")) return null;
        }
        if (host == null) return null;
        int number = scheme.equals("https") ? 443 : 80;
        if (port != null) {
            if (!port.matches("[0-9]{1,5}")) return null;
            number = Integer.parseInt(port);
            if (number > 65535) return null;
        }
        return scheme + "://" + (subdomains ? "*." : "") + host + ":" + number;
    }

    /** A host name in ASCII lower case, IDN as punycode; null for one no URL has. */
    private static String hostName(String name) {
        if (name.isEmpty()) return null;
        String ascii;
        try {
            ascii = IDN.toASCII(name, IDN.ALLOW_UNASSIGNED).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return null;
        }
        return ascii.matches("[a-z0-9._-]+") ? ascii : null;
    }

    /** An IPv6 literal as a URL writes it: in brackets, the longest run of zero groups compressed. */
    static String ipv6(String literal) {
        if (!InetAddresses.isNumericAddress(literal)) return null;
        InetAddress address = InetAddresses.parseNumericAddress(literal);
        if (!(address instanceof Inet6Address)) return null;
        byte[] bytes = address.getAddress();
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) groups[i] = ((bytes[2 * i] & 0xff) << 8) | (bytes[2 * i + 1] & 0xff);
        int best = -1;
        int bestLength = 1;
        for (int i = 0; i < 8; ) {
            if (groups[i] != 0) {
                i++;
                continue;
            }
            int end = i;
            while (end < 8 && groups[end] == 0) end++;
            if (end - i > bestLength) {
                best = i;
                bestLength = end - i;
            }
            i = end;
        }
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < 8; i++) {
            if (i == best) {
                out.append(i == 0 ? "::" : ":");
                i += bestLength - 1;
                continue;
            }
            out.append(Integer.toHexString(groups[i]));
            if (i < 7) out.append(':');
        }
        return out.append(']').toString();
    }
}
