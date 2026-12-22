package io.github.phateio.worldrewild;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Enumerates rare structures by reading chunk NBT ({@code structures.starts})
 * directly from the region files — no running-game state and no manual marking.
 * Builds a persistent registry of {world, type, footprint bbox}. Scans are
 * incremental: only chunks saved since the last scan are decompressed, so after
 * the initial full pass ongoing refreshes are cheap.
 */
final class StructureScanner {

    private static final Pattern REGION = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
    private static final int HEADER_BYTES = 8192;

    /** A registered structure, or the synthetic End central-island entry. */
    static final class Entry {
        final String world;
        final String type;        // e.g. "mansion"
        final int startCx;
        final int startCz;
        int minCx, minCz, maxCx, maxCz;   // chunk footprint (inclusive)
        long lastReset;           // epoch millis of our last reset (0 = never)

        Entry(String world, String type, int startCx, int startCz,
              int minCx, int minCz, int maxCx, int maxCz, long lastReset) {
            this.world = world;
            this.type = type;
            this.startCx = startCx;
            this.startCz = startCz;
            this.minCx = minCx;
            this.minCz = minCz;
            this.maxCx = maxCx;
            this.maxCz = maxCz;
            this.lastReset = lastReset;
        }

        String key() {
            return world + "|" + type + "|" + startCx + "|" + startCz;
        }

        long chunkCount() {
            return (long) (maxCx - minCx + 1) * (maxCz - minCz + 1);
        }
    }

    /** A world to scan: display name + its region directory. */
    record WorldDir(String name, File regionDir) {}

    private final WorldRewild plugin;
    private final File file;
    /**
     * Bumped when the scanner starts recognising starts it used to miss, so a
     * registry written by an older version gets one full rescan: an incremental
     * scan never re-reads the chunks it already passed over. 2 = 26.4 starts
     * without an "id" field.
     */
    private static final int SCAN_FORMAT = 2;

    private final Map<String, Entry> registry = new LinkedHashMap<>();
    private long lastScanEpochSec = 0;
    private volatile boolean scanning = false;

