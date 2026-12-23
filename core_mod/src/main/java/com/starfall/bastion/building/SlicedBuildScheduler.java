package com.starfall.bastion.building;

import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Main-thread sliced block placement scheduler enforcing strict < 3ms/tick frame budget.
 */
public final class SlicedBuildScheduler {
    public enum JobCategory {
        DAWN_RESTORE,
        HQ_BUILD,
        SLOT_UPGRADE,
        STREAM_BUILD
    }

    public static final class BuildJob {
        public final String jobId;
        public final JobCategory category;
        public final String structureId;
        public final List<ChunkSectionBatchWriter.BlockEdit> edits;
        public final Runnable onComplete;
        public int cursor = 0;

        public BuildJob(
                String jobId,
                JobCategory category,
                String structureId,
                List<ChunkSectionBatchWriter.BlockEdit> edits,
                Runnable onComplete
        ) {
            this.jobId = jobId;
            this.category = category;
            this.structureId = structureId;
            this.edits = edits;
            this.onComplete = onComplete;
        }
    }

    private final Deque<BuildJob> highPriority = new ArrayDeque<>();
    private final Deque<BuildJob> normalQueue = new ArrayDeque<>();

    private double lastTickMs = 0.0;
    private double maxTickMs = 0.0;
    private double p95TickMs = 0.0;
    private final double[] recentSamples = new double[120];
    private int sampleIdx = 0;
    private int sampleCount = 0;
    private long totalBlocksWritten = 0L;
    private long totalBuildTicks = 0L;
    private int schedulerTickCounter = 0;

    public void clear() {
        highPriority.clear();
        normalQueue.clear();
        lastTickMs = 0.0;
        maxTickMs = 0.0;
        p95TickMs = 0.0;
        sampleIdx = 0;
        sampleCount = 0;
        totalBlocksWritten = 0L;
        totalBuildTicks = 0L;
        schedulerTickCounter = 0;
    }

    public void enqueue(BuildJob job) {
        if (job == null || job.edits == null || job.edits.isEmpty()) {
            if (job != null && job.onComplete != null) {
                job.onComplete.run();
            }
            return;
        }
        if (job.category == JobCategory.DAWN_RESTORE) {
            highPriority.addLast(job);
        } else {
            normalQueue.addLast(job);
        }
    }

    public boolean isQueuedOrActive(String structureId) {
        if (structureId == null) return false;
        for (BuildJob j : highPriority) {
            if (structureId.equals(j.structureId)) return true;
        }
        for (BuildJob j : normalQueue) {
            if (structureId.equals(j.structureId)) return true;
        }
        return false;
    }

    public int cancelCategoryForStructure(JobCategory cat, String structureId) {
        if (cat == null || structureId == null) return 0;
        int removed = 0;
        java.util.Iterator<BuildJob> hi = highPriority.iterator();
        while (hi.hasNext()) {
            BuildJob j = hi.next();
            if (j.category == cat && structureId.equals(j.structureId)) {
                hi.remove();
                removed++;
            }
        }
        java.util.Iterator<BuildJob> ni = normalQueue.iterator();
        while (ni.hasNext()) {
            BuildJob j = ni.next();
            if (j.category == cat && structureId.equals(j.structureId)) {
                ni.remove();
                removed++;
            }
        }
        return removed;
    }

    public boolean isEmpty() {
        return highPriority.isEmpty() && normalQueue.isEmpty();
    }

    public int pendingJobCount() {
        return highPriority.size() + normalQueue.size();
    }

    public boolean hasCategory(JobCategory cat) {
        for (BuildJob j : highPriority) {
            if (j.category == cat) return true;
        }
        for (BuildJob j : normalQueue) {
            if (j.category == cat) return true;
        }
        return false;
    }

