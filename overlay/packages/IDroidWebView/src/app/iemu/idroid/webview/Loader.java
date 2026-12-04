// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.content.Context;
import android.content.res.Resources;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.MimeTypeMap;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Answers the device's requests for the URLs the guest serves (Local), and
 * its proxy's questions about a page's http: and https: requests
 * (Interception), which only the client answers. The
 * application's WebViewClient.shouldInterceptRequest comes first, as
 * Android's WebView asks it about every request; without its answer come the
 * application's assets and resources, its files and content providers when
 * its settings allow them, and the network for an origin it serves only in
 * part. Each request runs on a thread of its own, where Android's WebView
 * calls the client from its IO thread.
 */
final class Loader {
    /** What a request needs of its WebView. */
    interface Owner {
        Context context();

        WebView view();

        /** The application's client; null for none. */
        WebViewClient client();

        boolean fileAccess();

        boolean contentAccess();

        /** The main frame's answer, if the WebView already asked the client for it; taken once. */
        WebResourceResponse takePrefetched();

        /** A call to the relay about this WebView. */
        void send(String method, Bundle extras);
    }

    private static final int CHUNK = 256 * 1024;
    private static final ExecutorService sThreads = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "WebViewLoader");
        thread.setDaemon(true);
        return thread;
    });
    private static final Set<Integer> sActive = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> sCancelled = ConcurrentHashMap.newKeySet();

    private Loader() {}

    static void execute(Runnable task) {
        sThreads.execute(task);
    }

    /** The device no longer wants the answer to `request`. */
    static void cancel(int request) {
        if (sActive.contains(request)) sCancelled.add(request);
    }

    /** Answers `request` for `url`, the application's URL. */
    static void serve(Owner owner, int request, String url, String method, Map<String, String> headers,
            boolean mainFrame) {
        sActive.add(request);
        sThreads.execute(() -> {
            try {
                WebResourceResponse response = mainFrame ? owner.takePrefetched() : null;
                WebViewClient client = owner.client();
                if (response == null && client != null) {
                    response = client.shouldInterceptRequest(owner.view(),
                            new Request(url, mainFrame, method, headers));
                }
                if (response == null) response = builtIn(owner, url, method, headers);
                if (response == null) {
                    end(owner, request, true);
                } else {
                    answer(owner, request, response);
                }
            } catch (IOException | RuntimeException e) {
                Log.w(Host.TAG, "a page's request for " + url + ": " + e);
                end(owner, request, true);
            } finally {
                sActive.remove(request);
                sCancelled.remove(request);
            }
        });
    }

    /**
     * Answers the device's proxy about `request` for `url`, an http: or
     * https: URL of a page (Interception): the client's response, or an end
     * without one, which leaves the request to the network.
     */
    static void serveProxied(Owner owner, int request, String url, String method, Map<String, String> headers,
            boolean mainFrame) {
        sActive.add(request);
        sThreads.execute(() -> {
            try {
                WebViewClient client = owner.client();
                WebResourceResponse response = client == null ? null
                        : client.shouldInterceptRequest(owner.view(), new Request(url, mainFrame, method, headers));
                if (response == null) {
                    end(owner, request, false);
                } else {
                    answer(owner, request, response);
                }
            } catch (IOException | RuntimeException e) {
                Log.w(Host.TAG, "a page's request for " + url + ": " + e);
                end(owner, request, true);
            } finally {
                sActive.remove(request);
                sCancelled.remove(request);
            }
        });
    }

    private static void end(Owner owner, int request, boolean failed) {
        Bundle extras = new Bundle();
        extras.putInt("req", request);
        extras.putBoolean("failed", failed);
        owner.send("end", extras);
    }

    private static void answer(Owner owner, int request, WebResourceResponse response) throws IOException {
        Bundle head = new Bundle();
        head.putInt("req", request);
        head.putInt("status", response.getStatusCode() > 0 ? response.getStatusCode() : 200);
        head.putString("mime", response.getMimeType() == null ? "" : response.getMimeType());
        if (response.getEncoding() != null) head.putString("encoding", response.getEncoding());
        Bundle fields = new Bundle();
        Map<String, String> given = response.getResponseHeaders();
        if (given != null) {
            for (Map.Entry<String, String> field : given.entrySet()) {
                if (field.getKey() != null && field.getValue() != null) fields.putString(field.getKey(), field.getValue());
            }
        }
        head.putBundle("headers", fields);
        owner.send("respond", head);
        InputStream data = response.getData();
        if (data != null) {
            try (InputStream in = data) {
                byte[] buffer = new byte[CHUNK];
                int count;
                while ((count = fill(in, buffer)) > 0) {
                    if (sCancelled.contains(request)) return;
                    Bundle part = new Bundle();
                    part.putInt("req", request);
                    part.putByteArray("bytes", Arrays.copyOf(buffer, count));
                    owner.send("data", part);
                }
            }
        }
        end(owner, request, false);
    }

    private static int fill(InputStream in, byte[] buffer) throws IOException {
        int count = 0;
        while (count < buffer.length) {
            int read = in.read(buffer, count, buffer.length - count);
            if (read < 0) break;
            count += read;
        }
        return count;
    }

    /** What Android's WebView serves itself; null for nothing. */
    private static WebResourceResponse builtIn(Owner owner, String url, String method,
            Map<String, String> headers) throws IOException {
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        Context context = owner.context();
        switch (scheme) {
            case "file": {
                String path = uri.getPath();
                if (path == null) return null;
                // The application's assets and resources are always open to its pages.
                if (path.startsWith("/android_asset/")) {
                    return file(path, context.getAssets().open(path.substring("/android_asset/".length())));
                }
                if (path.startsWith("/android_res/")) return resource(context, path);
                if (!owner.fileAccess()) return null;
                return file(path, new FileInputStream(path));
            }
            case "content": {
                if (!owner.contentAccess()) return null;
                InputStream in = context.getContentResolver().openInputStream(uri);
                if (in == null) return null;
                String type = context.getContentResolver().getType(uri);
                return new WebResourceResponse(type != null ? type : mime(uri.getPath()), null, in);
            }
            case "http":
            case "https":
                return network(url, method, headers);
            default:
                return null;
        }
    }

    /** android_res/<type>/<name>.<extension>, as Android's WebView reads it. */
    private static WebResourceResponse resource(Context context, String path) {
        String[] parts = path.substring("/android_res/".length()).split("/");
        if (parts.length != 2) return null;
        String name = parts[1].contains(".") ? parts[1].substring(0, parts[1].lastIndexOf('.')) : parts[1];
        Resources resources = context.getResources();
        int id = resources.getIdentifier(name, parts[0], context.getPackageName());
        if (id == 0) return null;
        return file(path, resources.openRawResource(id));
    }

    private static WebResourceResponse file(String path, InputStream in) {
        return new WebResourceResponse(mime(path), null, in);
    }

    private static final Map<String, String> TYPES = new HashMap<>();
    static {
        TYPES.put("html", "text/html");
        TYPES.put("htm", "text/html");
        TYPES.put("js", "text/javascript");
        TYPES.put("mjs", "text/javascript");
        TYPES.put("css", "text/css");
        TYPES.put("json", "application/json");
        TYPES.put("svg", "image/svg+xml");
        TYPES.put("wasm", "application/wasm");
        TYPES.put("woff", "font/woff");
        TYPES.put("woff2", "font/woff2");
    }

    static String mime(String path) {
        if (path == null) return "application/octet-stream";
        int dot = path.lastIndexOf('.');
        String extension = dot < 0 ? "" : path.substring(dot + 1).toLowerCase(Locale.ROOT);
        String type = TYPES.get(extension);
        if (type == null) type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        if (type == null) type = URLConnection.guessContentTypeFromName(path);
        return type != null ? type : "application/octet-stream";
    }

    /** A request of a page on an origin the application serves, which it left to the network. */
    private static WebResourceResponse network(String url, String method, Map<String, String> headers)
            throws IOException {
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) return null;
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod(method.toUpperCase(Locale.ROOT));
        if (headers != null) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                // The connection asks for compression itself, and undoes it.
                if (header.getKey().equalsIgnoreCase("Accept-Encoding")) continue;
                connection.setRequestProperty(header.getKey(), header.getValue());
            }
        }
        CookieManager cookies = CookieManager.getInstance();
        String cookie = cookies.getCookie(url);
        if (cookie != null) connection.setRequestProperty("Cookie", cookie);
        int status = connection.getResponseCode();
        Map<String, String> fields = new HashMap<>();
        for (Map.Entry<String, List<String>> field : connection.getHeaderFields().entrySet()) {
            if (field.getKey() == null || field.getValue().isEmpty() || UNDONE.contains(
                    field.getKey().toLowerCase(Locale.ROOT))) continue;
            if (field.getKey().equalsIgnoreCase("Set-Cookie")) {
                for (String value : field.getValue()) cookies.setCookie(url, value);
                continue;
            }
            fields.put(field.getKey(), String.join(", ", field.getValue()));
        }
        String type = connection.getContentType();
        String mime = type == null ? mime(Uri.parse(url).getPath()) : type.split(";")[0].trim();
        String encoding = charset(type);
        InputStream in = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        String reason = connection.getResponseMessage();
        return new WebResourceResponse(mime, encoding, status, reason == null || reason.isEmpty() ? "OK" : reason,
                fields, in);
    }

    /** What no longer holds of the body the connection hands on. */
    private static final Set<String> UNDONE = Set.of("content-encoding", "content-length", "transfer-encoding");

    private static String charset(String type) {
        if (type == null) return null;
        for (String part : type.split(";")) {
            String field = part.trim();
            if (field.toLowerCase(Locale.ROOT).startsWith("charset=")) return field.substring("charset=".length());
        }
        return null;
    }
}
