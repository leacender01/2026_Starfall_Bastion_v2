package com.starfall.bastion.mixin;

import com.atsuishio.superbwarfare.data.gun.GunData;
import com.atsuishio.superbwarfare.data.gun.GunProp;
import com.atsuishio.superbwarfare.data.vehicle.DefaultVehicleData;
import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.atsuishio.superbwarfare.init.ModTags;
import com.atsuishio.superbwarfare.item.IVehicleInteract;
import com.starfall.bastion.logistics.ConvoyVehicleAccess;
import com.starfall.bastion.logistics.VehicleHooks;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.NameTagItem;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.function.Function;

@Mixin(value = VehicleEntity.class, priority = 1500, remap = false)
public abstract class SuperbWarfareVehicleMixin implements ConvoyVehicleAccess {
    @Unique
    private static final ThreadLocal<Entity.RemovalReason> STARFALL_REMOVE_REASON = new ThreadLocal<>();

    @Unique
    private static final EntityDataAccessor<Boolean> STARFALL_CONVOY_CTRL = SynchedEntityData.defineId(
            VehicleEntity.class, EntityDataSerializers.BOOLEAN
    );

    @Unique
    private static final EntityDataAccessor<Boolean> STARFALL_WARFRONT_CTRL = SynchedEntityData.defineId(
            VehicleEntity.class, EntityDataSerializers.BOOLEAN
    );

    @Shadow
    protected abstract int getInterpolationSteps();

    @Shadow
    protected abstract void setInterpolationSteps(int steps);

    @Shadow
    protected abstract double getXO();

    @Shadow
    protected abstract double getYO();

    @Shadow
    protected abstract double getZO();

    @Shadow
    protected abstract void checkSeatsSize();

    @Shadow
    protected abstract boolean canAddPassenger(Entity passenger);

    @Override
    public boolean starfall$isConvoyControlled() {
        VehicleEntity self = (VehicleEntity) (Object) this;
        return self.getEntityData().get(STARFALL_CONVOY_CTRL);
    }

    @Override
    public void starfall$setConvoyControlled(boolean controlled) {
        VehicleEntity self = (VehicleEntity) (Object) this;
        self.getEntityData().set(STARFALL_CONVOY_CTRL, controlled);
    }

    @Override
    public boolean starfall$isWarfrontControlled() {
        VehicleEntity self = (VehicleEntity) (Object) this;
        return self.getEntityData().get(STARFALL_WARFRONT_CTRL);
    }

    @Override
    public void starfall$setWarfrontControlled(boolean controlled) {
        VehicleEntity self = (VehicleEntity) (Object) this;
        self.getEntityData().set(STARFALL_WARFRONT_CTRL, controlled);
    }

    @Unique
    private boolean starfall$isAnyKinematicControlled() {
        return this.starfall$isConvoyControlled() || this.starfall$isWarfrontControlled();
    }

    @Inject(method = "defineSynchedData", at = @At("TAIL"))
    private void starfall$defineConvoyControlFlag(SynchedEntityData.Builder builder, CallbackInfo ci) {
        builder.define(STARFALL_CONVOY_CTRL, false);
        builder.define(STARFALL_WARFRONT_CTRL, false);
    }

    @Unique
    private boolean starfall$kinPinActive;

    @Unique
    private double starfall$kinPinX;

    @Unique
    private double starfall$kinPinY;

    @Unique
    private double starfall$kinPinZ;

