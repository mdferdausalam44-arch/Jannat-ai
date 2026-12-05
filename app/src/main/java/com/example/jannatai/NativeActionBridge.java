package com.example.jannatai;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.content.SharedPreferences;
import android.util.Patterns;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import androidx.core.content.FileProvider;

import org.json.JSONObject;
import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.File;

import android.util.Base64;

public class NativeActionBridge {
    public static final int REQUEST_CAMERA = 201;
    public static final int REQUEST_CONTACT = 202;
    public static final int REQUEST_TRUSTED_CONTACT = 203;

    private final Activity activity;
    private final WebView webView;

    private File cameraOutputFile;
    private Uri cameraOutputUri;
    private volatile boolean destroyed = false;

    public NativeActionBridge(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
    }

    public void shutdown() {
        destroyed = true;
        clearCameraFile();
    }

    private boolean isAvailable() {
        return !destroyed && !activity.isFinishing() && !activity.isDestroyed();
    }

    private boolean isValidPhoneNumber(String number) {
        return number != null
                && !number.trim().isEmpty()
                && Patterns.PHONE.matcher(number.trim()).matches();
    }

    @JavascriptInterface
    public void openNotificationAccessSettings() {
        activity.runOnUiThread(() -> {
            if (!isAvailable()) return;
            try {
                Intent intent = new Intent(
                        Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
                );
                activity.startActivity(intent);
            } catch (Exception e) {
                sendEvent("onActionError", "notification_settings_unavailable");
            }
        });
    }

    @JavascriptInterface
    public boolean isNotificationListenerConnected() {
        if (!isAvailable()) return false;
        return JannatNotificationListener.isListenerConnected();
    }

