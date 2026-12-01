// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.media.AudioFormat;
import android.speech.tts.SynthesisCallback;
import android.speech.tts.SynthesisRequest;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeechService;
import android.speech.tts.Voice;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Android's text-to-speech engine, spoken by the device (`speech`): the host
 * writes each utterance with one of its voices into 16-bit mono PCM, which
 * comes back in pieces (`speech.data`) that this service hands to Android's
 * SynthesisCallback, so speak() plays through Android's audio and
 * synthesizeToFile() writes a file. Each piece taken is acknowledged
 * (`speech.ack`), which paces the host. The voices and languages are the
 * host's list (SpeechVoices). Without a host that offers `speech`, an
 * utterance fails at once, and one the host stops answering fails after
 * WAIT_MS.
 */
public final class HostSpeech extends TextToSpeechService {
    /** How long the host may take to the first piece, and from one piece to the next. */
    private static final long WAIT_MS = 10_000;
    /** The audio's rate when the host sends none (an utterance without sound). */
    private static final int SAMPLE_RATE = 24_000;
    private static final AtomicInteger sNextId = new AtomicInteger(1);
    private static final Frame WAKE = new Frame(Frame.header("speech.wake"), null);
    private static final Frame LOST = new Frame(Frame.header("speech.lost"), null);

    /** The utterance being synthesized, which the host's pieces go to. */
    private static volatile Utterance sCurrent;

    /** What onLoadLanguage or onLoadVoice last loaded: ISO 639-2, ISO 3166 alpha-3 and variant. */
    private volatile String[] mLanguage;

    private static final class Utterance {
        final int id;
        final LinkedBlockingQueue<Frame> pieces = new LinkedBlockingQueue<>();
        volatile boolean stopped;

        Utterance(int id) {
            this.id = id;
        }
    }

    /** A piece or the end of an utterance, on the host link's reader thread. */
    static void deliver(Frame frame) {
        Utterance utterance = sCurrent;
        if (utterance != null && frame.header.optInt("id", -1) == utterance.id) utterance.pieces.offer(frame);
    }

    /** The host went away: the utterance stops waiting for it. */
    static void hostLost() {
        Utterance utterance = sCurrent;
        if (utterance != null) utterance.pieces.offer(LOST);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        voices().refresh();
    }

    private SpeechVoices voices() {
        return SpeechVoices.get(this);
    }

    @Override
    protected int onIsLanguageAvailable(String lang, String country, String variant) {
        return voices().availability(lang, country, variant);
    }

    @Override
    protected String[] onGetLanguage() {
        String[] language = mLanguage;
        if (language != null) return language;
        Locale device = Locale.getDefault();
        SpeechVoices.Entry voice = voices().best(device.getLanguage(), device.getCountry());
        List<SpeechVoices.Entry> all = voices().list();
        if (voice == null && !all.isEmpty()) voice = all.get(0);
        return voice == null ? new String[] {"", "", ""}
                : new String[] {voice.language, voice.country, voice.variant};
    }

    @Override
    protected int onLoadLanguage(String lang, String country, String variant) {
        int available = voices().availability(lang, country, variant);
        SpeechVoices.Entry voice = voices().best(lang, country);
        if (available >= TextToSpeech.LANG_AVAILABLE && voice != null) {
            mLanguage = new String[] {voice.language, voice.country,
                    available == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE ? variant : voice.variant};
        } else if (voices().list().isEmpty()) {
            // Called from onCreate on the main thread: ask, but do not wait.
            voices().refresh();
        }
        return available;
    }

    @Override
    public List<Voice> onGetVoices() {
        List<SpeechVoices.Entry> entries = voices().list();
        if (entries.isEmpty()) voices().refresh();
        List<Voice> voices = new ArrayList<>(entries.size());
        for (SpeechVoices.Entry entry : entries) {
            voices.add(new Voice(entry.id, entry.locale, entry.quality, Voice.LATENCY_NORMAL, false,
                    Collections.emptySet()));
        }
        return voices;
    }

    @Override
    public String onGetDefaultVoiceNameFor(String lang, String country, String variant) {
        SpeechVoices.Entry voice = voices().best(lang, country);
        return voice == null ? null : voice.id;
    }

    @Override
    public int onIsValidVoiceName(String voiceName) {
        return voices().named(voiceName) != null ? TextToSpeech.SUCCESS : TextToSpeech.ERROR;
    }

