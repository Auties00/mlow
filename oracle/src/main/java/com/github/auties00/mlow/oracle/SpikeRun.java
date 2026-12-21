/* Implements the spike's encode and decode through the module's Opus entry points. */
package com.github.auties00.mlow.oracle;

import com.dylibso.chicory.runtime.ExportFunction;
import com.dylibso.chicory.runtime.Memory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/**
 * The codec part of the spike: encodes {@value #PACKETS} packets of 60 ms of {@link SpikeSignal} through the
 * module's {@code opus_encode} with SMPL on, then decodes them with {@code opus_decode}.
 *
 * <p>Writes {@code <prefix>.input.s16} (the signal, s16le), {@code <prefix>.packets} (each packet as a u16le
 * length then its bytes) and {@code <prefix>.pcm.s16} (the decoded PCM, s16le). The Node replay
 * ({@code oracle/node/spike.mjs}) makes the same calls and writes the same files, so the two can be compared byte
 * for byte.
 */
final class SpikeRun {
    static final int PACKETS = 110;
    static final int FRAME = 960;
    static final int BITRATE = 16000;
    static final int OPUS_SET_BITRATE = 4002;
    static final int OPUS_SET_DTX = 4016;
    static final int OPUS_APPLICATION_VOIP = 2048;

    private SpikeRun() {
    }

