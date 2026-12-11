package com.thinith.screenrecorder;

import android.content.ContentValues;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Screen -> H.264, (system audio + mic, mixed) -> AAC, both written into one MP4.
 */
class ScreenRecorder {
    interface ErrorListener {
        void onError(String message);
    }

    private static final String TAG = "ScreenRecorder";
    private static final int SAMPLE_RATE = 44100;
    private static final int FRAMES = 1024;

    private final Context context;
    private final MediaProjection projection;
    private final boolean wantSystem, wantMic, audioOnly;
    private final ErrorListener listener;

    private MediaCodec video, audio;
    private Surface surface;
    private VirtualDisplay display;
    private AudioRecord systemRecord, micRecord;
    private Thread videoThread, audioThread;
    private volatile boolean stopping;

    private Uri uri;
    private ParcelFileDescriptor file;
    private MediaMuxer muxer;
    private boolean muxerStarted;
    private int videoTrack = -1, audioTrack = -1;
    private int videoSamples, audioSamples;
    final String where;
    private long baseUs;
    // Encoded data that arrives before both tracks are known.
    private final List<Pending> pending = new ArrayList<>();

    private static class Pending {
        boolean isVideo;
        ByteBuffer data;
        MediaCodec.BufferInfo info;
    }

    ScreenRecorder(Context context, MediaProjection projection,
                   boolean systemAudio, boolean mic, boolean audioOnly, ErrorListener listener) {
        this.context = context;
        this.projection = projection;
        this.wantSystem = systemAudio;
        this.wantMic = mic;
        this.audioOnly = audioOnly;
        this.where = audioOnly ? "Music/ScreenRecordings" : "Movies/ScreenRecordings";
        this.listener = listener;
    }

    void start() throws Exception {
        DisplayMetrics metrics = new DisplayMetrics();
        context.getSystemService(DisplayManager.class)
                .getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics);

        createOutput();
        if (!audioOnly) {
            try {
                createVideoEncoder(metrics, 1920);
            } catch (Exception e) {
                Log.w(TAG, "Full size not supported, using a smaller size", e);
                if (video != null) video.release();
                createVideoEncoder(metrics, 1280);
            }
        }
        if (wantSystem || wantMic) createAudio();
        if (video == null && audio == null) throw new IllegalStateException("Nothing to record");

