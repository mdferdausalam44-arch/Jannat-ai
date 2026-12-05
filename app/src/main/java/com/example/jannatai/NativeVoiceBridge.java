package com.example.jannatai;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.speech.tts.UtteranceProgressListener;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Locale;

public class NativeVoiceBridge {
    private final Activity activity;
    private final WebView webView;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private SpeechRecognizer recognizer;
    private TextToSpeech textToSpeech;
    private boolean ttsReady = false;
    private boolean pendingListening = false;
    private boolean destroyed = false;

    // Ignore callbacks from older recognition and TTS sessions.
    private long recognitionSession = 0;
    private long utteranceSequence = 0;
    private String activeUtteranceId = null;

    // Keep the latest reply if Android TTS is still initializing.
    private String pendingText;
    private String pendingLanguage;
    private float pendingRate;
    private float pendingPitch;
public NativeVoiceBridge(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;

        textToSpeech = new TextToSpeech(activity, status -> {
            if (status == TextToSpeech.SUCCESS && !destroyed && textToSpeech != null) {
                ttsReady = true;
                textToSpeech.setOnUtteranceProgressListener(
                        new UtteranceProgressListener() {
                            @Override
                            public void onStart(String utteranceId) {
                                if (utteranceId.equals(activeUtteranceId)) {
                                    sendEvent("onStatus", "speaking");
                                }
                            }

                            @Override
                            public void onDone(String utteranceId) {
                                if (utteranceId.equals(activeUtteranceId)) {
                                    activeUtteranceId = null;
                                    sendEvent("onUtteranceDone", utteranceId);
                                }
                            }

                            @Override
                            public void onError(String utteranceId) {
                                if (utteranceId.equals(activeUtteranceId)) {
                                    activeUtteranceId = null;
                                    sendEvent("onUtteranceError", utteranceId);
                                }
                            }

                            @Override
                            public void onStop(String utteranceId, boolean interrupted) {
                                if (!interrupted && utteranceId.equals(activeUtteranceId)) {
                                    activeUtteranceId = null;
                                    sendEvent("onStatus", "idle");
                                }
                            }
                        }
                );

                if (pendingText != null) {
                    String text = pendingText;
                    String language = pendingLanguage;
                    float rate = pendingRate;
                    float pitch = pendingPitch;

                    pendingText = null;
                    pendingLanguage = null;
                    speakNow(text, language, rate, pitch);
                }
            } else if (!destroyed) {
                sendEvent("onError", "tts_initialization_failed");
            }
        });
    }

