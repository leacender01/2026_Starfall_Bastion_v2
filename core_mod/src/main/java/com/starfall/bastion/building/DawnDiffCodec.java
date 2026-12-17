package com.starfall.bastion.building;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Pure-Java GZIP sparse block-diff + dawn structure state codec for core_zero DawnRestoreHook.
 * Stores per-day binary files under <worldDir>/data/starfall_dawn/day_<N>.bin with keepDays pruning.
 */
public final class DawnDiffCodec {
    public record BlockDiffEntry(int x, int y, int z, String blockStateSpec) {}

    public record SlotDawnState(
            String id,
            String blueprintId,
            int tier,
            int originX,
            int originY,
            int originZ,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            int totalBlocks,
            boolean materialized
    ) {}

    public record PendingRestoreRecord(
            int dayNumber,
            List<String> dirtyStructureIds,
            List<int[]> changedPadsXZ,
            List<int[]> removedBoxes,
            List<BlockDiffEntry> postDawnOriginals
    ) {}

    public record DawnStructureDiffFile(
            int dayNumber,
            List<SlotDawnState> structureStates,
            List<BlockDiffEntry> sparseDiffs
    ) {}

    private static final int MAGIC = 0x53464432; // "SFD2"
    private static final int PENDING_MAGIC = 0x53465031; // "SFP1"

    private DawnDiffCodec() {}

