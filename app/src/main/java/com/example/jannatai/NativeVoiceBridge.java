package com.example.jannatai;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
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
    private String currentLanguage = "bn-BD";

    public NativeVoiceBridge(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;

        textToSpeech = new TextToSpeech(activity, status -> {
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true;
            }
        });
    }

    @JavascriptInterface
    public void startListening(String language) {
        handler.post(() -> {
            if (destroyed) return;

            currentLanguage = validLanguage(language);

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
                    sendEvent("onStatus", "listening");
                }

                @Override
                public void onBeginningOfSpeech() {
                    sendEvent("onStatus", "hearing");
                }

                @Override
                public void onRmsChanged(float rmsdB) {}

                @Override
                public void onBufferReceived(byte[] buffer) {}

                @Override
                public void onEndOfSpeech() {
                    sendEvent("onStatus", "processing");
                }

                @Override
                public void onError(int error) {
                    sendEvent("onError", "speech_error_" + error);
                }

                @Override
                public void onResults(Bundle results) {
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
            intent.putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE,
                    currentLanguage
            );
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE,
                    currentLanguage);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);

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
            if (recognizer != null) {
                try {
                    recognizer.stopListening();
                } catch (Exception ignored) {}
            }
        });
    }

    @JavascriptInterface
    public void speak(String text, String language, float rate, float pitch) {
        handler.post(() -> {
            if (destroyed || !ttsReady || textToSpeech == null) return;
            if (text == null || text.trim().isEmpty()) return;

            String lang = validLanguage(language);
            Locale locale = Locale.forLanguageTag(lang);

            int result = textToSpeech.setLanguage(locale);
            if (result == TextToSpeech.LANG_MISSING_DATA
                    || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                sendEvent("onError", "tts_language_unavailable");
                return;
            }

            textToSpeech.setSpeechRate(Math.max(0.65f, Math.min(rate, 1.2f)));
            textToSpeech.setPitch(Math.max(0.8f, Math.min(pitch, 1.3f)));
            textToSpeech.speak(
                    text,
                    TextToSpeech.QUEUE_FLUSH,
                    null,
                    "jannat_native_voice"
            );
        });
    }

    @JavascriptInterface
    public void stopSpeaking() {
        handler.post(() -> {
            if (textToSpeech != null) {
                textToSpeech.stop();
            }
        });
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
