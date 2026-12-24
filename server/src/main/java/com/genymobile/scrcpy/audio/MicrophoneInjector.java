package com.genymobile.scrcpy.audio;

import com.genymobile.scrcpy.AndroidVersions;
import com.genymobile.scrcpy.AsyncProcessor;
import com.genymobile.scrcpy.util.IO;
import com.genymobile.scrcpy.util.Ln;
import com.genymobile.scrcpy.wrappers.AudioPolicy;

import android.annotation.TargetApi;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.net.LocalSocket;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;

/**
 * Replace the audio recorded by the apps from the device microphone by the audio received from the client.
 * <p>
 * The client sends either raw audio samples (48kHz, mono, 16-bit little-endian), without any header, or OPUS packets having the same duration and
 * the same size, prefixed by their size (16-bit big-endian).
 */
@TargetApi(AndroidVersions.API_33_ANDROID_13)
public final class MicrophoneInjector implements AsyncProcessor {

    // All the audio sources capturing the device microphone
    private static final List<Integer> CAPTURE_PRESETS = Arrays.asList(
            MediaRecorder.AudioSource.DEFAULT,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_PERFORMANCE);

    private static final int SAMPLES_PER_MS = AudioConfig.SAMPLE_RATE / 1000;
    private static final int BYTES_PER_MS = SAMPLES_PER_MS * AudioConfig.BYTES_PER_SAMPLE; // mono

    private static final int CHUNK_MS = 10;

    private static final int OPUS_PACKET_MS = 40;
    private static final int OPUS_MAX_PACKET_SIZE = 2048;

    // Buffering on the device, to absorb the jitter
    private static final int BUFFER_MS = 50;

    // If more audio is pending (typically after the connection stalled), drop it to keep the latency low
    private static final int MAX_PENDING_MS = 100;

    // On buffer underrun, the system injects silence for a short time (about 500ms), then considers that the AudioTrack is inactive, so the apps
    // record the real device microphone again. To avoid that, write some silence if nothing is received for this duration.
    private static final int KEEP_ALIVE_MS = 100;

    private final LocalSocket socket;
    private final AudioCodec codec;
    private final PhoneCallMonitor phoneCallMonitor = new PhoneCallMonitor(this::restartInjection);
    private final DeviceMicrophoneMuter deviceMicrophoneMuter; // may be null
    private volatile Injection injection;

    private Thread thread;

    public MicrophoneInjector(LocalSocket socket, AudioCodec codec, boolean muteDeviceMicrophone) {
        this.socket = socket;
        this.codec = codec;
        deviceMicrophoneMuter = muteDeviceMicrophone ? new DeviceMicrophoneMuter() : null;
    }

    private void forward() throws IOException {
        socket.setSoTimeout(KEEP_ALIVE_MS);
        if (codec == AudioCodec.OPUS) {
            forwardOpus();
        } else {
            forwardRaw();
        }
    }

    private void forwardRaw() throws IOException {
        InputStream input = socket.getInputStream();

        byte[] chunk = new byte[CHUNK_MS * BYTES_PER_MS];
        while (readFully(chunk, chunk.length)) {
            // Block until there is enough space in the AudioTrack buffer
            injection.write(chunk);

            int pending = input.available();
            if (pending > MAX_PENDING_MS * BYTES_PER_MS) {
                // Keep the samples aligned
                long skipped = input.skip(pending - pending % chunk.length);
                Ln.v("Microphone audio is late, " + skipped / BYTES_PER_MS + "ms skipped");
            }
        }
    }

    private void forwardOpus() throws IOException {
        InputStream input = socket.getInputStream();

        byte[] header = new byte[2];
        byte[] packet = new byte[OPUS_MAX_PACKET_SIZE];
        boolean late = false;
        try (MicrophoneDecoder decoder = new MicrophoneDecoder()) {
            while (readFully(header, header.length)) {
                int size = (header[0] & 0xFF) << 8 | (header[1] & 0xFF);
                if (size > packet.length) {
                    throw new IOException("Invalid microphone packet size: " + size);
                }
                if (!readFully(packet, size)) {
                    break;
                }
                // Always decode, even if the samples are dropped, to keep the decoder state consistent
                byte[] samples = decoder.decode(packet, size);

                int pendingPackets = input.available() / (header.length + size);
                if (!late && pendingPackets * OPUS_PACKET_MS > MAX_PENDING_MS) {
                    Ln.v("Microphone audio is late, " + pendingPackets * OPUS_PACKET_MS + "ms skipped");
                    late = true;
                } else if (pendingPackets == 0) {
                    late = false;
                }

                if (!late) {
                    injection.write(samples);
                }
            }
        }
    }