    public void tick(ServerLevel level, CampaignSavedData data, BuildingConfig cfg) {
        if (highPriority.isEmpty() && normalQueue.isEmpty()) {
            lastTickMs = 0.0;
            return;
        }

        long startNs = System.nanoTime();
        long budgetNs = (long) (Math.min(1.8, Math.max(0.4, cfg.maxMillisPerTick())) * 1_000_000.0);
        long deadlineNs = startNs + budgetNs;
        int remainingBlocks = Math.max(64, Math.min(600, cfg.maxBlocksPerTick()));
        int writtenThisTick = 0;
        schedulerTickCounter++;

        while (remainingBlocks > 0 && System.nanoTime() < deadlineNs) {
            BuildJob job = pickReadyJob(level, data, (schedulerTickCounter & 7) == 0);
            if (job == null) break;

            if ((schedulerTickCounter & 3) == 0 && System.nanoTime() < deadlineNs) {
                prefetchUpcomingChunks(level, job, 4);
            }
            int wrote = ChunkSectionBatchWriter.applyBatch(level, job.edits, job.cursor, remainingBlocks, deadlineNs, cfg);
            job.cursor += wrote;
            remainingBlocks -= wrote;
            writtenThisTick += wrote;

            if (job.category == JobCategory.HQ_BUILD && data.getStructureRegistry().getHqState() != null && wrote > 0) {
                var hqs = data.getStructureRegistry().getHqState();
                int nextPlaced = Math.min(hqs.totalHqBlocks(), hqs.placedHqBlocks() + wrote);
                data.getStructureRegistry().setHqState(hqs.withProgress(nextPlaced, hqs.totalHqBlocks(), hqs.hqBuildComplete()));
            }

            if (job.cursor >= job.edits.size()) {
                if (!highPriority.isEmpty() && highPriority.peekFirst() == job) {
                    highPriority.pollFirst();
                } else {
                    normalQueue.remove(job);
                }
                if (job.onComplete != null) {
                    job.onComplete.run();
                }
                if (System.nanoTime() >= deadlineNs) {
                    break;
                }
            } else {
                // Either frame budget exhausted or waiting for async chunk generation on worker pool
                break;
            }
        }

        if (writtenThisTick > 0) {
            totalBlocksWritten += writtenThisTick;
            totalBuildTicks++;
            double ms = (System.nanoTime() - startNs) / 1_000_000.0;
            lastTickMs = ms;
            maxTickMs = Math.max(maxTickMs, ms);
            recentSamples[sampleIdx] = ms;
            sampleIdx = (sampleIdx + 1) % recentSamples.length;
            sampleCount = Math.min(recentSamples.length, sampleCount + 1);
            p95TickMs = computeP95();
            data.setDirty();
        }
    }

    /**
     * Drains all pending jobs immediately in bounded chunks (used only by admin /starfall struct materialize
     * or test harness when synchronous completion is explicitly requested).
     */
    public int drainAllImmediate(ServerLevel level, CampaignSavedData data, BuildingConfig cfg) {
        return drainMatchingImmediate(level, data, cfg, job -> true);
    }

    public int drainMatchingImmediate(
            ServerLevel level,
            CampaignSavedData data,
            BuildingConfig cfg,
            java.util.function.Predicate<BuildJob> filter
    ) {
        int total = 0;
        List<BuildJob> keepHigh = new ArrayList<>();
        while (!highPriority.isEmpty()) {
            BuildJob job = highPriority.pollFirst();
            if (job == null) continue;
            if (!filter.test(job)) {
                keepHigh.add(job);
                continue;
            }
            int wrote = ChunkSectionBatchWriter.applyBatch(level, job.edits, job.cursor, job.edits.size() - job.cursor, Long.MAX_VALUE, cfg);
            job.cursor += wrote;
            total += wrote;
            if (job.onComplete != null) job.onComplete.run();
        }
        highPriority.addAll(keepHigh);

        List<BuildJob> keepNormal = new ArrayList<>();
        while (!normalQueue.isEmpty()) {
            BuildJob job = normalQueue.pollFirst();
            if (job == null) continue;
            if (!filter.test(job)) {
                keepNormal.add(job);
                continue;
            }
            int wrote = ChunkSectionBatchWriter.applyBatch(level, job.edits, job.cursor, job.edits.size() - job.cursor, Long.MAX_VALUE, cfg);
            job.cursor += wrote;
            total += wrote;
            if (job.onComplete != null) job.onComplete.run();
        }
        normalQueue.addAll(keepNormal);
        data.setDirty();
        return total;
    }

