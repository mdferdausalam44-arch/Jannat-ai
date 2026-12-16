package com.example.jannatai;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

public class JannatWakeWordService extends Service {
    public static final String ACTION_START =
            "com.example.jannatai.action.WAKE_START";
    public static final String ACTION_STOP =
            "com.example.jannatai.action.WAKE_STOP";
    public static final String EXTRA_WAKE_DETECTED = "wake_word_detected";

    private static final String CHANNEL_ID = "jannat_wake_listener";
    private static final int NOTIFICATION_ID = 7301;
    private static final int SAMPLE_RATE = 16000;
    private static final int CHUNK_SAMPLES = 1600;

    private volatile boolean running = false;
    private volatile AudioRecord recorder;
    private Thread worker;

    private HeedDspPreprocessor dsp;
    private HeedOnnxModel model;

    public static void start(Context context) {
        Intent intent = new Intent(context, JannatWakeWordService.class);
        intent.setAction(ACTION_START);
        ContextCompat.startForegroundService(context, intent);
    }

    public static void stop(Context context) {
        Intent intent = new Intent(context, JannatWakeWordService.class);
        intent.setAction(ACTION_STOP);
        context.startService(intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            getSharedPreferences("jannat_wake_settings", MODE_PRIVATE)
                    .edit().putBoolean("wake_enabled", false).apply();
            running = false;
            stopRecorder();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        try {
            Notification notification = buildNotification();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                );
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (SecurityException | IllegalStateException error) {
            stopSelf();
            return START_NOT_STICKY;
        }

        if (worker == null || !worker.isAlive()) {
            running = true;
            worker = new Thread(this::runDetector, "JannatWakeDetector");
            worker.start();
        }
        return START_NOT_STICKY;
    }

    private void runDetector() {
        try {
            if (Build.VERSION.SDK_INT >= 23
                    && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return;
            }

            dsp = new HeedDspPreprocessor(getApplicationContext());
            model = new HeedOnnxModel(getApplicationContext());

            int minBytes = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
            );
            if (minBytes <= 0) return;

            int bufferBytes = Math.max(minBytes, CHUNK_SAMPLES * 2 * 2);
            AudioRecord audio = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
            );
            if (audio.getState() != AudioRecord.STATE_INITIALIZED) {
                audio.release();
                return;
            }

            recorder = audio;
            audio.startRecording();

            short[] pcm = new short[CHUNK_SAMPLES];
            float[] samples = new float[CHUNK_SAMPLES];
            int consecutive = 0;

            while (running && !Thread.currentThread().isInterrupted()) {
                int count = audio.read(pcm, 0, pcm.length, AudioRecord.READ_BLOCKING);
                if (count <= 0) continue;

                for (int i = 0; i < count; i++) {
                    samples[i] = pcm[i] / 32768.0f;
                }

                if (count == CHUNK_SAMPLES) {
                    dsp.ingest(samples);
                } else {
                    float[] partial = new float[count];
                    for (int i = 0; i < count; i++) partial[i] = samples[i];
                    dsp.ingest(partial);
                }

                if (!dsp.isWindowReady() || !dsp.passesEnergyGate()) {
                    consecutive = 0;
                    continue;
                }

                float[] features = dsp.computeMel();
                if (features == null) {
                    consecutive = 0;
                    continue;
                }

                float probability = model.predict(features);
                if (probability >= model.getThreshold()) {
                    consecutive++;
                } else {
                    consecutive = 0;
                }

                if (consecutive >= 2) {
                    running = false;
                    stopRecorder();
                    openJannat();
                    break;
                }
            }
        } catch (Exception ignored) {
            // Do not log or transmit microphone audio.
        } finally {
            running = false;
            stopRecorder();
            closeDetector();
            stopForeground(true);
            stopSelf();
        }
    }

    private void openJannat() {
        try {
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            intent.putExtra(EXTRA_WAKE_DETECTED, true);
            startActivity(intent);
        } catch (RuntimeException ignored) {
            // The persistent notification remains the user-visible way back.
        }
    }

    private synchronized void stopRecorder() {
        AudioRecord audio = recorder;
        recorder = null;
        if (audio != null) {
            try {
                if (audio.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    audio.stop();
                }
            } catch (RuntimeException ignored) {
            }
            try {
                audio.release();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void closeDetector() {
        if (model != null) {
            try {
                model.close();
            } catch (Exception ignored) {
            }
            model = null;
        }
        dsp = null;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Jannat Wake Listening",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("দৃশ্যমান মাইক্রোফোন ও Wake-word listening status");
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPending = PendingIntent.getActivity(
                this, 7302, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Intent stopIntent = new Intent(this, JannatWakeWordService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(
                this, 7303, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Jannat AI — Listening")
                .setContentText("Wake word শনাক্ত করতে মাইক্রোফোন চালু আছে")
                .setContentIntent(openPending)
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
                .build();
    }

    @Override
    public void onDestroy() {
        running = false;
        stopRecorder();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
