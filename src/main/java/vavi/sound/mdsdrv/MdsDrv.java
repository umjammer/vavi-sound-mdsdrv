/*
 * https://github.com/superctr/MDSDRV
 */

package vavi.sound.mdsdrv;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Arrays;

import vavi.sound.ctrmml.ByteVector;
import vavi.sound.ctrmml.Riff;
import vavi.sound.ctrmml.platform.MdsdrvLinker;

import static java.lang.System.getLogger;


/**
 * MDSDRV - Mega Drive 68K Sound Driver
 * <p>
 * Copyright (c) 2019-2022 Ian Karlsson
 * <p>
 * Ported to Java by vavi.
 * <p>
 * The methods follow the routines of {@code src/original/assembly/mdsdrv.68k} one by one and
 * carry their names. Byte and word fields are held in ints that are always kept masked to their
 * original (unsigned) width, so every place where the 68000 treats one as signed has a cast.
 */
public class MdsDrv {

    private static final Logger logger = getLogger(MdsDrv.class.getName());

    /** Persistent Z80 RAM buffer (8KB) - must exist for the lifetime of the driver */
    protected final byte[] z80RamBuffer = new byte[0x2000];

    public static final int MDSDRV_VER = 0x0006;
    public static final int MDSDRV_MIN_VER = 0x0003;

    public static final int RCOUNT = 4;
    private static final int TCOUNT = 16;
    private static final int TSTACK_COUNT = 8;

    private static final int rf_active = 15;
    private static final int rf_stop = 14;
    public static final int rf_fade_in = 13;

    // note flags
    private static final int nf_ins = 0;
    private static final int nf_sustain = nf_ins;
    private static final int nf_pcm_header = nf_ins;
    private static final int nf_vol = 1;
    private static final int nf_fm3 = 2;
    private static final int nf_pcm_pitch = nf_fm3;
    private static final int nf_pan_lfo = 3;
    private static final int nf_nmode = nf_pan_lfo;
    private static final int nf_slur = 4;
    private static final int nf_key_off = 5;
    private static final int nf_key_on = 6;
    private static final int nf_enabled = 7;

    // channel flags
    private static final int cf_drum_mode = 0;
    private static final int cf_mtab_carry = 1;
    private static final int cf_pcm_control = 2;
    private static final int cf_stop = 3;
    private static final int cf_suspend = 4;
    private static final int cf_background = 5;
    private static final int cf_key_on = 7;

    private static final int nm_init = (1 << nf_ins) | (1 << nf_pan_lfo) | (1 << nf_enabled);
    private static final int nm_restore = (1 << nf_key_off) | (1 << nf_ins) | (1 << nf_vol) | (1 << nf_pan_lfo)
            | (1 << nf_fm3);
    private static final int cm_pause = (1 << cf_suspend) | (1 << cf_stop);

    public static final int ct_fm = 0;
    private static final int ct_psg = 6;
    public static final int ct_psgn = 9;

    private static final int pe_pcm1 = 7;
    public static final int pe_pcm2 = 6;
    public static final int pe_pcm3 = 5;
    private static final int pe_fade_stop = 4;

    // offsets of the track data (mdsdrv.inc), as macro tables and TL commands address it
    private static final int T_VOL = 24;
    private static final int T_FM_TL = 54;

    // Z80 public variables (mdssub.inc)
    private static final int z_mode_change = MdDef.z80_ram + 0x0e02;
    private static final int z_key_on = MdDef.z80_ram + 0x0e03;
    private static final int z_min_buffer = MdDef.z80_ram + 0x0e04;
    private static final int z_mode = MdDef.z80_ram + 0x0e05;
    private static final int z_vtab = MdDef.z80_ram + 0x0f00;

    public static class TrackData {
        int t_note_flag;
        int t_channel_flag;
        /** sequence base, relative to sdtop */
        int t_base_addr;
        /** operator mask, bit 7: fm3 special mode, bit 6-3: operators masked out (top 8 bits of t_base_addr) */
        int t_op_mask;
        int t_position;
        /** in bytes */
        int t_stack_pos;
        int t_counter;
        int t_rest_time;
        int t_note_time;

        int t_channel_id;
        /** request slot * 2, {@code RCOUNT * 2} when the track is free */
        public int t_request_id;
        int t_ins;
        int t_ins_trs;
        int t_note;
        int t_dtn;
        int t_pitch;
        int t_last_pitch;
        int t_trs;
        int t_pta;
        int t_vol;

        int t_mtab_repeat;
        int t_mtab_addr;
        int t_mtab_delay;
        int t_mtab_pos;

        int t_peg_addr;
        int t_peg_mod;
        int t_peg_delay;
        int t_peg_pos;

        final int[] t_stack = new int[TSTACK_COUNT];

        int t_fm_pan_lfo;
        int t_fm_alg;
        final int[] t_fm_tl = new int[4];

        int t_psg_eg_addr;
        int t_psg_eg_pos;
        int t_psg_eg_delay;
        int t_psg_nreset;
        int t_psg_nmode;

        public int t_pcm_pan;
        int t_pcm_pitch;
        int t_pcm_header;
        int t_pcm_length;

        /**
         * Number of times this track has taken its master loop (a backward 0xF5 jump).
         * Used to expose a song loop count via getNowLoopCounter(). Not in the original.
         */
        public int t_loop_count;

        /** {@code btst} on t_note_flag */
        private boolean note(int bit) {
            return (t_note_flag & (1 << bit)) != 0;
        }

        /** {@code bclr} on t_note_flag, returns the previous state */
        private boolean clearNote(int bit) {
            boolean old = note(bit);
            t_note_flag &= ~(1 << bit);
            return old;
        }

        /** {@code btst} on t_channel_flag */
        private boolean channel(int bit) {
            return (t_channel_flag & (1 << bit)) != 0;
        }

        /** {@code bclr} on t_channel_flag, returns the previous state */
        private boolean clearChannel(int bit) {
            boolean old = channel(bit);
            t_channel_flag &= ~(1 << bit);
            return old;
        }

        /** {@code st t_last_pitch(twork)}: only the high byte is set, which no real pitch has */
        private void forcePitch() {
            t_last_pitch |= 0xff00;
        }
    }

    public static class WorkArea {
        public Memory w_sdtop;
        final int[] w_request = new int[RCOUNT];
        final int[] w_tempo = new int[RCOUNT];
        final int[] w_counter = new int[RCOUNT];
        final int[] w_seq_step = new int[RCOUNT];
        /** high byte: volume (0-127), low byte: the same as PSG/PCM attenuation (0-15) */
        final int[] w_volume = new int[RCOUNT];
        final int[] w_tmask = new int[RCOUNT];
        final int[] w_chmask = new int[RCOUNT];

        int w_bgm_volume;
        int w_se_volume;

        int w_priority;
        int w_fade_rate;

        int w_fade_target;
        int w_comm;

        int w_pcm_bank;
        int w_pcm_mode;
        /** PCM data (Assembly: a2 in mds_init) */
        public Memory w_pcm_ptr;

        int w_fm3_mask;
        int w_fm3_alg;
        final int[] w_fm3_tl = new int[4];

        int w_gtempo;

        public final TrackData[] w_track = new TrackData[TCOUNT];

        public WorkArea() {
            for (int i = 0; i < TCOUNT; i++) {
                w_track[i] = new TrackData();
            }
        }
    }

    public void mds_top(WorkArea a0, Memory a1, Memory a2) {
        mds_init(a0, a1, a2);
        mds_update(a0);
        mds_request(a0, 0, 0);
        mds_command(a0, 0, 0, 0);
    }

    public static final String version_str = "MDSDRV0.6 230612";