    @Inject(
            method = "baseTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;baseTick()V",
                    shift = At.Shift.AFTER
            )
    )
    private void starfall$preBaseTickConvoyStep(CallbackInfo ci) {
        this.starfall$kinPinActive = false;
        VehicleEntity self = (VehicleEntity) (Object) this;
        if (!self.level().isClientSide && this.starfall$isAnyKinematicControlled()) {
            if (this.starfall$isConvoyControlled()) {
                VehicleHooks.onConvoyPreBaseTick(self);
            } else if (this.starfall$isWarfrontControlled()) {
                VehicleHooks.onWarfrontPreBaseTick(self);
            }
            if (self.isAlive() && this.starfall$isAnyKinematicControlled()) {
                this.starfall$kinPinX = self.getX();
                this.starfall$kinPinY = self.getY();
                this.starfall$kinPinZ = self.getZ();
                this.starfall$kinPinActive = true;
            }
        }
    }

    @Inject(method = "preventStacking", at = @At("HEAD"), cancellable = true)
    private void starfall$skipPreventStackingForKinematic(CallbackInfo ci) {
        if (this.starfall$isAnyKinematicControlled()) {
            ci.cancel();
        }
    }

    @Inject(method = "supportEntities", at = @At("HEAD"), cancellable = true)
    private void starfall$skipSupportEntitiesForKinematic(CallbackInfo ci) {
        if (this.starfall$isAnyKinematicControlled()) {
            ci.cancel();
        }
    }

    @Inject(method = "baseTick", at = @At("TAIL"))
    private void starfall$enforceKinematicPosAfterBaseTick(CallbackInfo ci) {
        if (!this.starfall$kinPinActive) return;
        this.starfall$kinPinActive = false;
        VehicleEntity self = (VehicleEntity) (Object) this;
        if (!self.level().isClientSide && self.isAlive() && this.starfall$isAnyKinematicControlled()) {
            if (Math.abs(self.getX() - this.starfall$kinPinX) > 1e-4
                    || Math.abs(self.getY() - this.starfall$kinPinY) > 1e-4
                    || Math.abs(self.getZ() - this.starfall$kinPinZ) > 1e-4) {
                self.setPos(this.starfall$kinPinX, this.starfall$kinPinY, this.starfall$kinPinZ);
                self.updateOBB();
                self.refreshBoundingBoxFromOBBs();
            }
        }
    }

    @Inject(method = "travel", at = @At("HEAD"), cancellable = true)
    private void starfall$skipTravelForKinematicConvoy(CallbackInfo ci) {
        if (this.starfall$isAnyKinematicControlled()) {
            ci.cancel();
        }
    }

    @Redirect(
            method = "baseTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/atsuishio/superbwarfare/data/vehicle/DefaultVehicleData;getGravity()D"
            )
    )
    private double starfall$zeroGravityForKinematicConvoy(DefaultVehicleData data) {
        return this.starfall$isAnyKinematicControlled() ? 0.0 : data.getGravity();
    }

    @Redirect(
            method = "baseTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/atsuishio/superbwarfare/entity/vehicle/base/VehicleEntity;move(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V"
            )
    )
    private void starfall$skipMoveForKinematicConvoy(VehicleEntity self, MoverType type, Vec3 motion) {
        if (!this.starfall$isAnyKinematicControlled()) {
            self.move(type, motion);
        }
    }

    @Redirect(
            method = "baseTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/atsuishio/superbwarfare/entity/vehicle/base/VehicleEntity;collideBlocks()V"
            )
    )
    private void starfall$skipCollideBlocksForKinematicConvoy(VehicleEntity self) {
        if (!this.starfall$isAnyKinematicControlled()) {
            self.collideBlocks();
        }
    }

    @Inject(method = "terrainCompact", at = @At("HEAD"), cancellable = true)
    private void starfall$skipTerrainCompactForKinematicConvoy(List<Vec3> positions, CallbackInfo ci) {
        if (this.starfall$isAnyKinematicControlled()) {
            ci.cancel();
        }
    }

    @Inject(method = "handleClientSync", at = @At("HEAD"), cancellable = true)
    private void starfall$matchedClientSyncForConvoy(CallbackInfo ci) {
        VehicleEntity self = (VehicleEntity) (Object) this;
        if (self.level().isClientSide && this.starfall$isAnyKinematicControlled()) {
            int steps = this.getInterpolationSteps();
            if (steps <= 0) {
                self.setDeltaMovement(0.0, 0.0, 0.0);
                self.setOnGround(true);
                ci.cancel();
                return;
            }
            double inv = 1.0 / (double) steps;
            double nx = self.getX() + (this.getXO() - self.getX()) * inv;
            double ny = self.getY() + (this.getYO() - self.getY()) * inv;
            double nz = self.getZ() + (this.getZO() - self.getZ()) * inv;
            float factor = 1.0f / (float) steps;
            float dYaw = Mth.wrapDegrees(self.getServerYaw() - self.getYRot());
            float dPitch = Mth.wrapDegrees(self.getServerPitch() - self.getXRot());
            self.setYRot(self.getYRot() + factor * dYaw);
            self.setXRot(self.getXRot() + factor * dPitch);
            self.setPos(nx, ny, nz);
            self.setDeltaMovement(0.0, 0.0, 0.0);
            self.setOnGround(true);
            this.setInterpolationSteps(steps - 1);
            ci.cancel();
        }
    }

    @Inject(method = "lerpTo", at = @At("TAIL"))
    private void starfall$crispLerpForKinematicConvoy(
            double x, double y, double z, float yRot, float xRot, int steps, CallbackInfo ci
    ) {
        if (this.starfall$isAnyKinematicControlled()) {
            this.setInterpolationSteps(3);
        }
    }

    @Inject(method = "canPlaceItem", at = @At("HEAD"), cancellable = true)
    private void starfall$banHeavyCratesInAircraft(int slot, ItemStack stack, CallbackInfoReturnable<Boolean> cir) {
        VehicleEntity self = (VehicleEntity) (Object) this;
        if (VehicleHooks.isAircraft(self) && VehicleHooks.isHeavyCrateStack(stack)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "remove", at = @At("HEAD"))
    private void starfall$captureRemoveReason(Entity.RemovalReason reason, CallbackInfo ci) {
        STARFALL_REMOVE_REASON.set(reason);
    }

    @Redirect(
            method = "remove",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/atsuishio/superbwarfare/entity/vehicle/base/VehicleEntity;spawnAtLocation(Lnet/minecraft/world/item/ItemStack;F)Lnet/minecraft/world/entity/item/ItemEntity;"
            )
    )
    private ItemEntity starfall$guardRemoveDrops(VehicleEntity self, ItemStack stack, float yOffset) {
        Entity.RemovalReason reason = STARFALL_REMOVE_REASON.get();
        if (VehicleHooks.shouldSuppressInventoryDropOnRemove(self, reason)) {
            return null;
        }
        // Suppress vanilla remove(KILLED) drop for ALL heavy crates so VehicleHooks.onVehicleDestroyedOrKilled drops them once without duplication
        if (reason == Entity.RemovalReason.KILLED && VehicleHooks.isHeavyCrateStack(stack)) {
            return null;
        }
        ItemEntity dropped = self.spawnAtLocation(stack, yOffset);
        VehicleHooks.protectSpawnedCrateDrop(dropped);
        return dropped;
    }

    @Inject(method = "remove", at = @At("RETURN"))
    private void starfall$clearRemoveReason(Entity.RemovalReason reason, CallbackInfo ci) {
        STARFALL_REMOVE_REASON.remove();
        if (reason == Entity.RemovalReason.KILLED) {
            VehicleHooks.onVehicleDestroyedOrKilled((Entity) (Object) this);
        }
    }

    @Inject(method = "afterShoot", at = @At("TAIL"))
    private void starfall$refundConvoyAmmoAfterShoot(GunData data, Vec3 target, CallbackInfo ci) {
        if (this.starfall$isAnyKinematicControlled() && data != null && !data.useBackpackAmmo()) {
            Integer costObj = data.get(GunProp.AMMO_COST_PER_SHOOT);
            int cost = costObj != null ? Math.max(1, costObj) : 1;
            data.ammo.add(cost);
        }
    }

    @Inject(method = "interact", at = @At("HEAD"), cancellable = true)
    private void starfall$guardConvoyAndCarryInteract(
            Player player, InteractionHand hand, CallbackInfoReturnable<InteractionResult> cir
    ) {
        if (player == null) return;
        // Client-side carry guard: prevent client visual driver-kick or boarding desync while player holds a heavy crate
        if (player.level().isClientSide && VehicleHooks.isPlayerCarryingCrateClient(player.getId())) {
            cir.setReturnValue(InteractionResult.CONSUME);
            return;
        }
        if (this.starfall$isWarfrontControlled()) {
            cir.setReturnValue(InteractionResult.CONSUME);
            return;
        }
        if (this.starfall$isConvoyControlled()) {
            ItemStack main = player.getMainHandItem();
            if (main.is(ModTags.Items.TOOLS_CROWBAR)
                    || main.getItem() instanceof IVehicleInteract
                    || main.getItem() instanceof NameTagItem) {
                cir.setReturnValue(InteractionResult.PASS);
                return;
            }
            if (player.isShiftKeyDown()) {
                cir.setReturnValue(InteractionResult.PASS);
            }
        }
    }

    @Inject(
            method = "interact",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/atsuishio/superbwarfare/entity/vehicle/base/VehicleEntity;getFirstPassenger()Lnet/minecraft/world/entity/Entity;",
                    ordinal = 1
            ),
            cancellable = true
    )
    private void starfall$preventFriendlyDriverEjectOnInteract(
            Player player, InteractionHand hand, CallbackInfoReturnable<InteractionResult> cir
    ) {
        VehicleEntity self = (VehicleEntity) (Object) this;
        Entity first = self.getFirstPassenger();
        if (!VehicleHooks.isProtectedFriendlyDriver(first, self)) {
            return;
        }
        // Keep Seat 0 friendly EasyNPC driver mounted on BOTH client & server; board open passenger seat (Seat 2 HMG on convoys)
        if (this.canAddPassenger(player)) {
            if (player instanceof FakePlayer) {
                cir.setReturnValue(InteractionResult.PASS);
                return;
            }
            player.setSprinting(false);
            if (!player.level().isClientSide) {
                cir.setReturnValue(player.startRiding(self) ? InteractionResult.CONSUME : InteractionResult.PASS);
                return;
            }
        }
        cir.setReturnValue(InteractionResult.PASS);
    }

    @Inject(method = "openMenu", at = @At("HEAD"), cancellable = true)
    private void starfall$blockConvoyVehicleMenu(Player player, CallbackInfo ci) {
        if (this.starfall$isAnyKinematicControlled()) {
            ci.cancel();
        }
    }

    @Inject(method = "changeSeat", at = @At("HEAD"), cancellable = true)
    private void starfall$lockProtectedSeats(Entity entity, int index, CallbackInfoReturnable<Boolean> cir) {
        VehicleEntity self = (VehicleEntity) (Object) this;
        if (this.starfall$isConvoyControlled()) {
            if (!VehicleHooks.isConvoyCrew(entity) && index != 2) {
                cir.setReturnValue(false);
            }
            return;
        }
        if (index == 0 && entity instanceof Player && VehicleHooks.isProtectedFriendlyDriver(self.getFirstPassenger(), self)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "getEntityIndexOverride", at = @At("RETURN"), cancellable = true)
    private void starfall$convoyClientServerSeatOverride(CallbackInfoReturnable<Function<Entity, Integer>> cir) {
        if (this.starfall$isWarfrontControlled()) {
            Function<Entity, Integer> existing = cir.getReturnValue();
            cir.setReturnValue(passenger -> {
                if (passenger == null || passenger instanceof Player) return -1;
                var tags = passenger.getTags();
                if (tags != null && !tags.isEmpty()) {
                    if (tags.contains("starfall_warfront_driver")) return 0;
                    if (tags.contains("starfall_wf_seat_1")) return 1;
                    if (tags.contains("starfall_wf_seat_2")) return 2;
                    if (tags.contains("starfall_wf_seat_3")) return 3;
                    if (tags.contains("starfall_wf_seat_4")) return 4;
                }
                if (passenger.level().isClientSide && existing != null) {
                    Integer idx = existing.apply(passenger);
                    if (idx != null && idx >= 0) return idx;
                }
                return -1;
            });
            return;
        }
        if (!this.starfall$isConvoyControlled()) {
            return;
        }
        Function<Entity, Integer> existing = cir.getReturnValue();
        cir.setReturnValue(passenger -> {
            if (passenger instanceof Player) {
                return 2;
            }
            if (existing != null) {
                Integer idx = existing.apply(passenger);
                if (idx != null && idx >= 0) {
                    return idx;
                }
            }
            if (passenger != null) {
                var tags = passenger.getTags();
                if (tags != null) {
                    if (tags.contains("starfall_convoy_driver")) return 0;
                    if (tags.contains("starfall_convoy_loader")) return 1;
                }
            }
            return -1;
        });
    }

    @Inject(method = "canAddPassenger", at = @At("HEAD"), cancellable = true)
    private void starfall$enforceConvoySeat2OnlyForPlayers(Entity passenger, CallbackInfoReturnable<Boolean> cir) {
        if (this.starfall$isWarfrontControlled() && passenger instanceof Player) {
            cir.setReturnValue(false);
            return;
        }
        if (!this.starfall$isConvoyControlled() || VehicleHooks.isConvoyCrew(passenger)) {
            return;
        }
        VehicleEntity self = (VehicleEntity) (Object) this;
        this.checkSeatsSize();
        List<Entity> ordered = self.getOrderedPassengers();
        boolean seat2Open = ordered != null && ordered.size() > 2 && ordered.get(2) == null;
        cir.setReturnValue(seat2Open);
    }

    @Inject(method = "destroy", at = @At("TAIL"))
    private void starfall$onCombatDestroy(CallbackInfo ci) {
        VehicleHooks.onVehicleDestroyedOrKilled((Entity) (Object) this);
    }
}
