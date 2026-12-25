/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package vavi.sound.mdsdrv.driver;

import java.io.InputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

import musicDriverInterface.ChipAction;
import musicDriverInterface.ChipDatum;
import musicDriverInterface.IDriver;
import musicDriverInterface.MetaData;
import musicDriverInterface.MetaData.Tag;
import musicDriverInterface.MmlDatum;
import vavi.sound.mdsdrv.MdsDrv;
import vavi.sound.mdsdrv.MdsPcm;
import vavi.sound.mdsdrv.Memory;
import vavi.sound.mdsdrv.RiffMdsParser;
import vavi.util.compat.Tuple;

import static java.lang.System.getLogger;


/**
 * MdPcmInst.
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-01-13 nsano initial version <br>
 */
public class MdsDriver extends MdsDrv implements IDriver {

    private static final Logger logger = getLogger(MdsDriver.class.getName());

    /** the request slot of the BGM, the others are for sound effects */
    private static final int BGM_SLOT = RCOUNT - 1;

    private WorkArea workArea;
    private MdsPcm mdsPcm;

    // Chip write callbacks from IDriver consumers
    private Consumer<ChipDatum> writeOPNA; // Primary FM (YM2612 treated as OPNA/B/compat)
    private Consumer<ChipDatum> writePSG; // SN76489
    private Consumer<ChipDatum> writePCM; // PCM
    Consumer<Function<Integer, Integer>> workReader;

    @Override
    public void init(List<ChipAction> chipsConsumer, MmlDatum[] srcBuf,
                     Function<String, InputStream> appendFileReaderCallback, Object... additionalOption) {
        if (chipsConsumer != null && !chipsConsumer.isEmpty()) {
            this.writeOPNA = chipsConsumer.get(0)::writeRegister;
            if (chipsConsumer.size() > 1) {
                this.writePSG = chipsConsumer.get(1)::writeRegister;
logger.log(Level.DEBUG, "MdsDriver init: writeOPNA and writePSG set: " + this.writePSG);
            }
        }

        // Convert MmlDatum[] to byte array for Memory
        byte[] data = new byte[srcBuf.length];
        for (int i = 0; i < srcBuf.length; i++) {
            data[i] = (byte) srcBuf[i].dat;
        }

        Memory memory = new ByteArrayMemory(data, 0);
        this.workArea = new WorkArea();
        this.mdsPcm = new MdsPcm(this.z80RamBuffer, sampleRate);

        if (writeOPNA != null) this.mdsPcm.setFmCallback(writeOPNA);

        int result = this.mds_init(workArea, memory, null); // a .mds brings its own PCM data
        if (result != 0) {
            logger.log(Level.ERROR, "MdsDrv init failed: " + result);
        } else {
            logger.log(Level.DEBUG, "MdsDrv init success");
        }

        // Start Request (Request 1 = Play) - Default behavior
        // The player typically calls startMusic, but mds_init might need to be ready.
    }

    @Override
    public void startMusic(int musicNumber) {
        if (workArea != null) {
            logger.log(Level.DEBUG, "startMusic: " + musicNumber);
            started = false;
            mds_request(workArea, musicNumber + 1, BGM_SLOT);
        }
    }

    @Override
    public void stopMusic() {
        if (workArea != null) {
            mds_request(workArea, 0, BGM_SLOT);
        }
    }

    // Override MdsDrv write methods to output to ChipAction
    @Override
    protected void write_fm_port0(int addr, int data) {
        if (writeOPNA != null) {
//logger.log(Level.TRACE, "%02X, %02X".formatted(addr, data));
            writeOPNA.accept(new ChipDatum(0, addr, data));
        }
    }

    @Override
    protected void write_fm_port1(int addr, int data) {
        if (writeOPNA != null) {
            writeOPNA.accept(new ChipDatum(1, addr, data));
        }
    }

    // We also need to capture Z80 writes if possible?
    @Override
    protected void writeIo(int port, int data) {
        // Implement if MDSound allows IO hooking.
        // For now, ignore.
    }

    private int sampleRate = 44100;
    private double samplesPerFrame = 735.0; // Default 44100 / 60
    private double sampleCounter = 0.0;

    @Override
    @SafeVarargs
    public final void startRendering(int renderingFreq, Tuple<String, Integer>... chipMasterClocks) {
        if (renderingFreq <= 0) renderingFreq = 44100;
        this.sampleRate = renderingFreq;
        if (mdsPcm != null) mdsPcm.setSampleRate(renderingFreq);
        this.samplesPerFrame = (double) renderingFreq / 60.0; // Target 60Hz update rate
        this.sampleCounter = 0.0;
logger.log(Level.DEBUG, "startRendering: freq=%d samplesPerFrame=%.2f".formatted(renderingFreq, samplesPerFrame));
    }

    @Override
    public void render() {
        if (workArea != null) {
            sampleCounter += 1.0;
            if (mdsPcm != null) mdsPcm.update(workArea.w_pcm_ptr);

            if (sampleCounter >= samplesPerFrame) {
                sampleCounter -= samplesPerFrame;
                mds_update(workArea);
            }
        }
    }

    @Override
    public void stopRendering() {
    }