    static void run(EmscriptenHost host, FunctionMap fm, Path prefix) throws IOException {
        Memory mem = host.memory();
        ExportFunction malloc = host.export("malloc");
        ExportFunction init = host.export("oracle_opus_encoder_init");
        ExportFunction ctl = host.export("oracle_opus_encoder_ctl");
        ExportFunction encode = host.export("oracle_opus_encode");
        ExportFunction decoderCreate = host.export("oracle_opus_decoder_create");
        ExportFunction decoderCtl = host.export("oracle_opus_decoder_ctl");
        ExportFunction decode = host.export("oracle_opus_decode");

        short[] input = SpikeSignal.generate(PACKETS * FRAME, 1);
        ByteBuffer in = ByteBuffer.allocate(input.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        in.asShortBuffer().put(input);
        Files.write(Path.of(prefix + ".input.s16"), in.array());

        int scratch = (int) malloc.apply(64)[0];
        int pcm = (int) malloc.apply(FRAME * 2 * 2)[0];
        int data = (int) malloc.apply(4000)[0];
        int out = (int) malloc.apply(FRAME * 2 * 6)[0];

        long t0 = System.nanoTime();
        host.export("oracle_smpl_global_init").apply();
        long tInit = System.nanoTime();
        System.out.printf("SMPL global init %.1f ms%n", (tInit - t0) / 1e6);
        int encSize = fm.offset("encoder_size_base") + fm.offset("encoder_size_per_channel");
        int enc = (int) malloc.apply(encSize)[0];
        int err = (int) init.apply(enc, SpikeSignal.RATE, 1, OPUS_APPLICATION_VOIP)[0];
        check(err == 0, "opus_encoder_init returned " + err);
        int smpl = fm.offsets().getOrDefault("request_set_use_smpl", -1);
        if (smpl < 0) {
            smpl = probe(host, ctl, mem, scratch, enc, encSize, fm.offset("encoder_use_smpl"));
            check(smpl > 0, "no SMPL request found");
            check(ctl(ctl, mem, scratch, enc, smpl, 1) == 0, "SMPL request");
        } else {
            check(ctl(ctl, mem, scratch, enc, smpl, 1) == 0, "SMPL request");
        }
        int readBack = ctlGet(ctl, mem, scratch, enc, smpl + 1);
        System.out.printf("encoder: SMPL request %d (get %d reads %d, flag %d)%n", smpl, smpl + 1, readBack,
                mem.readInt(enc + fm.offset("encoder_use_smpl")));
        check(ctl(ctl, mem, scratch, enc, OPUS_SET_BITRATE, BITRATE) == 0, "OPUS_SET_BITRATE");
        check(ctl(ctl, mem, scratch, enc, OPUS_SET_DTX, 1) == 0, "OPUS_SET_DTX");

        ByteArrayOutputStream packets = new ByteArrayOutputStream();
        byte[][] frames = new byte[PACKETS][];
        Map<String, Integer> tocs = new TreeMap<>();
        long t1 = System.nanoTime();
        long encodeTail = 0;
        for (int p = 0; p < PACKETS; p++) {
            long tp = System.nanoTime();
            for (int i = 0; i < FRAME; i++) {
                mem.writeShort(pcm + 2 * i, input[p * FRAME + i]);
            }
            int n = (int) encode.apply(enc, pcm, FRAME, data, 4000)[0];
            check(n >= 0, "opus_encode returned " + n + " at packet " + p);
            frames[p] = mem.readBytes(data, n);
            packets.write(n & 0xFF);
            packets.write(n >>> 8);
            packets.writeBytes(frames[p]);
            tocs.merge(n == 0 ? "empty" : String.format("0x%02x", frames[p][0] & 0xFF), 1, Integer::sum);
            if (p >= PACKETS - 30) {
                encodeTail += System.nanoTime() - tp;
            }
        }
        long t2 = System.nanoTime();
        Files.write(Path.of(prefix + ".packets"), packets.toByteArray());
        System.out.printf("encoder setup %.1f ms; encode %d packets %.1f ms (%.2f ms/packet)%n", (t1 - t0) / 1e6,
                PACKETS, (t2 - t1) / 1e6, (t2 - t1) / 1e6 / PACKETS);
        System.out.printf("encode, last 30 packets: %.2f ms/packet%n", encodeTail / 1e6 / 30);
        System.out.println("TOC bytes: " + tocs);
        System.out.println("packets sha256 " + OracleBuilds.sha256(packets.toByteArray()) + ", "
                + packets.size() + " bytes");

        int dec = (int) decoderCreate.apply(SpikeSignal.RATE, 1, scratch + 32)[0];
        check(dec != 0 && mem.readInt(scratch + 32) == 0, "opus_decoder_create failed: " + mem.readInt(scratch + 32));
        int dr = ctl(decoderCtl, mem, scratch, dec, smpl, 1);
        System.out.printf("decoder: SMPL request %d returned %d, flag %d%n", smpl, dr,
                mem.readInt(dec + fm.offset("decoder_use_smpl")));
        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        long t3 = System.nanoTime();
        long decodeTail = 0;
        for (int p = 0; p < PACKETS; p++) {
            long tp = System.nanoTime();
            mem.write(data, frames[p], 0, frames[p].length);
            int n = (int) decode.apply(dec, data, frames[p].length, out, FRAME * 6, 0)[0];
            check(n > 0, "opus_decode returned " + n + " at packet " + p);
            decoded.writeBytes(mem.readBytes(out, n * 2));
            if (p >= PACKETS - 30) {
                decodeTail += System.nanoTime() - tp;
            }
        }
        long t4 = System.nanoTime();
        Files.write(Path.of(prefix + ".pcm.s16"), decoded.toByteArray());
        System.out.printf("decode %d packets %.1f ms (%.2f ms/packet)%n", PACKETS, (t4 - t3) / 1e6,
                (t4 - t3) / 1e6 / PACKETS);
        System.out.printf("decode, last 30 packets: %.2f ms/packet%n", decodeTail / 1e6 / 30);
        System.out.println("pcm sha256 " + OracleBuilds.sha256(decoded.toByteArray()) + ", "
                + decoded.size() / 2 + " samples");
    }

    /**
     * Calls every request of the ctl's ranges with the value 1 and reports those that set the flag, putting the
     * whole memory and the stack pointer back after each call.
     */
    private static int probe(EmscriptenHost host, ExportFunction ctl, Memory mem, int va, int st, int size,
                             int flagOffset) {
        int found = -1;
        int bytes = mem.pages() * 65536;
        byte[] saved = mem.readBytes(0, bytes);
        long sp = host.instance().global(0).getValue();
        java.util.List<Integer> requests = new java.util.ArrayList<>();
        for (int r = 4000; r <= 4130; r++) {
            requests.add(r);
        }
        for (int r = 8000; r <= 8012; r++) {
            requests.add(r);
        }
        for (int r = 10000; r <= 10030; r++) {
            requests.add(r);
        }
        for (int r = 11000; r <= 11030; r++) {
            requests.add(r);
        }
        for (int r : requests) {
            String outcome;
            try {
                int result = ctl(ctl, mem, va, st, r, 1);
                int flag = mem.readInt(st + flagOffset);
                outcome = "returned " + result + ", flag " + flag;
                if (flag == 1 && result == 0 && found < 0) {
                    found = r;
                }
            } catch (RuntimeException e) {
                outcome = "failed: " + e.getMessage();
            }
            if (outcome.contains("flag 1") || r == 4090 || r == 4092) {
                System.out.println("  probe " + r + " " + outcome);
            }
            if (mem.pages() * 65536 != bytes) {
                throw new IllegalStateException("memory grew during probe " + r);
            }
            mem.write(0, saved, 0, bytes);
            host.instance().global(0).setValue(sp);
        }
        return found;
    }

    private static int ctl(ExportFunction f, Memory mem, int va, int st, int request, int value) {
        mem.writeI32(va, value);
        return (int) f.apply(st, request, va)[0];
    }

    private static int ctlGet(ExportFunction f, Memory mem, int va, int st, int request) {
        mem.writeI32(va, va + 16);
        mem.writeI32(va + 16, -12345);
        f.apply(st, request, va);
        return mem.readInt(va + 16);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
