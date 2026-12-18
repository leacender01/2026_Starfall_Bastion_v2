package com.starfall.bastion.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.BuildingConfig;
import com.starfall.bastion.building.ChunkSectionBatchWriter;
import com.starfall.bastion.building.NbtBlueprintCache;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.construction.ConstructionConfig;
import com.starfall.bastion.construction.ConstructionLedgerLogic;
import com.starfall.bastion.construction.FrontlineCorridorLogic;
import com.starfall.bastion.construction.SapperProtectionRules;
import com.starfall.bastion.construction.TrenchGeometryLogic;
import com.starfall.bastion.network.S2CDamagedGhostsPayload;
import com.starfall.bastion.network.S2CHammerStatePayload;
import com.starfall.bastion.network.S2CShovelStatePayload;
import com.starfall.bastion.registry.StarfallRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.joml.Matrix4f;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Native 3D full-block translucent hologram preview renderer + live tactical construction HUD:
 * - Renders actual translucent BlockState models (cyan/emerald=valid, red=blocked, amber=in-progress/ghost)
 * - Supports LINE_WALL, MINE_SPUR (solid 3w/5w roads & tactical bridge), all 4 Heavy Sapper Crates,
 *   and synced nearby PROGRESSIVE_SITE / DamagedGhost voxels
 * - Draws a crisp top-right tactical HUD (below Difficulty badge) with dimensions, block count, estimated resource cost & validity
 */
public final class ConstructionHologramRenderer {
    private static final int MAX_PREVIEW_BLOCKS_PER_FRAME = 256;
    private static final int MAX_SYNCED_GHOST_CUBES_PER_FRAME = 256;
    private static final int MAX_SYNCED_GHOST_LINES_PER_FRAME = 48;
    private static final double GHOST_CULL_DIST_SQ = 40.0 * 40.0;

    private record PreviewBlock(int x, int y, int z, BlockState state, float yOffset) {}

    private record PreviewCacheKey(
            long bucketTick,
            String itemId,
            String modeId,
            String wallStyleId,
            String roadStyleId,
            int heightMode,
            int airDistance,
            boolean hasStart, int sx, int sy, int sz,
            boolean hasEnd, int ex, int ey, int ez,
            long targetPacked,
            int yawBucket,
            boolean insideCorridor
    ) {}

    private static PreviewCacheKey lastPreviewKey = null;
    private static PreviewSummary lastPreviewSummary = null;

    private record PreviewSummary(
            List<PreviewBlock> blocks,
            BlockPos startPos,
            BlockPos endPos,
            int dimX,
            int dimY,
            int dimZ,
            int plannedCount,
            long creditsCost,
            int alloyCost,
            boolean valid,
            String invalidReason
    ) {}

    private static final class TranslucentTintConsumer implements VertexConsumer {
        private final VertexConsumer delegate;
        private final int tintR;
        private final int tintG;
        private final int tintB;
        private final int tintA;

        TranslucentTintConsumer(VertexConsumer delegate, int tintR, int tintG, int tintB, int tintA) {
            this.delegate = delegate;
            this.tintR = tintR;
            this.tintG = tintG;
            this.tintB = tintB;
            this.tintA = tintA;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            return delegate.addVertex(x, y, z);
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            return delegate.setColor((r * tintR) / 255, (g * tintG) / 255, (b * tintB) / 255, Math.min(a, tintA));
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            return delegate.setUv(u, v);
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return delegate.setUv1(u, v);
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return delegate.setUv2(u, v);
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return delegate.setNormal(x, y, z);
        }

        @Override
        public void addVertex(
                float x, float y, float z, int color, float u, float v,
                int packedOverlay, int packedLight, float nx, float ny, float nz
        ) {
            int a = Math.min((color >>> 24) & 0xFF, tintA);
            int r = (((color >>> 16) & 0xFF) * tintR) / 255;
            int g = (((color >>> 8) & 0xFF) * tintG) / 255;
            int b = ((color & 0xFF) * tintB) / 255;
            int tinted = (a << 24) | (r << 16) | (g << 8) | b;
            delegate.addVertex(x, y, z, tinted, u, v, packedOverlay, packedLight, nx, ny, nz);
        }

        @Override
        public void putBulkData(
                PoseStack.Pose pose, BakedQuad quad,
                float r, float g, float b, float a, int packedLight, int packedOverlay
        ) {
            delegate.putBulkData(
                    pose, quad,
                    r * (tintR / 255.0f), g * (tintG / 255.0f), b * (tintB / 255.0f),
                    Math.min(a, tintA / 255.0f), packedLight, packedOverlay
            );
        }

        @Override
        public void putBulkData(
                PoseStack.Pose pose, BakedQuad quad,
                float[] brightness, float r, float g, float b, float a,
                int[] combinedLights, int combinedOverlay, boolean readExistingColor
        ) {
            delegate.putBulkData(
                    pose, quad, brightness,
                    r * (tintR / 255.0f), g * (tintG / 255.0f), b * (tintB / 255.0f),
                    Math.min(a, tintA / 255.0f), combinedLights, combinedOverlay, readExistingColor
            );
        }
    }

    private ConstructionHologramRenderer() {}

