package vavi.sound.mdsdrv;

import java.util.function.Consumer;

import musicDriverInterface.ChipDatum;


/**
 * MdsPcm - Emulates mdssub.z80 PCM mixing logic.
 * <p>
 * Like the original this mixes a buffer (32 samples from 2 channels, or 30 samples from 3
 * channels) at a time, and picks up requests of the 68000 side ({@link MdsDrv}) from the Z80 RAM
 * between two buffers. What is left out is the buffering ahead that hides DMA waits.
 */
public class MdsPcm {

    private final byte[] z80Ram;

    // Z80 RAM offsets (from mdssub.inc)
    private static final int Z_MODE_CHANGE = 0x0e02;
    private static final int Z_KEY_ON = 0x0e03;
    private static final int Z_MODE = 0x0e05;
    private static final int Z_PCM1 = 0x0e08;

    // Offsets within Z_PCM struct
    private static final int ZP_KEY_ON = 0;
    private static final int ZP_VOL = 1;
    private static final int ZP_PITCH = 2;
    private static final int ZP_BANK = 3;
    private static final int ZP_ADDR = 4;
    private static final int ZP_COUNT = 6;

    /** output rate of the mixing modes (2 and 3 channels) */
    private static final double RATE_2CH = 17500;
    private static final double RATE_3CH = 13300;

    /** pitch_update_fill/mix: whether to advance to the next byte after each of 8 output samples */
    private static final int[][] pitch_update = {
            {0, 0, 0, 0, 0, 0, 0, 1},
            {0, 0, 0, 1, 0, 0, 0, 1},
            {0, 0, 1, 0, 0, 1, 0, 1},
            {0, 1, 0, 1, 0, 1, 0, 1},
            {0, 1, 0, 1, 0, 1, 1, 1},
            {0, 1, 1, 1, 0, 1, 1, 1},
            {0, 1, 1, 1, 1, 1, 1, 1},
            {1, 1, 1, 1, 1, 1, 1, 1},
    };

    /** Internal state for playback */
    private static class ChannelState {
        boolean active;
        /** position in the PCM data */
        int position;
        /** 1-8 */
        int pitch = 1;
        /** high byte 1: end */
        int count;
    }

    private final ChannelState[] channels = {new ChannelState(), new ChannelState(), new ChannelState()};

    private final int[] buffer = new int[32];
    private int bufferSize;
    private int bufferPos;
    /** no channel is playing, the DAC is off so that FM6 can be heard */
    private boolean idle;

    private double accumulator = 0;
    private double hostSampleRate;

    private Consumer<ChipDatum> fmCallback;

    public MdsPcm(byte[] z80Ram, int sampleRate) {
        this.z80Ram = z80Ram;
        this.hostSampleRate = sampleRate;
    }

    public void setFmCallback(Consumer<ChipDatum> callback) {
        this.fmCallback = callback;
    }

    /** @param sampleRate how many times a second {@link #update} is called */
    public void setSampleRate(int sampleRate) {
        this.hostSampleRate = sampleRate;
    }

    private void write(int reg, int data) {
        if (fmCallback != null) {
            fmCallback.accept(new ChipDatum(0, reg, data));
        }
    }

    /** Advances the time by one host sample. */
    public void update(Memory pcmPtr) {
        accumulator += (z80Ram[Z_MODE] == 3 ? RATE_3CH : RATE_2CH) / hostSampleRate;
        while (accumulator >= 1.0) {
            accumulator -= 1.0;
            if (bufferPos >= bufferSize) {
                bufferPos = 0;
                bufferSize = mix(pcmPtr);
            }
            if (bufferPos < bufferSize) {
                // the YM2612 DAC takes unsigned data
                write(0x2a, (buffer[bufferPos++] + 0x80) & 0xff);
            }
        }
    }

    /** Main loop, one turn. @return number of samples mixed */
    private int mix(Memory pcmPtr) {
        int mode = z80Ram[Z_MODE];
        if (z80Ram[Z_MODE_CHANGE] != 0) {
            z80Ram[Z_MODE_CHANGE] = 0;
            for (ChannelState ch : channels) ch.active = false;
        }
        int channelCount = mode == 2 || mode == 3 ? mode : 0;

        z80Ram[Z_KEY_ON] = 0;
        boolean playing = false;
        for (int i = 0; i < channels.length; i++) {
            int z = Z_PCM1 + i * 8;
            ChannelState ch = channels[i];
            if (i >= channelCount) {
                if (channelCount == 0) z80Ram[z + ZP_KEY_ON] = 0;
                ch.active = false;
                continue;
            }
            if (z80Ram[z + ZP_KEY_ON] != 0) {
                z80Ram[z + ZP_KEY_ON] = 0;
                keyOn(ch, z);
            }
            if (z80Ram[z + ZP_VOL] < 0) ch.active = false; // key off
            playing |= ch.active;
        }

        if (!playing) {
            if (!idle) {
                idle = true;
                write(0x2a, 0x80); // silence dac
                write(0x2b, 0x00); // disable dac
            }
            return 0;
        }
        if (idle) {
            idle = false;
            write(0x2b, 0x80); // enable dac
        }

        int size = mode == 3 ? 30 : 32;
        for (int i = 0; i < size; i++) buffer[i] = 0;
        // the 3rd channel is mixed first, which matters for the saturation only
        if (mode == 3) mixChannel(2, true, pcmPtr);
        mixChannel(0, mode == 3, pcmPtr);
        mixChannel(1, mode == 3, pcmPtr);
        return size;
    }

    private void keyOn(ChannelState ch, int z) {
        int addr = (z80Ram[z + ZP_ADDR] & 0xff) | (z80Ram[z + ZP_ADDR + 1] & 0x7f) << 8;
        ch.position = (z80Ram[z + ZP_BANK] & 0xff) * 0x8000 + addr;
        int pitch = z80Ram[z + ZP_PITCH];
        if (pitch >= 1 && pitch <= pitch_update.length) ch.pitch = pitch;
        ch.count = (z80Ram[z + ZP_COUNT] & 0xff) | (z80Ram[z + ZP_COUNT + 1] & 0xff) << 8;
        ch.active = true;
    }

    private void mixChannel(int index, boolean mode3, Memory pcmPtr) {
        ChannelState ch = channels[index];
        if (!ch.active) return;

        int volume = (z80Ram[Z_PCM1 + index * 8 + ZP_VOL] & 0xff) << 8; // page of the volume table
        int[] advance = pitch_update[ch.pitch - 1];
        int p = 0;
        for (int loop = mode3 ? 5 : 4; loop > 0; loop--) {
            for (int i = 0; i < 8; i++) {
                // mode 3 outputs only 6 samples for the 8 steps, 0 and 4 are left out
                if (mode3 && (i & 3) == 0) continue;
                int sample = pcmPtr != null ? pcmPtr.read8(ch.position) & 0xff : 0x80;
                buffer[p] = Math.clamp(buffer[p] + z80Ram[volume | sample], -128, 127);
                p++;
                ch.position += advance[i];
                // channel 1 and 2 still skip the bytes of those to keep the pitch, channel 3
                // has no time for that
                if (mode3 && index != 2 && (i & 3) == 3) ch.position += advance[i - 3];
            }
        }

        ch.count--;
        if (ch.count >> 8 <= 1) ch.active = false;
    }
}