    /**
     * Read the requested number of bytes from the socket.
     *
     * @return {@code false} on end of stream
     */
    private boolean readFully(byte[] buffer, int len) throws IOException {
        int offset = 0;
        while (offset < len) {
            try {
                int r = IO.read(socket.getFileDescriptor(), buffer, offset, len - offset);
                if (r == 0) {
                    return false;
                }
                offset += r;
            } catch (IOException e) {
                if (!IO.isEAgain(e)) {
                    throw e;
                }
                // Nothing received in time
                injection.write(new byte[CHUNK_MS * BYTES_PER_MS]);
            }
        }
        return true;
    }

    /**
     * On some devices, the audio is injected into a phone call only if the injection is started during the call.
     * <p>
     * This method is not called from the injection thread: starting an injection may take more than one second, and the current one must be kept
     * active in the meantime, otherwise the device microphone would be used.
     */
    private void restartInjection() {
        Ln.d("Phone call started, restarting the microphone injection");
        Injection previousInjection = injection;
        try {
            injection = new Injection();
        } catch (ReflectiveOperationException | RuntimeException e) {
            Ln.w("Could not restart the microphone injection", e);
            return;
        }
        previousInjection.stop();
    }

    @Override
    public void start(TerminationListener listener) {
        thread = new Thread(() -> {
            boolean fatalError = false;
            try {
                injection = new Injection();
                phoneCallMonitor.start();
                if (deviceMicrophoneMuter != null) {
                    deviceMicrophoneMuter.start();
                }
                try {
                    forward();
                } finally {
                    if (deviceMicrophoneMuter != null) {
                        deviceMicrophoneMuter.stop();
                        deviceMicrophoneMuter.join();
                    }
                    phoneCallMonitor.stop();
                    phoneCallMonitor.join();
                }
            } catch (Throwable t) {
                Ln.e("Microphone injection error", t);
                fatalError = true;
            } finally {
                if (injection != null) {
                    injection.stop();
                }
                Ln.d("Microphone injector stopped");
                listener.onTerminated(fatalError);
            }
        }, "microphone");
        thread.start();
    }

    @Override
    public void stop() {
        // Do nothing, the thread terminates when the socket is shut down
    }

    @Override
    public void join() throws InterruptedException {
        if (thread != null) {
            thread.join();
        }
    }

    /**
     * An active injection: on creation, the audio recorded by the apps is immediately replaced by the audio written.
     */
    private static final class Injection {

        private final AudioPolicy audioPolicy;
        private final AudioTrack track;
        private boolean stopped;

        Injection() throws ReflectiveOperationException {
            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioConfig.ENCODING)
                    .setSampleRate(AudioConfig.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();

            audioPolicy = AudioPolicy.createRecordInjection(CAPTURE_PRESETS, format);
            audioPolicy.register();
            try {
                track = audioPolicy.createAudioTrackSource();
                track.play();
            } catch (ReflectiveOperationException | RuntimeException e) {
                audioPolicy.unregister();
                throw e;
            }
        }

        synchronized void write(byte[] samples) throws IOException {
            if (stopped) {
                // Replaced by a new injection in the meantime
                return;
            }

            // The system may recreate the track internally (typically when a phone call starts), with its default buffer size
            track.setBufferSizeInFrames(BUFFER_MS * SAMPLES_PER_MS);

            int w = track.write(samples, 0, samples.length);
            if (w < 0) {
                throw new IOException("Could not write audio: " + w);
            }
        }

        synchronized void stop() {
            stopped = true;
            track.release();
            audioPolicy.unregister();
        }
    }
}
