package com.starfall.bastion.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.starfall.bastion.network.C2SHammerModePayload;
import com.starfall.bastion.network.C2SShovelActionPayload;
import com.starfall.bastion.network.S2CHammerStatePayload;
import com.starfall.bastion.network.S2CShovelStatePayload;
import com.starfall.bastion.registry.StarfallRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.Direction;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

/**
 * Client-only input handler for Builder/Repair Hammer and multi-node Tactical Sapper Shovel.
 */
public final class HammerInputHandler {
    private static final String CAT = "key.categories.starfall_bastion";
    private static final KeyMapping KEY_CYCLE_STYLE = new KeyMapping("key.starfall_bastion.hammer_style", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_V, CAT);
    private static final KeyMapping KEY_HEIGHT_MODE = new KeyMapping("key.starfall_bastion.hammer_height_mode", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_H, CAT);
    private static final KeyMapping KEY_NUDGE_FWD = new KeyMapping("key.starfall_bastion.hammer_nudge_fwd", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_UP, CAT);
    private static final KeyMapping KEY_NUDGE_BACK = new KeyMapping("key.starfall_bastion.hammer_nudge_back", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_DOWN, CAT);
    private static final KeyMapping KEY_NUDGE_LEFT = new KeyMapping("key.starfall_bastion.hammer_nudge_left", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_LEFT, CAT);
    private static final KeyMapping KEY_NUDGE_RIGHT = new KeyMapping("key.starfall_bastion.hammer_nudge_right", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT, CAT);
    private static final KeyMapping KEY_NUDGE_UP = new KeyMapping("key.starfall_bastion.hammer_nudge_up", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_PAGE_UP, CAT);
    private static final KeyMapping KEY_NUDGE_DOWN = new KeyMapping("key.starfall_bastion.hammer_nudge_down", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_PAGE_DOWN, CAT);
    private static final KeyMapping KEY_CONFIRM = new KeyMapping("key.starfall_bastion.hammer_confirm", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_ENTER, CAT);

    private HammerInputHandler() {}

    public static void init(IEventBus modBus) {
        modBus.addListener((RegisterKeyMappingsEvent ev) -> {
            ev.register(KEY_CYCLE_STYLE);
            ev.register(KEY_HEIGHT_MODE);
            ev.register(KEY_NUDGE_FWD);
            ev.register(KEY_NUDGE_BACK);
            ev.register(KEY_NUDGE_LEFT);
            ev.register(KEY_NUDGE_RIGHT);
            ev.register(KEY_NUDGE_UP);
            ev.register(KEY_NUDGE_DOWN);
            ev.register(KEY_CONFIRM);
        });
        NeoForge.EVENT_BUS.addListener(HammerInputHandler::onMouseScroll);
        NeoForge.EVENT_BUS.addListener(HammerInputHandler::onInteractionTriggered);
        NeoForge.EVENT_BUS.addListener(HammerInputHandler::onClientTick);
    }

    private static void onInteractionTriggered(InputEvent.InteractionKeyMappingTriggered event) {
        if (!event.isAttack()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.screen != null) return;
        if (!mc.player.getMainHandItem().is(StarfallRegistry.SAPPER_SHOVEL.get())) return;
        S2CShovelStatePayload sh = StarfallConstructionClientState.getShovelState();
        if (sh.nodes() != null && !sh.nodes().isEmpty()) {
            event.setSwingHand(false);
            event.setCanceled(true);
            PacketDistributor.sendToServer(new C2SShovelActionPayload(3, 0));
        }
    }

    private static void onMouseScroll(InputEvent.MouseScrollingEvent event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.screen != null) return;
        double dy = event.getScrollDeltaY();
        if (Math.abs(dy) < 1e-4) return;
        int dir = dy > 0 ? 1 : -1;

        if (mc.player.getMainHandItem().is(StarfallRegistry.SAPPER_SHOVEL.get())) {
            S2CShovelStatePayload sh = StarfallConstructionClientState.getShovelState();
            if (Screen.hasAltDown()) {
                event.setCanceled(true);
                PacketDistributor.sendToServer(new C2SShovelActionPayload(2, dir));
                return;
            }
            if (mc.player.isShiftKeyDown()) {
                event.setCanceled(true);
                PacketDistributor.sendToServer(new C2SShovelActionPayload(1, dir));
                return;
            }
            if (sh.nodes() != null && !sh.nodes().isEmpty()) {
                event.setCanceled(true);
                PacketDistributor.sendToServer(new C2SShovelActionPayload(0, dir));
                return;
            }
            return;
        }

