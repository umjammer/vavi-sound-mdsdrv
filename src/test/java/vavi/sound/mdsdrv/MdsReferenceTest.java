package vavi.sound.mdsdrv;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Compares the port with the original driver.
 * <p>
 * The {@code .crc} files hold checksums of everything the original (src/original/assembly,
 * assembled and run in a 68000 emulator) wrote to the sound chips and to the Z80, taken every
 * 60 frames. {@code random*.seq} are generated songs which use all commands, {@code random*.txt}
 * the requests and commands sent while they play. {@code mixer.txt} has the same for the DAC
 * output of mdssub.z80, run in a Z80 emulator.
 */
class MdsReferenceTest {

    private static final Path REFERENCE = Path.of("src/test/resources/reference");
    private static final Path BGM = Path.of("src/test/resources/data/bgm");

    private static final class Log {
        final CRC32 crc = new CRC32();

        void add(String format, Object... args) {
            crc.update((format.formatted(args) + "\n").getBytes(StandardCharsets.US_ASCII));
        }
    }

    private static void compare(Path song, List<String> script, Path golden) throws Exception {
        Log log = new Log();
        MdsDrv driver = new MdsDrv() {
            @Override protected void write_fm_port0(int reg, int data) {
                log.add("F0 %02x %02x", reg, data);
            }
            @Override protected void write_fm_port1(int reg, int data) {
                log.add("F1 %02x %02x", reg, data);
            }
            @Override protected Memory getPsgMemory() {
                return new ByteArrayMemory(new byte[0]) {
                    @Override public void write8(int address, int data) {
                        log.add("P %02x", data);
                    }
                };
            }
        };
        MdsDrv.WorkArea work = new MdsDrv.WorkArea();
        assertEquals(0, driver.mds_init(work, new MdsDrv.ByteArrayMemory(Files.readAllBytes(song)), null));
        log.crc.reset();

        byte[] z80 = driver.z80RamBuffer;
        int event = 0;
        int frame = 0;
        for (String line : Files.readAllLines(golden)) {
            String[] expected = line.split(" ");
            for (; frame < Integer.parseInt(expected[0]); frame++) {
                for (; event < script.size(); event++) {
                    String[] e = script.get(event).split(" ");
                    if (Integer.parseInt(e[0]) != frame) break;
                    int a = Integer.parseInt(e[2], 16);
                    int b = Integer.parseInt(e[3], 16);
                    int c = Integer.parseInt(e[4], 16);
                    if (e[1].equals("0")) {
                        driver.mds_request(work, a, b);
                    } else {
                        int result = driver.mds_command(work, a, b, c);
                        if (e[1].equals("2")) log.add("R %04x", result & 0xffff);
                    }
                }
                driver.mds_update(work);

                StringBuilder pcm = new StringBuilder("Z");
                for (int z = 0x0e08; z < 0x0e20; z += 8) {
                    pcm.append(" ").append(z80[z] != 0 ? 1 : 0);
                    z80[z] = 0; // the Z80 would do that
                    for (int i = 1; i < 8; i++) pcm.append("%02x".formatted(z80[z + i]));
                }
                log.add("%s", pcm);
            }
            assertEquals(expected[1], "%08x".formatted(log.crc.getValue()),
                    song.getFileName() + " differs within the 60 frames before frame " + frame);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"idk", "junkers_high", "midnight", "passport", "sand_light"})
    void song(String name) throws Exception {
        compare(BGM.resolve(name + ".mds"), List.of("0 0 1 3 0"), REFERENCE.resolve(name + ".crc"));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8})
    void random(int n) throws Exception {
        compare(REFERENCE.resolve("random" + n + ".seq"),
                Files.readAllLines(REFERENCE.resolve("random" + n + ".txt")),
                REFERENCE.resolve("random" + n + ".crc"));
    }

    @Test
    void mixer() throws Exception {
        byte[] rom = new byte[0x40000];
        int seed = 1;
        for (int i = 0; i < rom.length; i++) {
            seed = (seed * 1103515245 + 12345) & 0x7fffffff;
            rom[i] = (byte) (seed >> 16);
        }
        Memory pcm = new MdsDrv.ByteArrayMemory(rom);

        for (String line : Files.readAllLines(REFERENCE.resolve("mixer.txt"))) {
            String[] fields = line.split(" ");
            MdsDrv driver = new MdsDrv();
            byte[] header = new byte[16];
            header[0] = 0x10;
            header[1] = 0x01;
            header[2] = 0x1f;
            assertEquals(0, driver.mds_init(new MdsDrv.WorkArea(), new MdsDrv.ByteArrayMemory(header), null));
            for (int i = 2; i < fields.length; i++) {
                String[] poke = fields[i].split("=");
                driver.z80RamBuffer[Integer.parseInt(poke[0], 16)] = (byte) Integer.parseInt(poke[1], 16);
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            MdsPcm mixer = new MdsPcm(driver.z80RamBuffer, 44100);
            mixer.setFmCallback(d -> {
                if (d.address == 0x2a && (d.data != 0x80 || out.size() > 0)) out.write(d.data);
            });
            for (int i = 0; i < 44100 * 4; i++) mixer.update(pcm);

            int size = Integer.parseInt(fields[0]);
            // the original drops what is left in its buffer when the last sample ends
            assertTrue(out.size() >= size && out.size() <= size + 65, line);
            CRC32 crc = new CRC32();
            crc.update(Arrays.copyOf(out.toByteArray(), size));
            assertEquals(fields[1], "%08x".formatted(crc.getValue()), line);
        }
    }
}
