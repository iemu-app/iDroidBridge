// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;

import java.util.ArrayList;
import java.util.List;

/**
 * The activities a text-to-speech engine answers for HostSpeech: the voice
 * check (ACTION_CHECK_TTS_DATA) lists the host's voices' locales, the sample
 * text (ACTION_GET_SAMPLE_TEXT) is a sentence in the asked language, and
 * installing voice data (ACTION_INSTALL_TTS_DATA) has nothing to do, since the
 * device keeps its own voices.
 */
public final class SpeechDataActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent intent = getIntent();
        String action = intent.getAction();
        if (TextToSpeech.Engine.ACTION_CHECK_TTS_DATA.equals(action)) {
            SpeechVoices voices = SpeechVoices.get(this);
            // The host's list may have to be asked for, which waits.
            new Thread(() -> {
                List<SpeechVoices.Entry> entries = voices.list();
                if (entries.isEmpty()) entries = voices.fetch();
                ArrayList<String> available = new ArrayList<>();
                for (SpeechVoices.Entry entry : entries) {
                    String locale = entry.localeString();
                    if (!available.contains(locale)) available.add(locale);
                }
                Intent data = new Intent()
                        .putStringArrayListExtra(TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES, available)
                        .putStringArrayListExtra(TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES, new ArrayList<>());
                int result = available.isEmpty()
                        ? TextToSpeech.Engine.CHECK_VOICE_DATA_FAIL : TextToSpeech.Engine.CHECK_VOICE_DATA_PASS;
                runOnUiThread(() -> {
                    setResult(result, data);
                    finish();
                });
            }, "idroid-host-speech-check").start();
            return;
        }
        if (TextToSpeech.Engine.ACTION_GET_SAMPLE_TEXT.equals(action)) {
            String sample = sample(intent.getStringExtra("language"), intent.getStringExtra("country"));
            if (sample != null) {
                setResult(TextToSpeech.LANG_AVAILABLE,
                        new Intent().putExtra(TextToSpeech.Engine.EXTRA_SAMPLE_TEXT, sample));
            } else {
                // The caller falls back to a sample of its own.
                setResult(TextToSpeech.LANG_NOT_SUPPORTED);
            }
        }
        finish();
    }

    /** A sentence in the language (ISO 639-2 or two letters), or null for one this has none in. */
    private static String sample(String language, String country) {
        String region = SpeechVoices.iso3Country(country);
        switch (SpeechVoices.iso3Language(language)) {
            case "eng":
                return "This is an example of speech synthesis.";
            case "zho":
                return "TWN".equals(region) || "HKG".equals(region) || "MAC".equals(region)
                        ? "這是語音合成的範例。" : "这是语音合成的示例。";
            case "jpn":
                return "これは音声合成の例です。";
            default:
                return null;
        }
    }
}
