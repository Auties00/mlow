/* Implements the oracle's stage-map loader per oracle/recipes/<build>/functions.tsv and offsets.tsv. */
package com.github.auties00.mlow.oracle;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The stage map of one pinned build: for each role (an Opus entry point, an MLow stage, a libm function), the
 * index of the function in the original module, and the structure offsets the recipes read
 * ({@code recipes/<build>/functions.tsv} and {@code recipes/<build>/offsets.tsv}).
 *
 * <p>Recipes name functions by role, so the same recipe runs on every build; this map turns a role into the
 * build's function index. Instances are immutable and thread-safe.
 *
 * @param build the build id
 * @param indices the function index of each role, in file order
 * @param offsets the structure offsets and sizes a recipe reads, by name
 * @param rows the rows of the stage map, in file order
 */
public record FunctionMap(String build, Map<String, Integer> indices, Map<String, Integer> offsets, List<Row> rows) {
    /**
     * One function of the stage map.
     *
     * @param index the function index in the original module
     * @param role the role, unique in the map
     * @param area the part of the codec the function belongs to
     * @param confidence how sure the identification is: {@code high}, {@code medium} or {@code low}
     * @param evidence what identifies it
     */
    public record Row(int index, String role, String area, String confidence, String evidence) {
    }

    /**
     * Creates a map.
     *
     * @param build the build id
     * @param indices the function index of each role
     * @param offsets the structure offsets by name
     * @param rows the rows of the stage map
     */
    public FunctionMap {
        indices = Collections.unmodifiableMap(new LinkedHashMap<>(indices));
        offsets = Collections.unmodifiableMap(new LinkedHashMap<>(offsets));
        rows = List.copyOf(rows);
    }

    /**
     * Loads the map of a build.
     *
     * @param build the build id
     * @return the map
     * @throws IOException if a recipe file is missing or unreadable, or a role appears twice
     */
    public static FunctionMap load(String build) throws IOException {
        Map<String, Integer> indices = new LinkedHashMap<>();
        Map<String, Integer> offsets = new LinkedHashMap<>();
        List<Row> rows = new ArrayList<>();
        for (String[] f : table("recipes/" + build + "/functions.tsv")) {
            Row row = new Row(Integer.parseInt(f[0]), f[1], f[2], f[3], f.length > 4 ? f[4] : "");
            if (indices.put(row.role(), row.index()) != null) {
                throw new IOException("role " + row.role() + " appears twice in the stage map of " + build);
            }
            rows.add(row);
        }
        for (String[] f : table("recipes/" + build + "/offsets.tsv")) {
            offsets.put(f[0], Integer.parseInt(f[1]));
        }
        return new FunctionMap(build, indices, offsets, rows);
    }

    private static List<String[]> table(String resource) throws IOException {
        List<String[]> out = new ArrayList<>();
        try (InputStream in = FunctionMap.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("missing recipe file " + resource);
            }
            String[] lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n");
            boolean header = true;
            for (String line : lines) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                if (header) {
                    header = false;
                    continue;
                }
                out.add(line.strip().split("\t"));
            }
        }
        return out;
    }

    /**
     * {@return the exports to add, {@code oracle_<role>} for each role}
     */
    public Map<String, Integer> exports() {
        Map<String, Integer> exports = new LinkedHashMap<>();
        indices.forEach((role, index) -> exports.put("oracle_" + role, index));
        return exports;
    }

    /**
     * Returns the function index of a role.
     *
     * @param role the role
     * @return the function index in the original module
     * @throws IllegalArgumentException if the map has no such role
     */
    public int index(String role) {
        Integer i = indices.get(role);
        if (i == null) {
            throw new IllegalArgumentException("no role " + role + " in the stage map of build " + build);
        }
        return i;
    }

    /**
     * Returns the role of a function index.
     *
     * @param index the function index in the original module
     * @return the role, or {@code null} when the map does not name the function
     */
    public String role(int index) {
        for (Row r : rows) {
            if (r.index() == index) {
                return r.role();
            }
        }
        return null;
    }

    /**
     * Returns the offset of a named field.
     *
     * @param name the field name
     * @return the offset in bytes
     * @throws IllegalArgumentException if the map has no such field
     */
    public int offset(String name) {
        Integer o = offsets.get(name);
        if (o == null) {
            throw new IllegalArgumentException("no offset " + name + " for build " + build);
        }
        return o;
    }
}
