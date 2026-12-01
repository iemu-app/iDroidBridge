// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.webkit.WebView;

import java.lang.reflect.InvocationHandler;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * What AndroidX WebKit has one WebView put into its pages (WebViewCompat):
 * scripts that run at the start of each document (addDocumentStartJavaScript)
 * and objects on which a page posts messages to the application
 * (addWebMessageListener). The device injects both into the frames whose
 * origin one of their rules allows (Origins), in the order they were added,
 * from the next document on. This side keeps them for a host that comes
 * back, and hands the application each message a page posts, on its main
 * thread, with a proxy that answers the object that posted it.
 */
final class Injection {
    /** A call of the host about this WebView; nothing without a host. */
    interface Sender {
        void send(String method, Bundle extras);
    }

    private static final class Listener {
        final String[] rules;
        final InvocationHandler handler;

        Listener(String[] rules, InvocationHandler handler) {
            this.rules = rules;
            this.handler = handler;
        }
    }

    private final WebView mWebView;
    private final Sender mSender;
    /** Each script by its number, and its rules, in the order the application added them. */
    private final Map<Integer, String[]> mRules = new LinkedHashMap<>();
    private final Map<Integer, String> mScripts = new LinkedHashMap<>();
    private int mNextScript = 1;
    private final Map<String, Listener> mListeners = new LinkedHashMap<>();
    /**
     * The reply proxies of the objects that posted lately, by the host's
     * number: one object, one proxy, as AndroidX's JavaScriptReplyProxy says.
     */
    private final Map<Integer, InvocationHandler> mReplies = new LinkedHashMap<Integer, InvocationHandler>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, InvocationHandler> eldest) {
            return size() > 64;
        }
    };

    Injection(WebView webView, Sender sender) {
        mWebView = webView;
        mSender = sender;
    }

    /** The WebView's side of the boundary (WebViewProviderBoundaryInterface). */
    InvocationHandler boundary() {
        return new Compat.Handler(false) {
            @Override
            Object call(String name, Object[] args) {
                switch (name) {
                    case "addDocumentStartJavaScript":
                        return addScript((String) args[0], (String[]) args[1]);
                    case "addWebMessageListener":
                        addListener((String) args[0], (String[]) args[1], (InvocationHandler) args[2]);
                        return null;
                    case "removeWebMessageListener":
                        removeListener((String) args[0]);
                        return null;
                    case "getWebViewClient":
                        return mWebView.getWebViewClient();
                    case "getWebChromeClient":
                        return mWebView.getWebChromeClient();
                    default:
                        return null;
                }
            }
        };
    }

    /** A script for the start of each document whose frame's origin a rule allows; its handle removes it. */
    synchronized InvocationHandler addScript(String script, String[] rules) {
        if (script == null) throw new NullPointerException("script shouldn't be null");
        String[] normalized = Origins.normalize(rules);
        int number = mNextScript++;
        mScripts.put(number, script);
        mRules.put(number, normalized);
        sendScript(number);
        return new Compat.Handler(false) {
            @Override
            Object call(String name, Object[] args) {
                if (name.equals("remove")) removeScript(number);
                return null;
            }
        };
    }

    private synchronized void removeScript(int number) {
        if (mScripts.remove(number) == null) return;
        mRules.remove(number);
        Bundle extras = new Bundle();
        extras.putInt("script", number);
        mSender.send("removescript", extras);
    }

    synchronized void addListener(String name, String[] rules, InvocationHandler listener) {
        if (name == null) throw new NullPointerException("jsObjectName shouldn't be null");
        if (listener == null) throw new NullPointerException("listener shouldn't be null");
        String[] normalized = Origins.normalize(rules);
        if (name.isEmpty()) throw new IllegalArgumentException("jsObjectName shouldn't be empty");
        if (mListeners.containsKey(name)) throw new IllegalArgumentException("jsObjectName " + name + " was already added.");
        mListeners.put(name, new Listener(normalized, listener));
        sendListener(name);
    }

    /** The object stays in the documents that have it; what it posts from now on reaches nobody. */
    synchronized void removeListener(String name) {
        if (name == null || mListeners.remove(name) == null) return;
        Bundle extras = new Bundle();
        extras.putString("name", name);
        mSender.send("removelistener", extras);
    }

    private void sendScript(int number) {
        Bundle extras = new Bundle();
        extras.putInt("script", number);
        extras.putStringArray("rules", mRules.get(number));
        extras.putString("source", mScripts.get(number));
        mSender.send("addscript", extras);
    }

    private void sendListener(String name) {
        Bundle extras = new Bundle();
        extras.putString("name", name);
        extras.putStringArray("rules", mListeners.get(name).rules);
        mSender.send("addlistener", extras);
    }

    /** A new host has none of them: the scripts and listeners go again, before the page loads again. */
    synchronized void resend() {
        mReplies.clear();
        for (Integer number : mScripts.keySet()) sendScript(number);
        for (String name : mListeners.keySet()) sendListener(name);
    }

    /** A message a page posted on a listener's object, on the main thread. */
    void deliver(Bundle data) {
        String name = data.getString("name");
        int number = data.getInt("reply");
        Listener listener;
        InvocationHandler reply;
        synchronized (this) {
            listener = mListeners.get(name);
            // A message that crossed the listener's removal reaches nobody.
            if (listener == null) return;
            reply = mReplies.get(number);
            if (reply == null) {
                reply = replyProxy(number);
                mReplies.put(number, reply);
            }
        }
        String text = data.getString("message", "");
        try {
            Compat.call(listener.handler, "WebMessageListenerBoundaryInterface", "onPostMessage",
                    new Class<?>[] {WebView.class, InvocationHandler.class, Uri.class, boolean.class,
                            InvocationHandler.class},
                    mWebView, message(text), Uri.parse(data.getString("origin", "null")), data.getBoolean("main"),
                    reply);
        } catch (ReflectiveOperationException e) {
            Log.w(Host.TAG, "a web message for " + name + ": " + e);
        }
    }

    /** A page's message, as WebMessageBoundaryInterface: text without ports. */
    private static InvocationHandler message(String text) {
        InvocationHandler payload = new Compat.Handler(false) {
            @Override
            Object call(String name, Object[] args) {
                switch (name) {
                    case "getType":
                        return 0; // WebMessagePayloadType.TYPE_STRING
                    case "getAsString":
                        return text;
                    case "getAsArrayBuffer":
                        throw new IllegalStateException("the message is a string");
                    case "getSupportedFeatures":
                        return new String[0];
                    default:
                        return null;
                }
            }
        };
        return new Compat.Handler(false) {
            @Override
            Object call(String name, Object[] args) {
                switch (name) {
                    case "getData":
                        return text;
                    case "getPorts":
                        return new InvocationHandler[0];
                    case "getMessagePayload":
                        return payload;
                    case "getSupportedFeatures":
                        return new String[0];
                    default:
                        return null;
                }
            }
        };
    }

    /** What answers the object of the host's reply number `number` (JsReplyProxyBoundaryInterface). */
    private InvocationHandler replyProxy(int number) {
        return new Compat.Handler(false) {
            private Object mPeer;

            @Override
            Object call(String name, Object[] args) throws Exception {
                switch (name) {
                    case "getOrCreatePeer":
                        synchronized (this) {
                            if (mPeer == null) mPeer = ((Callable<?>) args[0]).call();
                            return mPeer;
                        }
                    case "postMessage":
                        reply(number, (String) args[0]);
                        return null;
                    case "postMessageWithPayload":
                        reply(number, text((InvocationHandler) args[0]));
                        return null;
                    default:
                        return null;
                }
            }
        };
    }

    /** A payload's text; null for an ArrayBuffer, which this WebView does not carry (WEB_MESSAGE_ARRAY_BUFFER). */
    private static String text(InvocationHandler payload) throws ReflectiveOperationException {
        if (payload == null) return null;
        String boundary = "WebMessagePayloadBoundaryInterface";
        Object type = Compat.call(payload, boundary, "getType", new Class<?>[0]);
        if (!Integer.valueOf(0).equals(type)) {
            Log.w(Host.TAG, "a reply that is not a string: not sent");
            return null;
        }
        return (String) Compat.call(payload, boundary, "getAsString", new Class<?>[0]);
    }

    private void reply(int number, String text) {
        if (text == null) return;
        Bundle extras = new Bundle();
        extras.putInt("reply", number);
        extras.putString("message", text);
        mSender.send("reply", extras);
    }
}
