package org.liberationdata.fornax.api.internal;

import org.liberationdata.fornax.api.Speech;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * 16-bit PCM WAV files, written and read the one way everywhere: the audio a client sends a Fornax4j Server to
 * transcribe, the speech a server sends back ({@code Audio.wav} in fornax-core writes its WAVs here), and the speech an
 * in-process {@link org.liberationdata.fornax.api.Speaker} gives, which goes through the same WAV so that it is the same
 * samples as a server's.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class Wav {
    private Wav() {}

    /** A sample as 16-bit PCM: clipped to full scale, then scaled by 32767, so that 1 and -1 are the same distance out. */
    public static short pcm16(float sample) { return (short) Math.round(Math.max(-1f, Math.min(1f, sample)) * 32767f); }

    /** A 16-bit PCM sample as a float, by 32768, as WAV readers take one: -32768 is -1. */
    public static float sample16(short pcm) { return pcm / 32768f; }

    /**
     * The channels, interleaved, as a WAV file's bytes: 16-bit PCM at this rate. Each channel has the same number of
     * samples.
     */
    public static byte[] write(int sampleRate, float[]... channels) {
        int n = channels[0].length, c = channels.length;
        for (float[] ch : channels)
            if (ch.length != n) throw new IllegalArgumentException("channels of " + n + " and " + ch.length + " samples");
        ByteBuffer b = header(sampleRate, c, n);
        for (int i = 0; i < n; i++) for (float[] ch : channels) b.putShort(pcm16(ch[i]));
        return b.array();
    }

    /**
     * Speech as the stereo WAV a Fornax4j Server sends from {@code /v1/audio/speech}, both sides the same, each sample
     * the 16-bit one it was read from ({@link #exact16}): so a server that speaks through an in-process
     * {@link org.liberationdata.fornax.api.Speaker} sends the bytes it sent when it wrote the engine's audio itself
     * ({@code Audio.wav()}). Written by {@link #write} instead, by 32767, each sample past half scale would come out a
     * step nearer zero.
     */
    public static byte[] stereo16(Speech speech) {
        float[] s = speech.samples();
        ByteBuffer b = header(speech.sampleRate(), 2, s.length);
        for (float x : s) {
            short pcm = exact16(x);
            b.putShort(pcm).putShort(pcm);
        }
        return b.array();
    }

    /**
     * The 16-bit sample a sample read from a 16-bit WAV ({@link #sample16}) was: by 32768, the inverse of the read, so
     * the round trip is exact. Clipped to the 16-bit range, for a sample that wasn't read so.
     */
    static short exact16(float sample) {
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(sample * 32768f)));
    }

    /** A 16-bit PCM WAV's 44-byte header for {@code frames} frames of {@code channels}, ready for the samples. */
    private static ByteBuffer header(int sampleRate, int channels, int frames) {
        int data = frames * channels * 2;
        ByteBuffer b = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + data).put("WAVE".getBytes(StandardCharsets.US_ASCII));
        b.put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) channels)
                .putInt(sampleRate).putInt(sampleRate * channels * 2).putShort((short) (channels * 2)).putShort((short) 16);
        b.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(data);
        return b;
    }

    /**
     * A 16-bit PCM WAV's samples as {@link Speech}, its channels mixed down to one (their mean): what a Fornax4j Server
     * sends from {@code /v1/audio/speech}, which is stereo with the same samples on both sides, so the mix is each side
     * as it is.
     *
     * @throws IllegalArgumentException for bytes that aren't a WAV, or one that isn't 16-bit PCM
     */
    public static Speech speech(byte[] wav) {
        ByteBuffer b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        if (wav.length < 12 || b.getInt(0) != 0x46464952 || b.getInt(8) != 0x45564157)   // "RIFF", "WAVE"
            throw new IllegalArgumentException("not a WAV file");
        int format = 0, channels = 0, rate = 0, bits = 0;
        for (long pos = 12; pos + 8 <= wav.length; ) {
            int id = b.getInt((int) pos), size = b.getInt((int) pos + 4), body = (int) pos + 8;
            if (id == 0x20746d66 && size >= 16 && body + 16 <= wav.length) {   // "fmt "
                format = b.getShort(body) & 0xffff;
                channels = b.getShort(body + 2) & 0xffff;
                rate = b.getInt(body + 4);
                bits = b.getShort(body + 14) & 0xffff;
            } else if (id == 0x61746164) {   // "data"
                if (format != 1 || bits != 16 || channels == 0 || rate <= 0)
                    throw new IllegalArgumentException("not a 16-bit PCM WAV (format " + format + ", " + bits + " bits, "
                            + channels + " channels, " + rate + " Hz)");
                int frames = (int) (Math.min(Integer.toUnsignedLong(size), wav.length - body) / (2L * channels));
                float[] mono = new float[frames];
                for (int i = 0; i < frames; i++) {
                    float sum = 0;
                    for (int c = 0; c < channels; c++) sum += sample16(b.getShort(body + (i * channels + c) * 2));
                    mono[i] = sum / channels;
                }
                return new Speech(mono, rate);
            }
            pos = body + Integer.toUnsignedLong(size) + (size & 1);
        }
        throw new IllegalArgumentException("a WAV file with no data");
    }
}