    public static void init() {
        NeoForge.EVENT_BUS.addListener(ConstructionHologramRenderer::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(ConstructionHologramRenderer::onRenderGui);
    }

    private static void ensureClientCacheReady() {
        if (NbtBlueprintCache.isEmpty()) {
            try {
                Path cfgDir = FMLPaths.CONFIGDIR.get().resolve("starfall");
                if (Files.isDirectory(cfgDir)) {
                    NbtBlueprintCache.reload(cfgDir);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;

        ItemStack held = mc.player.getMainHandItem();
        boolean holdingHammer = !held.isEmpty() && held.is(StarfallRegistry.REPAIR_HAMMER.get());
        boolean holdingShovel = !held.isEmpty() && held.is(StarfallRegistry.SAPPER_SHOVEL.get());
        ConstructionConfig cCfg = StarfallConfig.get().construction();
        ResourceLocation itemKey = !held.isEmpty() ? BuiltInRegistries.ITEM.getKey(held.getItem()) : null;
        ConstructionConfig.HeavyCrateConfig crate = (itemKey != null && StarfallRegistry.MOD_ID.equals(itemKey.getNamespace()))
                ? cCfg.findCrate(itemKey.getPath())
                : null;
        List<StarfallConstructionClientState.ResolvedGhostVoxel> syncedVoxels = StarfallConstructionClientState.getResolvedGhosts();
        boolean hasSyncedGhosts = syncedVoxels != null && !syncedVoxels.isEmpty();
        if (!holdingHammer && !holdingShovel && crate == null && !hasSyncedGhosts) return;

        ensureClientCacheReady();
        PoseStack pose = event.getPoseStack();
        Vec3 cam = event.getCamera().getPosition();
        Vec3 lookVec = mc.player.getLookAngle();
        boolean firstPerson = mc.options.getCameraType().isFirstPerson();
        MultiBufferSource.BufferSource bufSrc = mc.renderBuffers().bufferSource();
        S2CHammerStatePayload state = StarfallConstructionClientState.getHammerState();

        if (holdingShovel) {
            renderShovelLevelOverlay(mc, pose, cam, bufSrc, state, cCfg);
            if (hasSyncedGhosts) {
                renderSyncedGhostsOnly(pose, cam, lookVec, firstPerson, bufSrc, syncedVoxels);
            }
            return;
        }
        if (!holdingHammer && crate == null) {
            renderSyncedGhostsOnly(pose, cam, lookVec, firstPerson, bufSrc, syncedVoxels);
            return;
        }

        PreviewSummary preview = getCachedPreviewSummary(mc, holdingHammer, crate, state, cCfg);
        boolean isRoadPreview = holdingHammer && "mine_spur".equals(state.modeId());

        pose.pushPose();
        pose.translate(-cam.x, -cam.y, -cam.z);

        // Pass 1: Translucent full-block previews for active drag/crate preview ONLY
        if (preview != null && !preview.blocks().isEmpty()) {
            int tr = preview.valid() ? 95 : 255;
            int tg = preview.valid() ? 245 : 75;
            int tb = preview.valid() ? 200 : 75;
            VertexConsumer tc = new TranslucentTintConsumer(bufSrc.getBuffer(RenderType.translucent()), tr, tg, tb, isRoadPreview ? 165 : 135);
            MultiBufferSource ghostSrc = rt -> tc;
            int rendered = 0;
            for (PreviewBlock pb : preview.blocks()) {
                if (rendered >= MAX_PREVIEW_BLOCKS_PER_FRAME) break;
                if (pb.state() == null || pb.state().isAir() || pb.state().getRenderShape() == RenderShape.INVISIBLE) continue;
                if (pb.yOffset() > 0.0f) {
                    renderElevatedGhostBlock(mc, pose, pb.state(), pb.x() - 0.003, pb.y() + pb.yOffset(), pb.z() - 0.003, 1.006f, ghostSrc);
                } else {
                    renderSingleGhostBlock(mc, pose, pb.state(), pb.x(), pb.y(), pb.z(), ghostSrc);
                }
                rendered++;
            }
            bufSrc.endBatch(RenderType.translucent());
        }

        // Fast Pass 1B: Lightweight exposed-face debug quads for synced PROGRESSIVE_SITE & damaged ghosts (zero translucent sorting lag)
        if (hasSyncedGhosts) {
            renderSyncedGhostQuadsPass(pose, cam, lookVec, firstPerson, bufSrc, syncedVoxels);
            bufSrc.endBatch(RenderType.debugQuads());
        }

        // Pass 2: Highlight anchor wireframes & road outlines & unfinished yellow outlines & 180m boundary markers
        VertexConsumer lines = bufSrc.getBuffer(RenderType.lines());
        if (hasSyncedGhosts) {
            renderSyncedGhostLinePass(pose, cam, lookVec, firstPerson, lines, syncedVoxels);
        }
        if (isRoadPreview && preview != null && !preview.blocks().isEmpty()) {
            float lr = preview.valid() ? 0.15f : 1.0f;
            float lg = preview.valid() ? 0.95f : 0.2f;
            float lb = preview.valid() ? 0.85f : 0.2f;
            int n = preview.blocks().size();
            int step = Math.max(1, n / 64);
            for (int i = 0; i < n; i += step) {
                PreviewBlock pb = preview.blocks().get(i);
                LevelRenderer.renderLineBox(
                        pose, lines,
                        pb.x() + 0.02, pb.y() + 0.85, pb.z() + 0.02,
                        pb.x() + 0.98, pb.y() + 1.15, pb.z() + 0.98,
                        lr, lg, lb, 0.72f
                );
            }
        }
        if (preview != null && preview.startPos() != null) {
            BlockPos a = preview.startPos();
            LevelRenderer.renderLineBox(pose, lines, a.getX(), a.getY(), a.getZ(), a.getX() + 1.0, a.getY() + 1.0, a.getZ() + 1.0, 1.0f, 0.88f, 0.18f, 0.95f);
        }
        if (preview != null && preview.endPos() != null) {
            BlockPos b = preview.endPos();
            float er = state.hasEndPos() ? 0.25f : 0.2f;
            float eg = state.hasEndPos() ? 1.0f : 0.85f;
            float eb = state.hasEndPos() ? 0.45f : 1.0f;
            LevelRenderer.renderLineBox(pose, lines, b.getX(), b.getY(), b.getZ(), b.getX() + 1.0, b.getY() + 1.0, b.getZ() + 1.0, er, eg, eb, 0.95f);
        }
        if (crate != null && preview != null && !preview.blocks().isEmpty()) {
            int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE;
            int x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
            for (PreviewBlock pb : preview.blocks()) {
                x0 = Math.min(x0, pb.x()); y0 = Math.min(y0, pb.y()); z0 = Math.min(z0, pb.z());
                x1 = Math.max(x1, pb.x()); y1 = Math.max(y1, pb.y()); z1 = Math.max(z1, pb.z());
            }
            LevelRenderer.renderLineBox(
                    pose, lines, x0, y0, z0, x1 + 1.0, y1 + 1.0, z1 + 1.0,
                    preview.valid() ? 0.2f : 1.0f, preview.valid() ? 0.95f : 0.2f, preview.valid() ? 0.65f : 0.2f, 0.85f
            );
        }

        if (state.hasAnchors()) {
            double rem = state.corridorHalfWidth() - state.distanceToAnchor();
            if (rem <= cCfg.corridorWarnMargin()) {
                double dx = mc.player.getX() - state.anchorX();
                double dz = mc.player.getZ() - state.anchorZ();
                double norm = Math.hypot(dx, dz);
                if (norm > 1.0) {
                    double ux = dx / norm;
                    double uz = dz / norm;
                    double bx = state.anchorX() + ux * state.corridorHalfWidth();
                    double bz = state.anchorZ() + uz * state.corridorHalfWidth();
                    double tx = -uz;
                    double tz = ux;
                    double py = mc.player.getY() + 0.15;
                    for (int s = -12; s <= 12; s += 4) {
                        double cx = bx + tx * s;
                        double cz = bz + tz * s;
                        LevelRenderer.renderLineBox(pose, lines, cx - 0.35, py, cz - 0.35, cx + 0.35, py + 2.4, cz + 0.35, 1.0f, 0.18f, 0.18f, 0.85f);
                    }
                }
            }
        }

        pose.popPose();
        bufSrc.endBatch(RenderType.lines());
    }

    private static void renderSyncedGhostsOnly(
            PoseStack pose, Vec3 cam, Vec3 lookVec, boolean firstPerson, MultiBufferSource.BufferSource bufSrc,
            List<StarfallConstructionClientState.ResolvedGhostVoxel> voxels
    ) {
        if (voxels == null || voxels.isEmpty()) return;
        pose.pushPose();
        pose.translate(-cam.x, -cam.y, -cam.z);
        renderSyncedGhostQuadsPass(pose, cam, lookVec, firstPerson, bufSrc, voxels);
        bufSrc.endBatch(RenderType.debugQuads());
        VertexConsumer lines = bufSrc.getBuffer(RenderType.lines());
        renderSyncedGhostLinePass(pose, cam, lookVec, firstPerson, lines, voxels);
        pose.popPose();
        bufSrc.endBatch(RenderType.lines());
    }

    private static boolean isGhostVisible(
            Vec3 cam, Vec3 lookVec, boolean firstPerson, int vx, int vy, int vz
    ) {
        double dx = (vx + 0.5) - cam.x;
        double dy = (vy + 0.5) - cam.y;
        double dz = (vz + 0.5) - cam.z;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq > GHOST_CULL_DIST_SQ) return false;
        if (!firstPerson || distSq <= 9.0) return true;
        double len = Math.sqrt(distSq);
        double dot = (dx * lookVec.x + dy * lookVec.y + dz * lookVec.z) / len;
        return dot >= -0.25;
    }

    private static void renderSyncedGhostQuadsPass(
            PoseStack pose, Vec3 cam, Vec3 lookVec, boolean firstPerson, MultiBufferSource.BufferSource bufSrc,
            List<StarfallConstructionClientState.ResolvedGhostVoxel> voxels
    ) {
        if (voxels == null || voxels.isEmpty()) return;
        VertexConsumer vc = bufSrc.getBuffer(RenderType.debugQuads());
        Matrix4f mat = pose.last().pose();
        int count = 0;
        for (StarfallConstructionClientState.ResolvedGhostVoxel gv : voxels) {
            if (count >= MAX_SYNCED_GHOST_CUBES_PER_FRAME) break;
            if (!isGhostVisible(cam, lookVec, firstPerson, gv.x(), gv.y(), gv.z())) continue;
            int mask = gv.faceMask();
            if (mask == 0) continue;
            int r = 255;
            int g = gv.progressive() ? 215 : 145;
            int b = gv.progressive() ? 55 : 40;
            int a = gv.progressive() ? 95 : 110;
            float x0 = gv.x() - 0.004f, y0 = gv.y() - 0.004f, z0 = gv.z() - 0.004f;
            float x1 = gv.x() + 1.004f, y1 = gv.y() + 1.004f, z1 = gv.z() + 1.004f;
            if ((mask & 1) != 0) {
                vc.addVertex(mat, x0, y0, z0).setColor(r, g, b, a);
                vc.addVertex(mat, x1, y0, z0).setColor(r, g, b, a);
                vc.addVertex(mat, x1, y0, z1).setColor(r, g, b, a);
                vc.addVertex(mat, x0, y0, z1).setColor(r, g, b, a);
            }
            if ((mask & 2) != 0) {
                vc.addVertex(mat, x0, y1, z1).setColor(r, g, b, a);
                vc.addVertex(mat, x1, y1, z1).setColor(r, g, b, a);
                vc.addVertex(mat, x1, y1, z0).setColor(r, g, b, a);
                vc.addVertex(mat, x0, y1, z0).setColor(r, g, b, a);
            }
            if ((mask & 4) != 0) {
                vc.addVertex(mat, x1, y0, z0).setColor(r, g, b, a);
                vc.addVertex(mat, x0, y0, z0).setColor(r, g, b, a);
                vc.addVertex(mat, x0, y1, z0).setColor(r, g, b, a);
                vc.addVertex(mat, x1, y1, z0).setColor(r, g, b, a);
            }
            if ((mask & 8) != 0) {
                vc.addVertex(mat, x0, y0, z1).setColor(r, g, b, a);
                vc.addVertex(mat, x1, y0, z1).setColor(r, g, b, a);
                vc.addVertex(mat, x1, y1, z1).setColor(r, g, b, a);
                vc.addVertex(mat, x0, y1, z1).setColor(r, g, b, a);
            }
            if ((mask & 16) != 0) {
                vc.addVertex(mat, x0, y0, z0).setColor(r, g, b, a);
                vc.addVertex(mat, x0, y0, z1).setColor(r, g, b, a);
                vc.addVertex(mat, x0, y1, z1).setColor(r, g, b, a);
                vc.addVertex(mat, x0, y1, z0).setColor(r, g, b, a);
            }
            if ((mask & 32) != 0) {
                vc.addVertex(mat, x1, y0, z1).setColor(r, g, b, a);
                vc.addVertex(mat, x1, y0, z0).setColor(r, g, b, a);
                vc.addVertex(mat, x1, y1, z0).setColor(r, g, b, a);
                vc.addVertex(mat, x1, y1, z1).setColor(r, g, b, a);
            }
            count++;
        }
    }

    private static void renderSyncedGhostLinePass(
            PoseStack pose, Vec3 cam, Vec3 lookVec, boolean firstPerson,
            VertexConsumer lines, List<StarfallConstructionClientState.ResolvedGhostVoxel> voxels
    ) {
        int progCount = 0;
        for (StarfallConstructionClientState.ResolvedGhostVoxel gv : voxels) {
            if (gv.progressive() && isGhostVisible(cam, lookVec, firstPerson, gv.x(), gv.y(), gv.z())) {
                progCount++;
            }
        }
        if (progCount == 0) return;
        int stride = Math.max(1, progCount / MAX_SYNCED_GHOST_LINES_PER_FRAME);
        int seen = 0;
        int rendered = 0;
        for (StarfallConstructionClientState.ResolvedGhostVoxel gv : voxels) {
            if (!gv.progressive() || !isGhostVisible(cam, lookVec, firstPerson, gv.x(), gv.y(), gv.z())) continue;
            if ((seen++ % stride) != 0) continue;
            if (++rendered > MAX_SYNCED_GHOST_LINES_PER_FRAME) break;
            LevelRenderer.renderLineBox(
                    pose, lines,
                    gv.x() + 0.01, gv.y() + 0.01, gv.z() + 0.01,
                    gv.x() + 0.99, gv.y() + 0.99, gv.z() + 0.99,
                    1.0f, 0.88f, 0.18f, 0.55f
            );
        }
    }

    private static void renderElevatedGhostBlock(
            Minecraft mc, PoseStack pose, BlockState bs, double x, double y, double z, float scale, MultiBufferSource ghostSrc
    ) {
        pose.pushPose();
        pose.translate(x, y, z);
        pose.scale(scale, scale, scale);
        try {
            mc.getBlockRenderer().renderSingleBlock(bs, pose, ghostSrc, LightTexture.FULL_BRIGHT, OverlayTexture.NO_OVERLAY);
        } catch (Throwable ignored) {
        }
        pose.popPose();
    }

    private static BlockPos getShovelHoveredGround(Minecraft mc) {
        HitResult ray = mc.player.pick(10.0, 0.0f, false);
        if (!(ray instanceof BlockHitResult bhr) || ray.getType() != HitResult.Type.BLOCK) return null;
        BlockPos p = bhr.getBlockPos();
        for (int step = 0; step < 2; step++) {
            BlockState st = mc.level.getBlockState(p);
            if (st.canBeReplaced() && !st.liquid() && !st.isAir() && p.getY() > 50) {
                p = p.below();
            } else {
                break;
            }
        }
        return p;
    }

    private static void renderShovelLevelOverlay(
            Minecraft mc, PoseStack pose, Vec3 cam, MultiBufferSource.BufferSource bufSrc,
            S2CHammerStatePayload hState, ConstructionConfig cCfg
    ) {
        S2CShovelStatePayload sh = StarfallConstructionClientState.getShovelState();
        BlockPos hovered = getShovelHoveredGround(mc);
        boolean fillPreview = sh.mode() == 2;

        List<TrenchGeometryLogic.TrenchVoxel> excVoxels = new ArrayList<>();
        List<BlockPos> redVoxels = new ArrayList<>();
        List<BlockPos> fillVoxels = new ArrayList<>();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();

        if (fillPreview && hovered != null) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dy = 0; dy <= 1; dy++) {
                        int tx = hovered.getX() + dx;
                        int ty = Math.max(50, hovered.getY() + dy);
                        int tz = hovered.getZ() + dz;
                        BlockState st = mc.level.getBlockState(mpos.set(tx, ty, tz));
                        if (st.isAir() || st.liquid() || st.canBeReplaced()) {
                            fillVoxels.add(new BlockPos(tx, ty, tz));
                            break;
                        }
                    }
                }
            }
        } else {
            List<int[]> previewNodes = new ArrayList<>(sh.nodes());
            if (hovered != null && previewNodes.size() < 12) {
                if (previewNodes.isEmpty()
                        || previewNodes.get(previewNodes.size() - 1)[0] != hovered.getX()
                        || previewNodes.get(previewNodes.size() - 1)[1] != hovered.getY()
                        || previewNodes.get(previewNodes.size() - 1)[2] != hovered.getZ()) {
                    previewNodes.add(new int[]{hovered.getX(), hovered.getY(), hovered.getZ()});
                }
            }
            List<TrenchGeometryLogic.TrenchVoxel> raw = TrenchGeometryLogic.computePolylineTrench(
                    previewNodes, sh.width(), sh.depth(), sh.mode() == 1, 50, mc.player.getYRot()
            );
            for (TrenchGeometryLogic.TrenchVoxel v : raw) {
                BlockState cur = mc.level.getBlockState(mpos.set(v.x(), v.y(), v.z()));
                if (cur.isAir()) continue;
                String bid = BuiltInRegistries.BLOCK.getKey(cur.getBlock()).toString();
                if (v.y() >= 50 && SapperProtectionRules.isShovelExcavatableBlock(bid)) {
                    excVoxels.add(v);
                } else {
                    redVoxels.add(new BlockPos(v.x(), v.y(), v.z()));
                }
            }
        }