    public static byte[] encode(DawnStructureDiffFile file) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos);
             DataOutputStream dos = new DataOutputStream(gz)) {
            dos.writeInt(MAGIC);
            dos.writeInt(file.dayNumber());

            List<SlotDawnState> states = file.structureStates();
            dos.writeInt(states.size());
            for (SlotDawnState st : states) {
                dos.writeUTF(st.id());
                dos.writeUTF(st.blueprintId());
                dos.writeInt(st.tier());
                dos.writeInt(st.originX());
                dos.writeInt(st.originY());
                dos.writeInt(st.originZ());
                dos.writeInt(st.minX());
                dos.writeInt(st.minY());
                dos.writeInt(st.minZ());
                dos.writeInt(st.maxX());
                dos.writeInt(st.maxY());
                dos.writeInt(st.maxZ());
                dos.writeInt(st.totalBlocks());
                dos.writeBoolean(st.materialized());
            }

            // Palette-indexed sparse diffs for compact disk footprint
            Map<String, Integer> paletteIdx = new LinkedHashMap<>();
            List<String> palette = new ArrayList<>();
            List<BlockDiffEntry> diffs = file.sparseDiffs();
            for (BlockDiffEntry d : diffs) {
                if (!paletteIdx.containsKey(d.blockStateSpec())) {
                    paletteIdx.put(d.blockStateSpec(), palette.size());
                    palette.add(d.blockStateSpec());
                }
            }
            dos.writeInt(palette.size());
            for (String p : palette) {
                dos.writeUTF(p);
            }
            dos.writeInt(diffs.size());
            for (BlockDiffEntry d : diffs) {
                dos.writeInt(d.x());
                dos.writeInt(d.y());
                dos.writeInt(d.z());
                dos.writeInt(paletteIdx.get(d.blockStateSpec()));
            }
            dos.flush();
        }
        return baos.toByteArray();
    }

    public static DawnStructureDiffFile decode(byte[] raw) throws IOException {
        try (ByteArrayInputStream bais = new ByteArrayInputStream(raw);
             GZIPInputStream gz = new GZIPInputStream(bais);
             DataInputStream dis = new DataInputStream(gz)) {
            int magic = dis.readInt();
            if (magic != MAGIC) {
                throw new IOException("Invalid dawn diff magic: 0x" + Integer.toHexString(magic));
            }
            int day = dis.readInt();
            int stateCount = dis.readInt();
            List<SlotDawnState> states = new ArrayList<>(stateCount);
            for (int i = 0; i < stateCount; i++) {
                states.add(new SlotDawnState(
                        dis.readUTF(),
                        dis.readUTF(),
                        dis.readInt(),
                        dis.readInt(),
                        dis.readInt(),
                        dis.readInt(),
                        dis.readInt(),
                        dis.readInt(),
                        dis.readInt(),
                        dis.readInt(),
                        dis.readInt(),
                        dis.readInt(),
                        dis.readInt(),
                        dis.readBoolean()
                ));
            }
            int palSize = dis.readInt();
            List<String> palette = new ArrayList<>(palSize);
            for (int i = 0; i < palSize; i++) {
                palette.add(dis.readUTF());
            }
            int diffCount = dis.readInt();
            List<BlockDiffEntry> diffs = new ArrayList<>(diffCount);
            for (int i = 0; i < diffCount; i++) {
                int x = dis.readInt();
                int y = dis.readInt();
                int z = dis.readInt();
                int pIdx = dis.readInt();
                String spec = (pIdx >= 0 && pIdx < palette.size()) ? palette.get(pIdx) : "minecraft:air";
                diffs.add(new BlockDiffEntry(x, y, z, spec));
            }
            return new DawnStructureDiffFile(day, Collections.unmodifiableList(states), Collections.unmodifiableList(diffs));
        }
    }

    public static Path resolveDayFile(Path dawnDir, int dayNumber) {
        return dawnDir.resolve("day_" + dayNumber + ".bin");
    }

    public static void writeDayFileAndPrune(Path dawnDir, DawnStructureDiffFile file, int keepDays) throws IOException {
        Files.createDirectories(dawnDir);
        Path target = resolveDayFile(dawnDir, file.dayNumber());
        Files.write(target, encode(file));
        pruneOldDays(dawnDir, file.dayNumber(), keepDays);
    }

    public static DawnStructureDiffFile readDayFile(Path dawnDir, int dayNumber) throws IOException {
        Path target = resolveDayFile(dawnDir, dayNumber);
        if (!Files.exists(target)) return null;
        return decode(Files.readAllBytes(target));
    }

    public static int pruneOldDays(Path dawnDir, int latestDay, int keepDays) throws IOException {
        if (!Files.isDirectory(dawnDir)) return 0;
        int minKeepDay = Math.max(1, latestDay - Math.max(1, keepDays) + 1);
        int deleted = 0;
        try (var stream = Files.list(dawnDir)) {
            for (Path p : stream.toList()) {
                String fn = p.getFileName().toString();
                if (!fn.startsWith("day_") || !fn.endsWith(".bin")) continue;
                try {
                    int day = Integer.parseInt(fn.substring(4, fn.length() - 4));
                    if (day < minKeepDay) {
                        Files.deleteIfExists(p);
                        deleted++;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return deleted;
    }

    public static Path resolvePendingFile(Path dawnDir) {
        return dawnDir.resolve("pending_restore.bin");
    }

    public static void writePendingRestore(Path dawnDir, PendingRestoreRecord rec) throws IOException {
        Files.createDirectories(dawnDir);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos);
             DataOutputStream dos = new DataOutputStream(gz)) {
            dos.writeInt(PENDING_MAGIC);
            dos.writeInt(rec.dayNumber());
            dos.writeInt(rec.dirtyStructureIds().size());
            for (String s : rec.dirtyStructureIds()) dos.writeUTF(s);
            dos.writeInt(rec.changedPadsXZ().size());
            for (int[] p : rec.changedPadsXZ()) {
                dos.writeInt(p[0]); dos.writeInt(p[1]); dos.writeInt(p[2]); dos.writeInt(p[3]);
            }
            dos.writeInt(rec.removedBoxes().size());
            for (int[] b : rec.removedBoxes()) {
                for (int k = 0; k < 6; k++) dos.writeInt(b[k]);
            }
            dos.writeInt(rec.postDawnOriginals().size());
            for (BlockDiffEntry d : rec.postDawnOriginals()) {
                dos.writeInt(d.x()); dos.writeInt(d.y()); dos.writeInt(d.z()); dos.writeUTF(d.blockStateSpec());
            }
            dos.flush();
        }
        Files.write(resolvePendingFile(dawnDir), baos.toByteArray());
    }

    public static PendingRestoreRecord readPendingRestore(Path dawnDir) throws IOException {
        Path p = resolvePendingFile(dawnDir);
        if (!Files.exists(p)) return null;
        try (ByteArrayInputStream bais = new ByteArrayInputStream(Files.readAllBytes(p));
             GZIPInputStream gz = new GZIPInputStream(bais);
             DataInputStream dis = new DataInputStream(gz)) {
            int magic = dis.readInt();
            if (magic != PENDING_MAGIC) throw new IOException("Invalid pending magic");
            int day = dis.readInt();
            int sc = dis.readInt();
            List<String> ids = new ArrayList<>(sc);
            for (int i = 0; i < sc; i++) ids.add(dis.readUTF());
            int pc = dis.readInt();
            List<int[]> pads = new ArrayList<>(pc);
            for (int i = 0; i < pc; i++) pads.add(new int[]{dis.readInt(), dis.readInt(), dis.readInt(), dis.readInt()});
            int rc = dis.readInt();
            List<int[]> boxes = new ArrayList<>(rc);
            for (int i = 0; i < rc; i++) boxes.add(new int[]{dis.readInt(), dis.readInt(), dis.readInt(), dis.readInt(), dis.readInt(), dis.readInt()});
            int oc = dis.readInt();
            List<BlockDiffEntry> origs = new ArrayList<>(oc);
            for (int i = 0; i < oc; i++) origs.add(new BlockDiffEntry(dis.readInt(), dis.readInt(), dis.readInt(), dis.readUTF()));
            return new PendingRestoreRecord(day, List.copyOf(ids), List.copyOf(pads), List.copyOf(boxes), List.copyOf(origs));
        }
    }

    public static void deletePendingRestore(Path dawnDir) throws IOException {
        Files.deleteIfExists(resolvePendingFile(dawnDir));
    }
}
