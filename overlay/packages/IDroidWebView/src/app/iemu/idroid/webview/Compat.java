// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.util.Log;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewProvider;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The provider's side of AndroidX WebKit's "support library" boundary.
 * AndroidX calls the objects returned here through proxies of its boundary
 * interfaces, so every handler answers by method name. The provider names
 * only the features it implements (getSupportedFeatures): AndroidX asks before
 * it calls, and an application that uses a feature without asking gets
 * AndroidX's own UnsupportedOperationException, as with a WebView that lacks
 * it. Every other boundary method answers nothing (null, false or zero).
 */
public final class Compat {
    /**
     * The features of org.chromium.support_lib_boundary.util.Features this
     * provider implements. Those the framework's WebView API covers (message
     * ports and channels, errors, clients, service workers, the visual state
     * callback, redirects) AndroidX takes from the framework; the others come
     * through the boundary. PROXY_OVERRIDE is not one: proxies are not this
     * part's.
     */
    private static final String[] FEATURES = {
        "ALGORITHMIC_DARKENING",
        "FORCE_DARK",
        "FORCE_DARK_BEHAVIOR",
        "OFF_SCREEN_PRERASTER",
        "SAFE_BROWSING_ENABLE",
        "DISABLED_ACTION_MODE_MENU_ITEMS",
        "SUPPRESS_ERROR_PAGE",
        "DOCUMENT_START_SCRIPT:1",
        "WEB_MESSAGE_LISTENER",
        "VISUAL_STATE_CALLBACK",
        "RECEIVE_WEB_RESOURCE_ERROR",
        "RECEIVE_HTTP_ERROR",
        "WEB_RESOURCE_ERROR_GET_DESCRIPTION",
        "WEB_RESOURCE_ERROR_GET_CODE",
        "WEB_MESSAGE_PORT_POST_MESSAGE",
        "WEB_MESSAGE_PORT_CLOSE",
        "WEB_MESSAGE_PORT_SET_MESSAGE_CALLBACK",
        "CREATE_WEB_MESSAGE_CHANNEL",
        "POST_WEB_MESSAGE",
        "WEB_MESSAGE_CALLBACK_ON_MESSAGE",
        "GET_WEB_VIEW_CLIENT",
        "GET_WEB_CHROME_CLIENT",
        "SERVICE_WORKER_BASIC_USAGE",
        "SERVICE_WORKER_CACHE_MODE",
        "SERVICE_WORKER_CONTENT_ACCESS",
        "SERVICE_WORKER_FILE_ACCESS",
        "SERVICE_WORKER_BLOCK_NETWORK_LOADS",
        "SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST",
        "GET_COOKIE_INFO",
        "MUTE_AUDIO",
        "SHOULD_OVERRIDE_WITH_REDIRECTS",
        "WEB_RESOURCE_REQUEST_IS_REDIRECT",
    };

    private Compat() {}

    public static InvocationHandler factory() {
        return new Handler() {
            @Override
            Object call(String name, Object[] args) {
                switch (name) {
                    case "getSupportedFeatures":
                        return FEATURES.clone();
                    case "getWebkitToCompatConverter":
                        return CONVERTER;
                    case "createWebView":
                        return args != null && args.length == 1 && args[0] instanceof WebView
                                ? webView((WebView) args[0]) : null;
                    default:
                        return null;
                }
            }
        };
    }

    /** A WebView's side of the boundary (WebViewProviderBoundaryInterface); AndroidX asks on each call. */
    private static InvocationHandler webView(WebView webView) {
        WebViewProvider provider = webView.getWebViewProvider();
        return provider instanceof Provider ? ((Provider) provider).compat() : null;
    }