        pose.pushPose();
        pose.translate(-cam.x, -cam.y, -cam.z);

        int rendered = 0;
        if (!excVoxels.isEmpty()) {
            VertexConsumer digC = new TranslucentTintConsumer(bufSrc.getBuffer(RenderType.translucent()), 255, 145, 50, 145);
            MultiBufferSource digSrc = rt -> digC;
            for (TrenchGeometryLogic.TrenchVoxel v : excVoxels) {
                if (rendered >= MAX_PREVIEW_BLOCKS_PER_FRAME) break;
                BlockState st = mc.level.getBlockState(mpos.set(v.x(), v.y(), v.z()));
                if (st.isAir() || st.getRenderShape() == RenderShape.INVISIBLE) continue;
                renderElevatedGhostBlock(mc, pose, st, v.x() - 0.004, v.y() + 0.015, v.z() - 0.004, 1.008f, digSrc);
                rendered++;
            }
        }
        if (!fillVoxels.isEmpty()) {
            VertexConsumer fillC = new TranslucentTintConsumer(bufSrc.getBuffer(RenderType.translucent()), 80, 235, 140, 140);
            MultiBufferSource fillSrc = rt -> fillC;
            BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();
            for (BlockPos fp : fillVoxels) {
                if (rendered >= MAX_PREVIEW_BLOCKS_PER_FRAME) break;
                renderSingleGhostBlock(mc, pose, grass, fp.getX(), fp.getY(), fp.getZ(), fillSrc);
                rendered++;
            }
        }
        if (!sh.activeRemaining().isEmpty() && rendered < MAX_PREVIEW_BLOCKS_PER_FRAME) {
            VertexConsumer activeC = new TranslucentTintConsumer(bufSrc.getBuffer(RenderType.translucent()), 255, 215, 65, 135);
            MultiBufferSource activeSrc = rt -> activeC;
            for (int[] ap : sh.activeRemaining()) {
                if (rendered >= MAX_PREVIEW_BLOCKS_PER_FRAME) break;
                BlockState cur = mc.level.getBlockState(mpos.set(ap[0], ap[1], ap[2]));
                if (cur.isAir() || cur.getRenderShape() == RenderShape.INVISIBLE) continue;
                renderElevatedGhostBlock(mc, pose, cur, ap[0] - 0.004, ap[1] + 0.015, ap[2] - 0.004, 1.008f, activeSrc);
                rendered++;
            }
        }
        bufSrc.endBatch(RenderType.translucent());

