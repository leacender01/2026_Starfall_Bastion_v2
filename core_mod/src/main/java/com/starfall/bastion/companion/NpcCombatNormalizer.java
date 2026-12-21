package com.starfall.bastion.companion;

import de.markusbordihn.easynpc.data.attribute.CombatAttributes;
import de.markusbordihn.easynpc.data.attribute.EntityAttributes;
import de.markusbordihn.easynpc.data.attribute.InteractionAttributes;
import de.markusbordihn.easynpc.data.attribute.MovementAttributes;
import de.markusbordihn.easynpc.data.objective.ObjectiveDataSet;
import de.markusbordihn.easynpc.entity.easynpc.data.AttributeDataCapable;
import de.markusbordihn.easynpc.entity.easynpc.data.ObjectiveDataCapable;
import net.minecraft.world.entity.Mob;

/**
 * Normalizes EasyNPC 7.21.0 immutable attribute Records & ObjectiveDataSet for Starfall units:
 * - Combat soldiers (friendly barracks, enemy warfront/garrison, companions, HVT): vulnerable to projectiles & melee,
 *   pushable (prevents stacking), movable, and stripped of EasyNPC's 300-tick LOOK_AT_* goal re-injection.
 * - Immortal service units (base merchants, convoy crew, mounted vehicle drivers): invulnerable, immovable,
 *   non-pushable, zero native look goals.
 */
public final class NpcCombatNormalizer {
    private NpcCombatNormalizer() {}

    public static void applyCombatSoldier(Mob mob) {
        if (mob == null) return;
        mob.setInvulnerable(false);
        mob.goalSelector.removeAllGoals(g -> true);
        mob.targetSelector.removeAllGoals(g -> true);

        if (mob instanceof AttributeDataCapable<?> adc) {
            EntityAttributes attrs = adc.getEntityAttributes();
            if (attrs == null) attrs = new EntityAttributes();

            CombatAttributes combat = attrs.getCombatAttributes();
            if (combat == null) combat = new CombatAttributes();
            combat = combat
                    .withIsInvulnerable(false)
                    .withIsAttackableByPlayers(true)
                    .withIsAttackableByMonsters(true)
                    .withIsAttackableByFactions(true);
            attrs.setCombatAttributes(combat);

            InteractionAttributes inter = attrs.getInteractionAttributes();
            if (inter == null) inter = new InteractionAttributes();
            inter = inter
                    .withCanBeHitByProjectile(true)
                    .withIsPushable(true)
                    .withPushEntities(true)
                    .withBlockVehicleMounting(false);
            attrs.setInteractionAttributes(inter);

            MovementAttributes move = attrs.getMovementAttributes();
            if (move == null) move = new MovementAttributes();
            move = move.withIsImmovable(false);
            attrs.setMovementAttributes(move);

            adc.setEntityAttributes(new EntityAttributes(attrs.createTag()));
        }

        if (mob instanceof ObjectiveDataCapable<?> odc) {
            odc.setObjectiveDataSet(new ObjectiveDataSet());
        }
    }

    public static void applyImmortalService(Mob mob) {
        if (mob == null) return;
        mob.setInvulnerable(true);
        mob.goalSelector.removeAllGoals(g -> true);
        mob.targetSelector.removeAllGoals(g -> true);

        if (mob instanceof AttributeDataCapable<?> adc) {
            EntityAttributes attrs = adc.getEntityAttributes();
            if (attrs == null) attrs = new EntityAttributes();

            CombatAttributes combat = attrs.getCombatAttributes();
            if (combat == null) combat = new CombatAttributes();
            combat = combat
                    .withIsInvulnerable(true)
                    .withIsAttackableByPlayers(false)
                    .withIsAttackableByMonsters(false)
                    .withIsAttackableByFactions(false);
            attrs.setCombatAttributes(combat);

            InteractionAttributes inter = attrs.getInteractionAttributes();
            if (inter == null) inter = new InteractionAttributes();
            inter = inter
                    .withCanBeHitByProjectile(false)
                    .withIsPushable(false)
                    .withPushEntities(false)
                    .withBlockVehicleMounting(false);
            attrs.setInteractionAttributes(inter);

            MovementAttributes move = attrs.getMovementAttributes();
            if (move == null) move = new MovementAttributes();
            move = move.withIsImmovable(true);
            attrs.setMovementAttributes(move);

            adc.setEntityAttributes(new EntityAttributes(attrs.createTag()));
        }

        if (mob instanceof ObjectiveDataCapable<?> odc) {
            odc.setObjectiveDataSet(new ObjectiveDataSet());
        }
    }
}