    @Override
    public void fadeOut() {
        // speed 3, to silence (7f), then stop the song (80)
        if (workArea != null) mds_command(workArea, 0x0a, (3 << 8) | 0x80 | 0x7f, 0);
    }

    @Override
    public Map<String, Object> getWork() {
        return Map.of("work", workArea);
    }

    @Override
    public void shotEffect() {
    }

    /**
     * Latched once the song has actually put tracks on air. Tracks are only allocated by
     * the first {@link #mds_update} after {@link #startMusic}, so before that every track
     * still reads as free and an unlatched "all tracks free" test would report the song
     * finished on its very first frame.
     */
    private boolean started = false;

    /**
     * @return 1 while playing, 0 once every track has reached its finish command,
     *         -1 if no song has been loaded
     */
    @Override
    public int getStatus() {
        if (workArea == null) return -1;

        for (TrackData t : workArea.w_track) {
            if (t.t_request_id < RCOUNT * 2) {
                started = true;
                return 1;
            }
        }

        // restarted: the old song is already off, the new one starts with the next update
        if (isPending(workArea, BGM_SLOT)) return 1;

        return started ? 0 : 1;
    }

    @Override
    public MmlDatum[] getData() {
        return null;
    }

    @Override
    public List<Tuple<String, String>> getTags() {
        return new ArrayList<>();
    }

    @Override
    public byte[] getPCMFromSrcBuf() {
        return null;
    }

    @Override
    public Tuple<String, short[]>[] getPCMTable() {
        return null;
    }

    @Override
    public ChipDatum[] getPCMSendData() {
        return null;
    }

    public void setMuteFlag(int chip, int ch, int page, boolean flg) {
    }

    public void setAllMuteFlag(boolean flg) {
    }

    @Override
    public void setDriverSwitch(Object... param) {
    }

    @Override
    public void writeRegister(ChipDatum reg) {
    }

    @Override
    public int getNowLoopCounter() {
        if (workArea == null) return 0;
        // The song has looped as many times as its least-looped still-active track.
        // A finished track carries t_request_id == RCOUNT * 2 and is ignored; a track
        // that keeps playing must loop via a backward 0xF5 jump, which bumps
        // t_loop_count. So the minimum over active tracks is the song loop count.
        int min = Integer.MAX_VALUE;
        for (TrackData t : workArea.w_track) {
            if (t.t_request_id < RCOUNT * 2) {
                min = Math.min(min, t.t_loop_count);
            }
        }
        return min == Integer.MAX_VALUE ? 0 : min;
    }

    @Override
    public int setLoopCount(int loopCounter) {
        return 0;
    }

    /**
     * The MML tags of the {@code "tag "} chunk and the {@link MetaData} tags they fill in, the
     * same mapping {@code vavi.sound.ctrmml.compiler.Compiler} reads out of an MML source. The
     * {@code J} variants get the same text: MML has one field per name, not one per script.
     */
    private static final Map<String, Tag[]> META_TAGS = Map.of(
            "title", new Tag[] {Tag.Title, Tag.TitleJ},
            "composer", new Tag[] {Tag.Composer, Tag.ComposerJ},
            "author", new Tag[] {Tag.Artist, Tag.ArtistJ},
            "programmer", new Tag[] {Tag.Arranger, Tag.ArrangerJ},
            "game", new Tag[] {Tag.GameTitle, Tag.GameTitleJ},
            "system", new Tag[] {Tag.GameSystem, Tag.GameSystemJ},
            "date", new Tag[] {Tag.ReleaseDate},
            "comment", new Tag[] {Tag.Memo});

    /**
     * The song metadata, which a {@code .MDS} only carries if it was built by this project's
     * compiler - MDSDRV's own tools drop the MML tags at link time. The result is empty for
     * anything else, there being nowhere else in the format for a title to hide.
     */
    @Override
    public MetaData getMetaData(byte[] srcBuf) {
        MetaData metaData = new MetaData();
        for (Map.Entry<String, String> e : RiffMdsParser.parse(srcBuf).tags.entrySet()) {
            Tag[] tags = META_TAGS.get(e.getKey().toLowerCase());
            if (tags == null) continue;
            for (Tag tag : tags) {
                metaData.set(tag, e.getValue());
            }
        }
        return metaData;
    }

    @Override
    protected Memory getPsgMemory() {
        Memory wrapped = super.getPsgMemory();
        return new Memory() {
            @Override public void write8(int addr, int data) {
                if (addr == 0xC00011) {
//logger.log(Level.TRACE, "PSG: %02x".formatted(data));
                    if (writePSG != null) writePSG.accept(new ChipDatum(0, 0, data)); // Port 0 assumed for PSG single port
                }
                else wrapped.write8(addr, data);
            }
            @Override public int read8(int addr) { return wrapped.read8(addr); }
            @Override public int read16(int addr) { return wrapped.read16(addr); }
            @Override public int read32(int addr) { return wrapped.read32(addr); }
            @Override public void write16(int addr, int data) { wrapped.write16(addr, data); }
            @Override public void write32(int addr, int data) { wrapped.write32(addr, data); }
            @Override public Memory add(int o) { return wrapped.add(o); }
        };
    }
}
