package com.openrecorder.app;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.Process;
import android.util.Log;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.function.Consumer;

/**
 * Records PCM to a WAV or FLAC file for sound-only recordings. Internal audio is captured in
 * stereo. When the microphone is recorded as well, it is mixed into the same file, because neither
 * container holds a second track.
 *
 * <p>24 bits are offered for the microphone alone: playback capture only delivers 16-bit audio.
 * The microphone is then read as float, and how much of that precision is real depends on the
 * device's audio hardware and driver.
 */
final class LosslessAudioRecorder {
    private static final String TAG = "LosslessAudioRecorder";
    private static final int READ_FRAMES = 4096;
    private static final int FLAC_COMPRESSION_LEVEL = 5;
    private static final long CODEC_TIMEOUT_US = 10_000L;
    private static final int MAX_CODEC_POLLS = 200;
    private static final long WORKER_JOIN_TIMEOUT_MS = 5_000L;

    private final Context context;
    private final MediaProjection projection;
    private final boolean capturePlayback;
    private final boolean includeMicrophone;
    private final boolean flac;
    private final boolean highResolution;
    /** Size of one sample as it is handed to the file or the encoder. */
    private final int bytesPerSample;
    private final int sampleRate;
    private final int channelCount;
    private final AudioTimestamp captureTimestamp = new AudioTimestamp();
    private final Object pauseLock = new Object();

    private AudioRecord playbackRecord;
    private AudioRecord microphoneRecord;
    private MediaCodec codec;
    private final MediaCodec.BufferInfo codecBufferInfo = new MediaCodec.BufferInfo();
    private FileChannel output;
    private RecordingTimeline timeline;
    private Thread worker;
    private Consumer<Exception> failureListener;
    private Runnable sizeLimitListener;
    private volatile Exception failure;
    private volatile boolean running;
    private volatile boolean paused;
    private volatile boolean finalized;
    private volatile long framesWritten;
    private boolean prepared;
    private boolean started;
    private boolean sizeLimitReached;
    private long outputPosition;
    private long captureSessionFrames;
    private long lastEstimatedBufferEndNanos = Long.MIN_VALUE;
    private byte[] flacHeader;

    LosslessAudioRecorder(
            Context context,
            MediaProjection projection,
            AudioSource audioSource,
            int sampleRate,
            boolean flac,
            boolean highResolution) {
        this.context = context.getApplicationContext();
        this.projection = projection;
        this.capturePlayback = audioSource.usesInternalAudio();
        this.includeMicrophone = audioSource.usesMicrophone();
        if (!capturePlayback && !includeMicrophone) {
            throw new IllegalArgumentException("An audio capture source is required");
        }
        this.sampleRate = RecordingOptions.normalizeSampleRate(sampleRate);
        this.channelCount = capturePlayback ? 2 : 1;
        this.flac = flac;
        this.highResolution = highResolution && !capturePlayback;
        // The FLAC encoder takes float input for 24 bits, while WAV stores packed integers.
        this.bytesPerSample = !this.highResolution ? 2 : flac ? 4 : 3;
    }

    /** Listeners are called from the capture thread. */
    void setListeners(Consumer<Exception> failureListener, Runnable sizeLimitListener) {
        this.failureListener = failureListener;
        this.sizeLimitListener = sizeLimitListener;
    }