    /**
     * Initialize driver with sequence data and PCM data.
     *
     * @param a1 {@code mdsseq.bin}, or a {@code .mds} file, which is then linked first the way
     *           {@code mdslink} does when it builds a ROM
     * @param a2 {@code mdspcm.bin}, not used for a {@code .mds} file, that brings its own
     * @return 0 if successful, non-zero if not
     */
    public int mds_init(WorkArea a0, Memory a1, Memory a2) {
        a0.w_pcm_ptr = a2;

        if (a1.read32(0) == 0x52494646) { // "RIFF"
            a1 = link(a0, a1);
            if (a1 == null) return mds_init_error(a0);
        }
        if (a1.read32(0) != 0x10011f00) {
            logger.log(Level.WARNING, "Invalid magic number: %08x".formatted(a1.read32(0)));
            return mds_init_error(a0);
        }
        // the version check of the original (MDSDRV_MIN_VER) is disabled on purpose

        a0.w_sdtop = a1.add(8);

        Arrays.fill(a0.w_request, 0);
        Arrays.fill(a0.w_tempo, 0);
        Arrays.fill(a0.w_counter, 0);
        Arrays.fill(a0.w_seq_step, 0);
        Arrays.fill(a0.w_volume, 0);
        Arrays.fill(a0.w_tmask, 0);
        Arrays.fill(a0.w_chmask, 0);
        a0.w_bgm_volume = 0;
        a0.w_se_volume = 0;
        a0.w_priority = 0;
        a0.w_fade_rate = 0;
        a0.w_fade_target = 0;
        a0.w_comm = 0;
        a0.w_fm3_mask = 0;
        a0.w_fm3_alg = 0;
        Arrays.fill(a0.w_fm3_tl, 0);

        a0.w_gtempo = (readIo(MdDef.io_version) & 0x40) != 0 ? 107 : 128; // PAL : NTSC

        for (TrackData t : a0.w_track) {
            t.t_note_flag = 0;
            t.t_channel_flag = 0;
            t.t_peg_addr = 0;
            t.t_psg_eg_addr = 0xfff8;
            t.t_psg_eg_pos = 0xff;
            t.t_psg_eg_delay = 0x0f;
            t.t_request_id = RCOUNT << 1; // channel is free
        }

        writeIo(MdDef.z80_bus_request, 0x100);
        writeIo(MdDef.z80_reset, 0x100);

        mds_z80_init(a0);

        // mute psg
        Memory psg = getPsgMemory();
        psg.write8(MdDef.sound_psg, 0x9f);
        psg.write8(MdDef.sound_psg, 0xbf);
        psg.write8(MdDef.sound_psg, 0xdf);
        psg.write8(MdDef.sound_psg, 0xff);

        writeIo(MdDef.z80_reset, 0x000);
        writeIo(MdDef.z80_reset, 0x100);
        writeIo(MdDef.z80_bus_request, 0);

        return 0;
    }

    private static int mds_init_error(WorkArea a0) {
        a0.w_sdtop = null;
        return -1;
    }

    /**
     * A {@code .mds} is an intermediate format: the pointers to its instruments, envelopes and
     * samples are only filled in when it is linked. So do that, leaving one format to play.
     */
    private static Memory link(WorkArea a0, Memory mds) {
        try {
            int size = Integer.reverseBytes(mds.read32(4)) + 8;
            byte[] data = new byte[size];
            for (int i = 0; i < size; i++) {
                data[i] = (byte) mds.read8(i);
            }
            MdsdrvLinker linker = new MdsdrvLinker();
            linker.addSong(new Riff(new ByteVector(data)));
            byte[] seq = linker.getSeqData().toByteArray();
            a0.w_pcm_ptr = new ByteArrayMemory(linker.getPcmData().toByteArray());
            return new ByteArrayMemory(seq);
        } catch (RuntimeException e) {
            logger.log(Level.ERROR, "cannot link .mds: " + e.getMessage(), e);
            return null;
        }
    }

    private static final int[] volume_table = {256, 203, 161, 128, 102, 81, 64, 51, 40, 32, 26, 20, 16, 13, 10, 0};

    /** The Z80 program itself is {@link MdsPcm}, this only sets up the memory the two share. */
    private void mds_z80_init(WorkArea a0) {
        a0.w_pcm_bank = 0; // w_pcm_ptr is addressed from 0
        a0.w_pcm_mode = 2;

        Arrays.fill(z80RamBuffer, (byte) 0);
        Memory zram = getZ80Ram();
        zram.write8(z_mode, 2);
        zram.write8(z_min_buffer, 40);

        int a1 = z_vtab;
        for (int vol : volume_table) {
            for (int d0 = 0; d0 < 256; d0++) {
                zram.write8(a1++, ((d0 - 128) * vol) >> 8);
            }
        }
    }

    /**
     * Sound request.
     *
     * @param d0 sound number, 0 to stop. add {@code 0x2000 + (fade_speed << 10)} to fade in
     * @param d1 priority level (request slot), 0 (highest) - 3 (BGM)
     */
    public void mds_request(WorkArea a0, int d0, int d1) {
        a0.w_request[d1 & 3] = (d0 & 0xffff) | (1 << rf_active) | (1 << rf_stop);
    }

    /** @return true if a song has been requested on the slot but not been started yet */
    protected static boolean isPending(WorkArea a0, int slot) {
        int request = a0.w_request[slot];
        return (request & (1 << rf_active)) != 0 && (request & ~((1 << rf_active) | (1 << rf_stop))) != 0;
    }

    /**
     * Command request.
     *
     * @param d0 command number
     * @param d1 command parameter
     * @param d2 second command parameter (command number >= 0x0b)
     * @return the return value of the command (if any)
     * @see "doc/api.md"
     */
    protected int mds_command(WorkArea a0, int d0, int d1, int d2) {
        switch (d0) {
            case 0x00: // get command count
                return 0x13;
            case 0x01: // get sound count
                return a0.w_sdtop.read16(-2);
            case 0x02: // get status
                return a0.w_tmask[d1];
            case 0x03: // get version
                return MDSDRV_VER;
            case 0x04: // get global tempo
                return a0.w_gtempo;
            case 0x05: // set global tempo
                a0.w_gtempo = d1 & 0xffff;
                return 0;
            case 0x06: // get initial volume
                return (a0.w_bgm_volume << 8) | a0.w_se_volume;
            case 0x07: // set initial volume
                a0.w_bgm_volume = (d1 >> 8) & 0xff;
                a0.w_se_volume = d1 & 0xff;
                return 0;
            case 0x08: // write data to FM port 0
                write_fm_port0((d1 >> 8) & 0xff, d1 & 0xff);
                return 0;
            case 0x09: // write data to FM port 1
                write_fm_port1((d1 >> 8) & 0xff, d1 & 0xff);
                return 0;
            case 0x0a:
                fade_bgm(a0, d1);
                return 0;
            case 0x0b:
                set_pause(a0, d1, d2);
                return 0;
            case 0x0c: // get song volume
                return a0.w_volume[d1] >> 8;
            case 0x0d: // set song volume
                setSongVolume(a0, d1, d2 & 0xff);
                return 0;
            case 0x0e: // get song tempo
                return a0.w_tempo[d1];
            case 0x0f: // set song tempo
                a0.w_tempo[d1] = d2 & 0xffff;
                return 0;
            case 0x10: // get comm byte
                return a0.w_comm;
            case 0x11: // set PCM mode
                mds_set_pcm_mode(a0, d1 & 0xff);
                getZ80Ram().write8(z_min_buffer, (d2 & 0xff) == 0 ? 40 : d2);
                return 0;
            case 0x12: // get PCM mode
                return getZ80Ram().read8(z_mode);
            default:
                return 0;
        }
    }

    protected void write_fm_port0(int d0, int d1) {
        Memory zram = getZ80Ram();
        zram.write8(MdDef.z80_ram + 0x4000, d0);
        zram.write8(MdDef.z80_ram + 0x4001, d1);
        mds_z80_start();
    }

    protected void write_fm_port1(int d0, int d1) {
        Memory zram = getZ80Ram();
        zram.write8(MdDef.z80_ram + 0x4002, d0);
        zram.write8(MdDef.z80_ram + 0x4003, d1);
        mds_z80_start();
    }

    private void write_fm(int port, int reg, int data) {
        if (port == 0)
            write_fm_port0(reg & 0xff, data & 0xff);
        else
            write_fm_port1(reg & 0xff, data & 0xff);
    }

    private void write_psg(int data) {
        getPsgMemory().write8(MdDef.sound_psg, data & 0xff);
    }

    private void mds_z80_start() {
        writeIo(MdDef.z80_bus_request, 0);
    }

    private static final int[] mds_fade_rate = {0x01, 0x11, 0x49, 0x55, 0x57, 0x77, 0x7f, 0xff};

    /** command 0x0a - fade BGM */
    private static void fade_bgm(WorkArea a0, int d1) {
        a0.w_pcm_mode &= ~(1 << pe_fade_stop);
        if ((d1 & 0x80) != 0) {
            a0.w_pcm_mode |= 1 << pe_fade_stop;
        }
        a0.w_fade_rate = mds_fade_rate[(d1 >> 8) & 7];
        a0.w_fade_target = d1 & 0x7f;
    }

    /** the masks number the tracks backwards, as the original loops count tnum down */
    private static int trackBit(int track) {
        return 1 << (TCOUNT - 1 - track);
    }

    /** command 0x0b - set pause */
    private static void set_pause(WorkArea a0, int d1, int d2) {
        for (int i = 0; i < TCOUNT; i++) {
            if ((a0.w_tmask[d1] & trackBit(i)) == 0) continue;
            TrackData t = a0.w_track[i];
            if (d2 != 0) {
                if (t.note(nf_enabled)) {
                    t.t_channel_flag |= cm_pause;
                }
            } else if (t.clearChannel(cf_suspend)) {
                t.t_note_flag |= nm_init | nm_restore;
            }
        }
    }

