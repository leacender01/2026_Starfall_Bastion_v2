package com.starfall.bastion.logistics;

/**
 * Explicit duck-interface implemented on SuperbWarfare VehicleEntity via SuperbWarfareVehicleMixin
 * so AI convoy kinematic takeover is cleanly isolated from vanilla/modded isNoGravity() flags.
 */
public interface ConvoyVehicleAccess {
    boolean starfall$isConvoyControlled();

    void starfall$setConvoyControlled(boolean controlled);

    boolean starfall$isWarfrontControlled();

    void starfall$setWarfrontControlled(boolean controlled);
}
