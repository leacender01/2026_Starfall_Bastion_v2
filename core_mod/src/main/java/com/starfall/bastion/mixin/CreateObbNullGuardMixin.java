package com.starfall.bastion.mixin;

import com.simibubi.create.content.contraptions.ContraptionCollider;
import com.simibubi.create.foundation.collision.CollisionList;
import com.simibubi.create.foundation.collision.ContinuousOBBCollider;
import com.simibubi.create.foundation.collision.OrientedBB;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.concurrent.atomic.AtomicInteger;

@Mixin(value = ContraptionCollider.class, remap = false)
public abstract class CreateObbNullGuardMixin {
    private static final Logger STARFALL_OBB_LOG = LoggerFactory.getLogger("StarfallCreateObbGuard");
    private static final AtomicInteger STARFALL_SUPPRESSED = new AtomicInteger(0);

    @Redirect(
            method = "collideEntities(Lcom/simibubi/create/content/contraptions/AbstractContraptionEntity;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/simibubi/create/foundation/collision/ContinuousOBBCollider;collideMany(Lcom/simibubi/create/foundation/collision/CollisionList;Lcom/simibubi/create/foundation/collision/CollisionList;Lcom/simibubi/create/foundation/collision/OrientedBB;Lnet/minecraft/world/phys/Vec3;FZ)Lcom/simibubi/create/foundation/collision/ContinuousOBBCollider$CollisionResponse;"
            ),
            remap = false
    )
    private static ContinuousOBBCollider.CollisionResponse starfall$safeCollideMany(
            CollisionList collidableBBs,
            CollisionList denseViableColliders,
            OrientedBB obb,
            Vec3 motion,
            float entityMaxStep,
            boolean doHorizontalPass
    ) {
        if (obb == null || motion == null
                || !Double.isFinite(motion.x) || !Double.isFinite(motion.y) || !Double.isFinite(motion.z)) {
            return starfall$emptyResponse();
        }
        try {
            return ContinuousOBBCollider.collideMany(
                    collidableBBs, denseViableColliders, obb, motion, entityMaxStep, doHorizontalPass
            );
        } catch (NullPointerException npe) {
            int count = STARFALL_SUPPRESSED.incrementAndGet();
            if (count == 1 || (count % 200) == 0) {
                STARFALL_OBB_LOG.warn(
                        "[StarfallBastion] Guarded Create ContinuousOBBCollider null mf.axis NPE (suppressed #{})",
                        count
                );
            }
            return starfall$emptyResponse();
        }
    }

    private static ContinuousOBBCollider.CollisionResponse starfall$emptyResponse() {
        ContinuousOBBCollider.CollisionResponse out = new ContinuousOBBCollider.CollisionResponse();
        out.surfaceCollision = false;
        out.collisionResponse = Vec3.ZERO;
        out.normal = Vec3.ZERO;
        out.location = Vec3.ZERO;
        out.temporalResponse = 1.0D;
        return out;
    }
}
