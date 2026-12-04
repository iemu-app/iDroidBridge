// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.content.Intent;
import android.net.Uri;
import android.webkit.JsPromptResult;
import android.webkit.MimeTypeMap;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * What the device asks an application on a page's behalf (host services
 * `webview.api`), in the forms Android's WebView hands its clients: a page's
 * dialog, a file chooser, a camera or microphone, and the end of the page's
 * process. Each answers once.
 */
final class Prompts {
    private Prompts() {}

    /** A dialog's answer: whether it was confirmed, and a prompt's text. */
    interface DialogAnswer {
        void answered(boolean confirmed, String text);
    }

    /** The JsPromptResult (a JsResult for alert and confirm) the client confirms or cancels. */
    static JsPromptResult dialog(DialogAnswer answer) {
        boolean[] done = {false};
        return new JsPromptResult(result -> {
            synchronized (done) {
                if (done[0]) return;
                done[0] = true;
            }
            JsPromptResult prompt = (JsPromptResult) result;
            answer.answered(prompt.getResult(), prompt.getResult() ? prompt.getStringResult() : null);
        });
    }

    /** Whether `client` has its own `name` rather than its framework class's. */
    static boolean overrides(Object client, Class<?> framework, String name, Class<?>... types) {
        if (client == null) return false;
        try {
            return client.getClass().getMethod(name, types).getDeclaringClass() != framework;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    /** A page's request for the camera or the microphone (WebChromeClient.onPermissionRequest). */
    static final class Permission extends PermissionRequest {
        private final Uri mOrigin;
        private final String[] mResources;
        private final Consumer<String[]> mAnswer;
        private boolean mAnswered;

        /** `answer` takes what the application granted, null for a refusal. */
        Permission(Uri origin, String[] resources, Consumer<String[]> answer) {
            mOrigin = origin;
            mResources = resources;
            mAnswer = answer;
        }

        @Override
        public Uri getOrigin() {
            return mOrigin;
        }

        @Override
        public String[] getResources() {
            return mResources.clone();
        }

        @Override
        public void grant(String[] resources) {
            answer(resources == null ? new String[0] : resources);
        }

        @Override
        public void deny() {
            answer(null);
        }

        private synchronized void answer(String[] granted) {
            if (mAnswered) return;
            mAnswered = true;
            mAnswer.accept(granted);
        }
    }

    /** A file input's request, as WebChromeClient.onShowFileChooser describes it. */
    static final class FileChooser extends WebChromeClient.FileChooserParams {
        private final int mMode;
        private final String[] mAccept;
        private final boolean mCapture;

        FileChooser(boolean multiple, boolean directory, String[] accept, boolean capture) {
            mMode = directory ? MODE_OPEN_FOLDER : multiple ? MODE_OPEN_MULTIPLE : MODE_OPEN;
            mAccept = accept.length == 0 ? new String[] {""} : accept;
            mCapture = capture;
        }

        @Override
        public int getMode() {
            return mMode;
        }

        @Override
        public String[] getAcceptTypes() {
            return mAccept.clone();
        }

        @Override
        public boolean isCaptureEnabled() {
            return mCapture;
        }

        @Override
        public CharSequence getTitle() {
            return null;
        }

        @Override
        public String getFilenameHint() {
            return null;
        }

        /** As Chromium's: ACTION_GET_CONTENT for the accepted types, openable, several when the input takes them. */
        @Override
        public Intent createIntent() {
            List<String> types = new ArrayList<>();
            for (String accept : mAccept) {
                for (String part : accept.split(",")) {
                    String type = part.trim();
                    if (type.startsWith(".")) type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(type.substring(1));
                    if (type != null && !type.isEmpty() && !types.contains(type)) types.add(type);
                }
            }
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(types.size() == 1 ? types.get(0) : "*/*");
            if (types.size() > 1) intent.putExtra(Intent.EXTRA_MIME_TYPES, types.toArray(new String[0]));
            if (mMode == MODE_OPEN_MULTIPLE) intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            return intent;
        }
    }

    /**
     * The end of the page's process: the device ended it (it says no more),
     * which Android reports as a process the system killed.
     */
    static final class Gone extends RenderProcessGoneDetail {
        @Override
        public boolean didCrash() {
            return false;
        }

        @Override
        public int rendererPriorityAtExit() {
            return WebView.RENDERER_PRIORITY_IMPORTANT;
        }
    }

    /** The Android resources of the device's capture kinds ("video", "audio"). */
    static String[] resources(List<String> kinds) {
        List<String> resources = new ArrayList<>();
        if (kinds.contains("video")) resources.add(PermissionRequest.RESOURCE_VIDEO_CAPTURE);
        if (kinds.contains("audio")) resources.add(PermissionRequest.RESOURCE_AUDIO_CAPTURE);
        return resources.toArray(new String[0]);
    }

    /** Whether `granted` holds every one of `asked`. */
    static boolean covers(String[] granted, String[] asked) {
        return granted != null && Arrays.asList(granted).containsAll(Arrays.asList(asked));
    }
}
