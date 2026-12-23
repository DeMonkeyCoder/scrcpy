package com.genymobile.scrcpy.audio;

import com.genymobile.scrcpy.AndroidVersions;

import android.annotation.TargetApi;
import android.media.MediaCodec;
import android.media.MediaFormat;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Decode the OPUS packets received from the client (48kHz, mono) to raw 16-bit audio samples.
 */
@TargetApi(AndroidVersions.API_29_ANDROID_10)
public final class MicrophoneDecoder implements Closeable {

    // Values used by libopus at 48kHz (see RFC 7845)
    private static final int PRE_SKIP_SAMPLES = 312;
    private static final long SEEK_PRE_ROLL_NS = 80_000_000;

    private static final int INPUT_TIMEOUT_US = 100_000;

    // Decoding a packet is very fast. If the decoded audio is not available in time, then it will be returned for the next packet.
    private static final int OUTPUT_TIMEOUT_US = 20_000;

    private final MediaCodec mediaCodec;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private long pts;

    public MicrophoneDecoder() throws IOException {
        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, AudioConfig.SAMPLE_RATE, 1);
        // <https://developer.android.com/reference/android/media/MediaCodec#CSD>
        format.setByteBuffer("csd-0", createOpusHead());
        format.setByteBuffer("csd-1", createLong(PRE_SKIP_SAMPLES * 1_000_000_000L / AudioConfig.SAMPLE_RATE));
        format.setByteBuffer("csd-2", createLong(SEEK_PRE_ROLL_NS));

        mediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        try {
            mediaCodec.configure(format, null, null, 0);
            mediaCodec.start();
        } catch (RuntimeException e) {
            mediaCodec.release();
            throw e;
        }
    }

    private static ByteBuffer createOpusHead() {
        // <https://datatracker.ietf.org/doc/html/rfc7845#section-5.1>
        ByteBuffer buffer = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("OpusHead".getBytes(StandardCharsets.US_ASCII));
        buffer.put((byte) 1); // version
        buffer.put((byte) 1); // channel count
        buffer.putShort((short) PRE_SKIP_SAMPLES);
        buffer.putInt(AudioConfig.SAMPLE_RATE);
        buffer.putShort((short) 0); // output gain
        buffer.put((byte) 0); // channel mapping family
        buffer.flip();
        return buffer;
    }

    private static ByteBuffer createLong(long value) {
        ByteBuffer buffer = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder());
        buffer.putLong(value);
        buffer.flip();
        return buffer;
    }

    /**
     * Decode a packet.
     *
     * @return the decoded audio samples (possibly empty)
     */
    public byte[] decode(byte[] packet, int size) throws IOException {
        int inputIndex = mediaCodec.dequeueInputBuffer(INPUT_TIMEOUT_US);
        if (inputIndex < 0) {
            throw new IOException("Microphone decoder is stuck");
        }
        mediaCodec.getInputBuffer(inputIndex).put(packet, 0, size);
        mediaCodec.queueInputBuffer(inputIndex, 0, size, pts, 0);
        pts += 1; // the presentation timestamp must be increasing, but its value is not used

        byte[] samples = {};
        int timeout = OUTPUT_TIMEOUT_US;
        while (true) {
            int outputIndex = mediaCodec.dequeueOutputBuffer(bufferInfo, timeout);
            if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return samples;
            }
            if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                int channels = mediaCodec.getOutputFormat().getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                if (channels != 1) {
                    throw new IOException("Unexpected microphone channel count: " + channels);
                }
            } else if (outputIndex >= 0) {
                int offset = samples.length;
                ByteBuffer buffer = mediaCodec.getOutputBuffer(outputIndex);
                samples = Arrays.copyOf(samples, offset + bufferInfo.size);
                buffer.position(bufferInfo.offset);
                buffer.get(samples, offset, bufferInfo.size);
                mediaCodec.releaseOutputBuffer(outputIndex, false);
                // One packet produces one buffer, but also retrieve any other buffer already available
                timeout = 0;
            }
        }
    }

    @Override
    public void close() {
        mediaCodec.release();
    }
}