        VertexConsumer lines = bufSrc.getBuffer(RenderType.lines());
        int lineLimit = 0;
        for (TrenchGeometryLogic.TrenchVoxel v : excVoxels) {
            if (++lineLimit > 256) break;
            LevelRenderer.renderLineBox(pose, lines, v.x(), v.y(), v.z(), v.x() + 1.0, v.y() + 1.0, v.z() + 1.0, 1.0f, 0.65f, 0.15f, 0.78f);
        }
        for (BlockPos rp : redVoxels) {
            if (++lineLimit > 320) break;
            LevelRenderer.renderLineBox(pose, lines, rp.getX(), rp.getY(), rp.getZ(), rp.getX() + 1.0, rp.getY() + 1.0, rp.getZ() + 1.0, 1.0f, 0.18f, 0.18f, 0.85f);
        }
        for (BlockPos fp : fillVoxels) {
            LevelRenderer.renderLineBox(pose, lines, fp.getX(), fp.getY(), fp.getZ(), fp.getX() + 1.0, fp.getY() + 1.0, fp.getZ() + 1.0, 0.25f, 0.95f, 0.55f, 0.85f);
        }
        for (int[] ap : sh.activeRemaining()) {
            if (++lineLimit > 420) break;
            LevelRenderer.renderLineBox(pose, lines, ap[0] + 0.02, ap[1] + 0.02, ap[2] + 0.02, ap[0] + 0.98, ap[1] + 0.98, ap[2] + 0.98, 1.0f, 0.85f, 0.2f, 0.82f);
        }
        for (int[] np : sh.nodes()) {
            LevelRenderer.renderLineBox(pose, lines, np[0] - 0.02, np[1] - 0.02, np[2] - 0.02, np[0] + 1.02, np[1] + 1.02, np[2] + 1.02, 1.0f, 0.9f, 0.15f, 0.95f);
        }
        if (hovered != null) {
            LevelRenderer.renderLineBox(pose, lines, hovered.getX(), hovered.getY(), hovered.getZ(), hovered.getX() + 1.0, hovered.getY() + 1.0, hovered.getZ() + 1.0, 0.2f, 0.9f, 1.0f, 0.95f);
        }
        pose.popPose();
        bufSrc.endBatch(RenderType.lines());
    }

    private static void renderSingleGhostBlock(
            Minecraft mc, PoseStack pose, BlockState bs, int x, int y, int z, MultiBufferSource ghostSrc
    ) {
        pose.pushPose();
        pose.translate(x, y, z);
        try {
            mc.getBlockRenderer().renderSingleBlock(bs, pose, ghostSrc, LightTexture.FULL_BRIGHT, OverlayTexture.NO_OVERLAY);
        } catch (Throwable ignored) {
        }
        pose.popPose();
    }

    private static void onRenderGui(RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.options.hideGui) return;
        ItemStack held = mc.player.getMainHandItem();
        if (held.isEmpty()) return;

        boolean holdingHammer = held.is(StarfallRegistry.REPAIR_HAMMER.get());
        boolean holdingShovel = held.is(StarfallRegistry.SAPPER_SHOVEL.get());
        ConstructionConfig cCfg = StarfallConfig.get().construction();
        ResourceLocation itemKey = BuiltInRegistries.ITEM.getKey(held.getItem());
        ConstructionConfig.HeavyCrateConfig crate = StarfallRegistry.MOD_ID.equals(itemKey.getNamespace())
                ? cCfg.findCrate(itemKey.getPath())
                : null;
        if (!holdingHammer && !holdingShovel && crate == null) return;

        S2CHammerStatePayload state = StarfallConstructionClientState.getHammerState();
        List<String> lines = new ArrayList<>(6);

        if (holdingShovel) {
            S2CShovelStatePayload sh = StarfallConstructionClientState.getShovelState();
            String mName = switch (sh.mode()) {
                case 1 -> "階梯進出戰壕";
                case 2 -> "3×3 彈坑填平";
                default -> "垂直深坑戰壕";
            };
            lines.add(String.format("§6§l[工兵戰術鏟] §e%s §f| §b%d寬 × %d深", mName, sh.width(), sh.depth()));
            String corStr = !state.hasAnchors()
                    ? "§7待機定址中"
                    : (state.insideCorridor()
                    ? String.format("§a走廊內 %.0f/%dm", state.distanceToAnchor(), state.corridorHalfWidth())
                    : String.format("§c走廊外 %.0f/%dm", state.distanceToAnchor(), state.corridorHalfWidth()));
            if (!sh.activeRemaining().isEmpty()) {
                lines.add("§b進行中戰壕: §f剩餘 §e" + sh.activeRemaining().size() + "§f 格（按住 §bShift+右鍵§f 連續挖掘） | " + corStr);
            } else if (!sh.nodes().isEmpty()) {
                lines.add(String.format("§a已鎖定節點: §e%d/12 §7(雙擊末點或Enter開工，左鍵退回) §f| %s", sh.nodes().size(), corStr));
            } else {
                lines.add("§7普通右鍵設第1節點 | Shift+長按右鍵挖掘工地 §f| " + corStr);
            }
            lines.add("§7" + (!sh.nodes().isEmpty() ? "滾輪:寬度  " : "") + "Shift+滾輪:深度  Alt+滾輪/V:模式  Shift+V:清空");
        } else {
            PreviewSummary preview = getCachedPreviewSummary(mc, holdingHammer, crate, state, cCfg);
            if (crate != null) {
                lines.add("§b§l[工兵貨箱] §e" + crate.label() + " §7(放置後以建築槌 §eShift+長按右鍵§7 敲建)");
            } else {
                String modeZh = switch (state.modeId()) {
                    case "line_wall" -> "拉線築牆";
                    case "mine_spur" -> "道路／支路鋪設";
                    case "salvage" -> "長按回收";
                    default -> "建造與修復";
                };
                String styleLabel = "";
                if ("line_wall".equals(state.modeId())) {
                    var ws = cCfg.findWallStyle(state.wallStyleId());
                    if (ws != null) styleLabel = " §f| §a" + ws.label();
                } else if ("mine_spur".equals(state.modeId())) {
                    var rs = cCfg.findRoadStyle(state.roadStyleId());
                    if (rs != null) styleLabel = " §f| §a" + rs.label();
                }
                lines.add("§b§l[建築槌] §e" + modeZh + styleLabel);
            }

            String hLabel = switch (state.heightMode()) {
                case 1 -> "水平鎖定Y";
                case 2 -> "3D自由坡度";
                default -> "貼地跟隨";
            };
            String corStr = !state.hasAnchors()
                    ? "§7待機定址中"
                    : (state.insideCorridor()
                    ? String.format("§a走廊內 %.0f/%dm", state.distanceToAnchor(), state.corridorHalfWidth())
                    : String.format("§c走廊外 %.0f/%dm", state.distanceToAnchor(), state.corridorHalfWidth()));
            lines.add("§f高度: §e" + hLabel + " §7(游標 " + state.airDistance() + "m) §f| " + corStr);

            if (holdingHammer && ("line_wall".equals(state.modeId()) || "mine_spur".equals(state.modeId()))) {
                if (!state.hasStartPos()) {
                    lines.add("§7階段: §f普通右鍵點 §e起點 A§f（蹲下 §bShift+長按右鍵§f 敲建未完工工地）");
                } else if (!state.hasEndPos()) {
                    lines.add(String.format("§e起點 A: (%d,%d,%d) §f→ 請普通右鍵鎖定 §b終點 B", state.startX(), state.startY(), state.startZ()));
                } else {
                    lines.add(String.format("§a預覽已鎖定 B(%d,%d,%d) §f— 方向鍵/PgUp/PgDn微調，普通右鍵或Enter開工", state.endX(), state.endY(), state.endZ()));
                }
            }

            if (preview != null && preview.plannedCount() > 0) {
                String costStr = preview.creditsCost() + " 信用幣" + (preview.alloyCost() > 0 ? (" + " + preview.alloyCost() + " 合金") : "");
                String validStr = preview.valid() ? "§a✓ 可建造" : ("§c✗ " + preview.invalidReason());
                lines.add(String.format("§f規模: §b%d×%d×%d §7(%d 格) §f| 預計: §6%s §f| %s",
                        preview.dimX(), preview.dimY(), preview.dimZ(), preview.plannedCount(), costStr, validStr));
            }

            if (holdingHammer) {
                lines.add("§7普通右鍵:選點/修復  Shift+右鍵:敲建/補彈  Shift+滾輪:模式  V:樣式  H:高度  Shift+V:清除");
            } else {
                lines.add("§7右鍵放下展開框架，再以建築槌 Shift+長按右鍵 敲擊建造（散兵坑速度 3x）");
            }
        }

        GuiGraphics gfx = event.getGuiGraphics();
        int maxW = 190;
        for (String s : lines) {
            maxW = Math.max(maxW, mc.font.width(s) + 14);
        }
        int boxH = 8 + lines.size() * 11;
        int screenW = mc.getWindow().getGuiScaledWidth();
        int boxX = Math.max(8, screenW - maxW - 8);
        int boxY = 32;
        gfx.fill(boxX, boxY, boxX + maxW, boxY + boxH, 0xA8101620);
        gfx.fill(boxX, boxY, boxX + maxW, boxY + 1, 0xFF3AD5FF);
        gfx.fill(boxX, boxY + boxH - 1, boxX + maxW, boxY + boxH, 0xFF285870);
        int ty = boxY + 4;
        for (String s : lines) {
            gfx.drawString(mc.font, s, boxX + 6, ty, 0xFFFFFF, true);
            ty += 11;
        }
    }

    private static PreviewSummary getCachedPreviewSummary(
            Minecraft mc,
            boolean holdingHammer,
            ConstructionConfig.HeavyCrateConfig crate,
            S2CHammerStatePayload state,
            ConstructionConfig cCfg
    ) {
        Level lvl = mc.level;
        if (lvl == null || mc.player == null) return null;
        BlockHitResult hit = (mc.hitResult instanceof BlockHitResult bhr && mc.hitResult.getType() == HitResult.Type.BLOCK)
                ? bhr : null;

        long targetPacked = Long.MIN_VALUE;
        int yawBucket = 0;
        if (crate != null) {
            if (hit == null) return null;
            BlockPos placePos = lvl.getBlockState(hit.getBlockPos()).canBeReplaced()
                    ? hit.getBlockPos()
                    : hit.getBlockPos().relative(hit.getDirection());
            targetPacked = placePos.asLong();
            float yaw = Math.floorMod(Math.round(mc.player.getYRot()), 360);
            yawBucket = (yaw >= 315 || yaw < 45) ? 180 : (yaw >= 45 && yaw < 135) ? 270 : (yaw >= 135 && yaw < 225) ? 0 : 90;
        } else if (holdingHammer && ("line_wall".equals(state.modeId()) || "mine_spur".equals(state.modeId()))) {
            BlockPos target;
            if (state.hasEndPos()) {
                target = new BlockPos(state.endX(), state.endY(), state.endZ());
            } else {
                HitResult ray = mc.player.pick(32.0, 0.0f, false);
                if (ray instanceof BlockHitResult rBhr && ray.getType() == HitResult.Type.BLOCK) {
                    target = ("mine_spur".equals(state.modeId()) && state.heightMode() == 0)
                            ? rBhr.getBlockPos()
                            : rBhr.getBlockPos().relative(rBhr.getDirection());
                } else {
                    int airDist = Math.max(3, Math.min(32, state.airDistance()));
                    target = BlockPos.containing(mc.player.getEyePosition().add(mc.player.getLookAngle().scale(airDist)));
                }
            }
            targetPacked = target.asLong();
        } else {
            return null;
        }

        PreviewCacheKey key = new PreviewCacheKey(
                lvl.getGameTime() / 2L,
                crate != null ? crate.crateId() : "",
                state.modeId(),
                state.wallStyleId(),
                state.roadStyleId(),
                state.heightMode(),
                state.airDistance(),
                state.hasStartPos(), state.startX(), state.startY(), state.startZ(),
                state.hasEndPos(), state.endX(), state.endY(), state.endZ(),
                targetPacked,
                yawBucket,
                state.insideCorridor()
        );
        if (key.equals(lastPreviewKey) && lastPreviewSummary != null) {
            return lastPreviewSummary;
        }
        PreviewSummary computed = computePreviewSummary(mc, holdingHammer, crate, state, cCfg);
        lastPreviewKey = key;
        lastPreviewSummary = computed;
        return computed;
    }

    private static PreviewSummary computePreviewSummary(
            Minecraft mc,
            boolean holdingHammer,
            ConstructionConfig.HeavyCrateConfig crate,
            S2CHammerStatePayload state,
            ConstructionConfig cCfg
    ) {
        Level lvl = mc.level;
        if (lvl == null) return null;
        BlockHitResult hit = (mc.hitResult instanceof BlockHitResult bhr && mc.hitResult.getType() == HitResult.Type.BLOCK)
                ? bhr : null;

        if (crate != null && hit != null) {
            BlockPos placePos = lvl.getBlockState(hit.getBlockPos()).canBeReplaced()
                    ? hit.getBlockPos()
                    : hit.getBlockPos().relative(hit.getDirection());
            NbtBlueprintCache.ParsedTemplate pt = NbtBlueprintCache.getTemplate(crate.blueprintId());
            BlueprintManifest.TemplateDef td = BlueprintManifest.get().templates().get(crate.blueprintId());
            int rawSx = pt != null ? pt.sizeX() : (td != null ? td.sizeX() : 5);
            int rawSy = pt != null ? pt.sizeY() : (td != null ? td.sizeY() : 3);
            int rawSz = pt != null ? pt.sizeZ() : (td != null ? td.sizeZ() : 5);
            float yaw = Math.floorMod(Math.round(mc.player.getYRot()), 360);
            int rotDeg = (yaw >= 315 || yaw < 45) ? 180 : (yaw >= 45 && yaw < 135) ? 270 : (yaw >= 135 && yaw < 225) ? 0 : 90;
            boolean swapXZ = (rotDeg == 90 || rotDeg == 270);
            int rotSx = swapXZ ? rawSz : rawSx;
            int rotSz = swapXZ ? rawSx : rawSz;
            int gy = pt != null ? pt.groundY() : (td != null ? td.groundY() : 0);
            int ox = placePos.getX() - rotSx / 2;
            int oz = placePos.getZ() - rotSz / 2;
            int oy = Math.max(49, placePos.getY() - 1 - gy);

            BuildingConfig bCfg = StarfallConfig.get().buildings();
            List<ChunkSectionBatchWriter.BlockEdit> edits = NbtBlueprintCache.expandTemplateToEdits(
                    crate.blueprintId(), ox, oy, oz, rotDeg, bCfg
            );
            List<PreviewBlock> blocks = new ArrayList<>(Math.min(MAX_PREVIEW_BLOCKS_PER_FRAME, edits.size()));
            int count = 0;
            for (ChunkSectionBatchWriter.BlockEdit ed : edits) {
                if (ed.state() != null && !ed.state().isAir()) {
                    count++;
                    if (blocks.size() < MAX_PREVIEW_BLOCKS_PER_FRAME) {
                        blocks.add(new PreviewBlock(ed.x(), ed.y(), ed.z(), ed.state(), 0.0f));
                    }
                }
            }
            boolean valid = !crate.corridorRequired() || !state.hasAnchors() || state.insideCorridor();
            String reason = valid ? "" : "超出 180m 戰線走廊";
            return new PreviewSummary(blocks, placePos, null, rotSx, rawSy, rotSz, Math.max(count, 1), crate.creditsCost(), crate.alloyCost(), valid, reason);
        }

        if (!holdingHammer || (!"line_wall".equals(state.modeId()) && !"mine_spur".equals(state.modeId()))) {
            return null;
        }

        BlockPos target;
        if (state.hasEndPos()) {
            target = new BlockPos(state.endX(), state.endY(), state.endZ());
        } else {
            HitResult ray = mc.player.pick(32.0, 0.0f, false);
            if (ray instanceof BlockHitResult rBhr && ray.getType() == HitResult.Type.BLOCK) {
                target = ("mine_spur".equals(state.modeId()) && state.heightMode() == 0)
                        ? rBhr.getBlockPos()
                        : rBhr.getBlockPos().relative(rBhr.getDirection());
            } else {
                int airDist = Math.max(3, Math.min(32, state.airDistance()));
                target = BlockPos.containing(mc.player.getEyePosition().add(mc.player.getLookAngle().scale(airDist)));
            }
        }

        if (!state.hasStartPos()) {
            return new PreviewSummary(List.of(), null, target, 1, 1, 1, 0, 0L, 0, true, "");
        }

        BlockPos a = new BlockPos(state.startX(), state.startY(), state.startZ());
        BlockPos b = (state.heightMode() == 1) ? new BlockPos(target.getX(), a.getY(), target.getZ()) : target;

        if ("line_wall".equals(state.modeId())) {
            ConstructionConfig.LineWallStyle ws = cCfg.findWallStyle(state.wallStyleId());
            if (ws == null) return null;
            double len = Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ());
            boolean lenOk = len <= cCfg.hammer().lineWallMaxLength();
            List<int[]> pts = bresenhamXZ(a.getX(), a.getZ(), b.getX(), b.getZ());
            BlockState primary = NbtBlueprintCache.parseBlockSpec(ws.primaryBlock());
            BlockState cap = NbtBlueprintCache.parseBlockSpec(ws.capBlock());
            List<PreviewBlock> blocks = new ArrayList<>(Math.min(MAX_PREVIEW_BLOCKS_PER_FRAME, pts.size() * ws.height()));
            int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
            int n = pts.size();
            for (int i = 0; i < n; i++) {
                int cx = pts.get(i)[0], cz = pts.get(i)[1];
                double t = n <= 1 ? 0.0 : i / (double) (n - 1);
                int interpY = (int) Math.round(a.getY() + (b.getY() - a.getY()) * t);
                int baseY = switch (state.heightMode()) {
                    case 1 -> Math.max(50, a.getY());
                    case 2 -> Math.max(50, interpY);
                    default -> findClientGroundBaseY(lvl, cx, cz, interpY);
                };
                for (int dy = 0; dy < ws.height(); dy++) {
                    int wy = baseY + dy;
                    if (blocks.size() < MAX_PREVIEW_BLOCKS_PER_FRAME) {
                        blocks.add(new PreviewBlock(cx, wy, cz, dy == ws.height() - 1 ? cap : primary, 0.0f));
                    }
                    minX = Math.min(minX, cx); maxX = Math.max(maxX, cx);
                    minY = Math.min(minY, wy); maxY = Math.max(maxY, wy);
                    minZ = Math.min(minZ, cz); maxZ = Math.max(maxZ, cz);
                }
            }
            int blockCount = n * ws.height();
            long credits = (long) n * ws.creditsPerMeter();
            int alloy = ConstructionLedgerLogic.computeAlloyCost(blockCount, ws);
            boolean valid = lenOk && (!state.hasAnchors() || state.insideCorridor());
            String reason = !lenOk ? ("長度超出 " + cCfg.hammer().lineWallMaxLength() + "m") : (!valid ? "超出 180m 戰線走廊" : "");
            return new PreviewSummary(
                    blocks, a, b,
                    maxX - minX + 1, maxY - minY + 1, maxZ - minZ + 1,
                    blockCount, credits, alloy, valid, reason
            );
        }

        // MINE_SPUR preview
        ConstructionConfig.MineSpurStyle rs = cCfg.findRoadStyle(state.roadStyleId());
        ConstructionConfig.MineSpurConfig spurCfg = cCfg.hammer().mineSpur();
        int width = rs != null ? rs.width() : spurCfg.width();
        int halfW = Math.max(1, width / 2);
        double len = Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ());
        boolean lenOk = len <= spurCfg.maxLength();
        List<int[]> pts = bresenhamXZ(a.getX(), a.getZ(), b.getX(), b.getZ());
        if (pts.isEmpty()) return null;

        BlockState surfSt = NbtBlueprintCache.parseBlockSpec(rs != null ? rs.surfaceBlock() : spurCfg.surfaceBlock());
        BlockState centerSt = NbtBlueprintCache.parseBlockSpec(rs != null && !rs.centerBlock().isBlank() ? rs.centerBlock() : (rs != null ? rs.surfaceBlock() : spurCfg.surfaceBlock()));
        BlockState edgeSt = NbtBlueprintCache.parseBlockSpec(rs != null ? rs.edgeBlock() : spurCfg.edgeBlock());
        String railSpec = rs != null ? rs.railingBlock() : "";
        boolean hasRail = railSpec != null && !railSpec.isBlank();
        BlockState railSt = hasRail ? NbtBlueprintCache.parseBlockSpec(railSpec) : null;

        List<int[]> centerline = new ArrayList<>(pts.size());
        int prevY = state.heightMode() == 0 ? findClientRoadTopY(lvl, pts.get(0)[0], pts.get(0)[1], a.getY()) : Math.max(50, a.getY());
        for (int i = 0; i < pts.size(); i++) {
            int cx = pts.get(i)[0], cz = pts.get(i)[1];
            double t = pts.size() <= 1 ? 0.0 : i / (double) (pts.size() - 1);
            int dy;
            if (state.heightMode() == 1) {
                dy = Math.max(50, a.getY());
            } else if (state.heightMode() == 2) {
                dy = Math.max(50, (int) Math.round(a.getY() + (b.getY() - a.getY()) * t));
            } else {
                dy = findClientRoadTopY(lvl, cx, cz, prevY);
                if (dy > prevY + 1) dy = prevY + 1;
                else if (dy < prevY - 1) dy = prevY - 1;
                dy = Math.max(50, dy);
            }
            prevY = dy;
            centerline.add(new int[]{cx, dy, cz, 0});
        }

        List<FrontlineCorridorLogic.RoadColumn> roadCols = FrontlineCorridorLogic.computeRoadColumns(
                centerline, halfW, a.getX(), a.getZ(), b.getX(), b.getZ()
        );
        if (roadCols.isEmpty()) return null;

        List<PreviewBlock> blocks = new ArrayList<>(Math.min(MAX_PREVIEW_BLOCKS_PER_FRAME, roadCols.size() * 2));
        BlockPos.MutableBlockPos wpos = new BlockPos.MutableBlockPos();
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        int plannedColBlocks = 0;
        for (FrontlineCorridorLogic.RoadColumn col : roadCols) {
            int wx = col.x(), dy = col.deckY(), wz = col.z();
            BlockState deck = col.isEdge() ? edgeSt : ((width >= 5 && col.perpDist() <= 0.65) ? centerSt : surfSt);
            if (blocks.size() < MAX_PREVIEW_BLOCKS_PER_FRAME) {
                BlockState worldSt = lvl.getBlockState(wpos.set(wx, dy, wz));
                float yBump = !worldSt.isAir() ? (worldSt.liquid() ? 0.14f : 0.05f) : 0.0f;
                blocks.add(new PreviewBlock(wx, dy, wz, deck, yBump));
            }
            plannedColBlocks += 2;
            if (hasRail && col.isEdge() && !col.nearEnds() && railSt != null) {
                if (blocks.size() < MAX_PREVIEW_BLOCKS_PER_FRAME) {
                    blocks.add(new PreviewBlock(wx, dy + 1, wz, railSt, 0.0f));
                }
                plannedColBlocks++;
                maxY = Math.max(maxY, dy + 1);
            }
            minX = Math.min(minX, wx); maxX = Math.max(maxX, wx);
            minY = Math.min(minY, dy); maxY = Math.max(maxY, dy);
            minZ = Math.min(minZ, wz); maxZ = Math.max(maxZ, wz);
        }
        long credits = (long) pts.size() * (rs != null ? rs.creditsPerMeter() : spurCfg.creditsPerMeter());
        int alloy = rs != null ? rs.alloyPerSegment() : spurCfg.alloyPerSegment();
        boolean valid = lenOk && pts.size() >= 2 && (!state.hasAnchors() || state.insideCorridor());
        String reason = !lenOk ? ("長度超出 " + spurCfg.maxLength() + "m") : (pts.size() < 2 ? "距離過短" : (!valid ? "超出 180m 戰線走廊" : ""));
        return new PreviewSummary(
                blocks, a, b,
                maxX - minX + 1, Math.max(1, maxY - minY + 1), maxZ - minZ + 1,
                plannedColBlocks, credits, alloy, valid, reason
        );
    }

    private static boolean isClientGroundSupportBlock(Level lvl, BlockPos pos, BlockState st) {
        if (st == null || st.isAir() || st.liquid() || st.canBeReplaced()) return false;
        if (st.is(BlockTags.LEAVES) || st.is(BlockTags.LOGS) || st.is(BlockTags.SAPLINGS) || st.is(BlockTags.FLOWERS)) {
            return false;
        }
        String blockId = BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
        if (SapperProtectionRules.isAxeClearableBlock(blockId)) {
            return false;
        }
        return !st.getCollisionShape(lvl, pos).isEmpty();
    }

    private static int findClientGroundBaseY(Level lvl, int x, int z, int hintY) {
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int y = Math.min(lvl.getMaxBuildHeight() - 2, hintY + 3); y >= Math.max(50, hintY - 6); y--) {
            BlockState st = lvl.getBlockState(mpos.set(x, y, z));
            if (isClientGroundSupportBlock(lvl, mpos, st)) {
                return y + 1;
            }
        }
        return Math.max(50, hintY);
    }

    private static int findClientRoadTopY(Level lvl, int x, int z, int hintY) {
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int y = Math.min(lvl.getMaxBuildHeight() - 2, hintY + 3); y >= Math.max(50, hintY - 6); y--) {
            BlockState st = lvl.getBlockState(mpos.set(x, y, z));
            if (st.liquid() || isClientGroundSupportBlock(lvl, mpos, st)) {
                return y;
            }
        }
        return Math.max(50, hintY);
    }

    private static List<int[]> bresenhamXZ(int x0, int z0, int x1, int z1) {
        List<int[]> pts = new ArrayList<>();
        int dx = Math.abs(x1 - x0);
        int dz = Math.abs(z1 - z0);
        int sx = x0 < x1 ? 1 : -1;
        int sz = z0 < z1 ? 1 : -1;
        int err = dx - dz;
        int x = x0;
        int z = z0;
        while (true) {
            pts.add(new int[]{x, z});
            if (x == x1 && z == z1) break;
            int e2 = 2 * err;
            if (e2 > -dz) { err -= dz; x += sx; }
            if (e2 < dx) { err += dx; z += sz; }
        }
        return pts;
    }
}