    /** Sets the volume of a request slot and has its tracks apply it. */
    private static void setSongVolume(WorkArea a0, int slot, int vol) {
        a0.w_volume[slot] = (vol << 8) | mds_convert_vol(vol);
        for (int i = 0; i < TCOUNT; i++) {
            if ((a0.w_tmask[slot] & trackBit(i)) != 0) {
                a0.w_track[i].t_note_flag |= 1 << nf_vol;
            }
        }
    }

    /** @param d0 2 or 3, 0 keeps the mode of the Z80 */
    private void mds_set_pcm_mode(WorkArea a0, int d0) {
        a0.w_pcm_mode = (a0.w_pcm_mode & 0x10) | d0;
        if (d0 == 0) return;
        Memory zram = getZ80Ram();
        zram.write8(z_mode_change, 1);
        zram.write8(z_mode, d0);
    }

    // Abstract IO and Memory methods
    private int readIo(int port) {
        return 0;
    }

    protected void writeIo(int port, int data) {
    }

    private final Memory z80Ram = new Memory() {
        @Override
        public int read8(int addr) {
            int offset = addr - MdDef.z80_ram;
            return offset >= 0 && offset < z80RamBuffer.length ? z80RamBuffer[offset] & 0xff : 0;
        }

        @Override
        public int read16(int addr) {
            return (read8(addr) << 8) | read8(addr + 1);
        }

        @Override
        public int read32(int addr) {
            return (read16(addr) << 16) | read16(addr + 2);
        }

        @Override
        public void write8(int addr, int data) {
            int offset = addr - MdDef.z80_ram;
            if (offset >= 0 && offset < z80RamBuffer.length) {
                z80RamBuffer[offset] = (byte) data;
            }
        }

        @Override
        public void write16(int addr, int data) {
            write8(addr, data >> 8);
            write8(addr + 1, data);
        }

        @Override
        public void write32(int addr, int data) {
            write16(addr, data >> 16);
            write16(addr + 2, data);
        }

        @Override
        public Memory add(int offset) {
            return this;
        }
    };

    private Memory getZ80Ram() {
        return z80Ram;
    }

    protected Memory getPsgMemory() {
        return getZ80Ram();
    }

    //
    // update sound driver
    //

    /** Updates all tracks and channels. Should be called on every VINT. */
    public void mds_update(WorkArea a0) {
        for (int rnum = RCOUNT - 1; rnum >= 0; rnum--) {
            if ((a0.w_request[rnum] & (1 << rf_active)) != 0) {
                mds_handle_request(a0, rnum, a0.w_request[rnum]);
            }
            if (a0.w_tmask[rnum] != 0) {
                int counter = (a0.w_counter[rnum] + a0.w_tempo[rnum] + 1) & 0xffff;
                int gtempo = Math.max(a0.w_gtempo, 1); // 0 would hang
                a0.w_seq_step[rnum] = counter / gtempo;
                a0.w_counter[rnum] = counter % gtempo;
            }
        }

        if (a0.w_priority != 0) {
            mds_update_priority(a0);
        }
        mds_update_fade(a0);

        for (int i = 0; i < TCOUNT; i++) {
            TrackData t = a0.w_track[i];
            if (!t.note(nf_enabled)) continue;

            // stays valid for the whole update, even if the track finishes and is freed in it.
            // A track that is already free only has its voice stopped (the original takes the
            // step count from beyond w_seq_step then, which is w_volume)
            int rnum = t.t_request_id >> 1;
            int steps = rnum < RCOUNT ? a0.w_seq_step[rnum] : 0;
            for (int d5 = 0; d5 < steps; d5++) {
                mds_update_seq(a0, t, i, rnum);
            }

            if (t.channel(cf_background)) { // skip voice update if bg
                if (t.clearChannel(cf_stop)) {
                    t.t_note_flag &= ~(1 << nf_enabled);
                }
                continue;
            }

            if (t.clearChannel(cf_stop)) {
                t.t_note_flag |= (1 << nf_fm3) | (1 << nf_key_off);
                t.t_note_flag &= ~(1 << nf_enabled);
            }
            do_voice_update(a0, t, rnum);
        }
    }

    /** channel update routine table */
    private void do_voice_update(WorkArea a0, TrackData t, int rnum) {
        switch (t.t_channel_id) {
            case 0, 1, 2 -> mds_fm_update(a0, t, rnum, t.t_channel_id);
            case 3, 4 -> mds_fm_update(a0, t, rnum, t.t_channel_id + 1);
            case 5 -> mds_fm6_update(a0, t, rnum);
            case 6 -> mds_psg_update(a0, t, rnum, 0x80);
            case 7 -> mds_psg_update(a0, t, rnum, 0xa0);
            case 8 -> mds_psg3_update(a0, t, rnum);
            case 9 -> mds_psgn_update(a0, t, rnum);
            case 10 -> mds_pcm_ch_update(a0, t, rnum, MdDef.z_pcm2, pe_pcm2);
            case 11 -> mds_pcm_ch_update(a0, t, rnum, MdDef.z_pcm3, pe_pcm3);
            default -> mds_dummy_update(a0, t, rnum);
        }
    }

    /** starts or stops song playback */
    private static void mds_handle_request(WorkArea a0, int rnum, int reqdata) {
        a0.w_priority = 0xff;

        if ((reqdata & (1 << rf_stop)) != 0) {
            // stop the already playing song, the new one starts on the next update
            stop_song(a0, rnum, reqdata & ~(1 << rf_stop));
            return;
        }

        reqdata &= ~(1 << rf_active);
        a0.w_request[rnum] = reqdata;
        if (reqdata == 0) return;

        Memory sdtop = a0.w_sdtop;
        if (sdtop == null) return;

        // BGM fade-in
        int maxid = sdtop.read16(-2);
        boolean fadeIn = false;
        if (reqdata > maxid) {
            int rate = reqdata & 0x3c00;
            reqdata ^= rate;
            if (rate == 0 || reqdata == 0 || reqdata > maxid) return;
            a0.w_fade_rate = mds_fade_rate[(rate >> 10) & 7];
            fadeIn = rnum == RCOUNT - 1;
        }

        // read song header
        a0.w_tempo[rnum] = (a0.w_gtempo - 1) & 0xffff;
        a0.w_counter[rnum] = 0;
        a0.w_seq_step[rnum] = 0;
        a0.w_tmask[rnum] = 0;

        int header = sdtop.read32(reqdata * 4);
        int tbase = header + (short) sdtop.read16(header);

        // handle initial volume
        int vol = (rnum == RCOUNT - 1 ? a0.w_bgm_volume : a0.w_se_volume) + sdtop.read8(header + 2);
        if ((vol & 0x80) != 0) vol = 0x7f;
        vol &= 0x7f;
        if (fadeIn) {
            a0.w_fade_target = vol;
            a0.w_pcm_mode &= ~(1 << pe_fade_stop);
            a0.w_volume[rnum] = 0x500f; // starting volume
        } else {
            a0.w_volume[rnum] = (vol << 8) | mds_convert_vol(vol);
        }

        int tcount = sdtop.read8(header + 3);
        int p = header + 4;
        for (int i = 0; i < TCOUNT && tcount > 0; i++) {
            TrackData t = a0.w_track[i];
            if (t.note(nf_enabled) || t.channel(cf_suspend)) continue; // track is already in use
            tcount--;

            t.t_base_addr = tbase;
            t.t_op_mask = 0;
            t.t_channel_id = sdtop.read8(p++);
            t.t_request_id = rnum << 1;
            t.t_note_flag = nm_init;
            t.t_channel_flag = sdtop.read8(p++);

            a0.w_tmask[rnum] |= trackBit(i);
            a0.w_chmask[rnum] |= (1 << t.t_channel_id) & 0xffff;

            t.forcePitch();
            t.t_ins = 0;
            t.t_ins_trs = 0x30;
            t.t_note = 0;
            t.t_dtn = 0;
            t.t_trs = 0;
            t.t_pta = 0;
            t.t_vol = 0x8f;
            t.t_mtab_repeat = 0;
            t.t_mtab_addr = 0;
            t.t_peg_addr = 0;
            t.t_peg_mod = 0;
            t.t_position = sdtop.read16(p);
            p += 2;
            t.t_stack_pos = 0;
            t.t_counter = 0;
            t.t_rest_time = 0x0b;
            t.t_note_time = 0x0b;
            t.t_loop_count = 0;

            if (t.t_channel_id >= ct_psg) {
                t.t_psg_nreset = 0;
                t.t_psg_nmode = 0;
                t.t_psg_eg_addr = 0xfff8; // the magic number, which doubles as an envelope
                t.t_psg_eg_pos = 0xff;
                t.t_psg_eg_delay = 0x0f;
            } else {
                t.t_fm_pan_lfo = 0xc0;
                t.t_fm_alg = 0;
                Arrays.fill(t.t_fm_tl, 0x7f);
            }
        }
    }