    StructureScanner(WorldRewild plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "structures.tsv");
    }

    boolean isScanning() {
        return scanning;
    }

    synchronized List<Entry> entries() {
        return new ArrayList<>(registry.values());
    }

    /**
     * The first registered structure whose chunk footprint overlaps the given
     * inclusive chunk box in {@code world}, or {@code null} if none. The registry
     * only holds the enabled reset types, so a hit means the box covers chunks
     * structure-reset periodically regenerates. Used by the Residence guard.
     */
    synchronized Entry firstOverlapping(String world, int minCx, int minCz, int maxCx, int maxCz) {
        for (Entry e : registry.values()) {
            if (e.world.equals(world)
                    && minCx <= e.maxCx && e.minCx <= maxCx
                    && minCz <= e.maxCz && e.minCz <= maxCz) {
                return e;
            }
        }
        return null;
    }

    /**
     * Live overlap test read straight from the region files, bypassing the scanned
     * registry: does any structure of {@code types} have a footprint overlapping the
     * inclusive chunk box, per the chunks' <i>current</i> {@code structures.starts}
     * NBT? Reads only the chunks inside the box, so it is bounded by the claim size.
     * Unlike {@link #firstOverlapping} it sees structures in freshly generated chunks
     * no scan has recorded yet — the claim-before-scan case the Residence guard must
     * still refuse. It finds a structure whose <i>start</i> chunk lies in the box
     * (where {@code starts} with the piece bounding boxes is stored); one merely
     * clipped by the box from a start outside it is left to {@link #firstOverlapping}
     * once scanned. Returns the matched type, or {@code null}. Unsynchronized: it
     * touches only the region files, never the shared registry.
     */
    String overlappingTypeLive(File regionDir, Set<String> types, int minCx, int minCz, int maxCx, int maxCz) {
        if (regionDir == null || !regionDir.isDirectory() || types.isEmpty()) {
            return null;
        }
        List<Entry> found = new ArrayList<>();
        for (int rx = minCx >> 5; rx <= (maxCx >> 5); rx++) {
            for (int rz = minCz >> 5; rz <= (maxCz >> 5); rz++) {
                File f = new File(regionDir, "r." + rx + "." + rz + ".mca");
                if (!f.isFile()) {
                    continue;
                }
                found.clear();
                try {
                    scanRegionChunks(f, rx, rz, types, minCx, minCz, maxCx, maxCz, found);
                } catch (Exception e) {
                    continue; // unreadable / torn read — treat as no hit for this region
                }
                for (Entry e : found) {
                    if (minCx <= e.maxCx && e.minCx <= maxCx && minCz <= e.maxCz && e.minCz <= maxCz) {
                        return e.type;
                    }
                }
            }
        }
        return null;
    }

    synchronized int size() {
        return registry.size();
    }

    synchronized boolean neverScanned() {
        return lastScanEpochSec == 0;
    }

    synchronized Map<String, Integer> countsByType() {
        Map<String, Integer> m = new TreeMap<>();
        for (Entry e : registry.values()) {
            m.merge(e.type, 1, Integer::sum);
        }
        return m;
    }

    synchronized void markReset(Entry e, long epochMs) {
        Entry cur = registry.get(e.key());
        if (cur != null) {
            cur.lastReset = epochMs;
            save();
        }
    }

    synchronized void clear() {
        registry.clear();
        lastScanEpochSec = 0;
        save();
    }

    // ------------------------------------------------------------------- scan

    /**
     * Scan the given worlds for structures of {@code types} (short ids, e.g.
     * "mansion"). Incremental unless {@code forceFull}: only chunks saved since
     * the last scan are decompressed. Runs off the main thread; {@code onDone}
     * runs on the main thread when finished.
     */
    void scanAsync(List<WorldDir> worlds, Set<String> types, boolean forceFull, Runnable onDone) {
        if (scanning) {
            return;
        }
        scanning = true;
        final long threshold = forceFull ? 0 : lastScanEpochSec;
        final long nowSec = System.currentTimeMillis() / 1000L;
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            List<Entry> found = new ArrayList<>();
            long[] stats = {0, 0}; // files scanned, chunks decompressed
            try {
                for (WorldDir wd : worlds) {
                    if (wd.regionDir() == null || !wd.regionDir().isDirectory()) {
                        continue;
                    }
                    File[] files = wd.regionDir().listFiles((d, n) -> REGION.matcher(n).matches());
                    if (files == null) {
                        continue;
                    }
                    for (File f : files) {
                        try {
                            scanRegion(wd.name(), f, types, threshold, found, stats);
                        } catch (Throwable t) {
                            plugin.getLogger().warning("Structure scan failed for " + f.getName() + ": " + t);
                        }
                    }
                }
            } catch (Throwable t) {
                plugin.getLogger().warning("Structure scan error: " + t);
            }
            int total;
            synchronized (this) {
                for (Entry e : found) {
                    Entry cur = registry.get(e.key());
                    if (cur != null) {
                        cur.minCx = e.minCx;
                        cur.minCz = e.minCz;
                        cur.maxCx = e.maxCx;
                        cur.maxCz = e.maxCz;
                    } else {
                        registry.put(e.key(), e);
                    }
                }
                registry.values().removeIf(e -> !types.contains(e.type));
                lastScanEpochSec = nowSec;
                save();
                total = registry.size();
            }
            scanning = false;
            plugin.getLogger().info("Structure scan " + (forceFull ? "(full)" : "(incremental)")
                    + ": " + found.size() + " starts seen, registry=" + total
                    + " (region files=" + stats[0] + ", chunks read=" + stats[1] + ").");
            if (onDone != null) {
                plugin.getServer().getScheduler().runTask(plugin, onDone);
            }
        });
    }

    private void scanRegion(String world, File f, Set<String> types, long threshold,
                            List<Entry> out, long[] stats) throws IOException {
        if (f.length() < HEADER_BYTES) {
            return;
        }
        byte[] header = new byte[HEADER_BYTES];
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.readFully(header);
            stats[0]++;
            for (int i = 0; i < 1024; i++) {
                int b = i * 4;
                int off = ((header[b] & 0xFF) << 16) | ((header[b + 1] & 0xFF) << 8) | (header[b + 2] & 0xFF);
                int cnt = header[b + 3] & 0xFF;
                if (off == 0 || cnt == 0) {
                    continue;
                }
                if (threshold > 0) {
                    long ts = readUInt32(header, 4096 + b);
                    if (ts <= threshold) {
                        continue; // unchanged since last scan
                    }
                }
                byte[] data = readChunk(raf, off, cnt);
                if (data == null) {
                    continue;
                }
                stats[1]++;
                extractStarts(world, Nbt.read(data), types, out);
            }
        }
    }

    /**
     * Like {@link #scanRegion} but reads only the chunks of {@code f} that fall within
     * the inclusive chunk box, and without the incremental timestamp filter — for the
     * on-demand live claim check, which needs current data regardless of when a chunk
     * was last saved. {@code rx}/{@code rz} are {@code f}'s region coordinates.
     */
    private static void scanRegionChunks(File f, int rx, int rz, Set<String> types,
                                         int minCx, int minCz, int maxCx, int maxCz,
                                         List<Entry> out) throws IOException {
        if (f.length() < HEADER_BYTES) {
            return;
        }
        int cx0 = Math.max(minCx, rx << 5);
        int cx1 = Math.min(maxCx, (rx << 5) + 31);
        int cz0 = Math.max(minCz, rz << 5);
        int cz1 = Math.min(maxCz, (rz << 5) + 31);
        if (cx0 > cx1 || cz0 > cz1) {
            return;
        }
        byte[] header = new byte[HEADER_BYTES];
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.readFully(header);
            for (int cz = cz0; cz <= cz1; cz++) {
                for (int cx = cx0; cx <= cx1; cx++) {
                    int b = ((cx & 31) + (cz & 31) * 32) * 4;
                    int off = ((header[b] & 0xFF) << 16) | ((header[b + 1] & 0xFF) << 8) | (header[b + 2] & 0xFF);
                    int cnt = header[b + 3] & 0xFF;
                    if (off == 0 || cnt == 0) {
                        continue;
                    }
                    byte[] data = readChunk(raf, off, cnt);
                    if (data == null) {
                        continue;
                    }
                    extractStarts("", Nbt.read(data), types, out);
                }
            }
        }
    }

    static byte[] readChunk(RandomAccessFile raf, int offSectors, int sectorCount) throws IOException {
        raf.seek((long) offSectors * 4096L);
        int len = raf.readInt();
        if (len <= 1 || len > sectorCount * 4096) {
            return null;
        }
        int comp = raf.readUnsignedByte();
        if ((comp & 0x80) != 0) {
            return null; // external .mcc payload — skip (rare, only huge chunks)
        }
        byte[] payload = new byte[len - 1];
        raf.readFully(payload);
        try {
            return switch (comp) {
                case 1 -> new GZIPInputStream(new ByteArrayInputStream(payload)).readAllBytes();
                case 2 -> new InflaterInputStream(new ByteArrayInputStream(payload)).readAllBytes();
                case 3 -> payload;
                default -> null; // e.g. 4 = LZ4, not used by this server
            };
        } catch (IOException e) {
            return null; // torn read (server saving concurrently) — skip
        }
    }

    @SuppressWarnings("unchecked")
    private static void extractStarts(String world, Map<String, Object> root, Set<String> types, List<Entry> out) {
        Object structs = root.get("structures");
        if (!(structs instanceof Map)) {
            return;
        }
        Object starts = ((Map<String, Object>) structs).get("starts");
        if (!(starts instanceof Map)) {
            return;
        }
        for (Map.Entry<String, Object> kv : ((Map<String, Object>) starts).entrySet()) {
            if (!(kv.getValue() instanceof Map)) {
                continue;
            }
            Map<String, Object> start = (Map<String, Object>) kv.getValue();
            // Up to 26.3 every start carries its own "id" ("INVALID" for an empty
            // one); 26.4 dropped that field, writes only real starts and keys each
            // by its structure id.
            String id = start.get("id") instanceof String s ? s : kv.getKey();
            String shortId = id.substring(id.indexOf(':') + 1);
            if (!types.contains(shortId)) {
                continue;
            }
            // Footprint = union of the pieces' bounding boxes (block coords).
            int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
            if (start.get("Children") instanceof List<?> children) {
                for (Object co : children) {
                    if (co instanceof Map && ((Map<String, Object>) co).get("BB") instanceof int[] bb && bb.length == 6) {
                        minX = Math.min(minX, bb[0]);
                        minZ = Math.min(minZ, bb[2]);
                        maxX = Math.max(maxX, bb[3]);
                        maxZ = Math.max(maxZ, bb[5]);
                    }
                }
            }
            int startCx = num(start.get("ChunkX"));
            int startCz = num(start.get("ChunkZ"));
            int minCx, minCz, maxCx, maxCz;
            if (maxX == Integer.MIN_VALUE) {
                minCx = maxCx = startCx; // no piece BB found; fall back to the start chunk
                minCz = maxCz = startCz;
            } else {
                minCx = minX >> 4;
                minCz = minZ >> 4;
                maxCx = maxX >> 4;
                maxCz = maxZ >> 4;
            }
            out.add(new Entry(world, shortId, startCx, startCz, minCx, minCz, maxCx, maxCz, 0));
        }
    }

    private static int num(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static long readUInt32(byte[] a, int off) {
        return ((a[off] & 0xFFL) << 24) | ((a[off + 1] & 0xFFL) << 16)
                | ((a[off + 2] & 0xFFL) << 8) | (a[off + 3] & 0xFFL);
    }

    // ------------------------------------------------------------ persistence

    synchronized void load() {
        registry.clear();
        if (!file.exists()) {
            return;
        }
        int format = 1;
        try (BufferedReader br = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("#scanFormat=")) {
                    try {
                        format = Integer.parseInt(line.substring(12).trim());
                    } catch (NumberFormatException ignored) {
                        // treat as outdated
                    }
                    continue;
                }
                if (line.startsWith("#lastScan=")) {
                    try {
                        lastScanEpochSec = Long.parseLong(line.substring(10).trim());
                    } catch (NumberFormatException ignored) {
                        // keep default
                    }
                    continue;
                }
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] p = line.split("\t");
                if (p.length < 9) {
                    continue; // (a trailing 10th column from older files is simply ignored)
                }
                Entry e = new Entry(p[0], p[1], Integer.parseInt(p[2]), Integer.parseInt(p[3]),
                        Integer.parseInt(p[4]), Integer.parseInt(p[5]), Integer.parseInt(p[6]),
                        Integer.parseInt(p[7]), Long.parseLong(p[8]));
                registry.put(e.key(), e);
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Failed to load structures.tsv: " + e);
        }
        if (format < SCAN_FORMAT && lastScanEpochSec != 0) {
            lastScanEpochSec = 0; // neverScanned() -> the next scan is a full one
            plugin.getLogger().info("structures.tsv predates scan format " + SCAN_FORMAT
                    + "; the next structure scan will be a full rescan (registry kept).");
        }
    }

    private void save() {
        try (PrintWriter pw = new PrintWriter(new FileWriter(file))) {
            pw.println("#scanFormat=" + SCAN_FORMAT);
            pw.println("#lastScan=" + lastScanEpochSec);
            for (Entry e : registry.values()) {
                pw.println(String.join("\t", e.world, e.type,
                        Integer.toString(e.startCx), Integer.toString(e.startCz),
                        Integer.toString(e.minCx), Integer.toString(e.minCz),
                        Integer.toString(e.maxCx), Integer.toString(e.maxCz),
                        Long.toString(e.lastReset)));
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Failed to save structures.tsv: " + e);
        }
    }
}