    synchronized void prepare() throws IOException {
        if (prepared) {
            return;
        }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("RECORD_AUDIO permission is required");
        }
        try {
            if (capturePlayback) {
                AudioPlaybackCaptureConfiguration captureConfiguration =
                        new AudioPlaybackCaptureConfiguration.Builder(projection)
                                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                                .build();
                playbackRecord = new AudioRecord.Builder()
                        .setAudioFormat(captureFormat(AudioFormat.CHANNEL_IN_STEREO))
                        .setBufferSizeInBytes(bufferSize(AudioFormat.CHANNEL_IN_STEREO))
                        .setAudioPlaybackCaptureConfig(captureConfiguration)
                        .build();
                ensureInitialized(playbackRecord, "Internal audio recorder");
            }
            if (includeMicrophone) {
                microphoneRecord = new AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.MIC)
                        .setAudioFormat(captureFormat(AudioFormat.CHANNEL_IN_MONO))
                        .setBufferSizeInBytes(bufferSize(AudioFormat.CHANNEL_IN_MONO))
                        .build();
                ensureInitialized(microphoneRecord, "Microphone recorder");
            }
            if (flac) {
                MediaFormat format = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_FLAC, sampleRate, channelCount);
                format.setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, FLAC_COMPRESSION_LEVEL);
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,
                        READ_FRAMES * channelCount * bytesPerSample);
                if (highResolution) {
                    format.setInteger(
                            MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT);
                }
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC);
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
            }
            prepared = true;
        } catch (IOException | RuntimeException error) {
            releaseResources();
            if (error instanceof SecurityException) {
                throw (SecurityException) error;
            }
            throw new IOException("Unable to prepare lossless audio capture", error);
        }
    }

    /** The descriptor stays owned by the caller and must remain open until this has stopped. */
    synchronized void setOutput(FileDescriptor descriptor) throws IOException {
        if (started || output != null) {
            throw new IllegalStateException("Audio output cannot be changed");
        }
        // The stream does not own the descriptor, so it is deliberately never closed here.
        output = new FileOutputStream(descriptor).getChannel();
        output.truncate(0L);
    }

    synchronized void start(RecordingTimeline timeline) throws IOException {
        if (started) {
            throw new IllegalStateException("Audio recorder is single-use");
        }
        if (output == null || timeline == null) {
            throw new IllegalStateException("Audio output is not configured");
        }
        prepare();
        this.timeline = timeline;
        if (!flac) {
            // Sizes are filled in once the recording ends.
            append(PcmContainers.wavHeader(sampleRate, channelCount, bitsPerSample(), 0L));
        }
        startRecords();
        started = true;
        running = true;
        worker = new Thread(this::captureLoop, "LosslessAudioCapture");
        worker.start();
    }

    private int bitsPerSample() {
        return highResolution ? 24 : 16;
    }

    private int captureEncoding() {
        return highResolution ? AudioFormat.ENCODING_PCM_FLOAT : AudioFormat.ENCODING_PCM_16BIT;
    }

    private AudioFormat captureFormat(int channelMask) {
        return new AudioFormat.Builder()
                .setEncoding(captureEncoding())
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build();
    }

    private int bufferSize(int channelMask) throws IOException {
        int minimumBuffer = AudioRecord.getMinBufferSize(
                sampleRate, channelMask, captureEncoding());
        if (minimumBuffer <= 0) {
            throw new IOException("Unsupported audio capture configuration");
        }
        return Math.max(minimumBuffer * 4, 128 * 1024);
    }

    private static void ensureInitialized(AudioRecord record, String name) throws IOException {
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            throw new IOException(name + " is unavailable");
        }
    }

    private void startRecords() throws IOException {
        try {
            for (AudioRecord record : new AudioRecord[] {playbackRecord, microphoneRecord}) {
                if (record == null) continue;
                record.startRecording();
                if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IOException("Audio capture did not start");
                }
            }
        } catch (IllegalStateException error) {
            throw new IOException("Unable to start audio capture", error);
        }
    }

    private void captureLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            capture();
        } catch (Exception error) {
            failure = error;
            Log.e(TAG, "Audio capture failed", error);
        }
        running = false;
        // Whatever was captured is still turned into a playable file after a failure.
        try {
            finishOutput();
        } catch (Exception error) {
            Log.e(TAG, "Unable to finalize the audio file", error);
            if (failure == null) {
                failure = error;
            }
        }
        if (failure != null) {
            if (failureListener != null) {
                failureListener.accept(failure);
            }
        } else if (sizeLimitReached && sizeLimitListener != null) {
            sizeLimitListener.run();
        }
    }

    private void capture() throws IOException, InterruptedException {
        AudioRecord primary = capturePlayback ? playbackRecord : microphoneRecord;
        boolean mixing = capturePlayback && includeMicrophone;
        short[] samples = highResolution ? null : new short[READ_FRAMES * channelCount];
        float[] floatSamples = highResolution ? new float[READ_FRAMES * channelCount] : null;
        ByteBuffer pcm = ByteBuffer.allocate(READ_FRAMES * channelCount * bytesPerSample)
                .order(ByteOrder.LITTLE_ENDIAN);
        short[] microphone = mixing ? new short[READ_FRAMES] : null;

        while (running && !sizeLimitReached) {
            synchronized (pauseLock) {
                while (running && paused) {
                    pauseLock.wait();
                }
            }
            if (!running) {
                break;
            }
            int count = highResolution
                    ? primary.read(
                            floatSamples, 0, floatSamples.length, AudioRecord.READ_BLOCKING)
                    : primary.read(samples, 0, samples.length, AudioRecord.READ_BLOCKING);
            if (count <= 0) {
                if (paused) continue;
                if (!running) break;
                throw new IOException("Audio read failed: " + count);
            }
            int frames = count / channelCount;
            long startFrame = captureSessionFrames;
            captureSessionFrames += frames;
            long startNanos = estimateBufferStartNanos(primary, startFrame, frames);

            if (mixing) {
                int microphoneCount = microphoneRecord.read(
                        microphone, 0, frames, AudioRecord.READ_BLOCKING);
                if (microphoneCount <= 0) {
                    if (paused) continue;
                    if (!running) break;
                    throw new IOException("Microphone read failed: " + microphoneCount);
                }
                frames = Math.min(frames, microphoneCount);
                mix(samples, microphone, frames);
            }
            pcm.clear();
            int sampleCount = frames * channelCount;
            for (int index = 0; index < sampleCount; index++) {
                if (!highResolution) {
                    pcm.putShort(samples[index]);
                } else if (flac) {
                    pcm.putFloat(floatSamples[index]);
                } else {
                    PcmContainers.putPcm24(pcm, floatSamples[index]);
                }
            }
            writeIncludedFrames(pcm, frames, startNanos);
        }
    }

    /** Adds the mono microphone to both channels at unity gain. */
    private void mix(short[] stereo, short[] microphone, int frames) {
        for (int frame = 0; frame < frames; frame++) {
            for (int channel = 0; channel < channelCount; channel++) {
                int index = frame * channelCount + channel;
                int mixed = stereo[index] + microphone[frame];
                stereo[index] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, mixed));
            }
        }
    }

    /** Writes only the parts of a buffer that were not captured while paused or after stopping. */
    private void writeIncludedFrames(ByteBuffer pcm, int frames, long startNanos)
            throws IOException {
        long endNanos = startNanos + AudioFrameClock.framesToNanos(frames, sampleRate);
        long cursorNanos = startNanos;
        while (cursorNanos < endNanos) {
            RecordingTimeline.IncludedRange range =
                    timeline.findNextIncludedRange(cursorNanos, endNanos);
            if (range == null) {
                return;
            }
            int from = frameOffset(range.startNanos, startNanos, frames);
            int to = frameOffset(range.endNanos, startNanos, frames);
            if (to > from) {
                writeFrames(pcm, from, to - from);
            }
            if (range.endNanos <= cursorNanos) {
                return;
            }
            cursorNanos = range.endNanos;
        }
    }

    private int frameOffset(long timestampNanos, long bufferStartNanos, int frames) {
        long offset = AudioFrameClock.nanosToFramesCeil(
                Math.max(0L, timestampNanos - bufferStartNanos), sampleRate);
        return (int) Math.min(frames, offset);
    }

    private void writeFrames(ByteBuffer source, int fromFrame, int frames) throws IOException {
        int frameBytes = channelCount * bytesPerSample;
        if (!flac) {
            long room = PcmContainers.WAV_MAX_DATA_BYTES / frameBytes - framesWritten;
            if (frames > room) {
                frames = (int) room;
                sizeLimitReached = true;
            }
        }
        ByteBuffer pcm = ByteBuffer.wrap(
                source.array(), fromFrame * frameBytes, frames * frameBytes).slice();
        if (flac) {
            encode(pcm, frames);
        } else {
            append(pcm);
            framesWritten += frames;
        }
    }

    private void append(ByteBuffer data) throws IOException {
        int length = data.remaining();
        PcmContainers.writeFully(output, data, outputPosition);
        outputPosition += length;
    }

    private void encode(ByteBuffer pcm, int frames) throws IOException {
        int frameBytes = channelCount * bytesPerSample;
        int remaining = frames;
        int polls = 0;
        while (remaining > 0) {
            int inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US);
            if (inputIndex < 0) {
                drainCodec(false);
                if (++polls >= MAX_CODEC_POLLS) {
                    throw new IOException("Timed out while feeding the FLAC encoder");
                }
                continue;
            }
            ByteBuffer input = codec.getInputBuffer(inputIndex);
            if (input == null) {
                throw new IOException("FLAC encoder input buffer is unavailable");
            }
            input.clear();
            int chunk = Math.min(remaining, input.remaining() / frameBytes);
            if (chunk == 0) {
                throw new IOException("FLAC encoder input buffer is too small");
            }
            pcm.limit(pcm.position() + chunk * frameBytes);
            input.put(pcm);
            pcm.limit(pcm.capacity());
            codec.queueInputBuffer(inputIndex, 0, chunk * frameBytes, presentationTimeUs(), 0);
            framesWritten += chunk;
            remaining -= chunk;
            polls = 0;
            drainCodec(false);
        }
    }

    private long presentationTimeUs() {
        return AudioFrameClock.framesToNanos(framesWritten, sampleRate) / 1_000L;
    }

    private void drainCodec(boolean untilEnd) throws IOException {
        int polls = 0;
        while (true) {
            int index = codec.dequeueOutputBuffer(
                    codecBufferInfo, untilEnd ? CODEC_TIMEOUT_US : 0L);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!untilEnd) return;
                if (++polls >= MAX_CODEC_POLLS) {
                    throw new IOException("Timed out while draining the FLAC encoder");
                }
                continue;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                ByteBuffer header = codec.getOutputFormat().getByteBuffer("csd-0");
                if (header != null) {
                    flacHeader = new byte[header.remaining()];
                    header.duplicate().get(flacHeader);
                }
                continue;
            }
            if (index < 0) continue;
            try {
                ByteBuffer data = codec.getOutputBuffer(index);
                if (data != null && codecBufferInfo.size > 0) {
                    data.position(codecBufferInfo.offset);
                    data.limit(codecBufferInfo.offset + codecBufferInfo.size);
                    // Encoders normally emit the stream header first. If one only reports it in
                    // the output format, write it before the first audio frame.
                    if (outputPosition == 0L) {
                        boolean inline = startsWithFlacMarker(data);
                        if (!inline && flacHeader == null) {
                            throw new IOException("FLAC encoder did not provide a stream header");
                        }
                        ByteBuffer header = inline ? data : ByteBuffer.wrap(flacHeader);
                        // An encoder without float support would misread the input as 16-bit.
                        if (PcmContainers.flacBitsPerSample(header) != bitsPerSample()) {
                            throw new IOException(
                                    "FLAC encoder cannot write " + bitsPerSample() + "-bit audio");
                        }
                        if (!inline) {
                            append(header);
                        }
                    }
                    append(data);
                }
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
            if ((codecBufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                return;
            }
            polls = 0;
        }
    }

    private static boolean startsWithFlacMarker(ByteBuffer data) {
        int start = data.position();
        return data.remaining() >= 4
                && data.get(start) == 'f' && data.get(start + 1) == 'L'
                && data.get(start + 2) == 'a' && data.get(start + 3) == 'C';
    }

    private void finishOutput() throws IOException {
        if (flac) {
            for (int attempts = 0; ; attempts++) {
                int inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US);
                if (inputIndex >= 0) {
                    codec.queueInputBuffer(inputIndex, 0, 0, presentationTimeUs(),
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    break;
                }
                if (attempts >= MAX_CODEC_POLLS) {
                    throw new IOException("Timed out while signaling the FLAC encoder");
                }
                drainCodec(false);
            }
            drainCodec(true);
            PcmContainers.writeFlacTotalSamples(output, framesWritten);
        } else {
            long dataBytes = framesWritten * channelCount * bytesPerSample;
            if ((dataBytes & 1) != 0) {
                append(ByteBuffer.wrap(new byte[1]));
            }
            PcmContainers.writeFully(output, PcmContainers.wavHeader(
                    sampleRate, channelCount, bitsPerSample(), dataBytes), 0L);
        }
        output.force(false);
        finalized = true;
    }

    /** True once the file on disk is complete and playable. */
    boolean isFinalized() {
        return finalized;
    }

    boolean hasSamples() {
        return framesWritten > 0L;
    }

    synchronized void pause() {
        if (!started || !running) {
            throw new IllegalStateException("Audio recording is not active");
        }
        synchronized (pauseLock) {
            if (paused) return;
            paused = true;
        }
        stopRecords();
    }

    synchronized void resume() throws IOException {
        if (!started || !running) {
            throw new IllegalStateException("Audio recording is not active");
        }
        synchronized (pauseLock) {
            if (!paused) return;
            startRecords();
            captureSessionFrames = 0L;
            lastEstimatedBufferEndNanos = Long.MIN_VALUE;
            paused = false;
            pauseLock.notifyAll();
        }
    }

    synchronized void requestStop() {
        running = false;
        synchronized (pauseLock) {
            paused = false;
            pauseLock.notifyAll();
        }
        stopRecords();
    }

    synchronized void awaitStopped() throws IOException {
        if (!started) return;
        joinWorker();
        if (failure != null) {
            throw new IOException("Lossless audio capture failed", failure);
        }
    }

    synchronized void release() {
        requestStop();
        try {
            joinWorker();
        } catch (IOException error) {
            Log.w(TAG, "Unable to stop the audio worker cleanly", error);
        }
        // A worker that is still alive keeps using these, so leave them to it.
        if (worker == null) {
            releaseResources();
        }
    }

    private void joinWorker() throws IOException {
        Thread activeWorker = worker;
        if (activeWorker == null || activeWorker == Thread.currentThread()) return;
        try {
            activeWorker.join(WORKER_JOIN_TIMEOUT_MS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while stopping audio", error);
        }
        if (activeWorker.isAlive()) {
            activeWorker.interrupt();
            throw new IOException("Timed out while stopping audio capture");
        }
        worker = null;
    }

    private long estimateBufferStartNanos(AudioRecord record, long startFrame, int frames) {
        long estimateNanos;
        int result;
        try {
            result = record.getTimestamp(captureTimestamp, AudioTimestamp.TIMEBASE_MONOTONIC);
        } catch (RuntimeException ignored) {
            result = AudioRecord.ERROR_INVALID_OPERATION;
        }
        if (result == AudioRecord.SUCCESS) {
            estimateNanos = AudioFrameClock.frameTimeNanos(captureTimestamp.framePosition,
                    captureTimestamp.nanoTime, startFrame, sampleRate);
        } else if (lastEstimatedBufferEndNanos != Long.MIN_VALUE) {
            estimateNanos = lastEstimatedBufferEndNanos;
        } else {
            estimateNanos = System.nanoTime()
                    - AudioFrameClock.framesToNanos(frames, sampleRate);
        }
        lastEstimatedBufferEndNanos =
                estimateNanos + AudioFrameClock.framesToNanos(frames, sampleRate);
        return estimateNanos;
    }

    private void stopRecords() {
        for (AudioRecord record : new AudioRecord[] {playbackRecord, microphoneRecord}) {
            if (record == null) continue;
            try {
                if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop();
                }
            } catch (IllegalStateException ignored) {
                // The audio server may already have stopped this recorder.
            }
        }
    }

    private void releaseResources() {
        for (AudioRecord record : new AudioRecord[] {playbackRecord, microphoneRecord}) {
            if (record != null) record.release();
        }
        playbackRecord = null;
        microphoneRecord = null;
        if (codec != null) {
            codec.release();
            codec = null;
        }
    }
}