    private static void stop_song(WorkArea a0, int rnum, int reqdata) {
        a0.w_request[rnum] = reqdata;
        for (int i = 0; i < TCOUNT; i++) {
            if ((a0.w_tmask[rnum] & trackBit(i)) == 0) continue;
            TrackData t = a0.w_track[i];
            t.t_channel_flag |= 1 << cf_stop;
            t.t_channel_flag &= ~(1 << cf_suspend);
            t.t_request_id = RCOUNT << 1; // track is free
        }
        a0.w_tmask[rnum] = 0;
        a0.w_chmask[rnum] = 0;

        if (rnum == RCOUNT - 1) {
            a0.w_fade_target = 0;
            a0.w_fade_rate = 0;
            a0.w_pcm_mode &= ~(1 << pe_fade_stop);
        }
    }

    /** update track priorities: a channel belongs to the lowest request slot that uses it */
    private static void mds_update_priority(WorkArea a0) {
        a0.w_priority = 0;

        for (TrackData t : a0.w_track) {
            if (!t.channel(cf_suspend) && !t.note(nf_enabled)) continue;

            // a recently stopped track (slot RCOUNT) yields to all of them
            boolean hasPriority = true;
            for (int r = 0; r < t.t_request_id >> 1; r++) {
                if ((a0.w_chmask[r] & (1 << t.t_channel_id)) != 0) {
                    hasPriority = false;
                    break;
                }
            }

            if (!hasPriority) {
                t.forcePitch();
                t.t_note_flag |= nm_restore;
                t.t_channel_flag |= 1 << cf_background;
            } else if (t.clearChannel(cf_background)) {
                // mask out a pending key on if a drum-enabled track is restored, or if less
                // than a 16th note is remaining until the next event
                if (t.channel(cf_drum_mode) || t.t_counter < 5) {
                    t.t_note_flag &= ~(1 << nf_key_on);
                }
            }
        }
    }

    /** update track fading: w_fade_rate is a rotating bit pattern of the frames to act on */
    private static void mds_update_fade(WorkArea a0) {
        int rate = a0.w_fade_rate;
        rate = (rate >> 1) | ((rate & 1) << 7);
        a0.w_fade_rate = rate;
        if ((rate & 0x80) == 0) return;

        int vol = a0.w_volume[RCOUNT - 1] >> 8;
        int target = a0.w_fade_target;
        int delta = target < vol ? -1 : 1;
        vol = (vol + delta) & 0xff;

        if ((((vol - target) ^ delta) & 0x80) == 0) { // exceeded target?
            a0.w_fade_rate = 0;
            vol = target;
            if ((a0.w_pcm_mode & (1 << pe_fade_stop)) != 0) { // stop after fade?
                a0.w_request[RCOUNT - 1] = (1 << rf_active) | (1 << rf_stop);
            }
        }
        setSongVolume(a0, RCOUNT - 1, vol);
    }

    //
    // update track sequences
    //

    private static final int mds_chn_cmd_base = 0xe0;
    private static final int mds_note_start = 0x82;

    private void mds_update_seq(WorkArea a0, TrackData t, int track, int rnum) {
        t.t_counter = (t.t_counter - 1) & 0xff;
        if (t.t_counter == 0xff) {
            read_commands(a0, t, track, rnum);
        }
        if (t.t_mtab_addr != 0) {
            mds_update_mtab(a0, t);
        }
    }

    /**
     * Command read loop, up to the next command that takes time.
     * {@code pos} always is the position of the next byte to read.
     */
    private void read_commands(WorkArea a0, TrackData t, int track, int rnum) {
        Memory sdtop = a0.w_sdtop;
        Memory tbase = sdtop.add(t.t_base_addr);
        int[] stack = t.t_stack;
        int pos = t.t_position;
        int sp = t.t_stack_pos >> 1; // in words here

        while (true) {
            int cmd = tbase.read8(pos++);

            if (cmd <= 0x80) { // rest
                if (cmd < 0x80) t.t_rest_time = cmd;
                t.t_counter = t.t_rest_time;
                t.t_note_flag |= 1 << nf_key_off;
                t.t_note_flag &= ~(1 << nf_key_on);
                break;
            }

            if (cmd < mds_chn_cmd_base) {
                if (cmd >= mds_note_start) { // note
                    t.t_note = cmd - mds_note_start;
                    t.t_note_flag |= 1 << nf_key_on;
                    if (!t.note(nf_slur)) {
                        if (t.channel(cf_mtab_carry)) {
                            t.t_mtab_delay = 0;
                            t.t_mtab_pos = 0;
                        }
                        t.t_note_flag |= 1 << nf_key_off;
                        if (t.channel(cf_drum_mode)) { // to the drum mode subroutine
                            stack[sp++ & 7] = pos;
                            pos = tbase.read16(t.t_note * 2);
                            continue;
                        }
                    }
                }
                pos = read_length(t, tbase, pos);
                break;
            }

            int param = tbase.read8(pos);
            switch (cmd) {
                case 0xe0: // slr - set note slur
                    t.t_note_flag |= 1 << nf_slur;
                    break;
                case 0xe1: // ins - set instrument (or PSG envelope)
                    cmd_ins(a0, t, tbase, param);
                    pos++;
                    break;
                case 0xe2: // vol - set volume
                    t.t_vol = param;
                    t.t_note_flag |= 1 << nf_vol;
                    pos++;
                    break;
                case 0xe3: // volm - modify volume
                    t.t_vol = (t.t_vol + param) & 0xff;
                    t.t_note_flag |= 1 << nf_vol;
                    pos++;
                    break;
                case 0xe4: // trs - set transpose
                    t.t_trs = param;
                    pos++;
                    break;
                case 0xe5: // trsm - modify transpose
                    t.t_trs = (t.t_trs + param) & 0xff;
                    pos++;
                    break;
                case 0xe6: // dtn - set detune
                    t.t_dtn = param;
                    pos++;
                    break;
                case 0xe7: // pta - set portamento
                    t.t_pta = param;
                    pos++;
                    break;
                case 0xe8: // peg - set pitch envelope
                    t.t_peg_mod = 0;
                    t.t_peg_delay = 0;
                    t.t_peg_pos = 0;
                    t.t_peg_addr = param == 0 ? 0 : tbase.read16((param - 1) * 2);
                    pos++;
                    break;
                case 0xe9: // pan - set panning
                    cmd_pan(t, param);
                    pos++;
                    break;
                case 0xea: // lfo - set lfo depth, or noise mode
                    if (t.t_channel_id < ct_psg)
                        cmd_lfo(t, param);
                    else
                        cmd_nmode(t, param);
                    pos++;
                    break;
                case 0xeb: // mtab - set macro table
                    t.t_mtab_delay = 0;
                    t.t_mtab_pos = 0;
                    if (param == 0) {
                        t.t_mtab_addr = 0;
                        t.t_channel_flag &= ~(1 << cf_mtab_carry);
                    } else {
                        t.t_mtab_addr = tbase.read16((param - 1) * 2);
                        t.t_channel_flag |= 1 << cf_mtab_carry;
                    }
                    pos++;
                    break;
                case 0xec: // flg - set channel flags
                    t.forcePitch();
                    if ((param & 0x80) != 0) { // fm3 flags
                        t.t_note_flag |= (1 << nf_fm3) | (1 << nf_vol);
                        t.t_op_mask = ((param << 3) ^ 0x80) & 0xff;
                    } else if ((param & 0x08) != 0) {
                        t.t_channel_flag |= 1 << (param & 7);
                    } else {
                        t.t_channel_flag &= ~(1 << (param & 7));
                    }
                    pos++;
                    break;
                case 0xed: // fmcreg - write to FM operator register
                    if (!t.channel(cf_background)) {
                        writeChannelReg(t, param, tbase.read8(pos + 1));
                    }
                    pos += 2;
                    break;
                case 0xee: // fmtl - set FM TL
                    setTrackVariable(t, T_FM_TL + (byte) param, tbase.read8(pos + 1));
                    if (param < 0x80) t.t_note_flag |= 1 << nf_vol;
                    pos += 2;
                    break;
                case 0xef: { // fmtlm - modify FM TL
                    int var = T_FM_TL + (byte) param;
                    setTrackVariable(t, var, addTl(getTrackVariable(t, var), tbase.read8(pos + 1)));
                    if (param < 0x80) t.t_note_flag |= 1 << nf_vol;
                    pos += 2;
                    break;
                }
                case 0xf0: // pcm - enable PCM
                    t.t_pcm_header = tbase.read16(param * 2);
                    t.t_pcm_pitch = sdtop.read8((short) t.t_pcm_header);
                    t.t_pcm_length = sdtop.read16((short) t.t_pcm_header + 6);
                    t.t_channel_flag |= 1 << cf_pcm_control;
                    t.t_note_flag |= (1 << nf_pcm_header) | (1 << nf_pcm_pitch);
                    pos++;
                    break;
                case 0xf1: // pcmrate - set PCM sample rate
                    t.t_pcm_pitch = param;
                    t.t_note_flag |= 1 << nf_pcm_pitch;
                    pos++;
                    break;
                case 0xf2: // pcmmode - switch PCM mixing mode
                    mds_set_pcm_mode(a0, param);
                    pos++;
                    break;
                case 0xf5: { // jump
                    int offset = (short) tbase.read16(pos);
                    // a backward jump is the track's master loop; count it so consumers
                    // can fade the song after a configured number of loops
                    if (offset < 0) t.t_loop_count++;
                    pos = (pos + 2 + offset) & 0xffff;
                    break;
                }
                case 0xf6: // fmreg - write to FM chip
                    write_fm(0, param, tbase.read8(pos + 1));
                    pos += 2;
                    break;
                case 0xf8: // comm - communication byte
                    a0.w_comm = param;
                    pos++;
                    break;
                case 0xf9: // tempo - set song tempo
                    a0.w_tempo[rnum] = param;
                    pos++;
                    break;
                case 0xfa: // lp - loop start
                    stack[sp & 7] = 0xff;
                    stack[(sp + 1) & 7] = pos;
                    sp += 2;
                    break;
                case 0xfb: { // lpf - loop finish
                    sp -= 2;
                    int count = stack[sp & 7];
                    if (count == 0xff) count = param;
                    count = (count - 1) & 0xff; // a count of 0 stays at ff, looping forever
                    if (count == 0) {
                        pos++;
                    } else {
                        stack[sp & 7] = count;
                        pos = stack[(sp + 1) & 7];
                        sp += 2;
                    }
                    break;
                }
                case 0xfc: // lpb - loop break
                    pos++;
                    if (stack[(sp - 2) & 7] == 1) {
                        sp -= 2;
                        pos += param;
                    }
                    break;
                case 0xfd: // lpbl - loop break (long)
                    if (stack[(sp - 2) & 7] == 1) {
                        sp -= 2;
                        pos += (short) tbase.read16(pos);
                    }
                    pos = (pos + 2) & 0xffff;
                    break;
                case 0xfe: // pat - subroutine
                    stack[sp++ & 7] = pos + 1;
                    pos = tbase.read16(param * 2);
                    break;
                case 0xf7: // dmfinish - drum mode finish byte
                    t.t_note = param;
                    pos = stack[--sp & 7];
                    t.t_position = read_length(t, tbase, pos);
                    t.t_stack_pos = sp << 1;
                    return;
                default: // f3, f4, ff - finish
                    if (sp != 0) {
                        pos = stack[--sp & 7]; // return from subroutine
                        break;
                    }
                    a0.w_priority = 0xff;
                    t.t_channel_flag |= 1 << cf_stop;
                    t.t_request_id = RCOUNT << 1; // track is free
                    if (rnum < RCOUNT) {
                        a0.w_tmask[rnum] &= ~trackBit(track);
                        a0.w_chmask[rnum] &= ~(1 << t.t_channel_id);
                    }
                    t.t_position = pos;
                    t.t_stack_pos = 0;
                    return;
            }
        }

        t.t_position = pos;
        t.t_stack_pos = sp << 1;
    }

