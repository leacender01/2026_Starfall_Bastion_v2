package com.starfall.bastion.mixin;

import com.starfall.bastion.client.StarfallDownedClientState;
import com.starfall.bastion.core.DownedAndRelicManager;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Enforces prone crawl pose (Pose.SWIMMING -> 0.6m hitbox) for pure-Java downed players.
 */
@Mixin(value = Player.class, remap = false)
public abstract class PlayerPoseMixin {

    @Inject(method = "updatePlayerPose", at = @At("TAIL"))
    private void starfall$enforceDownedCrawlPose(CallbackInfo ci) {
        Player self = (Player) (Object) this;
        if (self == null) return;
        boolean downed = self.level().isClientSide()
                ? StarfallDownedClientState.isDowned(self.getUUID())
                : DownedAndRelicManager.isPlayerDownedServer(self.getUUID());
        if (downed) {
            if (self.getPose() != Pose.SWIMMING) {
                self.setPose(Pose.SWIMMING);
            }
            if (self.isSprinting()) {
                self.setSprinting(false);
            }
        }
    }
}