        if (!mc.player.getMainHandItem().is(StarfallRegistry.REPAIR_HAMMER.get())) return;

        if (mc.player.isShiftKeyDown()) {
            event.setCanceled(true);
            PacketDistributor.sendToServer(new C2SHammerModePayload(0, dir));
            return;
        }
        if (Screen.hasAltDown()) {
            S2CHammerStatePayload state = StarfallConstructionClientState.getHammerState();
            if ("line_wall".equals(state.modeId()) || "mine_spur".equals(state.modeId())) {
                event.setCanceled(true);
                PacketDistributor.sendToServer(new C2SHammerModePayload(4, dir));
            }
        }
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.screen != null) return;
        boolean holdingHammer = mc.player.getMainHandItem().is(StarfallRegistry.REPAIR_HAMMER.get());
        boolean holdingShovel = mc.player.getMainHandItem().is(StarfallRegistry.SAPPER_SHOVEL.get());
        S2CHammerStatePayload state = StarfallConstructionClientState.getHammerState();
        S2CShovelStatePayload sh = StarfallConstructionClientState.getShovelState();
        Direction facing = mc.player.getDirection();

        while (KEY_CYCLE_STYLE.consumeClick()) {
            if (holdingShovel) {
                if (mc.player.isShiftKeyDown()) {
                    PacketDistributor.sendToServer(new C2SShovelActionPayload(4, 0));
                } else {
                    PacketDistributor.sendToServer(new C2SShovelActionPayload(2, 1));
                }
                continue;
            }
            if (!holdingHammer) continue;
            if (mc.player.isShiftKeyDown()) {
                PacketDistributor.sendToServer(new C2SHammerModePayload(2, 0));
            } else {
                PacketDistributor.sendToServer(new C2SHammerModePayload(1, 1));
            }
        }
        while (KEY_HEIGHT_MODE.consumeClick()) {
            if (holdingHammer) {
                PacketDistributor.sendToServer(new C2SHammerModePayload(3, 1));
            }
        }
        while (KEY_NUDGE_FWD.consumeClick()) {
            if (holdingHammer && state.hasEndPos()) sendHorizontalNudge(facing);
        }
        while (KEY_NUDGE_BACK.consumeClick()) {
            if (holdingHammer && state.hasEndPos()) sendHorizontalNudge(facing.getOpposite());
        }
        while (KEY_NUDGE_RIGHT.consumeClick()) {
            if (holdingHammer && state.hasEndPos()) sendHorizontalNudge(facing.getClockWise());
        }
        while (KEY_NUDGE_LEFT.consumeClick()) {
            if (holdingHammer && state.hasEndPos()) sendHorizontalNudge(facing.getCounterClockWise());
        }
        while (KEY_NUDGE_UP.consumeClick()) {
            if (holdingHammer && state.hasEndPos()) PacketDistributor.sendToServer(new C2SHammerModePayload(5, 4));
        }
        while (KEY_NUDGE_DOWN.consumeClick()) {
            if (holdingHammer && state.hasEndPos()) PacketDistributor.sendToServer(new C2SHammerModePayload(5, 5));
        }
        while (KEY_CONFIRM.consumeClick()) {
            if (holdingHammer && state.hasEndPos()) {
                PacketDistributor.sendToServer(new C2SHammerModePayload(6, 0));
            } else if (holdingShovel && sh.nodes() != null && !sh.nodes().isEmpty()) {
                PacketDistributor.sendToServer(new C2SShovelActionPayload(5, 0));
            }
        }
    }

    private static void sendHorizontalNudge(Direction dir) {
        int code = switch (dir) {
            case EAST -> 0;
            case WEST -> 1;
            case SOUTH -> 2;
            case NORTH -> 3;
            default -> 0;
        };
        PacketDistributor.sendToServer(new C2SHammerModePayload(5, code));
    }
}