    /** read note length (00..7f) or use the previous one (80..ff), returns the next position */
    private static int read_length(TrackData t, Memory tbase, int pos) {
        int length = tbase.read8(pos);
        if (length < 0x80) {
            t.t_note_time = length;
            pos++;
        }
        t.t_counter = t.t_note_time;
        return pos;
    }

    private static void cmd_ins(WorkArea a0, TrackData t, Memory tbase, int ins) {
        t.t_ins = ins;
        t.t_note_flag |= 1 << nf_key_off;
        t.t_channel_flag &= ~(1 << cf_pcm_control);
        int addr = tbase.read16(ins * 2);

        if (t.t_channel_id >= ct_psg) {
            t.t_note_flag &= ~(1 << nf_slur);
            t.t_psg_eg_addr = addr;
            t.t_psg_eg_pos = 0xff;
            t.t_psg_eg_delay = 0x0f;
            return;
        }

        // 24 bytes of register data, TL (4), FB/ALG, transpose
        Memory data = a0.w_sdtop.add((short) addr + 24);
        for (int op = 0; op < 4; op++) {
            t.t_fm_tl[op] = data.read8(op);
            if (t.t_channel_id == 2) a0.w_fm3_tl[op] = data.read8(op);
        }
        t.t_fm_alg = data.read8(4);
        if (t.t_channel_id == 2) a0.w_fm3_alg = data.read8(4);
        t.t_ins_trs = data.read8(5);
        t.t_note_flag |= 1 << nf_ins;
        t.forcePitch(); // may reset pitch
    }

    private static void cmd_pan(TrackData t, int param) {
        if (t.t_channel_id >= ct_psg) return; // fm only
        t.t_fm_pan_lfo = (t.t_fm_pan_lfo & 0x3f) | param;
        t.t_note_flag |= 1 << nf_pan_lfo;
    }

    private static void cmd_lfo(TrackData t, int param) {
        if (t.t_channel_id >= ct_psg) return; // fm only
        t.t_fm_pan_lfo = (t.t_fm_pan_lfo & 0xc0) | param;
        t.t_note_flag |= 1 << nf_pan_lfo;
    }

    private static void cmd_nmode(TrackData t, int param) {
        if (t.t_channel_id < ct_psg) return; // psg only
        t.forcePitch();
        t.t_psg_nmode = param;
        t.t_note_flag |= 1 << nf_nmode;
    }

    /** writes to a FM register, adding the offset of the channel */
    private void writeChannelReg(TrackData t, int reg, int data) {
        if (t.t_channel_id >= ct_psg) return;
        write_fm(t.t_channel_id / 3, reg + t.t_channel_id % 3, data);
    }

    /** adds a signed value to a TL, clamped to 0-7f */
    private static int addTl(int tl, int delta) {
        return Math.clamp((byte) tl + (byte) delta, 0, 0x7f);
    }

    /** update macro tables */
    private void mds_update_mtab(WorkArea a0, TrackData t) {
        t.t_mtab_delay = (t.t_mtab_delay - 1) & 0xff;
        if (t.t_mtab_delay != 0xff) return;

        Memory table = a0.w_sdtop.add(t.t_base_addr + (short) t.t_mtab_addr);
        int pos = t.t_mtab_pos; // of the next node

        while (true) {
            int cmd = table.read8(pos * 2);
            int param = table.read8(pos * 2 + 1);
            pos++;

            if (cmd < 0x80) { // 00-3f: set channel variable, 40-7f: add to channel variable
                int var = cmd & 0x3f;
                if (cmd >= 0x40) {
                    int value = getTrackVariable(t, var);
                    param = var >= T_FM_TL ? addTl(value, param) : (value + param) & 0xff;
                }
                setTrackVariable(t, var, param);
                if (var >= T_VOL) {
                    t.t_note_flag |= 1 << nf_vol;
                }
                continue;
            }
            if (cmd >= 0xc0) { // write FM channel register
                writeChannelReg(t, (cmd << 2) & 0xff, param);
                continue;
            }

            int backward = param - 0x100;
            switch (cmd) {
                case 0x80: // end, or jump back
                    if (param == 0) {
                        // keep the table so a new note can restart it, and wait here until then
                        t.t_mtab_delay = 0xff;
                        t.t_mtab_pos = (pos - 1) & 0xff;
                        return;
                    }
                    pos += backward;
                    break;
                case 0x82: // retrigger note and wait
                    t.t_note_flag |= (1 << nf_key_on) | (1 << nf_key_off);
                    // fall-through
                case 0x81: // wait
                    t.t_mtab_delay = param;
                    t.t_mtab_pos = pos & 0xff;
                    return;
                case 0x83: // enable carry
                    t.t_channel_flag &= ~(1 << cf_mtab_carry);
                    break;
                case 0x84: // set loop count
                    t.t_mtab_repeat = param;
                    break;
                case 0x85: // loop break
                    if (t.t_mtab_repeat == 0) pos += param;
                    break;
                case 0x86: // loop finish
                    t.t_mtab_repeat = (t.t_mtab_repeat - 1) & 0xff;
                    if (t.t_mtab_repeat != 0xff) pos += backward;
                    break;
                case 0x87: // set panning
                    cmd_pan(t, param);
                    break;
                case 0x88: // set lfo sensitivity
                    cmd_lfo(t, param);
                    break;
                case 0x89: // set psg noise mode
                    cmd_nmode(t, param);
                    break;
                case 0x8a: { // detune add
                    int dtn = (byte) t.t_dtn + (byte) param;
                    t.t_dtn = dtn & 0xff;
                    if (dtn != (byte) dtn) t.t_note = (t.t_note + 1) & 0xff;
                    break;
                }
                case 0x8b: { // detune sub
                    int dtn = (byte) t.t_dtn - (byte) param;
                    t.t_dtn = dtn & 0xff;
                    if (dtn != (byte) dtn) t.t_note = (t.t_note - 1) & 0xff;
                    break;
                }
                default:
                    logger.log(Level.DEBUG, "unknown macro table command: %02x".formatted(cmd));
                    break;
            }
        }
    }

