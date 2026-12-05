package com.example.jannatai;

import android.app.Notification;
import androidx.core.app.NotificationCompat;
import android.app.KeyguardManager;
import android.speech.tts.TextToSpeech;
import androidx.core.app.Person;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Bundle;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.List;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

public class JannatNotificationListener extends NotificationListenerService {

    private static volatile boolean listenerConnected = false;
    private static volatile JannatNotificationListener activeInstance;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final AtomicLong notificationCount = new AtomicLong(0);

    private TextToSpeech readAloudTts;
    private volatile boolean readAloudTtsReady = false;

    private static final String[] ALLOWED_PACKAGES = {
            "com.whatsapp",
            "com.facebook.orca",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging"
    };

    private static final String[] SENSITIVE_TERMS = {
            "otp",
            "one time password",
            "verification code",
            "security code",
            "password",
            "passcode",
            "pin code",
            "bank",
            "bkash",
            "bKash",
            "nagad",
            "rocket",
            "উটিপি",
            "ওটিপি",
            "পিন",
            "পাসওয়ার্ড",
            "ব্যাংক"
    };

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;

        readAloudTts = new TextToSpeech(this, status ->
                mainHandler.post(() -> {
                    readAloudTtsReady =
                            activeInstance == this
                            && readAloudTts != null
                            && status == TextToSpeech.SUCCESS;
                })
        );
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        listenerConnected = true;
    }

    @Override
    public void onListenerDisconnected() {
        listenerConnected = false;
        super.onListenerDisconnected();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        super.onNotificationPosted(sbn);

        try {
            if (sbn == null || !isAllowedPackage(sbn.getPackageName())) {
            return;
        }

        Notification notification = sbn.getNotification();
        if (notification == null) return;

        if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) {
            return;
        }

        Bundle extras = notification.extras;
        if (extras == null) return;

        CharSequence title = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence text = extras.getCharSequence(Notification.EXTRA_TEXT);
        CharSequence bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);

        if (containsSensitiveContent(title, text, bigText)) {
            return;
        }

            // Only count eligible notifications. Never store or forward their content.
            if (Build.VERSION.SDK_INT < 28) return;

            String senderNumber = getMessagingSenderNumber(notification);
            if (senderNumber == null || !isTrustedSender(senderNumber)) return;

            // Count only eligible notifications; content remains local and transient.
            notificationCount.incrementAndGet();

            if (isReadAloudEnabled() && isDeviceUnlocked()) {
                String messageText = getLatestTrustedMessageText(
                        notification, senderNumber
                );
                speakTrustedNotification(messageText);
            }
        } catch (RuntimeException ignored) {
            // Ignore malformed or unavailable notification data.
            // Never log notification content.
        }
    }


    private String getMessagingSenderNumber(Notification notification) {
        if (notification == null || Build.VERSION.SDK_INT < 28) return null;

        try {
            NotificationCompat.MessagingStyle style =
                    NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification);
            if (style == null) return null;

            // Require the conversation's own-user identity to reject self-authored messages.
            Person user = style.getUser();
            if (user == null || user.getUri() == null) return null;

            Uri userUri = Uri.parse(user.getUri());
            if (!"tel".equalsIgnoreCase(userUri.getScheme())) return null;

            String userNumber =
                    normalizePhoneNumber(userUri.getSchemeSpecificPart());
            if (userNumber.isEmpty()) return null;

            List<NotificationCompat.MessagingStyle.Message> messages = style.getMessages();
            if (messages == null || messages.isEmpty()) return null;

            // Check only the newest message; never fall back to an older sender.
            NotificationCompat.MessagingStyle.Message latest =
                    messages.get(messages.size() - 1);
            if (latest == null) return null;

            Person sender = latest.getPerson();
            if (sender == null || sender.getUri() == null) return null;

            Uri senderUri = Uri.parse(sender.getUri());
            if (!"tel".equalsIgnoreCase(senderUri.getScheme())) return null;

            String senderNumber =
                    normalizePhoneNumber(senderUri.getSchemeSpecificPart());

            if (senderNumber.isEmpty() || senderNumber.equals(userNumber)) {
                return null;
            }

            return senderNumber;
        } catch (RuntimeException ignored) {
            // Missing or malformed identity: fail closed.
            return null;
        }
    }

    private String getLatestTrustedMessageText(
            Notification notification, String expectedSender
    ) {
        if (notification == null || expectedSender == null) return null;

        try {
            NotificationCompat.MessagingStyle style =
                    NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification);
            if (style == null) return null;

            List<NotificationCompat.MessagingStyle.Message> messages = style.getMessages();
            if (messages == null || messages.isEmpty()) return null;

            NotificationCompat.MessagingStyle.Message latest =
                    messages.get(messages.size() - 1);
            if (latest == null || latest.getText() == null) return null;

            Person sender = latest.getPerson();
            if (sender == null || sender.getUri() == null) return null;

            Uri senderUri = Uri.parse(sender.getUri());
            if (!"tel".equalsIgnoreCase(senderUri.getScheme())) return null;

            String actualSender =
                    normalizePhoneNumber(senderUri.getSchemeSpecificPart());

            if (!expectedSender.equals(actualSender)) return null;

            String text = latest.getText().toString().trim();
            if (text.isEmpty() || text.length() > 500) return null;
            if (containsSensitiveContent(text)) return null;

            return text;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private boolean isReadAloudEnabled() {
        return getSharedPreferences(
                "jannat_trusted_contacts", MODE_PRIVATE
        ).getBoolean("notification_read_aloud_enabled", false);
    }

    private boolean isDeviceUnlocked() {
        try {
            KeyguardManager manager =
                    (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            return manager != null && !manager.isKeyguardLocked();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void speakTrustedNotification(String message) {
        if (message == null || message.isEmpty()) return;

        mainHandler.post(() -> {
            if (!readAloudTtsReady || readAloudTts == null
                    || !isReadAloudEnabled() || !isDeviceUnlocked()) {
                return;
            }

            try {
                Locale language = message.matches("(?s).*[\\u0980-\\u09FF].*")
                        ? Locale.forLanguageTag("bn-BD")
                        : Locale.US;

                int languageResult = readAloudTts.setLanguage(language);
                if (languageResult < 0) return;

                readAloudTts.setSpeechRate(0.84f);
                readAloudTts.setPitch(1.12f);
                readAloudTts.speak(
                        message,
                        TextToSpeech.QUEUE_FLUSH,
                        null,
                        "jannat_trusted_notification"
                );
            } catch (RuntimeException ignored) {
                // Never log or persist notification text.
            }
        });
    }

    private boolean isTrustedSender(String senderNumber) {
        if (senderNumber == null || senderNumber.isEmpty()) return false;
        try {
            SharedPreferences prefs = getSharedPreferences(
                    "jannat_trusted_contacts", MODE_PRIVATE
            );
            JSONArray contacts = new JSONArray(prefs.getString("contacts", "[]"));

            for (int i = 0; i < contacts.length(); i++) {
                JSONObject contact = contacts.optJSONObject(i);
                if (contact == null) continue;

                String savedNumber = normalizePhoneNumber(
                        contact.optString("number", "")
                );
                if (!savedNumber.isEmpty() && savedNumber.equals(senderNumber)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            // Invalid local contact data: fail closed.
        }
        return false;
    }

    private String normalizePhoneNumber(String number) {
        if (number == null) return "";
        String digits = number.replaceAll("\\D", "");
        if (digits.startsWith("00880")) {
            digits = digits.substring(2);
        }
        if (digits.startsWith("880")) {
            digits = "0" + digits.substring(3);
        }
        return digits;
    }

    private static boolean isAllowedPackage(String packageName) {
        if (packageName == null) return false;

        for (String allowed : ALLOWED_PACKAGES) {
            if (allowed.equals(packageName)) return true;
        }
        return false;
    }

    private static boolean containsSensitiveContent(CharSequence... values) {
        for (CharSequence value : values) {
            if (value == null) continue;

            String content = value.toString().toLowerCase(Locale.ROOT);

            for (String term : SENSITIVE_TERMS) {
                if (content.contains(term.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public void onDestroy() {
        listenerConnected = false;
        if (activeInstance == this) {
            activeInstance = null;
        }
        readAloudTtsReady = false;

        if (readAloudTts != null) {
            try {
                readAloudTts.stop();
                readAloudTts.shutdown();
            } catch (RuntimeException ignored) {
                // Service is shutting down.
            }
            readAloudTts = null;
        }

        super.onDestroy();
    }

    public static void stopReadAloud() {
        JannatNotificationListener service = activeInstance;
        if (service == null) return;

        service.mainHandler.post(() -> {
            if (service.readAloudTts != null) {
                try {
                    service.readAloudTts.stop();
                } catch (RuntimeException ignored) {
                    // TTS may already be shutting down.
                }
            }
        });
    }

    public static boolean isListenerConnected() {
        return listenerConnected;
    }

    public static long getNotificationCount() {
        return notificationCount.get();
    }
}
