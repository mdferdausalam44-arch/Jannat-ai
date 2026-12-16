package com.example.jannatai;

import android.Manifest;
import android.net.Uri;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Build;
import android.webkit.JavascriptInterface;
import android.os.Handler;
import android.os.Looper;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceRequest;
import android.widget.Toast;

import com.chaquo.python.android.AndroidPlatform;
import com.chaquo.python.Python;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static boolean isTrustedLocalUrl(String value) {
        try {
            Uri uri = Uri.parse(value);
            return "http".equals(uri.getScheme())
                    && "127.0.0.1".equals(uri.getHost())
                    && uri.getPort() == 5001
                    && uri.getUserInfo() == null;
        } catch (Exception ignored) {
            return false;
        }
    }

    private WebView webView;
    private PermissionRequest pendingRequest;
    private static final int MIC_PERMISSION_CODE = 101;
    private static final int NATIVE_MIC_PERMISSION_CODE = 102;
private static final int WAKE_PERMISSION_CODE = 103;
private boolean webPageLoaded = false;
private boolean pendingWakeDetected = false;
    private NativeVoiceBridge nativeVoiceBridge;
    private NativeActionBridge nativeActionBridge;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExecutorService startupExecutor;
    private volatile boolean activityDestroyed = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setAllowFileAccess(false);
        webView.getSettings().setAllowContentAccess(false);
        webView.getSettings().setMixedContentMode(
                android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        );
        nativeVoiceBridge = new NativeVoiceBridge(this, webView);
        webView.addJavascriptInterface(nativeVoiceBridge, "JannatNativeVoice");
        nativeActionBridge = new NativeActionBridge(this, webView);
        webView.addJavascriptInterface(nativeActionBridge, "JannatNativeAction");
        webView.addJavascriptInterface(new WakeControlBridge(), "JannatWakeControl");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (isTrustedLocalUrl(url)) {
                    webPageLoaded = true;
                    syncWakeStateToPage();
                    launchPendingWakeDictation();
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(
                    WebView view, WebResourceRequest request) {
                return request == null
                        || !request.isForMainFrame()
                        || !isTrustedLocalUrl(request.getUrl().toString());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return !isTrustedLocalUrl(url);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> {
                    if (activityDestroyed) {
                        request.deny();
                        return;
                    }
                    String[] requestedResources = request.getResources();
                    boolean audioOnly = requestedResources != null
                            && requestedResources.length == 1
                            && PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(
                                    requestedResources[0]);
                    boolean trustedOrigin = request.getOrigin() != null
                            && isTrustedLocalUrl(request.getOrigin().toString());

                    if (!audioOnly || !trustedOrigin) {
                        request.deny();
                        return;
                    }

                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                            == PackageManager.PERMISSION_GRANTED) {
                        request.grant(new String[]{
                                PermissionRequest.RESOURCE_AUDIO_CAPTURE
                        });
                    } else {
                        pendingRequest = request;
                        requestPermissions(
                                new String[]{Manifest.permission.RECORD_AUDIO},
                                MIC_PERMISSION_CODE
                        );
                    }
                });
            }
        });

        setContentView(webView);
        webView.loadData(
                "Jannat AI চালু হচ্ছে...",
                "text/plain",
                "UTF-8"
        );
        consumeWakeIntent(getIntent());

        startupExecutor = Executors.newSingleThreadExecutor();
        startupExecutor.execute(() -> {
            try {
                File webRoot = new File(getFilesDir(), "www");
                copyAssets("", webRoot);
                if (Thread.currentThread().isInterrupted() || activityDestroyed) return;

                if (!Python.isStarted()) {
                    Python.start(new AndroidPlatform(getApplicationContext()));
                }

                Python.getInstance()
                        .getModule("main")
                        .callAttr("start", getFilesDir().getAbsolutePath());

                handler.post(() -> {
                    if (!activityDestroyed && webView != null) {
                        webView.loadUrl("http://127.0.0.1:5001/");
                    }
                });

            } catch (Exception e) {
                String error = "Jannat চালু করা যায়নি: "
                        + e.getClass().getSimpleName() + ": " + e.getMessage();

                handler.post(() -> {
                    if (!activityDestroyed && webView != null) {
                        webView.loadData(error, "text/plain", "UTF-8");
                    }
                });
            }
        });
    }

    private void copyAssets(String assetPath, File destination) throws Exception {
        String[] requiredFiles = {
                "index.html",
                "static/js/app.js",
                "jannat-avatar.png"
        };

        for (String file : requiredFiles) {
            String[] parts = file.split("/");
            String currentAsset = "";
            File currentDestination = destination;

            for (int i = 0; i < parts.length; i++) {
                currentAsset = currentAsset.isEmpty()
                        ? parts[i] : currentAsset + "/" + parts[i];

                currentDestination = new File(currentDestination, parts[i]);

                if (i < parts.length - 1) {
                    if (!currentDestination.exists()) currentDestination.mkdirs();
                } else {
                    File parent = currentDestination.getParentFile();
                    if (parent != null) parent.mkdirs();

                    try (InputStream input = getAssets().open(currentAsset);
                         FileOutputStream output = new FileOutputStream(currentDestination)) {
                        byte[] buffer = new byte[8192];
                        int count;
                        while ((count = input.read(buffer)) != -1) {
                            output.write(buffer, 0, count);
                        }
                    }
                }
            }
        }
    }

    public void requestNativeMicPermission() {
        if (activityDestroyed) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            if (nativeVoiceBridge != null) {
                nativeVoiceBridge.onMicrophonePermissionResult(true);
            }
            return;
        }
        requestPermissions(
                new String[]{Manifest.permission.RECORD_AUDIO},
                NATIVE_MIC_PERMISSION_CODE
        );
    }


    private boolean isWakeEnabled() {
        return getSharedPreferences("jannat_wake_settings", MODE_PRIVATE)
                .getBoolean("wake_enabled", false);
    }

    private void setWakeEnabled(boolean enabled) {
        getSharedPreferences("jannat_wake_settings", MODE_PRIVATE)
                .edit().putBoolean("wake_enabled", enabled).apply();
    }

    private boolean hasWakePermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) return false;
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestWakeStart() {
        if (activityDestroyed) return;
        if (hasWakePermissions()) {
            startWakeServiceNow();
            return;
        }
        java.util.ArrayList<String> needed = new java.util.ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        requestPermissions(needed.toArray(new String[0]), WAKE_PERMISSION_CODE);
    }

    private void startWakeServiceNow() {
        try {
            setWakeEnabled(true);
            JannatWakeWordService.start(this);
            notifyWakeState(true);
        } catch (RuntimeException error) {
            setWakeEnabled(false);
            notifyWakeState(false);
            Toast.makeText(this, "Wake Listening চালু করা যায়নি।",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void stopWakeService(boolean clearPreference) {
        if (clearPreference) setWakeEnabled(false);
        stopService(new Intent(this, JannatWakeWordService.class));
        notifyWakeState(isWakeEnabled());
    }

    private void notifyWakeState(boolean enabled) {
        if (webPageLoaded && webView != null) {
            String js = "window.JannatWakeCallbacks && "
                    + "window.JannatWakeCallbacks.onNativeStateChanged("
                    + enabled + ");";
            webView.post(() -> webView.evaluateJavascript(js, null));
        }
    }

    private void syncWakeStateToPage() {
        notifyWakeState(isWakeEnabled());
    }

    private void consumeWakeIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(
                JannatWakeWordService.EXTRA_WAKE_DETECTED, false)) {
            pendingWakeDetected = true;
            intent.removeExtra(JannatWakeWordService.EXTRA_WAKE_DETECTED);
        }
    }

    private void launchPendingWakeDictation() {
        if (!pendingWakeDetected || !webPageLoaded || webView == null) return;
        pendingWakeDetected = false;
        webView.evaluateJavascript(
                "window.JannatWakeCallbacks && "
                        + "window.JannatWakeCallbacks.onWakeDetected();",
                null);
    }

    private final class WakeControlBridge {
        @JavascriptInterface
        public void startWakeListening() {
            runOnUiThread(() -> requestWakeStart());
        }

        @JavascriptInterface
        public void stopWakeListening() {
            runOnUiThread(() -> stopWakeService(true));
        }

        @JavascriptInterface
        public void pauseWakeForDictation() {
            runOnUiThread(() -> stopWakeService(false));
        }

        @JavascriptInterface
        public boolean isWakeListeningEnabled() {
            return isWakeEnabled();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        consumeWakeIntent(intent);
        launchPendingWakeDictation();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (nativeActionBridge != null) {
            nativeActionBridge.handleActivityResult(requestCode, resultCode, data);
        }
    }

    @Override
    protected void onDestroy() {
        activityDestroyed = true;
        if (nativeActionBridge != null) {
            nativeActionBridge.shutdown();
            nativeActionBridge = null;
        }

        if (nativeVoiceBridge != null) {
            nativeVoiceBridge.shutdown();
            nativeVoiceBridge = null;
        }

        handler.removeCallbacksAndMessages(null);

        if (startupExecutor != null) {
            startupExecutor.shutdownNow();
            startupExecutor = null;
        }

        if (pendingRequest != null) {
            try {
                pendingRequest.deny();
            } catch (Exception ignored) {
            }
            pendingRequest = null;
        }

        if (webView != null) {
            webView.removeJavascriptInterface("JannatNativeVoice");
            webView.removeJavascriptInterface("JannatNativeAction");
            webView.removeJavascriptInterface("JannatWakeControl");
            webView.stopLoading();
            webView.setWebChromeClient(null);
            webView.setWebViewClient(null);
            webView.destroy();
            webView = null;
        }

        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

        if (requestCode == WAKE_PERMISSION_CODE) {
            if (hasWakePermissions()) {
                startWakeServiceNow();
            } else {
                setWakeEnabled(false);
                notifyWakeState(false);
                Toast.makeText(this,
                        "Wake Listening-এর জন্য প্রয়োজনীয় অনুমতি লাগবে।",
                        Toast.LENGTH_LONG).show();
            }
            return;
        }

        if (requestCode == NATIVE_MIC_PERMISSION_CODE) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (nativeVoiceBridge != null) {
                nativeVoiceBridge.onMicrophonePermissionResult(granted);
            }
            return;
        }

        if (requestCode == MIC_PERMISSION_CODE && pendingRequest != null) {
            PermissionRequest request = pendingRequest;
            pendingRequest = null;

            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            boolean trustedOrigin = request.getOrigin() != null
                    && isTrustedLocalUrl(request.getOrigin().toString());

            if (granted && trustedOrigin && !activityDestroyed && webView != null) {
                request.grant(new String[]{
                        PermissionRequest.RESOURCE_AUDIO_CAPTURE
                });
            } else {
                request.deny();
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
