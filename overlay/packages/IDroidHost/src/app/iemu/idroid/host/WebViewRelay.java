// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.Log;

import app.iemu.idroid.pieces.Pieces;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The way between the WebView provider (app.iemu.idroid.webview), which runs in
 * each application's own process and cannot reach the host, and the device's
 * web views (host services capability `webview`). The provider calls this
 * provider (`call`); a view's id names both the device's web view and the
 * display-layer region it fills, and only the application that made a view
 * may use it. The host's reports reach the application through the Messenger
 * it gave when it made the view, on the application's main thread.
 */
public final class WebViewRelay extends ContentProvider {
    static final String AUTHORITY = "app.iemu.idroid.host.webview";

    // What a Messenger receives (Message.what), with its fields in the data.
    static final int STATE = 1;
    static final int PAGE = 2;
    static final int RESULT = 3;
    static final int ERROR = 4;
    static final int DECIDE = 5;
    /** The host came back without the views: the application makes its view again. */
    static final int RECONNECTED = 6;
    static final int INVOKE = 7;
    static final int DOWNLOAD = 8;
    /** The page asks for a URL the guest serves; the application answers it ("respond", "data", "end"). */
    static final int REQUEST = 9;
    static final int CANCEL = 10;
    /** A page posted on an object of the application's message listener (AndroidX addWebMessageListener). */
    static final int MESSAGE = 11;
    /** The page posted on its end of a channel whose other end the application keeps. */
    static final int PORT_MESSAGE = 12;
    static final int CONSOLE = 13;
    static final int HTTP_ERROR = 14;
    /** Where the page is scrolled and how large it is. */
    static final int SCROLL = 15;
    /** A server asks for credentials; the application answers ("authanswer"). */
    static final int AUTH = 16;
    /** The device does not trust a certificate; the application answers ("sslanswer"). */
    static final int SSL = 17;
    static final int CERTIFICATE = 18;
    static final int FOUND = 19;
    static final int PRINTED = 20;
    /** The page opened a window; the application shows it ("adopt") or not ("decline"). */
    static final int WINDOW = 21;
    static final int CLOSE = 22;
    /** A long press; the application says whether it took it ("longpressanswer"). */
    static final int LONG_PRESS = 23;
    /** Any other report about a view, as the host sent it ("t", "header", "body"): host services `webview.api`. */
    static final int FRAME = 24;

    /** The capability of a host and a guest that pass the newer messages on as they are (`frame`, `appframe`). */
    static final String API = "webview.api";
    /**
     * The types the relay makes itself from the calls above. A frame an application passes on is never one of
     * them, and its `id` or `uid` is the relay's: it speaks only for the application's own views.
     */
    private static final Set<String> RESERVED = new HashSet<>(Arrays.asList(
            "webview.create", "webview.destroy", "webview.load", "webview.post", "webview.html", "webview.navigate",
            "webview.eval", "webview.settings", "webview.interfaces", "webview.invoked", "webview.decided",
            "webview.response", "webview.data", "webview.end", "webview.script.add", "webview.script.remove",
            "webview.listener.add", "webview.listener.remove", "webview.reply", "webview.frame.post",
            "webview.port.post", "webview.port.close", "webview.scrollto", "webview.edges", "webview.auth.answer",
            "webview.ssl.answer", "webview.ssl.clear", "webview.find", "webview.find.next", "webview.find.clear",
            "webview.print", "webview.window.adopt", "webview.window.decline", "webview.longpress.answer",
            "webview.cookies.watch", "webview.cookie.set", "webview.cookies.remove", "webview.intercept"));
    /** The largest body of a passed frame that is queued for the host without waiting. */
    private static final int FRAME_QUEUED = 64 * 1024;
    /** How long an application's question to the host (`appframe` with `wait`) waits for the answer. */
    private static final long APP_FRAME_TIMEOUT_MS = 10000;
    /** The page loads a URL through the device's proxy (onLoadResource). */
    static final int RESOURCE = 25;

    /** Region ids of WebViews, above those test applications use. */
    private static final AtomicInteger sNextId = new AtomicInteger(0x10000);
    private static final AtomicInteger sNextRequest = new AtomicInteger(1);

    private static final class View {
        final int uid;
        final Messenger messenger;
        final IBinder.DeathRecipient death;

