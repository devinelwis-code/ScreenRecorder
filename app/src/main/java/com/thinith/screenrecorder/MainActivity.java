package com.thinith.screenrecorder;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Shows the HTML screen and handles the Android permission dialogs. */
public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 1;
    private static final int REQ_CAPTURE = 2;

    private boolean systemAudio = true;
    private boolean mic = true;
    private boolean audioOnly = false;
    private boolean asking = false;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) {
            systemAudio = saved.getBoolean("sys", true);
            mic = saved.getBoolean("mic", true);
            audioOnly = saved.getBoolean("audioOnly", false);
            asking = saved.getBoolean("asking", false);
        }
        WebView web = new WebView(this);
        web.setBackgroundColor(0xFF020617);
        web.getSettings().setJavaScriptEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // Open links (the footer) in the phone's browser, never inside the app.
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl()));
                } catch (Exception ignored) { }
                return true;
            }
        });
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("sys", systemAudio);
        out.putBoolean("mic", mic);
        out.putBoolean("audioOnly", audioOnly);
        out.putBoolean("asking", asking);
    }

    /** Methods callable from JavaScript. */
    private class Bridge {
        @JavascriptInterface
        public void start(boolean wantSystemAudio, boolean wantMic, boolean wantAudioOnly) {
            runOnUiThread(() -> {
                if (asking || RecorderService.state != RecorderService.IDLE) return;
                asking = true;
                systemAudio = wantSystemAudio;
                mic = wantMic;
                audioOnly = wantAudioOnly;
                askPermissions();
            });
        }

        @JavascriptInterface
        public void stop() {
            runOnUiThread(() -> {
                if (RecorderService.state == RecorderService.RECORDING) {
                    startService(new Intent(MainActivity.this, RecorderService.class)
                            .setAction(RecorderService.ACTION_STOP));
                }
            });
        }

        @JavascriptInterface
        public String status() {
            JSONObject o = new JSONObject();
            try {
                int state = RecorderService.state;
                o.put("state", state);
                o.put("seconds", state == RecorderService.RECORDING
                        ? (SystemClock.elapsedRealtime() - RecorderService.startedAt) / 1000 : 0);
                o.put("message", RecorderService.message);
            } catch (JSONException ignored) { }
            return o.toString();
        }
    }

    private void askPermissions() {
        List<String> needed = new ArrayList<>();
        // Android requires the microphone permission for system audio capture too.
        if ((mic || systemAudio) && !granted(Manifest.permission.RECORD_AUDIO)) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (needed.isEmpty()) askCapture();
        else requestPermissions(needed.toArray(new String[0]), REQ_PERMISSIONS);
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (code != REQ_PERMISSIONS) return;
        if ((mic || systemAudio) && !granted(Manifest.permission.RECORD_AUDIO)) {
            asking = false;
            RecorderService.message = "Audio permission denied";
            return;
        }
        askCapture();
    }

    private void askCapture() {
        if (audioOnly && !systemAudio) {      // microphone only: no screen-share dialog needed
            asking = false;
            launch(0, null);
            return;
        }
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        startActivityForResult(manager.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code != REQ_CAPTURE) return;
        asking = false;
        if (result != RESULT_OK || data == null) {
            RecorderService.message = "Capture Cancelled";
            return;
        }
        launch(result, data);
    }

    private void launch(int result, Intent data) {
        RecorderService.state = RecorderService.STARTING;
        Intent service = new Intent(this, RecorderService.class)
                .setAction(RecorderService.ACTION_START)
                .putExtra("code", result)
                .putExtra("sys", systemAudio)
                .putExtra("mic", mic)
                .putExtra("audioOnly", audioOnly);
        if (data != null) service.putExtra("data", data);
        startForegroundService(service);
    }
}
