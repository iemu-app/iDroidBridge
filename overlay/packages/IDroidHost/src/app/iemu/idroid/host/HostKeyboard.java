// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.inputmethodservice.InputMethodService;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.CursorAnchorInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The device's own keyboard as Android's input method. The host shows its
 * keyboard while an editor has focus and sends what the person types; this
 * service applies it to the editor and reports the editor's text around the
 * cursor back. Its own window is an empty strip as tall as the part of the
 * guest's screen the device's keyboard covers, so applications move their
 * editor above it.
 */
public final class HostKeyboard extends InputMethodService {
    private static final int CONTEXT = 1000;
    private static final String PREFERENCES = "keyboard";
    private static final String SELECTED_ONCE = "selected_once";

    private static HostKeyboard sRunning;
    /** The height the host last asked for, which a new instance starts with. */
    private static int sHeight;

    private HostLink mLink;
    private View mStrip;
    private boolean mEditing;
    /** The last edit the host sent that this service applied. */
    private int mSequence;
    private int mSelectionStart = -1;
    private int mSelectionEnd = -1;

    static HostKeyboard running() {
        return sRunning;
    }

    /**
     * This is the image's only input method and its default (method.xml's
     * isDefault), which Android enables and selects by itself. Once per
     * guest, when a host offers its keyboard, this makes sure it is enabled
     * and selected, for settings that name another; the person's own choice
     * in Android stands after that.
     */
    static void selectOnce(Context context) {
        SharedPreferences preferences =
                context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        if (preferences.getBoolean(SELECTED_ONCE, false)) return;
        String id = new ComponentName(context, HostKeyboard.class).flattenToShortString();
        ContentResolver resolver = context.getContentResolver();
        String enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_INPUT_METHODS);
        boolean listed = false;
        if (enabled != null && !enabled.isEmpty()) {
            for (String entry : enabled.split(":")) {
                if (entry.split(";")[0].equals(id)) listed = true;
            }
        }
        if (!listed) {
            Settings.Secure.putString(resolver, Settings.Secure.ENABLED_INPUT_METHODS,
                    enabled == null || enabled.isEmpty() ? id : enabled + ":" + id);
        }
        Settings.Secure.putString(resolver, Settings.Secure.DEFAULT_INPUT_METHOD, id);
        preferences.edit().putBoolean(SELECTED_ONCE, true).apply();
        Log.i(HostLink.TAG, "selected the host keyboard");
    }

    @Override
    public void onCreate() {
        super.onCreate();
        mLink = HostLink.get(this);
        sRunning = this;
    }

    @Override
    public void onDestroy() {
        if (sRunning == this) sRunning = null;
        super.onDestroy();
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        return false;
    }

    @Override
    public boolean onEvaluateInputViewShown() {
        super.onEvaluateInputViewShown();
        return true;
    }

    @Override
    public View onCreateInputView() {
        mStrip = new View(this);
        mStrip.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, sHeight));
        return mStrip;
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        mEditing = true;
        mSelectionStart = info.initialSelStart;
        mSelectionEnd = info.initialSelEnd;
        InputConnection connection = getCurrentInputConnection();
        try {
            JSONObject header = Frame.header("ime.start")
                    .put("inputType", info.inputType)
                    .put("imeOptions", info.imeOptions)
                    .put("action", info.imeOptions & EditorInfo.IME_MASK_ACTION)
                    .put("seq", mSequence);
            if (info.actionLabel != null) header.put("actionLabel", info.actionLabel.toString());
            if (info.hintText != null) header.put("hint", info.hintText.toString());
            putContext(header, connection);
            mLink.send(header, null);
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "ime.start: " + e);
        }
        if (connection != null) {
            connection.requestCursorUpdates(InputConnection.CURSOR_UPDATE_MONITOR
                    | InputConnection.CURSOR_UPDATE_IMMEDIATE);
        }
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        super.onFinishInputView(finishingInput);
        if (!mEditing) return;
        mEditing = false;
        mLink.send(Frame.header("ime.hide"), null);
    }

    @Override
    public void onUpdateSelection(int oldSelStart, int oldSelEnd, int newSelStart, int newSelEnd,
            int candidatesStart, int candidatesEnd) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd,
                candidatesStart, candidatesEnd);
        if (!mEditing) return;
        mSelectionStart = newSelStart;
        mSelectionEnd = newSelEnd;
        try {
            JSONObject header = Frame.header("ime.selection").put("seq", mSequence);
            int contextStart = putContext(header, getCurrentInputConnection());
            if (candidatesStart >= 0 && candidatesEnd >= candidatesStart && contextStart >= 0) {
                header.put("composing", new JSONArray()
                        .put(candidatesStart - contextStart).put(candidatesEnd - contextStart));
            }
            mLink.send(header, null);
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "ime.selection: " + e);
        }
    }

    @Override
    public void onUpdateCursorAnchorInfo(CursorAnchorInfo info) {
        float left = info.getInsertionMarkerHorizontal();
        if (!mEditing || Float.isNaN(left)) return;
        RectF marker = new RectF(left, info.getInsertionMarkerTop(),
                left + 1, info.getInsertionMarkerBottom());
        Matrix matrix = info.getMatrix();
        if (matrix != null) matrix.mapRect(marker);
        try {
            mLink.send(Frame.header("ime.cursor")
                    .put("x", Math.round(marker.left)).put("y", Math.round(marker.top))
                    .put("w", Math.max(1, Math.round(marker.width())))
                    .put("h", Math.max(1, Math.round(marker.height()))), null);
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "ime.cursor: " + e);
        }
    }

    /**
     * Puts the text before, in and after the selection into `header` and
     * answers where `before` starts in the editor, or -1 when unknown.
     */
    private int putContext(JSONObject header, InputConnection connection) throws JSONException {
        CharSequence before = null, selected = null, after = null;
        if (connection != null) {
            before = connection.getTextBeforeCursor(CONTEXT, 0);
            selected = connection.getSelectedText(0);
            after = connection.getTextAfterCursor(CONTEXT, 0);
        }
        String beforeText = before == null ? "" : before.toString();
        header.put("before", beforeText)
                .put("selected", selected == null ? "" : selected.toString())
                .put("after", after == null ? "" : after.toString());
        int start = Math.min(mSelectionStart, mSelectionEnd);
        return start < 0 ? -1 : start - beforeText.length();
    }

    /** Applies one message of the host's, on the main thread. */
    static void apply(Frame frame) {
        String type = frame.type();
        if ("ime.height".equals(type)) {
            sHeight = Math.max(0, frame.header.optInt("px", 0));
            HostKeyboard keyboard = sRunning;
            if (keyboard != null && keyboard.mStrip != null) {
                ViewGroup.LayoutParams params = keyboard.mStrip.getLayoutParams();
                if (params != null && params.height != sHeight) {
                    params.height = sHeight;
                    keyboard.mStrip.setLayoutParams(params);
                }
            }
            return;
        }
        HostKeyboard keyboard = sRunning;
        if (keyboard != null) keyboard.edit(frame);
    }

    private void edit(Frame frame) {
        JSONObject header = frame.header;
        String type = frame.type();
        if ("ime.dismissed".equals(type)) {
            if (mEditing) requestHideSelf(0);
            return;
        }
        mSequence = Math.max(mSequence, header.optInt("seq", mSequence));
        InputConnection connection = getCurrentInputConnection();
        if (connection == null) return;
        switch (type) {
            case "ime.commit": {
                String text = header.optString("text", "");
                if ("\n".equals(text)) {
                    sendKeyChar('\n');
                } else if (!text.isEmpty()) {
                    connection.commitText(text, 1);
                }
                break;
            }
            case "ime.compose":
                connection.setComposingText(header.optString("text", ""), 1);
                break;
            case "ime.finish":
                connection.finishComposingText();
                break;
            case "ime.replace":
                connection.beginBatchEdit();
                connection.finishComposingText();
                connection.deleteSurroundingText(Math.max(0, header.optInt("before", 0)),
                        Math.max(0, header.optInt("after", 0)));
                connection.commitText(header.optString("text", ""), 1);
                connection.endBatchEdit();
                break;
            case "ime.delete":
                sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL);
                break;
            case "ime.key": {
                int code = header.optInt("code", KeyEvent.KEYCODE_UNKNOWN);
                int meta = header.optInt("meta", 0);
                if (code == KeyEvent.KEYCODE_UNKNOWN) break;
                long now = SystemClock.uptimeMillis();
                connection.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta));
                connection.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, meta));
                break;
            }
            default:
                break;
        }
    }
}
