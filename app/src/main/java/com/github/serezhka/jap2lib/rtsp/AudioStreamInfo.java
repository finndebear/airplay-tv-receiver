package com.github.serezhka.jap2lib.rtsp;

public class AudioStreamInfo implements MediaStreamInfo {

    private final CompressionType compressionType;
    private final AudioFormat audioFormat;
    private final int samplesPerFrame;

    private AudioStreamInfo(CompressionType compressionType, AudioFormat audioFormat, int samplesPerFrame) {
        this.compressionType = compressionType;
        this.audioFormat = audioFormat;
        this.samplesPerFrame = samplesPerFrame;
    }

    @Override
    public StreamType getStreamType() {
        return StreamType.AUDIO;
    }

    public CompressionType getCompressionType() {
        return compressionType;
    }

    public AudioFormat getAudioFormat() {
        return audioFormat;
    }

    public int getSamplesPerFrame() {
        return samplesPerFrame;
    }

    public enum CompressionType {
        LPCM(1),
        ALAC(2),
        AAC(4),
        AAC_ELD(8),
        OPUS(32);

        private final int code;

        CompressionType(int code) {
            this.code = code;
        }

        public static CompressionType fromCode(long code) {
            for (CompressionType type : CompressionType.values()) {
                if (type.code == code) {
                    return type;
                }
            }
            throw new IllegalArgumentException("Unknown compression type with code: " + code);
        }
    }

    public enum AudioFormat {
        PCM_8000_16_1(0x4, 8000, 1, 16),
        PCM_8000_16_2(0x8, 8000, 2, 16),
        PCM_16000_16_1(0x10, 16000, 1, 16),
        PCM_16000_16_2(0x20, 16000, 2, 16),
        PCM_24000_16_1(0x40, 24000, 1, 16),
        PCM_24000_16_2(0x80, 24000, 2, 16),
        PCM_32000_16_1(0x100, 32000, 1, 16),
        PCM_32000_16_2(0x200, 32000, 2, 16),
        PCM_44100_16_1(0x400, 44100, 1, 16),
        PCM_44100_16_2(0x800, 44100, 2, 16),
        PCM_44100_24_1(0x1000, 44100, 1, 24),
        PCM_44100_24_2(0x2000, 44100, 2, 24),
        PCM_48000_16_1(0x4000, 48000, 1, 16),
        PCM_48000_16_2(0x8000, 48000, 2, 16),
        PCM_48000_24_1(0x10000, 48000, 1, 24),
        PCM_48000_24_2(0x20000, 48000, 2, 24),
        ALAC_44100_16_2(0x40000, 44100, 2, 16),
        ALAC_44100_24_2(0x80000, 44100, 2, 24),
        ALAC_48000_16_2(0x100000, 48000, 2, 16),
        ALAC_48000_24_2(0x200000, 48000, 2, 24),
        AAC_LC_44100_2(0x400000, 44100, 2, 16),
        AAC_LC_48000_2(0x800000, 48000, 2, 16),
        AAC_ELD_44100_2(0x1000000, 44100, 2, 16),
        AAC_ELD_48000_2(0x2000000, 48000, 2, 16),
        AAC_ELD_16000_1(0x4000000, 16000, 1, 16),
        AAC_ELD_24000_1(0x8000000, 24000, 1, 16),
        OPUS_16000_1(0x10000000, 16000, 1, 16),
        OPUS_24000_1(0x20000000, 24000, 1, 16),
        OPUS_48000_1(0x40000000, 48000, 1, 16),
        AAC_ELD_44100_1(0x80000000L, 44100, 1, 16),
        AAC_ELD_48000_1(0x100000000L, 48000, 1, 16);

        private final long code;
        public final int sampleRate, channels, bitDepth;

        AudioFormat(long code, int sampleRate, int channels, int bitDepth) {
            this.sampleRate = sampleRate; this.channels = channels; this.bitDepth = bitDepth;
            this.code = code;
        }

        public boolean isAacEld() {
            switch (this) {
                case AAC_ELD_44100_2: case AAC_ELD_48000_2:
                case AAC_ELD_44100_1: case AAC_ELD_48000_1:
                case AAC_ELD_16000_1: case AAC_ELD_24000_1:
                    return true;
                default: return false;
            }
        }

        public long code() { return code; }

        public static AudioFormat fromCode(long code) {
            for (AudioFormat format : AudioFormat.values()) {
                if (format.code == code) {
                    return format;
                }
            }
            throw new IllegalArgumentException("Unknown audio format with code: " + code);
        }
    }

    public static final class AudioStreamInfoBuilder {
        private AudioFormat audioFormat;
        private CompressionType compressionType;
        private int samplesPerFrame;

        public AudioStreamInfoBuilder audioFormat(AudioFormat audioFormat) {
            this.audioFormat = audioFormat;
            return this;
        }

        public AudioStreamInfoBuilder compressionType(CompressionType compressionType) {
            this.compressionType = compressionType;
            return this;
        }

        public AudioStreamInfoBuilder samplesPerFrame(int samplesPerFrame) {
            this.samplesPerFrame = samplesPerFrame;
            return this;
        }

        public AudioStreamInfo build() {
            return new AudioStreamInfo(compressionType, audioFormat, samplesPerFrame);
        }
    }
}
