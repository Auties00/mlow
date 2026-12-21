package com.github.auties00.mlow.internal.encoder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The encoder settings of a derivation recipe: the input rate, the frame duration, the encoder requests in order and
 * the scheduled requests by packet, applied to a {@link PacketEncoder} as the oracle applies them to the module.
 *
 * @param rate the input rate
 * @param channels the input channels: 2 when the recipe gives a right signal
 * @param frameMs the frame duration in ms
 * @param requests the requests, {@code {request, value}}, in order
 * @param schedule the requests applied before a packet, by packet index
 * @param maxBytes the packet capacity the oracle passed to each encode call
 */
record EncoderRecipe(int rate, int channels, int frameMs, List<int[]> requests, Map<Integer, List<int[]>> schedule,
                     int maxBytes) {
    /** The recipes directory, relative to the codec module. */
    static final Path RECIPES = Path.of("../oracle/recipes/derivations");

    /**
     * Reads the encoder settings of a recipe.
     *
     * @param name the recipe name
     * @return the settings
     * @throws IOException if the recipe cannot be read
     */
    static EncoderRecipe load(String name) throws IOException {
        var rate = 16000;
        var channels = 1;
        var frameMs = 60;
        var maxBytes = 4000;
        var requests = new ArrayList<int[]>();
        var schedule = new HashMap<Integer, List<int[]>>();
        for (var line : Files.readAllLines(RECIPES.resolve(name + ".recipe"))) {
            var t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) {
                continue;
            }
            var eq = t.indexOf('=');
            var key = t.substring(0, eq).strip();
            var value = t.substring(eq + 1).strip();
            switch (key) {
                case "encoder.rate" -> rate = Integer.parseInt(value);
                case "encoder.frame_ms" -> frameMs = Integer.parseInt(value);
                case "encoder.max_bytes" -> maxBytes = Integer.parseInt(value);
                case "encoder.ctl" -> requests.addAll(requests(value));
                case "encoder.schedule" -> {
                    // "P:R=V" starts the requests before packet P; a bare "R=V" adds to the same packet.
                    var packet = -1;
                    for (var item : value.split("\\s+")) {
                        var colon = item.indexOf(':');
                        if (colon >= 0) {
                            packet = Integer.parseInt(item.substring(0, colon));
                        }
                        schedule.computeIfAbsent(packet, k -> new ArrayList<>())
                                .addAll(requests(item.substring(colon + 1)));
                    }
                }
                case "signal.right" -> channels = 2;
                case "encoder.switch", "encoder.append", "decoder.packet" ->
                        throw new IllegalArgumentException(name + ": " + key + " is not supported");
                default -> {
                }
            }
        }
        // The coded channels are forced to the input's, as WhatsApp's codec forces them, from the start.
        var forced = false;
        for (var r : requests) {
            if (r[0] == 4022) {
                if (r[1] != channels) {
                    throw new IllegalArgumentException(name + ": request 4022=" + r[1] + " with " + channels
                            + " input channels");
                }
                forced = true;
            }
        }
        for (var list : schedule.values()) {
            for (var r : list) {
                if (r[0] == 4022 && r[1] != channels) {
                    throw new IllegalArgumentException(name + ": scheduled request 4022=" + r[1]);
                }
            }
        }
        if (channels == 2 && !forced) {
            throw new IllegalArgumentException(name + ": stereo input without request 4022=2");
        }
        return new EncoderRecipe(rate, channels, frameMs, requests, schedule, maxBytes);
    }

    private static List<int[]> requests(String value) {
        var out = new ArrayList<int[]>();
        for (var item : value.split("\\s+")) {
            var eq = item.indexOf('=');
            out.add(new int[] {Integer.parseInt(item.substring(0, eq)), Integer.parseInt(item.substring(eq + 1))});
        }
        return out;
    }

    /**
     * {@return the complexity the recipe sets, 9 by default}
     */
    int complexity() {
        var c = 9;
        for (var r : requests) {
            if (r[0] == 4010) {
                c = r[1];
            }
        }
        return c;
    }

    /**
     * Applies the requests to an encoder.
     *
     * @param e the encoder
     */
    void apply(PacketEncoder e) {
        for (var r : requests) {
            apply(e, r[0], r[1]);
        }
    }

    /**
     * Applies the requests scheduled before a packet.
     *
     * @param e the encoder
     * @param packet the packet index
     */
    void applyScheduled(PacketEncoder e, int packet) {
        for (var r : schedule.getOrDefault(packet, List.of())) {
            apply(e, r[0], r[1]);
        }
    }

    private static void apply(PacketEncoder e, int request, int value) {
        switch (request) {
            case 4024 -> {
                if (value != 3001) {
                    throw new IllegalArgumentException("signal " + value);
                }
            }
            // The coded channels, checked against the input's channels when the recipe is read.
            case 4022 -> {
            }
            case 4050 -> {
                if (value != 1) {
                    throw new IllegalArgumentException(request + "=" + value);
                }
            }
            case 4028 -> e.reset();
            case 4002 -> e.bitrate(value);
            case 4010 -> e.complexity(value);
            case 4036 -> e.lsbDepth(value);
            case 4012 -> e.inbandFec(value != 0);
            case 4014 -> e.packetLoss(value);
            case 4016 -> e.dtx(value != 0);
            case 4052 -> e.highpass(value);
            case 4060 -> e.importance(value);
            case 4062 -> e.flatness(value != 0);
            case 4064 -> e.vadNoiseAdaptation(value);
            case 4066 -> e.vadSlope(value);
            case 4068 -> e.vadLowCut(value);
            case 4070 -> e.constrained(value != 0);
            case 4072 -> e.request4072(value != 0);
            case 4076 -> e.holdRate(value != 0);
            case 4080 -> e.dtxHangover(value);
            case 4082 -> e.fecBitrate(value);
            case 4090 -> e.vadThreshold(value);
            // The Opus layer's FEC decision threshold (spec/encoder/settings.md): no effect on the MLow packets.
            case 4094 -> {
            }
            default -> throw new IllegalArgumentException("request " + request);
        }
    }
}