    @JavascriptInterface
    public void startListening() {
        handler.post(() -> {
            if (destroyed) return;

            // Invalidate and dispose of any previous recognition session immediately.
            recognitionSession++;
            if (recognizer != null) {
                try {
                    recognizer.cancel();
                } catch (Exception ignored) {}
                recognizer.destroy();
                recognizer = null;
            }

            // A new listening session cancels any reply waiting for TTS.
            pendingText = null;
            pendingLanguage = null;

            // Invalidate the previous TTS callback before stopping playback.
            activeUtteranceId = null;
            utteranceSequence++;
            if (textToSpeech != null && ttsReady) {
                textToSpeech.stop();
            }

            if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                pendingListening = true;
                if (activity instanceof MainActivity) {
                    ((MainActivity) activity).requestNativeMicPermission();
                }
                return;
            }

            startRecognition();
        });
    }

    private void startRecognition() {
        if (destroyed) return;

        final long sessionId = ++recognitionSession;

        if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
            sendEvent("onError", "recognition_unavailable");
            return;
        }

        try {
            if (recognizer != null) {
                recognizer.destroy();
                recognizer = null;
            }

            recognizer = SpeechRecognizer.createSpeechRecognizer(activity);
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override
                public void onReadyForSpeech(Bundle params) {
                    if (sessionId == recognitionSession) {
                        sendEvent("onStatus", "listening");
                    }
                }

                @Override
                public void onBeginningOfSpeech() {
                    if (sessionId == recognitionSession) {
                        sendEvent("onStatus", "hearing");
                    }
                }

                @Override
                public void onRmsChanged(float rmsdB) {}

                @Override
                public void onBufferReceived(byte[] buffer) {}

                @Override
                public void onEndOfSpeech() {
                    if (sessionId == recognitionSession) {
                        sendEvent("onStatus", "processing");
                    }
                }

                @Override
                public void onError(int error) {
                    if (sessionId == recognitionSession) {
                        sendEvent("onError", "speech_error_" + error);
                    }
                }

                @Override
                public void onResults(Bundle results) {
                    if (sessionId != recognitionSession) return;

                    ArrayList<String> matches =
                            results.getStringArrayList(
                                    SpeechRecognizer.RESULTS_RECOGNITION
                            );

                    if (matches != null && !matches.isEmpty()) {
                        sendEvent("onResult", matches.get(0));
                    } else {
                        sendEvent("onError", "no_speech_result");
                    }
                }

                @Override
                public void onPartialResults(Bundle partialResults) {}

                @Override
                public void onEvent(int eventType, Bundle params) {}
            });

            Intent intent = new Intent(
                    RecognizerIntent.ACTION_RECOGNIZE_SPEECH
            );
            intent.putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            );
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);

            if (Build.VERSION.SDK_INT >= 34) {
                intent.putExtra(
                        RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION,
                        true
                );
                intent.putExtra(
                        RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH,
                        RecognizerIntent.LANGUAGE_SWITCH_BALANCED
                );
                intent.putStringArrayListExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES,
                        new ArrayList<>(java.util.Arrays.asList("bn-BD", "en-US"))
                );
            }

            recognizer.startListening(intent);

        } catch (Exception e) {
            sendEvent("onError", "start_failed");
        }
    }

    public void onMicrophonePermissionResult(boolean granted) {
        handler.post(() -> {
            if (destroyed || !pendingListening) return;

            pendingListening = false;

            if (granted) {
                startRecognition();
            } else {
                sendEvent("onError", "microphone_permission_denied");
            }
        });
    }

    @JavascriptInterface
    public void stopListening() {
        handler.post(() -> {
            pendingListening = false;

            // Invalidate callbacks before cancelling the old recognition session.
            recognitionSession++;

            if (recognizer != null) {
                try {
                    recognizer.cancel();
                } catch (Exception ignored) {}
            }

            sendEvent("onStatus", "idle");
        });
    }

    @JavascriptInterface
    public void speak(String text, String language, float rate, float pitch) {
        handler.post(() -> {
            if (destroyed || text == null || text.trim().isEmpty()) return;

            if (!ttsReady || textToSpeech == null) {
                pendingText = text;
                pendingLanguage = language;
                pendingRate = rate;
                pendingPitch = pitch;
                return;
            }

            speakNow(text, language, rate, pitch);
        });
    }

    private void speakNow(String text, String language, float rate, float pitch) {
        if (destroyed || !ttsReady || textToSpeech == null
                || text == null || text.trim().isEmpty()) return;

        String lang = validLanguage(language);
        Locale locale = Locale.forLanguageTag(lang);

        int result = textToSpeech.setLanguage(locale);
        if (result == TextToSpeech.LANG_MISSING_DATA
                || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            sendEvent("onError", "tts_language_unavailable");
            return;
        }

        selectPreferredVoice(locale);

        textToSpeech.setSpeechRate(Math.max(0.65f, Math.min(rate, 1.2f)));
        textToSpeech.setPitch(Math.max(0.8f, Math.min(pitch, 1.3f)));

        String utteranceId = "jannat_native_voice_" + (++utteranceSequence);
        activeUtteranceId = utteranceId;

        int speakResult = textToSpeech.speak(
                text,
                TextToSpeech.QUEUE_FLUSH,
                null,
                utteranceId
        );

        if (speakResult == TextToSpeech.ERROR
                && utteranceId.equals(activeUtteranceId)) {
            activeUtteranceId = null;
            sendEvent("onStatus", "idle");
        }
    }

    @JavascriptInterface
    public void stopSpeaking() {
        handler.post(() -> {
            // Explicit stop also cancels a reply waiting for TTS initialization.
            pendingText = null;
            pendingLanguage = null;
            activeUtteranceId = null;
            utteranceSequence++;

            if (textToSpeech != null) {
                textToSpeech.stop();
                sendEvent("onStatus", "idle");
            }
        });
    }


    private void selectPreferredVoice(Locale locale) {
        if (textToSpeech == null || locale == null) return;

        try {
            java.util.Set<Voice> voices = textToSpeech.getVoices();
            if (voices == null) return;

            for (Voice voice : voices) {
                if (voice == null || voice.getLocale() == null
                        || voice.getName() == null) continue;

                if (!locale.getLanguage().equals(
                        voice.getLocale().getLanguage())) continue;

                String voiceName = voice.getName().toLowerCase(Locale.ROOT);
                if (voiceName.contains("female")
                        || voiceName.contains("woman")
                        || voiceName.contains("zira")
                        || voiceName.contains("samantha")
                        || voiceName.contains("susan")
                        || voiceName.contains("karen")
                        || voiceName.contains("victoria")
                        || voiceName.contains("aria")
                        || voiceName.contains("jenny")) {
                    textToSpeech.setVoice(voice);
                    return;
                }
            }
        } catch (Exception ignored) {
            // Keep Android's language-selected default voice.
        }
    }

    private String validLanguage(String language) {
        if ("en-US".equals(language)) return "en-US";
        return "bn-BD";
    }

    private void sendEvent(String callback, String value) {
        if (destroyed || webView == null) return;

        String safeValue = JSONObject.quote(value);
        String script = "if(window.JannatVoiceCallbacks && " +
                "typeof window.JannatVoiceCallbacks." + callback +
                " === 'function'){" +
                "window.JannatVoiceCallbacks." + callback +
                "(" + safeValue + ");}";

        handler.post(() -> {
            if (!destroyed && webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    public void shutdown() {
        destroyed = true;
        pendingListening = false;
        recognitionSession++;
        activeUtteranceId = null;
        utteranceSequence++;
        pendingText = null;
        pendingLanguage = null;

        if (recognizer != null) {
            try {
                recognizer.cancel();
            } catch (Exception ignored) {
            }
            recognizer.destroy();
            recognizer = null;
        }

        if (textToSpeech != null) {
            textToSpeech.stop();
            textToSpeech.shutdown();
            textToSpeech = null;
        }
    }
}