    @Override
    public int onLoadVoice(String voiceName) {
        SpeechVoices.Entry voice = voices().named(voiceName);
        if (voice == null) return TextToSpeech.ERROR;
        mLanguage = new String[] {voice.language, voice.country, voice.variant};
        return TextToSpeech.SUCCESS;
    }

    @Override
    protected void onStop() {
        Utterance utterance = sCurrent;
        if (utterance == null) return;
        utterance.stopped = true;
        utterance.pieces.offer(WAKE);
        stop(HostLink.get(this), utterance.id);
    }

    @Override
    protected void onSynthesizeText(SynthesisRequest request, SynthesisCallback callback) {
        CharSequence chars = request.getCharSequenceText();
        String text = chars == null ? "" : chars.toString();
        if (text.trim().isEmpty()) {
            if (callback.start(SAMPLE_RATE, AudioFormat.ENCODING_PCM_16BIT, 1) == TextToSpeech.SUCCESS) {
                callback.done();
            }
            return;
        }
        HostLink link = HostLink.get(this);
        if (!link.offers("speech")) {
            Log.w(HostLink.TAG, "speech: no host speaks");
            callback.error(TextToSpeech.ERROR_SERVICE);
            return;
        }
        // On the synthesis thread, which may wait for the host's list.
        if (voices().list().isEmpty()) voices().fetch();
        SpeechVoices.Entry voice = voices().named(request.getVoiceName());
        if (voice == null) voice = voices().best(request.getLanguage(), request.getCountry());
        Utterance utterance = new Utterance(sNextId.getAndIncrement());
        sCurrent = utterance;
        try {
            JSONObject header = Frame.header("speech.speak").put("id", utterance.id)
                    .put("rate", request.getSpeechRate()).put("pitch", request.getPitch());
            if (voice != null) {
                header.put("voice", voice.id).put("lang", voice.tag);
            } else {
                String tag = SpeechVoices.tag(request.getLanguage(), request.getCountry());
                if (!tag.isEmpty()) header.put("lang", tag);
            }
            if (!link.send(header, text.getBytes(StandardCharsets.UTF_8))) {
                callback.error(TextToSpeech.ERROR_SERVICE);
                return;
            }
            play(link, utterance, callback);
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "speech: " + e);
            callback.error(TextToSpeech.ERROR_SYNTHESIS);
        } finally {
            if (sCurrent == utterance) sCurrent = null;
        }
    }

    /** Hands the host's pieces to Android until the end, a stop, or no answer in time. */
    private static void play(HostLink link, Utterance utterance, SynthesisCallback callback)
            throws JSONException {
        boolean started = false;
        long taken = 0;
        while (true) {
            Frame frame;
            try {
                frame = utterance.pieces.poll(WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                frame = null;
            }
            // onStop told the host, and the callback answers nothing more.
            if (utterance.stopped) return;
            if (frame == null || frame == LOST) {
                Log.w(HostLink.TAG, frame == null ? "speech: the host did not answer" : "speech: the host went away");
                if (frame == null) stop(link, utterance.id);
                callback.error(frame == null ? TextToSpeech.ERROR_SYNTHESIS : TextToSpeech.ERROR_SERVICE);
                return;
            }
            if ("speech.done".equals(frame.type())) {
                String error = frame.header.optString("error", "");
                if (!error.isEmpty()) {
                    Log.w(HostLink.TAG, "speech: the host could not speak: " + error);
                    callback.error(TextToSpeech.ERROR_SYNTHESIS);
                } else if (started || callback.start(SAMPLE_RATE, AudioFormat.ENCODING_PCM_16BIT, 1)
                        == TextToSpeech.SUCCESS) {
                    callback.done();
                }
                return;
            }
            if (!started) {
                int rate = frame.header.optInt("hz", SAMPLE_RATE);
                if (callback.start(rate, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) {
                    stop(link, utterance.id);
                    return;
                }
                started = true;
            }
            byte[] audio = frame.body;
            // Whole samples, no more than the callback takes at once.
            int most = Math.max(2, callback.getMaxBufferSize() & ~1);
            for (int offset = 0; offset < audio.length; offset += most) {
                int length = Math.min(most, audio.length - offset);
                if (callback.audioAvailable(audio, offset, length) != TextToSpeech.SUCCESS) {
                    stop(link, utterance.id);
                    return;
                }
            }
            taken += audio.length;
            link.send(Frame.header("speech.ack").put("id", utterance.id).put("bytes", taken), null);
        }
    }

    private static void stop(HostLink link, int id) {
        try {
            link.send(Frame.header("speech.stop").put("id", id), null);
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "speech.stop: " + e);
        }
    }
}