    /** Track variables by their offset in the original track data (doc/mdsseq.md, "Macro table format") */
    private static int getTrackVariable(TrackData t, int offset) {
        return switch (offset) {
            case 14 -> t.t_ins;
            case 15 -> t.t_ins_trs;
            case 16 -> t.t_note;
            case 17 -> t.t_dtn;
            case 22 -> t.t_trs;
            case 23 -> t.t_pta;
            case T_VOL -> t.t_vol;
            case T_FM_TL, T_FM_TL + 1, T_FM_TL + 2, T_FM_TL + 3 -> t.t_fm_tl[offset - T_FM_TL];
            default -> 0;
        };
    }

    /** @see #getTrackVariable */
    private static void setTrackVariable(TrackData t, int offset, int value) {
        switch (offset) {
            case 14 -> t.t_ins = value;
            case 15 -> t.t_ins_trs = value;
            case 16 -> t.t_note = value;
            case 17 -> t.t_dtn = value;
            case 22 -> t.t_trs = value;
            case 23 -> t.t_pta = value;
            case T_VOL -> t.t_vol = value;
            case T_FM_TL, T_FM_TL + 1, T_FM_TL + 2, T_FM_TL + 3 -> t.t_fm_tl[offset - T_FM_TL] = value;
            default -> logger.log(Level.DEBUG, "unsupported track variable: %d".formatted(offset));
        }
    }

    //
    // pitch
    //

    /** The bytes from the original's mds_note_table on: note * 2 (120), octave * 8 (132), padding */
    private static final int[] mds_note_table = new int[256 + 120];
    static {
        Arrays.fill(mds_note_table, 88);
        for (int i = 0; i < 120; i++) mds_note_table[i] = i % 12 * 2;
        for (int i = 0; i < 132; i++) mds_note_table[120 + i] = i / 12 * 8;
    }

    /** octave * 8 */
    private static int octave(int note) {
        return mds_note_table[120 + note];
    }

    private static final int[] mds_fm_freq_tab = {
            161, 171, 181, 191, 203, 215, 228, 241, 255, 271, 287, 304,
            322, 341, 361, 383, 406, 430, 455, 482, 511, 541, 574, 608,
            644, 682, 723, 766, 811, 859, 910, 965, 1022, 1083, 1147, 1215,
            1288, 1364, 1445, 1531, 1622, 1719, 1821, 1929, 2044
    };

    private static final int[] mds_psg_freq_tab = {
            1710, 1614, 1524, 1438, 1357, 1281, 1209, 1141, 1077, 1017, 960, 906,
            855
    };

    private static int freq(int[] table, int index) {
        return table[Math.min(index, table.length - 1)];
    }

    /** @return A4 register value (block, f-num high) in the low byte, A0 (f-num low) in the high byte */
    private static int mds_get_fm_pitch(TrackData t, int pitch) {
        int note = pitch >> 8;
        int index = ((mds_note_table[note] + t.t_ins_trs) & 0xff) >> 1; // freq tab displacement
        int f = freq(mds_fm_freq_tab, index);
        f += ((freq(mds_fm_freq_tab, index + 1) - f) * (pitch & 0xff)) >> 8; // interpolate
        return ((f & 0xff) << 8) | (((f >> 8) + octave(note)) & 0xff);
    }

    private static int mds_get_psg_pitch(int pitch) {
        int note = pitch >> 8;
        int index = mds_note_table[note] >> 1;
        int f = freq(mds_psg_freq_tab, index);
        f -= ((f - freq(mds_psg_freq_tab, index + 1)) * (pitch & 0xff)) >> 8; // interpolate
        return f >> (octave(note) >> 3);
    }

    /** @return key code (high byte) and fraction (low byte) */
    private static int mds_pitch_update(WorkArea a0, TrackData t) {
        int d0 = (((t.t_note + t.t_trs) << 8) + (byte) t.t_dtn) & 0xffff; // portamento target

        // portamento update
        int delta = (short) (d0 - t.t_pitch);
        if (delta != 0) {
            if (t.t_pta != 0) {
                int step = delta >> 8;
                step += step < 0 ? -1 : 1;
                int next = t.t_pitch + ((short) (step * t.t_pta) >> 1);
                if (((short) (d0 - next) ^ delta) >= 0) { // target not passed
                    d0 = next & 0xffff;
                }
            }
            t.t_pitch = d0;
        }

        // pitch envelope update
        if (t.t_peg_addr == 0) return d0;

        if (t.note(nf_key_on)) {
            t.t_peg_delay = 0;
            t.t_peg_pos = 0;
        }

        boolean extended = (t.t_peg_addr & 0x8000) != 0;
        Memory node = a0.w_sdtop.add((t.t_peg_addr & 0x7fff) + t.t_peg_pos * (extended ? 6 : 4));
        int mod = t.t_peg_delay == 0 ? node.read16(0) : t.t_peg_mod;
        mod += extended ? node.read16(2) : (byte) node.read8(2);
        t.t_peg_mod = mod & 0xffff;
        d0 = (d0 + mod) & 0xffff;

        if (t.t_peg_delay != node.read8(extended ? 4 : 3)) {
            if (t.t_peg_delay != 0xfe) t.t_peg_delay++; // length ff = endless
        } else {
            t.t_peg_delay = 0;
            if (extended) {
                t.t_peg_pos = node.read8(5);
            } else {
                int next = (short) node.read16(4);
                t.t_peg_pos = next >= 0x7f00 ? next & 0xff : (t.t_peg_pos + 1) & 0xff;
            }
        }
        return d0;
    }

    //
    // FM
    //

    /** volume (0-127) of a request slot */
    private static int songVolume(WorkArea a0, int rnum) {
        return rnum < RCOUNT ? a0.w_volume[rnum] >> 8 : 0;
    }

    /** PSG/PCM attenuation (0-15) of a request slot */
    private static int songAttenuation(WorkArea a0, int rnum) {
        return rnum < RCOUNT ? a0.w_volume[rnum] & 0xff : 0;
    }

    private static final int[] mds_fm_op_table = {3, 3, 3, 3, 2, 1, 1, 0};
    private static final int[] mds_fm_vol_table = {42, 40, 37, 34, 32, 29, 26, 24, 21, 18, 16, 13, 10, 8, 5, 2};

    /** @param mask operators not to write (bit 6-3) */
    private void mds_fm3_update_pitch(TrackData t, int pitch, int mask) {
        int d0 = mds_get_fm_pitch(t, pitch);
        int[] regs = {0xad, 0xae, 0xac, 0xa6};
        for (int op = 0; op < 4; op++) {
            if ((mask & (0x08 << op)) == 0) {
                write_fm(0, regs[op], d0 & 0xff);
                write_fm(0, regs[op] - 4, d0 >> 8);
            }
        }
    }

    private static final int[] op_reg_table = {0x30, 0x50, 0x60, 0x70, 0x80, 0x90};

    /** FM patch upload */
    private void mds_fm_update_ins(WorkArea a0, TrackData t, int port, int ch) {
        for (int op = 0; op < 4; op++) { // channel mute
            write_fm(port, 0x40 + ch + op * 4, 0x7f);
        }

        int addr = (short) a0.w_sdtop.read16(t.t_base_addr + t.t_ins * 2);
        Memory data = a0.w_sdtop.add(addr);
        int p = 0;
        for (int reg : op_reg_table) {
            for (int op = 0; op < 4; op++) {
                write_fm(port, reg + ch + op * 4, data.read8(p++));
            }
        }
        write_fm(port, 0xb0 + ch, data.read8(28)); // feedback/algorithm
    }

    /** @return attenuation (0.75 dB steps) of a track */
    private static int fmVolume(WorkArea a0, TrackData t, int rnum) {
        int vol = t.t_vol;
        if (vol >= 0x80) vol = mds_fm_vol_table[Math.min(vol, 0x8f) & 0x0f];
        return (vol + songVolume(a0, rnum)) & 0xff;
    }

    private void mds_fm_update_vol(WorkArea a0, TrackData t, int rnum, int port, int ch) {
        if ((t.t_op_mask & 0x80) != 0) {
            mds_fm3_update_vol(a0, t, rnum, t.t_op_mask);
            return;
        }
        int vol = fmVolume(a0, t, rnum);
        for (int op = 3; op >= 0; op--) {
            int tl = t.t_fm_tl[op];
            if (op >= mds_fm_op_table[t.t_fm_alg & 7]) { // carrier
                tl += vol;
                if (tl >= 0x80) tl = 0xff;
            }
            write_fm(port, 0x40 + ch + op * 4, tl);
        }
    }