    @JavascriptInterface
    public boolean isNotificationAccessEnabled() {
        if (!isAvailable()) return false;
        try {
            String enabledListeners = Settings.Secure.getString(
                    activity.getContentResolver(),
                    "enabled_notification_listeners"
            );

            if (enabledListeners == null) return false;

            ComponentName component = new ComponentName(
                    activity,
                    JannatNotificationListener.class
            );

            String[] enabledComponents = enabledListeners.split(":");
            for (String entry : enabledComponents) {
                ComponentName enabledComponent =
                        ComponentName.unflattenFromString(entry.trim());
                if (component.equals(enabledComponent)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    @JavascriptInterface
    public boolean isNotificationReadAloudEnabled() {
        if (!isAvailable()) return false;
        return activity.getSharedPreferences(
                "jannat_trusted_contacts", Activity.MODE_PRIVATE
        ).getBoolean("notification_read_aloud_enabled", false);
    }

    @JavascriptInterface
    public void setNotificationReadAloudEnabled(boolean enabled) {
        if (!isAvailable()) return;

        activity.getSharedPreferences(
                "jannat_trusted_contacts", Activity.MODE_PRIVATE
        ).edit().putBoolean("notification_read_aloud_enabled", enabled).apply();

        if (!enabled) {
            JannatNotificationListener.stopReadAloud();
        }
    }

    @JavascriptInterface
    public void openDialer(String number) {
        if (!isValidPhoneNumber(number)) {
            sendEvent("onActionError", "invalid_phone_number");
            return;
        }

        activity.runOnUiThread(() -> {
            if (!isAvailable()) return;
            try {
                Intent intent = new Intent(
                        Intent.ACTION_DIAL,
                        Uri.fromParts("tel", number.trim(), null)
                );
                activity.startActivity(intent);
            } catch (Exception e) {
                sendEvent("onActionError", "dialer_unavailable");
            }
        });
    }

    @JavascriptInterface
    public void composeSms(String number, String message) {
        if (!isValidPhoneNumber(number)) {
            sendEvent("onActionError", "invalid_phone_number");
            return;
        }

        activity.runOnUiThread(() -> {
            if (!isAvailable()) return;
            try {
                Intent intent = new Intent(
                        Intent.ACTION_SENDTO,
                        Uri.fromParts("smsto", number.trim(), null)
                );
                if (message != null) {
                    intent.putExtra("sms_body", message);
                }
                activity.startActivity(intent);
            } catch (Exception e) {
                sendEvent("onActionError", "sms_app_unavailable");
            }
        });
    }

    @JavascriptInterface
    public void pickContact() {
        activity.runOnUiThread(() -> {
            if (!isAvailable()) return;
            try {
                Intent intent = new Intent(
                        Intent.ACTION_PICK,
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI
                );
                activity.startActivityForResult(intent, REQUEST_CONTACT);
            } catch (Exception e) {
                sendEvent("onActionError", "contacts_unavailable");
            }
        });
    }

    @JavascriptInterface
    public void pickTrustedContact() {
        activity.runOnUiThread(() -> {
            if (!isAvailable()) return;
            try {
                Intent intent = new Intent(
                        Intent.ACTION_PICK,
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI
                );
                activity.startActivityForResult(intent, REQUEST_TRUSTED_CONTACT);
            } catch (Exception e) {
                sendEvent("onActionError", "contacts_unavailable");
            }
        });
    }

    @JavascriptInterface
    public String getTrustedContacts() {
        if (!isAvailable()) return "[]";
        SharedPreferences prefs = activity.getSharedPreferences(
                "jannat_trusted_contacts", Activity.MODE_PRIVATE
        );
        return prefs.getString("contacts", "[]");
    }

    @JavascriptInterface
    public void removeTrustedContact(String number) {
        if (!isAvailable() || number == null || number.trim().isEmpty()) {
            sendEvent("onActionError", "trusted_contact_remove_failed");
            return;
        }

        try {
            SharedPreferences prefs = activity.getSharedPreferences(
                    "jannat_trusted_contacts", Activity.MODE_PRIVATE
            );
            JSONArray contacts = new JSONArray(
                    prefs.getString("contacts", "[]")
            );
            String target = normalizePhoneNumber(number);
            JSONArray updated = new JSONArray();
            boolean removed = false;

            for (int i = 0; i < contacts.length(); i++) {
                JSONObject item = contacts.optJSONObject(i);
                if (item == null) continue;

                String saved = normalizePhoneNumber(
                        item.optString("number", "")
                );

                if (!removed && !target.isEmpty() && target.equals(saved)) {
                    removed = true;
                } else {
                    updated.put(item);
                }
            }

            if (!removed) {
                sendEvent("onActionError", "trusted_contact_not_found");
                return;
            }

            if (!prefs.edit().putString("contacts", updated.toString()).commit()) {
                sendEvent("onActionError", "trusted_contact_remove_failed");
                return;
            }

            sendEvent("onTrustedContactsChanged", updated.toString());
        } catch (Exception e) {
            sendEvent("onActionError", "trusted_contact_remove_failed");
        }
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

    private void handleTrustedContactResult(Intent data) {
        Uri contactUri = data == null ? null : data.getData();
        if (contactUri == null) {
            sendEvent("onActionError", "contact_not_selected");
            return;
        }

        String[] columns = {
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
        };

        try (Cursor cursor = activity.getContentResolver().query(
                contactUri, columns, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) {
                sendEvent("onActionError", "contact_not_found");
                return;
            }

            int nameIndex = cursor.getColumnIndex(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
            );
            int numberIndex = cursor.getColumnIndex(
                    ContactsContract.CommonDataKinds.Phone.NUMBER
            );
            String name = nameIndex >= 0 ? cursor.getString(nameIndex) : "";
            String number = numberIndex >= 0 ? cursor.getString(numberIndex) : "";
            if (number == null || number.trim().isEmpty()) {
                sendEvent("onActionError", "contact_read_failed");
                return;
            }

            SharedPreferences prefs = activity.getSharedPreferences(
                    "jannat_trusted_contacts", Activity.MODE_PRIVATE
            );
            JSONArray contacts = new JSONArray(prefs.getString("contacts", "[]"));
            String normalized = normalizePhoneNumber(number);
            JSONArray updated = new JSONArray();
            boolean replaced = false;

            for (int i = 0; i < contacts.length(); i++) {
                JSONObject item = contacts.optJSONObject(i);
                if (item == null) continue;
                String existing = normalizePhoneNumber(
                        item.optString("number", "")
                );
                if (existing.equals(normalized)) {
                    if (!replaced) {
                        JSONObject replacement = new JSONObject();
                        replacement.put("name", name == null ? "" : name);
                        replacement.put("number", number.trim());
                        updated.put(replacement);
                        replaced = true;
                    }
                } else {
                    updated.put(item);
                }
            }

            if (!replaced) {
                JSONObject item = new JSONObject();
                item.put("name", name == null ? "" : name);
                item.put("number", number.trim());
                updated.put(item);
            }

            if (!prefs.edit().putString("contacts", updated.toString()).commit()) {
                sendEvent("onActionError", "trusted_contact_save_failed");
                return;
            }
            sendEvent("onTrustedContactAdded", updated.toString());
        } catch (Exception e) {
            sendEvent("onActionError", "trusted_contact_save_failed");
        }
    }

    @JavascriptInterface
    public void capturePhoto() {
        activity.runOnUiThread(() -> {
            if (!isAvailable()) return;

            try {
                File cameraDir = new File(activity.getCacheDir(), "camera");
                if (!cameraDir.exists() && !cameraDir.mkdirs()) {
                    sendEvent("onActionError", "camera_storage_unavailable");
                    return;
                }

                cameraOutputFile = File.createTempFile(
                        "jannat_camera_", ".jpg", cameraDir
                );

                cameraOutputUri = FileProvider.getUriForFile(
                        activity,
                        activity.getPackageName() + ".fileprovider",
                        cameraOutputFile
                );

                Intent intent = new Intent(
                        android.provider.MediaStore.ACTION_IMAGE_CAPTURE
                );

                intent.putExtra(
                        android.provider.MediaStore.EXTRA_OUTPUT,
                        cameraOutputUri
                );

                intent.addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                );

                intent.setClipData(
                        ClipData.newRawUri("Jannat camera image", cameraOutputUri)
                );

                if (intent.resolveActivity(
                        activity.getPackageManager()) == null) {
                    clearCameraFile();
                    sendEvent("onActionError", "camera_unavailable");
                    return;
                }

                activity.startActivityForResult(intent, REQUEST_CAMERA);

            } catch (Exception e) {
                clearCameraFile();
                sendEvent("onActionError", "camera_unavailable");
            }
        });
    }

    public void handleActivityResult(
            int requestCode, int resultCode, Intent data) {

        if (requestCode != REQUEST_CAMERA
                && requestCode != REQUEST_CONTACT
                && requestCode != REQUEST_TRUSTED_CONTACT) {
            return;
        }

        if (!isAvailable()) {
            clearCameraFile();
            return;
        }

        if (resultCode != Activity.RESULT_OK) {
            clearCameraFile();
            sendEvent("onActionError", "action_cancelled");
            return;
        }

        if (requestCode == REQUEST_CAMERA) {
            handleCameraResult(data);
        } else if (requestCode == REQUEST_CONTACT) {
            handleContactResult(data);
        } else {
            handleTrustedContactResult(data);
        }
    }

    private void handleCameraResult(Intent data) {
        Bitmap bitmap = null;

        try {
            if (cameraOutputFile != null
                    && cameraOutputFile.exists()
                    && cameraOutputFile.length() > 0) {

                if (cameraOutputFile.length() > 20L * 1024L * 1024L) {
                    sendEvent("onActionError", "camera_image_too_large");
                    return;
                }

                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(
                        cameraOutputFile.getAbsolutePath(), bounds
                );

                int sample = 1;
                int maxDimension = Math.max(bounds.outWidth, bounds.outHeight);

                while (maxDimension / sample > 1600) {
                    sample *= 2;
                }

                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = sample;

                bitmap = BitmapFactory.decodeFile(
                        cameraOutputFile.getAbsolutePath(), options
                );
            }

            // Fallback for camera apps that return only a thumbnail.
            if (bitmap == null && data != null && data.getExtras() != null) {
                Object value = data.getExtras().get("data");
                if (value instanceof Bitmap) {
                    bitmap = (Bitmap) value;
                }
            }

            if (bitmap == null) {
                sendEvent("onActionError", "camera_image_unavailable");
                return;
            }

            ByteArrayOutputStream output = new ByteArrayOutputStream();

            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output)) {
                sendEvent("onActionError", "camera_processing_failed");
                return;
            }

            byte[] imageBytes = output.toByteArray();

            if (imageBytes.length > 8 * 1024 * 1024) {
                sendEvent("onActionError", "camera_image_too_large");
                return;
            }

            String encoded = Base64.encodeToString(
                    imageBytes, Base64.NO_WRAP
            );

            sendEvent("onCameraResult", encoded);

        } catch (Exception e) {
            sendEvent("onActionError", "camera_processing_failed");
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
            clearCameraFile();
        }
    }

    private void clearCameraFile() {
        if (cameraOutputFile != null && cameraOutputFile.exists()) {
            cameraOutputFile.delete();
        }
        cameraOutputFile = null;
        cameraOutputUri = null;
    }

    private void handleContactResult(Intent data) {
        Uri contactUri = data == null ? null : data.getData();

        if (contactUri == null) {
            sendEvent("onActionError", "contact_not_selected");
            return;
        }

        String[] columns = {
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
        };

        try (Cursor cursor = activity.getContentResolver().query(
                contactUri, columns, null, null, null)) {

            if (cursor == null || !cursor.moveToFirst()) {
                sendEvent("onActionError", "contact_not_found");
                return;
            }

            int nameIndex = cursor.getColumnIndex(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
            );
            int numberIndex = cursor.getColumnIndex(
                    ContactsContract.CommonDataKinds.Phone.NUMBER
            );

            JSONObject result = new JSONObject();
            result.put("name", nameIndex >= 0
                    ? cursor.getString(nameIndex) : "");
            result.put("number", numberIndex >= 0
                    ? cursor.getString(numberIndex) : "");

            sendEvent("onContactSelected", result.toString());

        } catch (Exception e) {
            sendEvent("onActionError", "contact_read_failed");
        }
    }

    private void sendEvent(String callback, String value) {
        if (!isAvailable() || webView == null) return;

        String safeValue = JSONObject.quote(value);

        String script = "if(window.JannatActionCallbacks && "
                + "typeof window.JannatActionCallbacks." + callback
                + " === 'function'){"
                + "window.JannatActionCallbacks." + callback
                + "(" + safeValue + ");}";

        activity.runOnUiThread(() -> {
            if (isAvailable()) {
                webView.evaluateJavascript(script, null);
            }
        });
    }
}
