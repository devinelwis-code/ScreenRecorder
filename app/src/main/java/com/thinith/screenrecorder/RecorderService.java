package com.thinith.screenrecorder;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/** Foreground service, so recording continues while you use other apps. */
public class RecorderService extends Service {
    static final String ACTION_START = "start";
    static final String ACTION_STOP = "stop";
    static final int IDLE = 0, STARTING = 1, RECORDING = 2, SAVING = 3;

    // Read by the UI. The service and activity run in the same process.
    static volatile int state = IDLE;
    static volatile long startedAt;
    static volatile String message = "Ready to Capture";

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private ScreenRecorder recorder;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_START.equals(action)) begin(intent);
        else if (ACTION_STOP.equals(action)) finish(null);
        else stopSelf();
        return START_NOT_STICKY;
    }

    private void begin(Intent intent) {
        if (recorder != null) return;
        boolean systemAudio = intent.getBooleanExtra("sys", true);
        boolean mic = intent.getBooleanExtra("mic", true);
        boolean audioOnly = intent.getBooleanExtra("audioOnly", false);
        boolean needProjection = !audioOnly || systemAudio;
        try {
            // Must be in the foreground BEFORE asking for the projection (Android 10+).
            int type = 0;
            if (needProjection) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            if (mic && Build.VERSION.SDK_INT >= 30) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            }
            startForeground(1, notification(), type);

            if (needProjection) {
                projection = getSystemService(MediaProjectionManager.class)
                        .getMediaProjection(intent.getIntExtra("code", 0), intent.getParcelableExtra("data"));
                // Fires when the user taps the system's own "Stop sharing" control.
                projection.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        finish(null);
                    }
                }, main);
            }

            recorder = new ScreenRecorder(this, projection, systemAudio, mic, audioOnly,
                    error -> main.post(() -> finish(error)));
            recorder.start();
            startedAt = SystemClock.elapsedRealtime();
            state = RECORDING;
            message = "Recording";
        } catch (Exception e) {
            Log.e("ScreenRecorder", "Could not start", e);
            if (recorder != null) recorder.stop();
            recorder = null;
            release();
            state = IDLE;
            message = "Could not start: " + e.getMessage();
            stopSelf();
        }
    }

    private void finish(String error) {
        if (state != RECORDING) return;
        state = SAVING;
        message = "Saving…";
        ScreenRecorder current = recorder;
        String where = current.where;
        new Thread(() -> {
            boolean saved = current.stop();
            main.post(() -> {
                recorder = null;
                release();
                if (!saved) message = "Recording failed" + (error == null ? "" : ": " + error);
                else message = error == null ? "Saved to " + where : "Stopped early, file saved";
                state = IDLE;
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            });
        }).start();
    }

    private void release() {
        if (projection != null) {
            MediaProjection p = projection;
            projection = null;
            p.stop();
        }
    }

    @Override
    public void onDestroy() {
        if (state == RECORDING && recorder != null) {
            recorder.stop();
            release();
            state = IDLE;
        }
        super.onDestroy();
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                "rec", "Recording", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, RecorderService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "rec")
                .setSmallIcon(R.drawable.ic_app)
                .setContentTitle("Recording in progress")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop & Save", stop).build())
                .build();
    }
}