    /** @param mask operators not to write (bit 6-3) */
    private void mds_fm3_update_vol(WorkArea a0, TrackData t, int rnum, int mask) {
        int vol = fmVolume(a0, t, rnum);
        int[] bits = {0x08, 0x20, 0x10, 0x40}; // in register order: op 1, 3, 2, 4
        for (int op = 3; op >= 0; op--) {
            if ((mask & bits[op]) != 0) continue;
            int tl = a0.w_fm3_tl[op];
            if (op >= mds_fm_op_table[a0.w_fm3_alg & 7]) {
                tl += vol;
                if (tl >= 0x80) tl = 0x7f;
            }
            write_fm(0, 0x42 + op * 4, tl);
        }
    }

    /** FM3 special mode set */
    private void mds_fm3_update_flag(WorkArea a0, TrackData t, int d1) {
        if (!t.channel(cf_suspend)) { // don't clear flags when paused
            t.t_op_mask &= d1;
        }
        a0.w_fm3_mask &= d1;
        write_fm(0, 0x27, (d1 & 0x40) | 0x15);
    }

    /** release rate = max */
    private void mds_fm_cutoff(int port, int ch) {
        for (int op = 0; op < 4; op++) {
            write_fm(port, 0x80 + ch + op * 4, 0xff);
        }
    }

    private void mds_fm6_update(WorkArea a0, TrackData t, int rnum) {
        if (t.channel(cf_pcm_control)) {
            mds_pcm1_update(a0, t, rnum);
            return;
        }
        if ((a0.w_pcm_mode & (1 << pe_pcm1)) != 0) { // send key off if we just switched from PCM to FM
            a0.w_pcm_mode &= ~(1 << pe_pcm1);
            mds_z80_pcm_stop(MdDef.z_pcm1);
        }
        mds_fm_update(a0, t, rnum, 6);
    }

    /** @param chnid 0-2, 4-6 as in register 28 */
    private void mds_fm_update(WorkArea a0, TrackData t, int rnum, int chnid) {
        int port = chnid >> 2;
        int ch = chnid & 3;

        // key_off update
        if (t.clearNote(nf_key_off)) {
            t.t_channel_flag &= ~(1 << cf_key_on);

            if ((t.t_op_mask & 0x80) != 0) { // fm3 special mode
                a0.w_fm3_mask &= t.t_op_mask;
                write_fm(0, 0x28, a0.w_fm3_mask * 2 + 2);
                if (t.clearNote(nf_fm3)) {
                    if (t.note(nf_enabled)) {
                        mds_fm3_update_flag(a0, t, 0xff);
                    } else {
                        mds_fm3_update_flag(a0, t, 0);
                        mds_fm_cutoff(port, ch);
                        return;
                    }
                }
            } else {
                write_fm(0, 0x28, chnid);
                if (!t.note(nf_enabled)) {
                    mds_fm_cutoff(port, ch);
                    return;
                }
            }
        }

        // instrument and volume update
        if (t.clearNote(nf_ins)) {
            mds_fm_update_ins(a0, t, port, ch);
            t.t_note_flag |= 1 << nf_vol;
        }
        if (t.clearNote(nf_vol)) {
            mds_fm_update_vol(a0, t, rnum, port, ch);
        }

        // pitch update
        int pitch = mds_pitch_update(a0, t);
        if (pitch != t.t_last_pitch) {
            t.t_last_pitch = pitch;
            if ((t.t_op_mask & 0x80) != 0) {
                mds_fm3_update_pitch(t, pitch, t.t_op_mask);
            } else {
                int d0 = mds_get_fm_pitch(t, pitch);
                write_fm(port, 0xa4 + ch, d0 & 0xff);
                write_fm(port, 0xa0 + ch, d0 >> 8);
            }
        }

        // pan_lfo update
        if (t.clearNote(nf_pan_lfo)) {
            write_fm(port, 0xb4 + ch, t.t_fm_pan_lfo);
        }

        // key_on update
        if (t.clearNote(nf_key_on) && !t.clearNote(nf_slur)) {
            t.t_channel_flag |= 1 << cf_key_on;
            int ops = ~t.t_op_mask & 0xff;
            if ((ops & 0x80) == 0) { // fm3 special mode
                ops |= a0.w_fm3_mask;
                a0.w_fm3_mask = ops;
            }
            write_fm(0, 0x28, ((ops << 1) & 0xf0) | chnid);
        }
    }

    /**
     * FM3 special update, for the tracks of other channels that control operators of FM3
     *
     * @param mask operators not controlled by the track (bit 6-3)
     */
    private void mds_fm3_update(WorkArea a0, TrackData t, int rnum, int mask) {
        if (t.clearNote(nf_key_off)) {
            t.t_channel_flag &= ~(1 << cf_key_on);
            a0.w_fm3_mask &= mask;
            write_fm(0, 0x28, a0.w_fm3_mask * 2 + 2);
        }
        if (t.clearNote(nf_vol)) {
            mds_fm3_update_vol(a0, t, rnum, mask);
        }

        int pitch = mds_pitch_update(a0, t);
        if (pitch != t.t_last_pitch) {
            t.t_last_pitch = pitch;
            mds_fm3_update_pitch(t, pitch, mask);
        }

        if (t.clearNote(nf_key_on) && !t.clearNote(nf_slur)) {
            t.t_channel_flag |= 1 << cf_key_on;
            a0.w_fm3_mask |= ~mask & 0xff;
            write_fm(0, 0x28, (a0.w_fm3_mask << 1) & 0xf2);
        }
    }

    //
    // PSG
    //

    private static final int[] mds_psg_vol_table = new int[128];
    static {
        int[] runs = {5, 3, 2, 3, 3, 2, 3, 3, 2, 3, 3, 2, 3, 3, 24, 64}; // of 8f, 8e, .. 80
        int p = 0;
        for (int i = 0; i < runs.length; i++) {
            Arrays.fill(mds_psg_vol_table, p, p += runs[i], 0x8f - i);
        }
    }

    /** @return volume (0-127) as PSG/PCM attenuation (0-15) */
    private static int mds_convert_vol(int vol) {
        return 0x8f - mds_psg_vol_table[vol & 0x7f];
    }

    /**
     * PSG envelope update. The state is
     * <pre>
     *  t_psg_eg_addr   - beginning of envelope
     *  t_psg_eg_pos    - position. 0xff will stop the envelope.
     *  t_psg_eg_delay  - Low 4 bits: current PSG volume level (0 is loudest and 15 is silent).
     *                    High 4 bits: frames (minus 1) before the next byte is read,
     *                    0 waits for a key off.
     * </pre>
     */
    private void mds_psg_update_env(WorkArea a0, TrackData t, int rnum, int chnid) {
        if (!t.note(nf_enabled)) {
            mds_psg_silence(t, chnid);
            return;
        }

        boolean read; // read the envelope, or just let the delay pass?
        boolean keyOn = t.clearNote(nf_key_on) && !t.clearNote(nf_slur);
        if (keyOn && t.clearNote(nf_key_off)) {
            t.t_channel_flag |= 1 << cf_key_on;
            t.t_psg_eg_pos = 0;
            t.t_psg_eg_delay = 0x1f; // silence
            t.t_note_flag |= 1 << nf_sustain;
            t.forcePitch(); // always rewrite pitch after PSG keyon
            t.t_peg_delay = 0;
            t.t_peg_pos = 0;
            read = true;
        } else if (!keyOn && t.clearNote(nf_key_off)) { // skip delays for keyoff
            t.t_note_flag &= ~(1 << nf_sustain);
            t.t_channel_flag &= ~(1 << cf_key_on);
            read = true;
        } else {
            read = !t.note(nf_sustain);
            if (!read) {
                if (t.t_psg_eg_delay >= 0x20) {
                    t.t_psg_eg_delay -= 0x10;
                } else {
                    read = t.t_psg_eg_delay >= 0x10;
                }
            }
        }

        if (read) {
            int pos = (t.t_psg_eg_pos + 1) & 0xff;
            if (pos == 0) {
                mds_psg_silence(t, chnid);
                return;
            }
            Memory env = a0.w_sdtop.add((short) t.t_psg_eg_addr);
            int cmd = env.read8(pos - 1);
            boolean sustain = t.note(nf_sustain);
            if (sustain && cmd == 0x01) { // hold
                t.t_psg_eg_delay &= 0x0f;
                read = false;
            } else if (sustain && cmd == 0x02) { // jump
                pos = env.read8(pos);
                cmd = env.read8(pos++);
            } else if (!sustain && cmd == 0x01) { // released, go on behind the hold. can't jump
                t.t_note_flag |= 1 << nf_sustain;
                cmd = env.read8(pos++);
            }
            if (read) {
                if (cmd < 0x10) {
                    mds_psg_silence(t, chnid);
                    return;
                }
                t.t_psg_eg_pos = pos & 0xff;
                t.t_psg_eg_delay = cmd;
                t.t_note_flag |= 1 << nf_vol;
            }
        }

        if (t.clearNote(nf_vol)) {
            int vol = t.t_vol < 0x80 ? mds_psg_vol_table[t.t_vol] : t.t_vol;
            vol = (~vol & 0x0f) + (t.t_psg_eg_delay & 0x0f) + songAttenuation(a0, rnum);
            write_psg(chnid | 0x10 | Math.min(vol, 15));
        }
    }