    /**
     * Calls a method of an application's boundary object (one AndroidX made
     * with createInvocationHandlerFor): by the boundary interface's method of
     * that name, which AndroidX looks up again in its own class loader.
     */
    static Object call(InvocationHandler target, String boundary, String name, Class<?>[] types, Object... args)
            throws ReflectiveOperationException {
        Class<?> type = Class.forName("org.chromium.support_lib_boundary." + boundary, false,
                target.getClass().getClassLoader());
        try {
            return target.invoke(null, type.getMethod(name, types), args);
        } catch (RuntimeException | Error | ReflectiveOperationException e) {
            throw e;
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    private static final InvocationHandler CONVERTER = new Handler() {
        @Override
        Object call(String name, Object[] args) {
            if (name.equals("convertSettings") && args != null && args.length == 1
                    && args[0] instanceof WebSettings) {
                return settings((WebSettings) args[0]);
            }
            if (name.equals("convertCookieManager") && args != null && args.length == 1
                    && args[0] instanceof Cookies) {
                return cookies((Cookies) args[0]);
            }
            return null;
        }
    };

    /** The cookie manager's side of the boundary (WebViewCookieManagerBoundaryInterface): GET_COOKIE_INFO. */
    private static InvocationHandler cookies(Cookies cookies) {
        return new Handler(false) {
            @Override
            Object call(String name, Object[] args) {
                if (name.equals("getCookieInfo")) return cookies.info((String) args[0]);
                return null;
            }
        };
    }

    private static final Map<WebSettings, InvocationHandler> SETTINGS =
            Collections.synchronizedMap(new WeakHashMap<WebSettings, InvocationHandler>());

    /**
     * A WebView's settings through the boundary: what the framework's
     * WebSettings has a method for goes to it (dark mode, safe browsing, off-
     * screen prerasterization, action mode items); the rest is kept here so the
     * application reads back what it set.
     */
    private static InvocationHandler settings(final WebSettings settings) {
        synchronized (SETTINGS) {
            InvocationHandler existing = SETTINGS.get(settings);
            if (existing != null) return existing;
            InvocationHandler made = new Handler() {
                private final Map<String, Object> mKept = new HashMap<>();

                @Override
                Object call(String name, Object[] args) throws Exception {
                    switch (name) {
                        case "setForceDarkBehavior":
                        case "setWillSuppressErrorPage":
                            mKept.put(name.substring(3), args[0]);
                            return null;
                        case "getForceDarkBehavior":
                            return value(name.substring(3), 2 /* PREFER_WEB_THEME_OVER_USER_AGENT_DARKENING */);
                        case "getWillSuppressErrorPage":
                            return value(name.substring(3), false);
                        default:
                            return framework(settings, name, args);
                    }
                }

                private Object value(String key, Object fallback) {
                    Object value = mKept.get(key);
                    return value != null ? value : fallback;
                }
            };
            SETTINGS.put(settings, made);
            return made;
        }
    }

    /** The same-named framework WebSettings method, if there is one. */
    private static Object framework(WebSettings settings, String name, Object[] args) throws Exception {
        for (Method method : WebSettings.class.getMethods()) {
            if (method.getName().equals(name)
                    && method.getParameterCount() == (args == null ? 0 : args.length)) {
                return method.invoke(settings, args);
            }
        }
        return null;
    }

    /**
     * A boundary object: answers by method name, with Object's own methods
     * kept sane. A lenient one logs a failure and answers nothing; another
     * throws it to the application, as Chromium's WebView would.
     */
    abstract static class Handler implements InvocationHandler {
        private final boolean mLenient;

        Handler() {
            this(true);
        }

        Handler(boolean lenient) {
            mLenient = lenient;
        }

        abstract Object call(String name, Object[] args) throws Exception;

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            switch (name) {
                case "equals":
                    return proxy == (args == null ? null : args[0]);
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "toString":
                    return "IDroidWebView." + getClass().getSimpleName();
                default:
                    break;
            }
            try {
                Object result = call(name, args);
                return result != null ? result : empty(method.getReturnType());
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            } catch (RuntimeException e) {
                if (!mLenient) throw e;
                Log.w(Host.TAG, "AndroidX WebKit " + name + ": " + e);
                return empty(method.getReturnType());
            }
        }

        private static Object empty(Class<?> type) {
            if (type == boolean.class) return false;
            if (type == int.class) return 0;
            if (type == long.class) return 0L;
            if (type == float.class) return 0F;
            if (type == double.class) return 0D;
            return null;
        }
    }
}