    private BuildJob pickReadyJob(ServerLevel level, CampaignSavedData data, boolean allowPrefetchSkipped) {
        if (!highPriority.isEmpty()) {
            return highPriority.peekFirst();
        }
        if (normalQueue.isEmpty()) {
            return null;
        }
        // Rule A: HQ_BUILD jobs have strict write-order dependencies (hq_perimeter clears pads to air
        // before slot/gate/bastion templates stamp over them, and hq_finalize_marker must run last).
        // Always return the first HQ_BUILD job in strict FIFO order even if its cursor chunk is unloaded.
        for (BuildJob j : normalQueue) {
            if (j != null && j.category == JobCategory.HQ_BUILD) {
                return j;
            }
        }
        // Rule B: SLOT_UPGRADE jobs also execute strictly FIFO ahead of background streaming.
        for (BuildJob j : normalQueue) {
            if (j != null && j.category == JobCategory.SLOT_UPGRADE) {
                return j;
            }
        }
        // Rule C: Only STREAM_BUILD jobs remain; prefer loaded-chunk outposts > citadel/POI > roads by proximity.
        List<net.minecraft.server.level.ServerPlayer> players = level.players();
        StructureRegistry reg = data != null ? data.getStructureRegistry() : null;
        BuildJob best = null;
        int bestPriority = -1;
        double bestDistSq = Double.MAX_VALUE;
        int prefetchedSkipped = 0;

        for (BuildJob j : normalQueue) {
            if (j == null || j.edits == null || j.cursor >= j.edits.size()) {
                return j;
            }
            ChunkSectionBatchWriter.BlockEdit ed = j.edits.get(j.cursor);
            int cx = ed.x() >> 4;
            int cz = ed.z() >> 4;
            if (level.getChunkSource().getChunkNow(cx, cz) == null) {
                if (allowPrefetchSkipped && prefetchedSkipped < 2) {
                    prefetchUpcomingChunks(level, j, 2);
                    prefetchedSkipped++;
                }
                continue;
            }
            int priority = 0;
            if (reg != null && j.structureId != null && !j.structureId.isEmpty()) {
                StructureRegistry.StructureEntry se = reg.get(j.structureId);
                if (se != null) {
                    if (se.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                            || se.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY) {
                        priority = 2;
                    } else if (se.kind() == StructureRegistry.StructureKind.CITADEL_SHELL
                            || se.kind() == StructureRegistry.StructureKind.POI) {
                        priority = 1;
                    }
                }
            }
            double distSq = Double.MAX_VALUE;
            if (!players.isEmpty()) {
                for (net.minecraft.server.level.ServerPlayer sp : players) {
                    if (!sp.isAlive() || sp.level() != level) continue;
                    double dx = sp.getX() - ed.x();
                    double dz = sp.getZ() - ed.z();
                    double d2 = dx * dx + dz * dz;
                    if (d2 < distSq) distSq = d2;
                }
            } else {
                distSq = 0.0;
            }
            if (best == null || priority > bestPriority || (priority == bestPriority && distSq < bestDistSq)) {
                best = j;
                bestPriority = priority;
                bestDistSq = distSq;
            }
        }
        return best != null ? best : normalQueue.peekFirst();
    }

    private static void prefetchUpcomingChunks(ServerLevel level, BuildJob job, int maxDistinctChunks) {
        if (job == null || job.edits == null || job.cursor >= job.edits.size()) return;
        Set<Long> seen = new HashSet<>();
        int scanEnd = Math.min(job.edits.size(), job.cursor + 8192);
        for (int i = job.cursor; i < scanEnd; i += 8) {
            ChunkSectionBatchWriter.BlockEdit ed = job.edits.get(i);
            int cx = ed.x() >> 4;
            int cz = ed.z() >> 4;
            long ck = (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
            if (seen.add(ck)) {
                if (level.getChunkSource().getChunkNow(cx, cz) == null) {
                    ChunkPos cp = new ChunkPos(cx, cz);
                    level.getChunkSource().addRegionTicket(ChunkSectionBatchWriter.BUILD_TICKET, cp, 2, cp);
                }
                if (seen.size() >= maxDistinctChunks) break;
            }
        }
    }

    private double computeP95() {
        if (sampleCount == 0) return 0.0;
        double[] copy = new double[sampleCount];
        System.arraycopy(recentSamples, 0, copy, 0, sampleCount);
        java.util.Arrays.sort(copy);
        int idx = Math.min(sampleCount - 1, (int) Math.floor(sampleCount * 0.95));
        return copy[idx];
    }

    public double lastTickMs() {
        return lastTickMs;
    }

    public double maxTickMs() {
        return maxTickMs;
    }

    public double p95TickMs() {
        return p95TickMs;
    }

    public long totalBlocksWritten() {
        return totalBlocksWritten;
    }

    public long totalBuildTicks() {
        return totalBuildTicks;
    }
}
