// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.util.Log;
import android.util.SparseArray;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The system chooser (config_chooserActivity). With a host that offers its
 * share sheet, the sheet is the chooser: the activities that take the shared
 * intent go to the host as targets beside the device's own, and the host
 * answers with the one the person picked, which starts as the sharing
 * application would have started it, its grants included. Without one, a
 * plain list of the same targets.
 */
public final class ChooserActivity extends Activity {
    private static final int ICON_SIZE = 120;
    private static final int GRANT_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;

    /** Open sessions by number, on the main thread. */
    private static final SparseArray<ChooserActivity> sSessions = new SparseArray<>();
    private static int sNextSession = 1;

    private static final class Target {
        final Intent intent;
        final CharSequence label;
        final Drawable icon;

        Target(Intent intent, CharSequence label, Drawable icon) {
            this.intent = intent;
            this.label = label;
            this.icon = icon;
        }
    }

    private final List<Target> mTargets = new ArrayList<>();
    private IntentSender mChosenSender;
    private int mSession;
    private boolean mDone;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent chooser = getIntent();
        Intent shared = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        if (shared == null) {
            finish();
            return;
        }
        shared = new Intent(shared);
        shared.addFlags(chooser.getFlags() & GRANT_FLAGS);
        if (shared.getClipData() == null && chooser.getClipData() != null) {
            shared.setClipData(chooser.getClipData());
        }
        mChosenSender = chooser.getParcelableExtra(
                Intent.EXTRA_CHOSEN_COMPONENT_INTENT_SENDER, IntentSender.class);
        collectTargets(chooser, shared);
        CharSequence title = chooser.getCharSequenceExtra(Intent.EXTRA_TITLE);

        HostLink link = HostLink.get(this);
        if (!link.offers("sharesheet")) {
            showList(title);
            return;
        }
        mSession = sNextSession++;
        sSessions.put(mSession, this);
        final Intent content = shared;
        new Thread(() -> {
            try {
                JSONObject header;
                byte[] body;
                ByteArrayOutputStream icons = new ByteArrayOutputStream();
                JSONArray targets = new JSONArray();
                for (int i = 0; i < mTargets.size(); i++) {
                    byte[] png = png(mTargets.get(i).icon);
                    icons.write(png);
                    targets.put(new JSONObject().put("id", i)
                            .put("label", mTargets.get(i).label.toString()).put("icon", png.length));
                }
                SharePayload payload;
                try {
                    payload = SharePayload.collect(this, content, "share.sheet",
                            Frame.MAX_BODY - icons.size());
                } catch (SharePayload.TooLarge e) {
                    payload = SharePayload.textOnly(content, "share.sheet");
                }
                header = payload.header.put("session", mSession).put("targets", targets);
                if (title != null) header.put("title", title.toString());
                ByteArrayOutputStream all = new ByteArrayOutputStream();
                all.write(payload.body);
                icons.writeTo(all);
                body = all.toByteArray();
                if (!link.send(header, body)) runOnUiThread(() -> showList(title));
            } catch (IOException | JSONException | SecurityException e) {
                Log.w(HostLink.TAG, "chooser: " + e);
                runOnUiThread(() -> showList(title));
            }
        }, "idroid-host-chooser").start();
    }

    @Override
    protected void onDestroy() {
        if (mSession != 0 && sSessions.get(mSession) == this) {
            sSessions.remove(mSession);
            if (!mDone) {
                try {
                    HostLink.get(this).send(
                            Frame.header("share.dismiss").put("session", mSession), null);
                } catch (JSONException e) {
                    Log.w(HostLink.TAG, "share.dismiss: " + e);
                }
            }
        }
        super.onDestroy();
    }

    /** The host's answer, on the main thread. */
    static void deliver(Frame frame) {
        ChooserActivity chooser = sSessions.get(frame.header.optInt("session", 0));
        if (chooser == null) return;
        if ("share.pick".equals(frame.type())) {
            chooser.launch(frame.header.optInt("target", -1));
        } else {
            chooser.mDone = true;
            chooser.finish();
        }
    }

    /** The host went away: every open sheet falls back to the list. */
    static void hostLost() {
        for (int i = 0; i < sSessions.size(); i++) {
            ChooserActivity chooser = sSessions.valueAt(i);
            chooser.mDone = true;
            chooser.showList(chooser.getIntent().getCharSequenceExtra(Intent.EXTRA_TITLE));
        }
        sSessions.clear();
    }

    private void collectTargets(Intent chooser, Intent shared) {
        PackageManager pm = getPackageManager();
        Set<ComponentName> excluded = new HashSet<>();
        ComponentName[] listed = chooser.getParcelableArrayExtra(
                Intent.EXTRA_EXCLUDE_COMPONENTS, ComponentName.class);
        if (listed != null) excluded.addAll(Arrays.asList(listed));

        Intent[] initial = chooser.getParcelableArrayExtra(Intent.EXTRA_INITIAL_INTENTS, Intent.class);
        if (initial != null) {
            for (Intent intent : initial) {
                ResolveInfo info = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
                if (info == null || info.activityInfo == null) continue;
                Intent explicit = new Intent(intent).setComponent(component(info));
                mTargets.add(new Target(explicit, info.loadLabel(pm), info.loadIcon(pm)));
            }
        }
        List<Target> found = new ArrayList<>();
        for (ResolveInfo info : pm.queryIntentActivities(shared, PackageManager.MATCH_DEFAULT_ONLY)) {
            ComponentName name = component(info);
            if (name.getPackageName().equals(getPackageName()) || excluded.contains(name)) continue;
            found.add(new Target(new Intent(shared).setComponent(name),
                    info.loadLabel(pm), info.loadIcon(pm)));
        }
        Collator collator = Collator.getInstance();
        found.sort((a, b) -> collator.compare(a.label.toString(), b.label.toString()));
        mTargets.addAll(found);
    }

    private static ComponentName component(ResolveInfo info) {
        return new ComponentName(info.activityInfo.packageName, info.activityInfo.name);
    }

    private static byte[] png(Drawable icon) {
        Bitmap bitmap = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        icon.setBounds(0, 0, ICON_SIZE, ICON_SIZE);
        icon.draw(canvas);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        bitmap.recycle();
        return out.toByteArray();
    }

    private void showList(CharSequence title) {
        if (isFinishing()) return;
        if (mTargets.isEmpty()) {
            finish();
            return;
        }
        CharSequence[] labels = new CharSequence[mTargets.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = mTargets.get(i).label;
        new AlertDialog.Builder(this)
                .setTitle(title != null ? title : getText(R.string.chooser_title))
                .setItems(labels, (dialog, which) -> launch(which))
                .setOnCancelListener(dialog -> finish())
                .show();
    }

    private void launch(int index) {
        mDone = true;
        if (index < 0 || index >= mTargets.size()) {
            finish();
            return;
        }
        Intent intent = mTargets.get(index).intent;
        try {
            startActivityAsCaller(intent, null, false, getUserId());
        } catch (RuntimeException e) {
            Log.w(HostLink.TAG, "chooser launch: " + e);
        }
        if (mChosenSender != null) {
            try {
                mChosenSender.sendIntent(this, RESULT_OK,
                        new Intent().putExtra(Intent.EXTRA_CHOSEN_COMPONENT, intent.getComponent()),
                        null, null);
            } catch (IntentSender.SendIntentException e) {
                Log.w(HostLink.TAG, "chosen component: " + e);
            }
        }
        finish();
    }
}