    private void mds_psg_silence(TrackData t, int chnid) {
        t.t_psg_eg_pos = 0xff; // disable envelope
        t.t_psg_eg_delay = 0x0f;
        t.t_channel_flag &= ~(1 << cf_key_on);
        t.t_note_flag &= ~(1 << nf_key_off);
        write_psg(chnid | 0x1f);
    }

    private void mds_psg3_update(WorkArea a0, TrackData t, int rnum) {
        if ((t.t_op_mask & 0x80) != 0) {
            write_psg(0xdf); // mute psg ch 3
            int mask = t.t_op_mask & 0x7f;
            if (mask != 0) {
                mds_fm3_update(a0, t, rnum, mask);
                return;
            }
            t.t_op_mask = 0; // disable fm3
        }
        mds_psg_update(a0, t, rnum, 0xc0);
    }

    private void mds_psg_update(WorkArea a0, TrackData t, int rnum, int chnid) {
        mds_psg_update_env(a0, t, rnum, chnid);
        mds_psg_update_pitch(t, mds_pitch_update(a0, t), chnid);
    }

    private void mds_psg_update_pitch(TrackData t, int pitch, int chnid) {
        if (pitch == t.t_last_pitch) return;
        t.t_last_pitch = pitch;
        int d0 = mds_get_psg_pitch(pitch);
        write_psg(chnid | (d0 & 0x0f));
        write_psg((d0 >> 4) & 0x7f);
    }

    private void mds_psgn_update(WorkArea a0, TrackData t, int rnum) {
        mds_psg_update_env(a0, t, rnum, 0xe0);
        int pitch = mds_pitch_update(a0, t);

        boolean reset = t.t_psg_nreset >= 0x80 || t.clearNote(nf_nmode);
        if (t.t_psg_nmode != 0) { // the pitch is that of psg3
            if (reset) write_psg(t.t_psg_nmode);
            mds_psg_update_pitch(t, pitch, 0xc0);
        } else if (reset || pitch != t.t_last_pitch) { // the key code is the noise mode
            t.t_last_pitch = pitch;
            write_psg(0xe0 | ((pitch >> 8) & 0x07));
        }
    }

    /** Dummy channel update (only check for FM3) */
    private void mds_dummy_update(WorkArea a0, TrackData t, int rnum) {
        if ((t.t_op_mask & 0x80) == 0) return;
        int mask = t.t_op_mask & 0x7f;
        if (mask != 0) {
            mds_fm3_update(a0, t, rnum, mask);
        } else {
            t.t_op_mask = 0; // disable fm3
        }
    }

    //
    // PCM
    //

    /** PCM2 and PCM3 channel update */
    private void mds_pcm_ch_update(WorkArea a0, TrackData t, int rnum, int zpcm, int pe) {
        boolean enabled = (a0.w_pcm_mode & (1 << pe)) != 0;
        a0.w_pcm_mode &= ~(1 << pe);
        if (t.channel(cf_pcm_control)) {
            if (t.note(nf_enabled)) {
                a0.w_pcm_mode |= 1 << pe;
                mds_pcm_update(a0, t, rnum, zpcm);
            } else {
                mds_pcm_key_off(t, zpcm);
            }
        } else if (enabled) {
            mds_z80_pcm_stop(zpcm);
        }
    }

    private void mds_pcm1_update(WorkArea a0, TrackData t, int rnum) {
        if (!t.note(nf_enabled)) {
            a0.w_pcm_mode &= ~(1 << pe_pcm1);
            mds_pcm_key_off(t, MdDef.z_pcm1);
            return;
        }
        if ((a0.w_pcm_mode & (1 << pe_pcm1)) == 0) { // send key off if we just switched from FM to PCM
            a0.w_pcm_mode |= 1 << pe_pcm1;
            write_fm(1, 0x28, 0x02); // sic, port 1
        }
        if (t.clearNote(nf_pan_lfo)) { // FM6 can always control the panning
            write_fm(1, 0xb6, t.t_fm_pan_lfo);
        }
        mds_pcm_update(a0, t, rnum, MdDef.z_pcm1);
    }

    private void mds_pcm_update(WorkArea a0, TrackData t, int rnum, int zpcm) {
        if (t.clearNote(nf_key_on)) {
            if (t.clearNote(nf_key_off)) {
                mds_pcm_key_on(a0, t, rnum, zpcm);
            }
        } else if (t.clearNote(nf_key_off)) {
            mds_pcm_key_off(t, zpcm);
        } else if (t.clearNote(nf_vol)) {
            getZ80Ram().write8(zpcm + MdDef.zp_vol, mds_z80_get_vol(a0, t, rnum));
        }
    }

    private void mds_pcm_key_on(WorkArea a0, TrackData t, int rnum, int zpcm) {
        Memory zram = getZ80Ram();
        t.t_channel_flag |= 1 << cf_key_on;
        t.t_note_flag &= ~((1 << nf_vol) | (1 << nf_slur));

        if (t.clearNote(nf_pcm_header)) {
            int addr = a0.w_sdtop.read32((short) t.t_pcm_header) & 0xff_ffff;
            // Z80 address in the $8000 window (little endian), and the 32k bank
            zram.write8(zpcm + MdDef.zp_addr + 1, 0x80 | ((addr >> 8) & 0x7f));
            zram.write8(zpcm + MdDef.zp_addr, addr);
            zram.write8(zpcm + MdDef.zp_bank, (addr >> 15) + a0.w_pcm_bank);
        }

        if (t.clearNote(nf_pcm_pitch)) {
            // number of mixing buffers to play (little endian). the Z80 stops when the high byte gets 1
            int mode3 = (a0.w_pcm_mode & 0x0f) == 3 ? 1 : 0;
            int bytesPerBuffer = Math.max((t.t_pcm_pitch * (4 + mode3)) & 0xff, 1); // 0 would crash
            int count = t.t_pcm_length / bytesPerBuffer + 0x1ff;
            zram.write8(zpcm + MdDef.zp_pitch, t.t_pcm_pitch);
            zram.write8(zpcm + MdDef.zp_count, count);
            zram.write8(zpcm + MdDef.zp_count + 1, count >> 8);
        }

        zram.write8(z_key_on, 0xff);
        zram.write8(zpcm + MdDef.zp_key_on, 0xff);
        zram.write8(zpcm + MdDef.zp_vol, mds_z80_get_vol(a0, t, rnum));
    }

    private void mds_pcm_key_off(TrackData t, int zpcm) {
        t.t_channel_flag &= ~(1 << cf_key_on);
        mds_z80_pcm_stop(zpcm);
    }

    private void mds_z80_pcm_stop(int zpcm) {
        Memory zram = getZ80Ram();
        zram.write8(zpcm + MdDef.zp_vol, zram.read8(zpcm + MdDef.zp_vol) | 0x80);
    }

    /** @return page of the volume table, 0f (loudest) - 1e (silent) */
    private static int mds_z80_get_vol(WorkArea a0, TrackData t, int rnum) {
        int vol = t.t_vol < 0x80 ? mds_psg_vol_table[t.t_vol] : t.t_vol;
        vol -= songAttenuation(a0, rnum);
        if (vol < 0x80) vol = 0;
        return (~vol & 0x0f) + 15;
    }

    public static class ByteArrayMemory implements Memory {
        private final byte[] data;
        private final int offset;
        
        public ByteArrayMemory(byte[] data) {
            this(data, 0);
        }

        public ByteArrayMemory(byte[] data, int offset) {
            this.data = data;
            this.offset = offset;
        }

        @Override
        public int read8(int addr) {
            int pos = offset + addr;
            if (pos < 0 || pos >= data.length) return 0;
            return data[pos] & 0xff;
        }

        @Override
        public int read16(int addr) {
            return (read8(addr) << 8) | read8(addr + 1);
        }

        @Override
        public int read32(int addr) {
            return (read16(addr) << 16) | read16(addr + 2);
        }

        @Override
        public void write8(int addr, int d) {
            int pos = offset + addr;
            if (pos >= 0 && pos < data.length) data[pos] = (byte)d;
        }

        @Override
        public void write16(int addr, int d) {
            write8(addr, d >> 8);
            write8(addr + 1, d);
        }

        @Override
        public void write32(int addr, int d) {
            write16(addr, d >> 16);
            write16(addr + 2, d);
        }

        @Override
        public Memory add(int o) {
            return new ByteArrayMemory(data, offset + o);
        }
    }
}