        baseUs = System.nanoTime() / 1000;
        if (video != null) {
            video.start();
            videoThread = new Thread(() -> guard(this::videoLoop), "video");
            videoThread.start();
        }
        if (audio != null) {
            audio.start();
            if (systemRecord != null) systemRecord.startRecording();
            if (micRecord != null) micRecord.startRecording();
            audioThread = new Thread(() -> guard(this::audioLoop), "audio");
            audioThread.start();
        }
    }

    private void createVideoEncoder(DisplayMetrics metrics, int maxSide) throws Exception {
        float scale = Math.min(1f, maxSide / (float) Math.max(metrics.widthPixels, metrics.heightPixels));
        int width = Math.round(metrics.widthPixels * scale) / 16 * 16;
        int height = Math.round(metrics.heightPixels * scale) / 16 * 16;

        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        // Keep producing frames when the screen is not changing.
        format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);

        video = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        video.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        surface = video.createInputSurface();
        // The display is attached after configure succeeds; frames queue until start().
        display = projection.createVirtualDisplay("recorder", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);
    }

    private void createAudio() throws Exception {
        AudioFormat pcm = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
        int size = Math.max(FRAMES * 8, AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2);

        if (wantSystem && projection != null) {
            AudioPlaybackCaptureConfiguration capture =
                    new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build();
            systemRecord = new AudioRecord.Builder()
                    .setAudioFormat(pcm)
                    .setBufferSizeInBytes(size)
                    .setAudioPlaybackCaptureConfig(capture)
                    .build();
        }
        if (wantMic) {
            micRecord = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(pcm)
                    .setBufferSizeInBytes(size)
                    .build();
        }

        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 128_000);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAMES * 2);
        audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        audio.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    }

    private void createOutput() throws Exception {
        String stamp = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date());
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, (audioOnly ? "AR_" : "SR_") + stamp + (audioOnly ? ".m4a" : ".mp4"));
        values.put(MediaStore.MediaColumns.MIME_TYPE, audioOnly ? "audio/mp4" : "video/mp4");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                (audioOnly ? Environment.DIRECTORY_MUSIC : Environment.DIRECTORY_MOVIES) + "/ScreenRecordings");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        uri = context.getContentResolver().insert(audioOnly
                ? MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IllegalStateException("Cannot create video file");
        file = context.getContentResolver().openFileDescriptor(uri, "rw");
        muxer = new MediaMuxer(file.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
    }

    private void guard(Runnable work) {
        try {
            work.run();
        } catch (Exception e) {
            Log.e(TAG, "Recording error", e);
            if (!stopping) listener.onError(e.getMessage());
        }
    }

    private void videoLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean endSent = false;
        long deadline = 0;
        while (true) {
            if (stopping && !endSent) {
                video.signalEndOfInputStream();
                endSent = true;
                deadline = System.currentTimeMillis() + 3000;
            }
            if (drainOne(video, info, true)) return;
            if (endSent && System.currentTimeMillis() > deadline) return;
        }
    }

    private void audioLoop() {
        short[] system = new short[FRAMES];
        short[] voice = new short[FRAMES];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long startUs = System.nanoTime() / 1000;
        long total = 0;

        while (!stopping) {
            int a = systemRecord != null ? systemRecord.read(system, 0, FRAMES) : 0;
            int b = micRecord != null ? micRecord.read(voice, 0, FRAMES) : 0;
            if (a < 0 || b < 0) throw new IllegalStateException("Audio read failed");
            int count = Math.max(a, b);
            if (count == 0) continue;

            int index = audio.dequeueInputBuffer(10_000);
            while (index < 0 && !stopping) {
                drainOne(audio, info, false);
                index = audio.dequeueInputBuffer(10_000);
            }
            if (index < 0) break;

            ByteBuffer in = audio.getInputBuffer(index);
            in.clear();
            in.order(ByteOrder.nativeOrder());
            for (int i = 0; i < count; i++) {
                int mixed = (i < a ? system[i] : 0) + (i < b ? voice[i] : 0);
                in.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, mixed)));
            }
            audio.queueInputBuffer(index, 0, count * 2, startUs + total * 1_000_000L / SAMPLE_RATE, 0);
            total += count;
            drainOne(audio, info, false);
        }

        long deadline = System.currentTimeMillis() + 3000;
        boolean endSent = false;
        while (System.currentTimeMillis() < deadline) {
            if (!endSent) {
                int index = audio.dequeueInputBuffer(10_000);
                if (index >= 0) {
                    audio.queueInputBuffer(index, 0, 0, startUs + total * 1_000_000L / SAMPLE_RATE,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    endSent = true;
                }
            }
            if (drainOne(audio, info, false)) return;
        }
    }

    /** Moves one encoder output into the MP4. Returns true at end of stream. */
    private boolean drainOne(MediaCodec codec, MediaCodec.BufferInfo info, boolean isVideo) {
        int index = codec.dequeueOutputBuffer(info, 10_000);
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            addTrack(codec.getOutputFormat(), isVideo);
            return false;
        }
        if (index < 0) return false;
        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
            ByteBuffer out = codec.getOutputBuffer(index);
            out.position(info.offset);
            out.limit(info.offset + info.size);
            write(out, info, isVideo);
        }
        codec.releaseOutputBuffer(index, false);
        return (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
    }

    private synchronized void addTrack(MediaFormat format, boolean isVideo) {
        if (isVideo) videoTrack = muxer.addTrack(format);
        else audioTrack = muxer.addTrack(format);

        if (!muxerStarted && (video == null || videoTrack >= 0) && (audio == null || audioTrack >= 0)) {
            muxer.start();
            muxerStarted = true;
            for (Pending p : pending) writeNow(p.data, p.info, p.isVideo);
            pending.clear();
        }
    }

    private synchronized void write(ByteBuffer data, MediaCodec.BufferInfo info, boolean isVideo) {
        MediaCodec.BufferInfo copy = new MediaCodec.BufferInfo();
        // Audio and video share one clock, shifted so the file starts near zero.
        copy.set(0, info.size, Math.max(0, info.presentationTimeUs - baseUs),
                info.flags & ~MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        ByteBuffer bytes = ByteBuffer.allocate(info.size);
        bytes.put(data);
        bytes.flip();
        if (muxerStarted) {
            writeNow(bytes, copy, isVideo);
        } else {
            Pending p = new Pending();
            p.isVideo = isVideo;
            p.data = bytes;
            p.info = copy;
            pending.add(p);
        }
    }

    private void writeNow(ByteBuffer data, MediaCodec.BufferInfo info, boolean isVideo) {
        muxer.writeSampleData(isVideo ? videoTrack : audioTrack, data, info);
        if (isVideo) videoSamples++; else audioSamples++;
    }

    /** Stops everything. Returns true if a playable file was saved. Safe to call once. */
    boolean stop() {
        stopping = true;
        join(audioThread);
        join(videoThread);

        quietly(() -> display.release());
        quietly(() -> systemRecord.stop());
        quietly(() -> systemRecord.release());
        quietly(() -> micRecord.stop());
        quietly(() -> micRecord.release());
        quietly(() -> video.stop());
        quietly(() -> video.release());
        quietly(() -> audio.stop());
        quietly(() -> audio.release());
        quietly(() -> surface.release());

        boolean ok = false;
        synchronized (this) {
            if (muxerStarted && (audioOnly ? audioSamples : videoSamples) > 0) {
                try {
                    muxer.stop();
                    ok = true;
                } catch (Exception e) {
                    Log.e(TAG, "Could not finish file", e);
                }
            }
            quietly(() -> muxer.release());
        }
        quietly(() -> {
            try {
                file.close();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        if (uri != null) {
            if (ok) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                context.getContentResolver().update(uri, values, null, null);
            } else {
                context.getContentResolver().delete(uri, null, null);
            }
        }
        return ok;
    }

    private static void join(Thread thread) {
        if (thread == null) return;
        try {
            thread.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Cleanup helper: some objects may be null or already stopped. */
    private static void quietly(Runnable r) {
        try {
            r.run();
        } catch (Exception ignored) { }
    }
}