        View(int uid, Messenger messenger, IBinder.DeathRecipient death) {
            this.uid = uid;
            this.messenger = messenger;
            this.death = death;
        }
    }

    private static final Map<Integer, View> sViews = new ConcurrentHashMap<>();
    /** The host's number of an `eval` request: its view and the application's number. */
    private static final Map<Integer, int[]> sRequests = new ConcurrentHashMap<>();
    /** The host's number of a page's request for a URL the guest serves: the view that answers it. */
    private static final Map<Integer, Integer> sLoads = new ConcurrentHashMap<>();
    /** The host's questions to an application (credentials, a certificate, a long press): the view asked. */
    private static final Map<Integer, Integer> sQuestions = new ConcurrentHashMap<>();
    /** The windows pages opened, by the host's number: the view that opened each. */
    private static final Map<Integer, Integer> sWindows = new ConcurrentHashMap<>();
    /** Each application's cookies as the host last sent them, by Linux user. */
    private static final Map<Integer, JSONArray> sCookies = new ConcurrentHashMap<>();
    /** The first copy of an application's cookies, until it arrives. */
    private static final Map<Integer, CountDownLatch> sCookiesArriving = new ConcurrentHashMap<>();
    /** Pieces of the large values in applications' next calls (a page's script), by Linux user. */
    private static final Pieces.Store sPieces = new Pieces.Store(128L << 20);
    /** Large values in messages to applications, which take them in pieces ("take"), by Linux user. */
    private static final Pieces.Outbox sOutbox = new Pieces.Outbox(128L << 20);

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        HostLink link = HostLink.get(getContext());
        int uid = Binder.getCallingUid();
        Bundle in = extras == null ? new Bundle() : extras;
        Bundle out = new Bundle();
        if ("piece".equals(method)) {
            sPieces.add(Integer.toString(uid), in);
            return out;
        }
        if ("take".equals(method)) {
            return sOutbox.take(Integer.toString(uid), in.getString("token", ""), in.getInt("offset", -1));
        }
        if (!sPieces.join(Integer.toString(uid), in)) {
            Log.w(HostLink.TAG, "webview " + method + ": a value is missing");
            return null;
        }
        try {
            switch (method) {
                case "available":
                    out.putBoolean("available", link.offers("webview"));
                    out.putBoolean("api", link.offers(API));
                    return out;
                case "create": {
                    Messenger messenger = in.getParcelable("messenger", Messenger.class);
                    if (messenger == null || !link.offers("webview")) return null;
                    int id = sNextId.getAndIncrement();
                    IBinder.DeathRecipient death = () -> forget(link, id);
                    messenger.getBinder().linkToDeath(death, 0);
                    sViews.put(id, new View(uid, messenger, death));
                    link.send(Frame.header("webview.create").put("id", id).put("uid", uid), null);
                    out.putInt("id", id);
                    return out;
                }
                case "getcookie":
                    out.putString("cookie", cookieHeader(cookies(link, uid), in.getString("url", "")));
                    return out;
                case "hascookies":
                    out.putBoolean("has", cookies(link, uid).length() > 0);
                    return out;
                case "getcookieinfo":
                    out.putStringArrayList("info", cookieInfo(cookies(link, uid), in.getString("url", "")));
                    return out;
                case "appframe": {
                    // A message of the application as a whole (its data store): the host answers a question
                    // with the same type and ".reply".
                    JSONObject header = passable(link, in);
                    if (header == null) return null;
                    header.put("uid", uid);
                    byte[] body = in.getByteArray("body");
                    if (!in.getBoolean("wait")) return link.send(header, body) ? out : null;
                    Frame reply = link.request(header, body, APP_FRAME_TIMEOUT_MS);
                    out.putString("header", reply.header.toString());
                    out.putByteArray("body", reply.body);
                    return out;
                }
                case "setcookie":
                    if (!link.send(Frame.header("webview.cookie.set").put("uid", uid)
                            .put("url", in.getString("url", "")).put("value", in.getString("value", "")), null)) {
                        return null;
                    }
                    watchCookies(link, uid);
                    return out;
                case "removecookies":
                    if (!link.send(Frame.header("webview.cookies.remove").put("uid", uid)
                            .put("session", in.getBoolean("session")), null)) {
                        return null;
                    }
                    watchCookies(link, uid);
                    return out;
                default:
                    break;
            }
            int id = in.getInt("id", -1);
            View view = sViews.get(id);
            if (view == null || view.uid != uid) return null;
            switch (method) {
                case "destroy":
                    view.messenger.getBinder().unlinkToDeath(view.death, 0);
                    forget(link, id);
                    break;
                case "load": {
                    JSONObject headers = new JSONObject();
                    Bundle given = in.getBundle("headers");
                    if (given != null) for (String name : given.keySet()) headers.put(name, given.getString(name));
                    link.send(Frame.header("webview.load").put("id", id).put("url", in.getString("url", ""))
                            .put("headers", headers), null);
                    break;
                }
                case "post": {
                    byte[] body = in.getByteArray("body");
                    link.send(Frame.header("webview.post").put("id", id).put("url", in.getString("url", "")),
                            body == null ? new byte[0] : body);
                    break;
                }
                case "html": {
                    JSONObject header = Frame.header("webview.html").put("id", id);
                    String base = in.getString("base");
                    if (base != null) header.put("base", base);
                    link.send(header, in.getString("html", "").getBytes(StandardCharsets.UTF_8));
                    break;
                }
                case "navigate":
                    link.send(Frame.header("webview.navigate").put("id", id)
                            .put("action", in.getString("action", "stop")), null);
                    break;
                case "eval": {
                    int request = sNextRequest.getAndIncrement();
                    sRequests.put(request, new int[] {id, in.getInt("req")});
                    link.send(Frame.header("webview.eval").put("id", id).put("req", request),
                            in.getString("script", "").getBytes(StandardCharsets.UTF_8));
                    break;
                }
                case "settings": {
                    JSONObject header = Frame.header("webview.settings").put("id", id)
                            .put("js", in.getBoolean("js", false)).put("windows", in.getBoolean("windows"))
                            .put("popups", in.getBoolean("popups")).put("console", in.getBoolean("console"));
                    String agent = in.getString("ua");
                    if (agent != null) header.put("ua", agent);
                    link.send(header, null);
                    break;
                }
                case "interfaces":
                    link.send(Frame.header("webview.interfaces").put("id", id)
                            .put("interfaces", new JSONObject(in.getString("interfaces", "{}"))), null);
                    break;
                case "invoked": {
                    JSONObject header = Frame.header("webview.invoked").put("req", in.getInt("req"));
                    String result = in.getString("result");
                    if (result == null) header.put("undefined", true);
                    link.send(header, result == null ? null : result.getBytes(StandardCharsets.UTF_8));
                    break;
                }
                case "decided":
                    link.send(Frame.header("webview.decided").put("req", in.getInt("req"))
                            .put("override", in.getBoolean("override")), null);
                    break;
                case "respond": {
                    int request = in.getInt("req");
                    if (!Integer.valueOf(id).equals(sLoads.get(request))) return null;
                    JSONObject fields = new JSONObject();
                    Bundle given = in.getBundle("headers");
                    if (given != null) for (String name : given.keySet()) fields.put(name, given.getString(name));
                    JSONObject header = Frame.header("webview.response").put("req", request)
                            .put("status", in.getInt("status", 200)).put("mime", in.getString("mime", ""))
                            .put("headers", fields);
                    String encoding = in.getString("encoding");
                    if (encoding != null) header.put("encoding", encoding);
                    link.send(header, null);
                    break;
                }
                case "data": {
                    int request = in.getInt("req");
                    if (!Integer.valueOf(id).equals(sLoads.get(request))) return null;
                    byte[] bytes = in.getByteArray("bytes");
                    link.send(Frame.header("webview.data").put("req", request), bytes == null ? new byte[0] : bytes);
                    break;
                }
                case "end": {
                    int request = in.getInt("req");
                    if (!sLoads.remove(request, id)) return null;
                    link.send(Frame.header("webview.end").put("req", request)
                            .put("failed", in.getBoolean("failed")), null);
                    break;
                }
                case "addscript":
                    link.send(Frame.header("webview.script.add").put("id", id).put("script", in.getInt("script"))
                            .put("rules", rules(in)), in.getString("source", "").getBytes(StandardCharsets.UTF_8));
                    break;
                case "removescript":
                    link.send(Frame.header("webview.script.remove").put("id", id).put("script", in.getInt("script")),
                            null);
                    break;
                case "addlistener":
                    link.send(Frame.header("webview.listener.add").put("id", id).put("name", in.getString("name", ""))
                            .put("rules", rules(in)), null);
                    break;
                case "removelistener":
                    link.send(Frame.header("webview.listener.remove").put("id", id)
                            .put("name", in.getString("name", "")), null);
                    break;
                case "reply":
                    // The host's reply numbers belong to the view, so a reply reaches only its own pages.
                    link.send(Frame.header("webview.reply").put("id", id).put("reply", in.getInt("reply")),
                            in.getString("message", "").getBytes(StandardCharsets.UTF_8));
                    break;
                case "framepost":
                    link.send(Frame.header("webview.frame.post").put("id", id)
                            .put("origin", in.getString("origin", "*")).put("ports", strings(in, "ports")),
                            in.getString("message", "").getBytes(StandardCharsets.UTF_8));
                    break;
                case "portpost":
                    link.send(Frame.header("webview.port.post").put("id", id).put("port", in.getString("port", ""))
                            .put("ports", strings(in, "ports")),
                            in.getString("message", "").getBytes(StandardCharsets.UTF_8));
                    break;
                case "portclose":
                    link.send(Frame.header("webview.port.close").put("id", id).put("port", in.getString("port", "")),
                            null);
                    break;
                case "scrollto":
                    link.send(Frame.header("webview.scrollto").put("id", id).put("x", in.getDouble("x"))
                            .put("y", in.getDouble("y")), null);
                    break;
                case "intercept":
                    // Whether the client answers requests: the device's proxy then asks it about each.
                    if (!link.offers("webview.proxy")) return null;
                    link.send(Frame.header("webview.intercept").put("id", id)
                            .put("requests", in.getBoolean("requests"))
                            .put("resources", in.getBoolean("resources")), null);
                    out.putBoolean("proxy", true);
                    break;
                case "edges":
                    if (!link.offers("webview.edges")) return null;
                    link.send(Frame.header("webview.edges").put("id", id).put("left", Math.max(0, in.getInt("left")))
                            .put("right", Math.max(0, in.getInt("right"))), null);
                    break;
                case "authanswer": {
                    int request = in.getInt("req");
                    if (!sQuestions.remove(request, id)) return null;
                    JSONObject header = Frame.header("webview.auth.answer").put("req", request);
                    String user = in.getString("user");
                    if (user != null) header.put("user", user).put("password", in.getString("password", ""));
                    link.send(header, null);
                    break;
                }
                case "sslanswer": {
                    int request = in.getInt("req");
                    if (!sQuestions.remove(request, id)) return null;
                    link.send(Frame.header("webview.ssl.answer").put("req", request)
                            .put("proceed", in.getBoolean("proceed")), null);
                    break;
                }
                case "sslclear":
                    link.send(Frame.header("webview.ssl.clear").put("id", id), null);
                    break;
                case "find":
                    link.send(Frame.header("webview.find").put("id", id),
                            in.getString("text", "").getBytes(StandardCharsets.UTF_8));
                    break;
                case "findnext":
                    link.send(Frame.header("webview.find.next").put("id", id)
                            .put("forward", in.getBoolean("forward", true)), null);
                    break;
                case "findclear":
                    link.send(Frame.header("webview.find.clear").put("id", id), null);
                    break;
                case "print": {
                    int request = sNextRequest.getAndIncrement();
                    sRequests.put(request, new int[] {id, in.getInt("req")});
                    link.send(Frame.header("webview.print").put("id", id).put("req", request)
                            .put("width", in.getDouble("width")).put("height", in.getDouble("height")), null);
                    break;
                }
                case "adopt": {
                    // Only a WebView of the application whose page opened the window shows it.
                    int window = in.getInt("window", -1);
                    Integer opener = sWindows.get(window);
                    View owner = opener == null ? null : sViews.get(opener);
                    if (owner == null || owner.uid != uid || !sWindows.remove(window, opener)) return null;
                    link.send(Frame.header("webview.window.adopt").put("id", id).put("window", window), null);
                    break;
                }
                case "decline": {
                    int window = in.getInt("window", -1);
                    if (!sWindows.remove(window, id)) return null;
                    link.send(Frame.header("webview.window.decline").put("window", window), null);
                    break;
                }
                case "longpressanswer": {
                    int request = in.getInt("req");
                    if (!sQuestions.remove(request, id)) return null;
                    link.send(Frame.header("webview.longpress.answer").put("req", request)
                            .put("handled", in.getBoolean("handled")), null);
                    break;
                }
                case "frame": {
                    // A message about the view: the host checks each answer against the view it asked.
                    JSONObject header = passable(link, in);
                    if (header == null) return null;
                    header.put("id", id);
                    // A large part (a chosen file's) waits until it is written, so the queue holds few.
                    byte[] body = in.getByteArray("body");
                    boolean sent = body != null && body.length > FRAME_QUEUED ? link.sendAndWait(header, body)
                            : link.send(header, body);
                    if (!sent) return null;
                    break;
                }
                default:
                    return null;
            }
        } catch (JSONException | IOException | RemoteException | RuntimeException e) {
            Log.w(HostLink.TAG, "webview " + method + ": " + e);
            return null;
        }
        return out;
    }

    /**
     * The header of a message an application passes on (`frame`, `appframe`), without the `id` and `uid` the
     * relay sets; null when the host does not take such messages or the type is not one the application may send.
     */
    private static JSONObject passable(HostLink link, Bundle in) throws JSONException {
        String type = in.getString("t", "");
        if (!link.offers(API) || !type.startsWith("webview.") || RESERVED.contains(type)) return null;
        String given = in.getString("header");
        JSONObject header = given == null ? new JSONObject() : new JSONObject(given);
        header.remove("id");
        header.remove("uid");
        return header.put("t", type);
    }

    /** A string array of a call as JSON. */
    private static JSONArray strings(Bundle in, String key) {
        JSONArray values = new JSONArray();
        String[] given = in.getStringArray(key);
        if (given != null) for (String value : given) values.put(value);
        return values;
    }

    /** A call's origin rules (Origins in the provider) as JSON. */
    private static JSONArray rules(Bundle in) {
        JSONArray rules = new JSONArray();
        String[] given = in.getStringArray("rules");
        if (given != null) for (String rule : given) rules.put(rule);
        return rules;
    }

    /** The view or its application went away: so does the host's web view. */
    private static void forget(HostLink link, int id) {
        if (sViews.remove(id) == null) return;
        sRequests.values().removeIf(request -> request[0] == id);
        sLoads.values().removeIf(view -> view == id);
        sQuestions.values().removeIf(view -> view == id);
        sWindows.values().removeIf(view -> view == id);
        try {
            link.send(Frame.header("webview.destroy").put("id", id), null);
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "webview.destroy: " + e);
        }
    }

    /** A report of the host, for the application whose view it names. */
    static void deliver(HostLink link, Frame frame) {
        JSONObject header = frame.header;
        Bundle data = new Bundle();
        int what;
        int id;
        switch (frame.type()) {
            case "webview.state":
                what = STATE;
                id = header.optInt("id", -1);
                data.putString("url", header.optString("url"));
                data.putString("title", header.optString("title"));
                data.putInt("progress", header.optInt("progress"));
                data.putBoolean("back", header.optBoolean("back"));
                data.putBoolean("forward", header.optBoolean("forward"));
                data.putBoolean("loading", header.optBoolean("loading"));
                JSONArray history = header.optJSONArray("history");
                ArrayList<String> urls = new ArrayList<>();
                ArrayList<String> titles = new ArrayList<>();
                for (int i = 0; history != null && i < history.length(); i++) {
                    JSONObject page = history.optJSONObject(i);
                    if (page == null) continue;
                    urls.add(page.optString("url"));
                    titles.add(page.optString("title"));
                }
                data.putStringArrayList("historyUrls", urls);
                data.putStringArrayList("historyTitles", titles);
                data.putInt("index", header.optInt("index", -1));
                break;
            case "webview.page":
                what = PAGE;
                id = header.optInt("id", -1);
                data.putBoolean("finished", header.optBoolean("finished"));
                data.putString("url", header.optString("url"));
                break;
            case "webview.result": {
                what = RESULT;
                int[] request = sRequests.remove(header.optInt("req", -1));
                if (request == null) return;
                id = request[0];
                data.putInt("req", request[1]);
                if (!header.optBoolean("failed")) {
                    data.putString("value", new String(frame.body, StandardCharsets.UTF_8));
                }
                break;
            }
            case "webview.error":
                what = ERROR;
                id = header.optInt("id", -1);
                data.putString("url", header.optString("url"));
                data.putInt("code", header.optInt("code", -1));
                data.putString("description", header.optString("description"));
                break;
            case "webview.invoke":
                what = INVOKE;
                id = header.optInt("id", -1);
                data.putInt("req", header.optInt("req"));
                data.putString("object", header.optString("object"));
                data.putString("method", header.optString("method"));
                data.putString("args", new String(frame.body, StandardCharsets.UTF_8));
                break;
            case "webview.download":
                what = DOWNLOAD;
                id = header.optInt("id", -1);
                data.putString("url", header.optString("url"));
                data.putString("mime", header.optString("mime"));
                data.putLong("length", header.optLong("length", -1));
                if (header.has("disposition")) data.putString("disposition", header.optString("disposition"));
                break;
            case "webview.cookies": {
                int uid = header.optInt("uid", -1);
                JSONArray cookies = header.optJSONArray("cookies");
                sCookies.put(uid, cookies == null ? new JSONArray() : cookies);
                CountDownLatch arriving = sCookiesArriving.remove(uid);
                if (arriving != null) arriving.countDown();
                return;
            }
            case "webview.request": {
                what = REQUEST;
                id = header.optInt("id", -1);
                int request = header.optInt("req", -1);
                sLoads.put(request, id);
                data.putInt("req", request);
                data.putString("url", header.optString("url"));
                data.putString("method", header.optString("method", "GET"));
                data.putBoolean("main", header.optBoolean("main"));
                Bundle fields = new Bundle();
                JSONObject given = header.optJSONObject("headers");
                if (given != null) {
                    for (Iterator<String> names = given.keys(); names.hasNext(); ) {
                        String name = names.next();
                        fields.putString(name, given.optString(name));
                    }
                }
                data.putBundle("headers", fields);
                break;
            }
            case "webview.cancel": {
                what = CANCEL;
                int request = header.optInt("req", -1);
                Integer owner = sLoads.remove(request);
                if (owner == null) return;
                id = owner;
                data.putInt("req", request);
                break;
            }
            case "webview.message":
                what = MESSAGE;
                id = header.optInt("id", -1);
                data.putString("name", header.optString("name"));
                data.putString("origin", header.optString("origin", "null"));
                data.putBoolean("main", header.optBoolean("main"));
                data.putInt("reply", header.optInt("reply"));
                data.putString("message", new String(frame.body, StandardCharsets.UTF_8));
                break;
            case "webview.port.message":
                what = PORT_MESSAGE;
                id = header.optInt("id", -1);
                data.putString("port", header.optString("port"));
                data.putString("message", new String(frame.body, StandardCharsets.UTF_8));
                break;
            case "webview.console":
                what = CONSOLE;
                id = header.optInt("id", -1);
                data.putString("level", header.optString("level", "log"));
                data.putString("source", header.optString("source"));
                data.putInt("line", header.optInt("line"));
                data.putString("message", new String(frame.body, StandardCharsets.UTF_8));
                break;
            case "webview.httperror": {
                what = HTTP_ERROR;
                id = header.optInt("id", -1);
                data.putString("url", header.optString("url"));
                data.putBoolean("main", header.optBoolean("main"));
                data.putInt("status", header.optInt("status"));
                data.putString("reason", header.optString("reason"));
                data.putString("mime", header.optString("mime"));
                Bundle fields = new Bundle();
                JSONObject given = header.optJSONObject("headers");
                if (given != null) {
                    for (Iterator<String> names = given.keys(); names.hasNext(); ) {
                        String name = names.next();
                        fields.putString(name, given.optString(name));
                    }
                }
                data.putBundle("headers", fields);
                break;
            }
            case "webview.scroll":
                what = SCROLL;
                id = header.optInt("id", -1);
                for (String key : new String[] {"x", "y", "cw", "ch", "w", "h", "zoom"}) {
                    data.putDouble(key, header.optDouble(key, 0));
                }
                break;
            case "webview.auth":
                what = AUTH;
                id = header.optInt("id", -1);
                sQuestions.put(header.optInt("req"), id);
                data.putInt("req", header.optInt("req"));
                data.putString("host", header.optString("host"));
                data.putString("realm", header.optString("realm"));
                break;
            case "webview.ssl":
                what = SSL;
                id = header.optInt("id", -1);
                sQuestions.put(header.optInt("req"), id);
                data.putInt("req", header.optInt("req"));
                data.putString("url", header.optString("url"));
                data.putInt("error", header.optInt("error", 3));
                data.putByteArray("certificate", frame.body);
                break;
            case "webview.certificate":
                what = CERTIFICATE;
                id = header.optInt("id", -1);
                data.putByteArray("certificate", frame.body);
                break;
            case "webview.found":
                what = FOUND;
                id = header.optInt("id", -1);
                data.putInt("active", header.optInt("active"));
                data.putInt("count", header.optInt("count"));
                break;
            case "webview.printed": {
                what = PRINTED;
                int[] request = sRequests.remove(header.optInt("req", -1));
                if (request == null) return;
                id = request[0];
                data.putInt("req", request[1]);
                if (!header.optBoolean("failed")) data.putByteArray("pdf", frame.body);
                break;
            }
            case "webview.window":
                what = WINDOW;
                id = header.optInt("id", -1);
                sWindows.put(header.optInt("window"), id);
                data.putInt("window", header.optInt("window"));
                data.putString("url", header.optString("url"));
                data.putBoolean("gesture", header.optBoolean("gesture"));
                data.putBoolean("dialog", header.optBoolean("dialog"));
                break;
            case "webview.close":
                what = CLOSE;
                id = header.optInt("id", -1);
                break;
            case "webview.longpress":
                what = LONG_PRESS;
                id = header.optInt("id", -1);
                sQuestions.put(header.optInt("req"), id);
                data.putInt("req", header.optInt("req"));
                data.putInt("type", header.optInt("type"));
                for (String key : new String[] {"extra", "href", "src", "title"}) {
                    data.putString(key, header.optString(key));
                }
                break;
            case "webview.decide":
                what = DECIDE;
                id = header.optInt("id", -1);
                data.putInt("req", header.optInt("req"));
                data.putString("url", header.optString("url"));
                data.putBoolean("gesture", header.optBoolean("gesture"));
                data.putBoolean("redirect", header.optBoolean("redirect"));
                break;
            case "webview.resource":
                what = RESOURCE;
                id = header.optInt("id", -1);
                data.putString("url", header.optString("url"));
                break;
            default:
                // The newer reports (`webview.api`) about a view go to its application as they are.
                if (!header.has("id")) return;
                what = FRAME;
                id = header.optInt("id", -1);
                data.putString("t", frame.type());
                data.putString("header", header.toString());
                data.putByteArray("body", frame.body);
                break;
        }
        View view = sViews.get(id);
        if (view == null) {
            // No application answers: the page's request fails, and the host's questions get no at once.
            try {
                if (what == REQUEST && sLoads.remove(data.getInt("req")) != null) {
                    link.send(Frame.header("webview.end").put("req", data.getInt("req")).put("failed", true), null);
                } else if (what == AUTH && sQuestions.remove(data.getInt("req")) != null) {
                    link.send(Frame.header("webview.auth.answer").put("req", data.getInt("req")), null);
                } else if (what == SSL && sQuestions.remove(data.getInt("req")) != null) {
                    link.send(Frame.header("webview.ssl.answer").put("req", data.getInt("req"))
                            .put("proceed", false), null);
                } else if (what == LONG_PRESS && sQuestions.remove(data.getInt("req")) != null) {
                    link.send(Frame.header("webview.longpress.answer").put("req", data.getInt("req"))
                            .put("handled", false), null);
                } else if (what == WINDOW && sWindows.remove(data.getInt("window")) != null) {
                    link.send(Frame.header("webview.window.decline").put("window", data.getInt("window")), null);
                }
            } catch (JSONException e) {
                Log.w(HostLink.TAG, "webview: " + e);
            }
            return;
        }
        send(link, id, view, what, data);
    }

    /** The host sends an application's cookies from now on; false without a host. */
    private static boolean watchCookies(HostLink link, int uid) {
        if (sCookies.containsKey(uid) || sCookiesArriving.containsKey(uid)) return true;
        sCookiesArriving.put(uid, new CountDownLatch(1));
        try {
            return link.send(Frame.header("webview.cookies.watch").put("uid", uid), null);
        } catch (JSONException e) {
            return false;
        }
    }

    /** An application's cookies, waiting a moment for the first copy. */
    private static JSONArray cookies(HostLink link, int uid) {
        if (!link.offers("webview")) return new JSONArray();
        watchCookies(link, uid);
        CountDownLatch arriving = sCookiesArriving.get(uid);
        if (arriving != null) {
            try {
                arriving.await(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        JSONArray cookies = sCookies.get(uid);
        return cookies == null ? new JSONArray() : cookies;
    }

    /** The Cookie header a request for `url` carries, as CookieManager.getCookie answers; null for none. */
    static String cookieHeader(JSONArray cookies, String url) {
        List<String> pairs = new ArrayList<>();
        for (JSONObject cookie : matching(cookies, url)) pairs.add(cookie.optString("name") + "=" + cookie.optString("value"));
        return pairs.isEmpty() ? null : String.join("; ", pairs);
    }

    /**
     * The cookies a request for `url` carries, each with its attributes, as AndroidX WebKit's
     * CookieManagerCompat.getCookieInfo answers: "name=value; domain=…; path=…; expires=…; secure; httponly".
     */
    static ArrayList<String> cookieInfo(JSONArray cookies, String url) {
        SimpleDateFormat date = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        date.setTimeZone(TimeZone.getTimeZone("GMT"));
        ArrayList<String> info = new ArrayList<>();
        for (JSONObject cookie : matching(cookies, url)) {
            StringBuilder line = new StringBuilder(cookie.optString("name")).append('=').append(cookie.optString("value"))
                    .append("; domain=").append(cookie.optString("domain")).append("; path=")
                    .append(cookie.optString("path", "/"));
            long expires = cookie.optLong("expires");
            if (expires > 0) line.append("; expires=").append(date.format(new Date(expires)));
            if (cookie.optBoolean("secure")) line.append("; secure");
            if (cookie.optBoolean("httpOnly")) line.append("; httponly");
            info.add(line.toString());
        }
        return info;
    }

    /** The cookies of `cookies` that a request for `url` carries. */
    private static List<JSONObject> matching(JSONArray cookies, String url) {
        List<JSONObject> matched = new ArrayList<>();
        Uri target = Uri.parse(url);
        String host = target.getHost();
        if (host == null) return matched;
        host = host.toLowerCase(java.util.Locale.ROOT);
        String path = target.getPath() == null || target.getPath().isEmpty() ? "/" : target.getPath();
        boolean secure = "https".equalsIgnoreCase(target.getScheme()) || "wss".equalsIgnoreCase(target.getScheme());
        long now = System.currentTimeMillis();
        for (int i = 0; i < cookies.length(); i++) {
            JSONObject cookie = cookies.optJSONObject(i);
            if (cookie == null) continue;
            String domain = cookie.optString("domain").toLowerCase(java.util.Locale.ROOT);
            boolean domainMatches = domain.startsWith(".")
                    ? host.equals(domain.substring(1)) || host.endsWith(domain)
                    : host.equals(domain);
            String cookiePath = cookie.optString("path", "/");
            boolean pathMatches = path.equals(cookiePath) || (path.startsWith(cookiePath)
                    && (cookiePath.endsWith("/") || path.charAt(cookiePath.length()) == '/'));
            long expires = cookie.optLong("expires");
            if (!domainMatches || !pathMatches || (cookie.optBoolean("secure") && !secure)
                    || (expires > 0 && expires <= now)) continue;
            matched.add(cookie);
        }
        return matched;
    }

    /** A new host has none of the views: each application makes its view again. */
    static void hostConnected(HostLink link) {
        sLoads.clear();
        for (Integer uid : new ArrayList<>(sCookies.keySet())) {
            sCookies.remove(uid);
            watchCookies(link, uid);
        }
        for (Map.Entry<Integer, View> entry : sViews.entrySet()) {
            View view = entry.getValue();
            try {
                link.send(Frame.header("webview.create").put("id", entry.getKey()).put("uid", view.uid), null);
            } catch (JSONException e) {
                continue;
            }
            send(link, entry.getKey(), view, RECONNECTED, new Bundle());
        }
    }

    private static void send(HostLink link, int id, View view, int what, Bundle data) {
        Message message = Message.obtain(null, what);
        message.setData(sOutbox.keep(Integer.toString(view.uid), data));
        try {
            view.messenger.send(message);
        } catch (RemoteException e) {
            forget(link, id);
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
