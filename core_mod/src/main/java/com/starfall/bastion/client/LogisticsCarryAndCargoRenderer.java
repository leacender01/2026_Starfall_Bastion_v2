package com.starfall.bastion.client;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.PlayerModel;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.entity.player.PlayerRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderHandEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.RenderLivingEvent;
import net.neoforged.neoforge.client.event.RenderPlayerEvent;
import net.neoforged.neoforge.common.NeoForge;

import java.util.List;
import java.util.Map;

/**
 * Client 3D renderer for Phase 3:
 * 1. 1st-person & 3rd-person two-arm crate carry (players and convoy loader NPCs).
 * 2. 3D truck bed [0..4] cargo crate blocks aligned to vehicle pitch/yaw/roll.
 */
public final class LogisticsCarryAndCargoRenderer {
    private static final float[][] BED_CRATE_SLOTS = {
            {-0.42f, 0.88f, -0.95f},
            { 0.42f, 0.88f, -0.95f},
            {-0.42f, 0.88f, -1.78f},
            { 0.42f, 0.88f, -1.78f}
    };

    private static volatile boolean initialized = false;

    private LogisticsCarryAndCargoRenderer() {}

    public static void init() {
        if (initialized) return;
        initialized = true;
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, LogisticsCarryAndCargoRenderer::onRenderHand);
        NeoForge.EVENT_BUS.addListener(LogisticsCarryAndCargoRenderer::onRenderPlayerPre);
        NeoForge.EVENT_BUS.addListener(LogisticsCarryAndCargoRenderer::onRenderPlayerPost);
        NeoForge.EVENT_BUS.addListener(LogisticsCarryAndCargoRenderer::onRenderLivingPost);
        NeoForge.EVENT_BUS.addListener(LogisticsCarryAndCargoRenderer::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(LogisticsCarryAndCargoRenderer::onClientTick);
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != null && (mc.level.getGameTime() % 40L) == 0L) {
            StarfallLogisticsClientState.pruneDeadEntities(mc.level);
        }
    }

    private static BlockState resolveCrateBlockState(String crateId) {
        if (crateId != null && !crateId.isBlank()) {
            String normalized = crateId.indexOf(':') >= 0 ? crateId : ("starfall_bastion:" + crateId);
            ResourceLocation rl = ResourceLocation.tryParse(normalized);
            if (rl != null && BuiltInRegistries.BLOCK.containsKey(rl)) {
                Block b = BuiltInRegistries.BLOCK.get(rl);
                if (b != Blocks.AIR) return b.defaultBlockState();
            }
        }
        return Blocks.IRON_BLOCK.defaultBlockState();
    }

    private static void onRenderHand(RenderHandEvent event) {
        Minecraft mc = Minecraft.getInstance();
        AbstractClientPlayer player = mc.player;
        if (player == null) return;
        StarfallLogisticsClientState.CarryVisual st = StarfallLogisticsClientState.getCarry(player.getId());
        if (st == null || !st.active()) return;

        event.setCanceled(true);
        if (event.getHand() != InteractionHand.MAIN_HAND) return;
        if (!(mc.getEntityRenderDispatcher().getRenderer(player) instanceof PlayerRenderer playerRenderer)) return;

        PoseStack ps = event.getPoseStack();
        MultiBufferSource buf = event.getMultiBufferSource();
        int light = event.getPackedLight();
        float pt = event.getPartialTick();

        float walk = Mth.lerp(pt, player.walkDistO, player.walkDist);
        float speed = (float) Math.min(1.0, player.getDeltaMovement().horizontalDistance() * 4.5);
        float bobX = Mth.cos(walk * 3.2f) * 0.025f * speed;
        float bobY = Math.abs(Mth.sin(walk * 3.2f)) * 0.032f * speed;

        ps.pushPose();
        ps.translate(bobX, -0.44f - bobY, -0.78f);

        ps.pushPose();
        ps.translate(-0.46f, -0.10f, 0.22f);
        ps.mulPose(Axis.XP.rotationDegrees(-62.0f));
        ps.mulPose(Axis.YP.rotationDegrees(18.0f));
        playerRenderer.renderLeftHand(ps, buf, light, player);
        ps.popPose();

        ps.pushPose();
        ps.translate(0.46f, -0.10f, 0.22f);
        ps.mulPose(Axis.XP.rotationDegrees(-62.0f));
        ps.mulPose(Axis.YP.rotationDegrees(-18.0f));
        playerRenderer.renderRightHand(ps, buf, light, player);
        ps.popPose();

        ps.pushPose();
        ps.translate(-0.26f, -0.02f, -0.26f);
        ps.scale(0.52f, 0.52f, 0.52f);
        mc.getBlockRenderer().renderSingleBlock(resolveCrateBlockState(st.crateId()), ps, buf, light, OverlayTexture.NO_OVERLAY);
        ps.popPose();

        ps.popPose();
    }

    private static void onRenderPlayerPre(RenderPlayerEvent.Pre event) {
        Player pl = event.getEntity();
        StarfallLogisticsClientState.CarryVisual st = StarfallLogisticsClientState.getCarry(pl.getId());
        if (st == null || !st.active()) return;
        PlayerModel<AbstractClientPlayer> model = event.getRenderer().getModel();
        model.leftArmPose = HumanoidModel.ArmPose.CROSSBOW_HOLD;
        model.rightArmPose = HumanoidModel.ArmPose.CROSSBOW_HOLD;
    }

    private static void onRenderPlayerPost(RenderPlayerEvent.Post event) {
        renderEntityCarriedCrate(event.getEntity(), event.getPoseStack(), event.getMultiBufferSource(), event.getPackedLight(), event.getPartialTick());
    }

    private static void onRenderLivingPost(RenderLivingEvent.Post<?, ?> event) {
        LivingEntity le = event.getEntity();
        if (le instanceof Player) return;
        renderEntityCarriedCrate(le, event.getPoseStack(), event.getMultiBufferSource(), event.getPackedLight(), event.getPartialTick());
    }

    private static void renderEntityCarriedCrate(
            LivingEntity entity, PoseStack ps, MultiBufferSource buf, int light, float pt
    ) {
        StarfallLogisticsClientState.CarryVisual st = StarfallLogisticsClientState.getCarry(entity.getId());
        if (st == null || !st.active()) return;

        Minecraft mc = Minecraft.getInstance();
        float bodyYaw = Mth.rotLerp(pt, entity.yBodyRotO, entity.yBodyRot);
        double rad = Math.toRadians(bodyYaw);
        double fwdX = -Math.sin(rad) * 0.52;
        double fwdZ = Math.cos(rad) * 0.52;

        ps.pushPose();
        ps.translate(fwdX, 0.96, fwdZ);
        ps.mulPose(Axis.YP.rotationDegrees(-bodyYaw));
        ps.translate(-0.27f, -0.22f, -0.27f);
        ps.scale(0.54f, 0.54f, 0.54f);
        mc.getBlockRenderer().renderSingleBlock(resolveCrateBlockState(st.crateId()), ps, buf, light, OverlayTexture.NO_OVERLAY);
        ps.popPose();
    }

    private static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_ENTITIES) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) return;
        Map<Integer, List<String>> allCargo = StarfallLogisticsClientState.allVehicleCargo();
        if (allCargo.isEmpty()) return;

        Vec3 cam = event.getCamera().getPosition();
        PoseStack ps = event.getPoseStack();
        MultiBufferSource.BufferSource buf = mc.renderBuffers().bufferSource();
        BlockRenderDispatcher brd = mc.getBlockRenderer();
        float pt = event.getPartialTick().getGameTimeDeltaPartialTick(true);
        boolean any = false;

        for (Map.Entry<Integer, List<String>> entry : allCargo.entrySet()) {
            Entity e = mc.level.getEntity(entry.getKey());
            if (e == null || !e.isAlive() || e.distanceToSqr(cam) > (96.0 * 96.0)) continue;
            List<String> crateIds = entry.getValue();
            if (crateIds == null || crateIds.isEmpty()) continue;

            double ex = Mth.lerp(pt, e.xo, e.getX());
            double ey = Mth.lerp(pt, e.yo, e.getY());
            double ez = Mth.lerp(pt, e.zo, e.getZ());
            float yaw = Mth.rotLerp(pt, e.yRotO, e.getYRot());
            float pitch = (e instanceof VehicleEntity ve) ? ve.getPitch(pt) : e.getViewXRot(pt);
            float roll = (e instanceof VehicleEntity ve) ? ve.getRoll(pt) : 0.0f;
            int light = LevelRenderer.getLightColor(mc.level, e.blockPosition().above());

            ps.pushPose();
            ps.translate(ex - cam.x, ey - cam.y, ez - cam.z);
            ps.mulPose(Axis.YP.rotationDegrees(-yaw));
            ps.mulPose(Axis.XP.rotationDegrees(pitch));
            ps.mulPose(Axis.ZP.rotationDegrees(roll));

            int count = Math.min(BED_CRATE_SLOTS.length, crateIds.size());
            for (int idx = 0; idx < count; idx++) {
                String cid = crateIds.get(idx);
                if (cid == null || cid.isBlank()) continue;
                float[] slot = BED_CRATE_SLOTS[idx];
                ps.pushPose();
                ps.translate(slot[0] - 0.26f, slot[1], slot[2] - 0.26f);
                ps.scale(0.52f, 0.52f, 0.52f);
                brd.renderSingleBlock(resolveCrateBlockState(cid), ps, buf, light, OverlayTexture.NO_OVERLAY);
                ps.popPose();
                any = true;
            }
            ps.popPose();
        }
        if (any) {
            buf.endBatch();
        }
    }
}
