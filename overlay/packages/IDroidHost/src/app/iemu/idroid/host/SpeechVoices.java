// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.Context;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IllformedLocaleException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The device's voices as the host last listed them (`speech.voices`), in the
 * host's order: the first voice of a language or of a locale is its default.
 * The list is kept in device-protected storage, so the engine knows its
 * languages before the host connects after a boot, and the host is asked
 * again on each connection and when its voices change. Reads never wait for
 * the host; only fetch() does, within a timeout.
 */
final class SpeechVoices {
    private static final String FILE = "speech-voices.json";
    private static final long TIMEOUT_MS = 5_000;

    /** One voice of the host's, with its locale in Android's codes. */
    static final class Entry {
        /** The host's identifier, which is the Android voice's name. */
        final String id;
        /** BCP 47, as the host has it. */
        final String tag;
        final Locale locale;
        /** Android's Voice.QUALITY_*. */
        final int quality;
        /** ISO 639-2, ISO 3166 alpha-3 (or empty) and the variant, as TextToSpeechService passes them. */
        final String language;
        final String country;
        final String variant;

        Entry(String id, String tag, Locale locale, int quality, String language, String country,
                String variant) {
            this.id = id;
            this.tag = tag;
            this.locale = locale;
            this.quality = quality;
            this.language = language;
            this.country = country;
            this.variant = variant;
        }

        /** "lan-COU-variant", as ACTION_CHECK_TTS_DATA lists a voice. */
        String localeString() {
            StringBuilder text = new StringBuilder(language);
            if (!country.isEmpty()) text.append('-').append(country);
            if (!variant.isEmpty()) text.append('-').append(variant);
            return text.toString();
        }
    }

    private static SpeechVoices sInstance;
    private static Map<String, String> sLanguages;
    private static Map<String, String> sCountries;

    private final Context mContext;
    private final AtomicFile mFile;
    private final ExecutorService mWorker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean mQueued = new AtomicBoolean();
    private volatile List<Entry> mVoices;

    static synchronized SpeechVoices get(Context context) {
        if (sInstance == null) sInstance = new SpeechVoices(context.getApplicationContext());
        return sInstance;
    }

    private SpeechVoices(Context context) {
        mContext = context;
        mFile = new AtomicFile(new File(context.createDeviceProtectedStorageContext().getFilesDir(), FILE));
    }

    /** The voices, from memory or the stored list; empty before a host ever listed them. */
    List<Entry> list() {
        List<Entry> voices = mVoices;
        if (voices != null) return voices;
        synchronized (this) {
            if (mVoices == null) mVoices = read();
            return mVoices;
        }
    }

    /** Asks the host for its voices on a thread of this class's; one request waits at most. */
    void refresh() {
        if (!mQueued.compareAndSet(false, true)) return;
        mWorker.execute(() -> {
            mQueued.set(false);
            fetch();
        });
    }

    /**
     * Asks the host for its voices and waits for them, at most TIMEOUT_MS;
     * the list there was when no host offers `speech` or it does not answer.
     * Only for a thread that may wait.
     */
    List<Entry> fetch() {
        HostLink link = HostLink.get(mContext);
        if (!link.offers("speech")) return list();
        try {
            Frame reply = link.request(Frame.header("speech.voices"), null, TIMEOUT_MS);
            JSONArray voices = reply.header.optJSONArray("voices");
            List<Entry> entries = parse(voices == null ? new JSONArray() : voices);
            mVoices = entries;
            write(voices == null ? "[]" : voices.toString());
            return entries;
        } catch (IOException e) {
            Log.w(HostLink.TAG, "speech voices: " + e.getMessage());
            return list();
        }
    }

    /** The voice named `name`, or null. */
    Entry named(String name) {
        if (name == null || name.isEmpty()) return null;
        for (Entry voice : list()) {
            if (voice.id.equals(name)) return voice;
        }
        return null;
    }

    /**
     * The default voice of a language and country (ISO 639-2 and 3166 alpha-3,
     * or the two-letter codes): the first of the locale, else the first of the
     * language; null without one.
     */
    Entry best(String language, String country) {
        String wanted = iso3Language(language);
        String region = iso3Country(country);
        Entry first = null;
        for (Entry voice : list()) {
            if (!voice.language.equalsIgnoreCase(wanted)) continue;
            if (!region.isEmpty() && voice.country.equalsIgnoreCase(region)) return voice;
            if (first == null) first = voice;
        }
        return first;
    }

