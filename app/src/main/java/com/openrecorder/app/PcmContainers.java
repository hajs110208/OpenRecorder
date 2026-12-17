package com.openrecorder.app;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

/** Header handling for the lossless containers. Plain Java so it can be checked off-device. */
final class PcmContainers {
    static final int WAV_HEADER_BYTES = 44;
    /** RIFF stores sizes in 32 bits, which caps the sample data just below 4 GiB. */
    static final long WAV_MAX_DATA_BYTES = 0xFFFFFFFFL - WAV_HEADER_BYTES;
    private static final int PCM_24_SCALE = 1 << 23;

    private static final int FLAC_TOTAL_SAMPLES_OFFSET = 21;

    private PcmContainers() {
    }

    /** A canonical integer PCM WAV header for 16 or 24 bits per sample. */
    static ByteBuffer wavHeader(
            int sampleRate, int channelCount, int bitsPerSample, long dataBytes) {
        int blockAlign = channelCount * bitsPerSample / 8;
        ByteBuffer header = ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        // RIFF chunks are padded to an even length, which only the outer size counts.
        header.putInt((int) (dataBytes + (dataBytes & 1) + WAV_HEADER_BYTES - 8));
        header.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        header.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        header.putInt(16);
        header.putShort((short) 1);
        header.putShort((short) channelCount);
        header.putInt(sampleRate);
        header.putInt(sampleRate * blockAlign);
        header.putShort((short) blockAlign);
        header.putShort((short) bitsPerSample);
        header.put("data".getBytes(StandardCharsets.US_ASCII));
        header.putInt((int) dataBytes);
        header.flip();
        return header;
    }

    /** Appends one float sample in [-1, 1] as packed little-endian 24-bit PCM. */
    static void putPcm24(ByteBuffer target, float sample) {
        int value = Math.max(-PCM_24_SCALE,
                Math.min(PCM_24_SCALE - 1, Math.round(sample * PCM_24_SCALE)));
        target.put((byte) value);
        target.put((byte) (value >> 8));
        target.put((byte) (value >> 16));
    }

    /** Bits per sample declared by a buffer starting with a FLAC marker and STREAMINFO. */
    static int flacBitsPerSample(ByteBuffer header) {
        int start = header.position();
        if (header.remaining() <= FLAC_TOTAL_SAMPLES_OFFSET) {
            return 0;
        }
        return (((header.get(start + 20) & 0x01) << 4)
                | ((header.get(start + 21) & 0xF0) >>> 4)) + 1;
    }

    /**
     * A streaming FLAC encoder cannot know the length in advance and leaves it at zero, which
     * players show as an unknown duration. STREAMINFO keeps it in 36 bits starting at the low
     * nibble of byte 21. Files that do not start with a FLAC marker are left untouched.
     */
    static void writeFlacTotalSamples(FileChannel channel, long totalSamples) throws IOException {
        ByteBuffer head = ByteBuffer.allocate(FLAC_TOTAL_SAMPLES_OFFSET + 1);
        while (head.hasRemaining()) {
            if (channel.read(head, head.position()) < 0) {
                return;
            }
        }
        if (head.get(0) != 'f' || head.get(1) != 'L' || head.get(2) != 'a' || head.get(3) != 'C'
                || (head.get(4) & 0x7F) != 0) {
            return;
        }
        ByteBuffer field = ByteBuffer.allocate(5);
        field.put((byte) ((head.get(FLAC_TOTAL_SAMPLES_OFFSET) & 0xF0)
                | ((totalSamples >>> 32) & 0x0F)));
        field.putInt((int) totalSamples);
        field.flip();
        writeFully(channel, field, FLAC_TOTAL_SAMPLES_OFFSET);
    }

    static void writeFully(FileChannel channel, ByteBuffer data, long position)
            throws IOException {
        while (data.hasRemaining()) {
            position += channel.write(data, position);
        }
    }
}
