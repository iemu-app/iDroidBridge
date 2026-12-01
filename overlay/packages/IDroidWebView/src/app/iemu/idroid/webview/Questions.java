// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.net.http.SslCertificate;
import android.os.Bundle;
import android.webkit.HttpAuthHandler;
import android.webkit.SslErrorHandler;

import java.io.ByteArrayInputStream;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.function.BiConsumer;

/**
 * The handlers a WebViewClient answers the device's questions with: a
 * server's request for credentials and a certificate the device does not
 * trust. Each answers once; Android's default client cancels.
 */
final class Questions {
    private Questions() {}

    static final class Auth extends HttpAuthHandler {
        private final BiConsumer<String, Bundle> mSend;
        private final int mRequest;
        private boolean mAnswered;

        Auth(BiConsumer<String, Bundle> send, int request) {
            mSend = send;
            mRequest = request;
        }

        @Override
        public boolean useHttpAuthUsernamePassword() {
            return false;
        }

        @Override
        public void proceed(String username, String password) {
            answer(username == null ? "" : username, password == null ? "" : password);
        }

        @Override
        public void cancel() {
            answer(null, null);
        }

        private synchronized void answer(String user, String password) {
            if (mAnswered) return;
            mAnswered = true;
            Bundle extras = new Bundle();
            extras.putInt("req", mRequest);
            if (user != null) {
                extras.putString("user", user);
                extras.putString("password", password);
            }
            mSend.accept("authanswer", extras);
        }
    }

    static final class Ssl extends SslErrorHandler {
        private final BiConsumer<String, Bundle> mSend;
        private final int mRequest;
        private boolean mAnswered;

        Ssl(BiConsumer<String, Bundle> send, int request) {
            mSend = send;
            mRequest = request;
        }

        @Override
        public void proceed() {
            answer(true);
        }

        @Override
        public void cancel() {
            answer(false);
        }

        private synchronized void answer(boolean proceed) {
            if (mAnswered) return;
            mAnswered = true;
            Bundle extras = new Bundle();
            extras.putInt("req", mRequest);
            extras.putBoolean("proceed", proceed);
            mSend.accept("sslanswer", extras);
        }
    }

    /** The certificate of DER bytes; null for none or one that does not parse. */
    static SslCertificate certificate(byte[] der) {
        if (der == null || der.length == 0) return null;
        try {
            X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(der));
            return new SslCertificate(certificate);
        } catch (CertificateException | ClassCastException e) {
            return null;
        }
    }
}