    /** TextToSpeech.LANG_* for a language, country and variant, as onIsLanguageAvailable answers. */
    int availability(String language, String country, String variant) {
        String wanted = iso3Language(language);
        String region = iso3Country(country);
        String kind = variant == null ? "" : variant;
        int found = TextToSpeech.LANG_NOT_SUPPORTED;
        for (Entry voice : list()) {
            if (!voice.language.equalsIgnoreCase(wanted)) continue;
            found = Math.max(found, TextToSpeech.LANG_AVAILABLE);
            if (region.isEmpty() || !voice.country.equalsIgnoreCase(region)) continue;
            found = Math.max(found, TextToSpeech.LANG_COUNTRY_AVAILABLE);
            if (!kind.isEmpty() && voice.variant.equalsIgnoreCase(kind)) {
                return TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE;
            }
        }
        return found;
    }

    /** A BCP 47 tag for a language and country in Android's codes, for a locale no voice has. */
    static String tag(String language, String country) {
        String code = twoLetter(language, true);
        if (code.isEmpty()) return "";
        String region = twoLetter(country, false);
        return region.isEmpty() ? code : code + "-" + region;
    }

    /** ISO 639-2 for a language code of two or three letters. */
    static String iso3Language(String code) {
        if (code == null || code.length() != 2) return code == null ? "" : code;
        try {
            return new Locale.Builder().setLanguage(code).build().getISO3Language();
        } catch (IllformedLocaleException | MissingResourceException e) {
            return code;
        }
    }

    /** ISO 3166 alpha-3 for a country code of two or three letters. */
    static String iso3Country(String code) {
        if (code == null || code.length() != 2) return code == null ? "" : code;
        try {
            return new Locale.Builder().setRegion(code).build().getISO3Country();
        } catch (IllformedLocaleException | MissingResourceException e) {
            return code;
        }
    }

    /** The two-letter code of an ISO 639-2 language or 3166 alpha-3 country; codes of other lengths stay. */
    private static String twoLetter(String code, boolean language) {
        if (code == null || code.length() != 3) return code == null ? "" : code;
        Map<String, String> codes = codes(language);
        String found = codes.get(language ? code.toLowerCase(Locale.ROOT) : code.toUpperCase(Locale.ROOT));
        return found != null ? found : language ? code : "";
    }

    private static synchronized Map<String, String> codes(boolean language) {
        if (sLanguages == null) {
            Map<String, String> languages = new HashMap<>();
            for (String code : Locale.getISOLanguages()) {
                try {
                    languages.putIfAbsent(new Locale.Builder().setLanguage(code).build().getISO3Language(), code);
                } catch (IllformedLocaleException | MissingResourceException e) {
                    // Not a code Android's locales know.
                }
            }
            Map<String, String> countries = new HashMap<>();
            for (String code : Locale.getISOCountries()) {
                try {
                    countries.putIfAbsent(new Locale.Builder().setRegion(code).build().getISO3Country(), code);
                } catch (IllformedLocaleException | MissingResourceException e) {
                    // Not a code Android's locales know.
                }
            }
            sLanguages = languages;
            sCountries = countries;
        }
        return language ? sLanguages : sCountries;
    }

    private static List<Entry> parse(JSONArray voices) {
        List<Entry> entries = new ArrayList<>();
        for (int i = 0; i < voices.length(); i++) {
            JSONObject voice = voices.optJSONObject(i);
            if (voice == null) continue;
            String id = voice.optString("id", "");
            String tag = voice.optString("lang", "");
            if (id.isEmpty() || tag.isEmpty()) continue;
            Locale locale = Locale.forLanguageTag(tag);
            if (locale.getLanguage().isEmpty()) continue;
            String language;
            String country;
            try {
                language = locale.getISO3Language();
                country = locale.getISO3Country();
            } catch (MissingResourceException e) {
                continue;
            }
            entries.add(new Entry(id, tag, locale, voice.optInt("quality", Voice.QUALITY_NORMAL), language,
                    country, locale.getVariant()));
        }
        return Collections.unmodifiableList(entries);
    }

    private List<Entry> read() {
        try {
            return parse(new JSONArray(new String(mFile.readFully(), StandardCharsets.UTF_8)));
        } catch (FileNotFoundException e) {
            return Collections.emptyList();
        } catch (IOException | JSONException e) {
            Log.w(HostLink.TAG, "speech voices: the stored list is unreadable: " + e.getMessage());
            return Collections.emptyList();
        }
    }

    private void write(String voices) {
        FileOutputStream out = null;
        try {
            out = mFile.startWrite();
            out.write(voices.getBytes(StandardCharsets.UTF_8));
            mFile.finishWrite(out);
        } catch (IOException e) {
            if (out != null) mFile.failWrite(out);
            Log.w(HostLink.TAG, "speech voices: could not be stored: " + e.getMessage());
        }
    }
}
