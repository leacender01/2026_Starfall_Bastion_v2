package com.starfall.bastion.client;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.common.NeoForge;

public final class StarfallClientSetup {
    private StarfallClientSetup() {}

    public static void initClient(IEventBus modBus) {
        StarfallImeGuardClient.init();
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut ev) -> StarfallDownedClientState.clear());
    }
}
