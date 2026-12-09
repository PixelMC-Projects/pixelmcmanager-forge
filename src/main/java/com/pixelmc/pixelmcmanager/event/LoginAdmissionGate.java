package com.pixelmc.pixelmcmanager.event;

import com.mojang.authlib.GameProfile;
import com.pixelmc.pixelmcmanager.bridge.BridgeAgent;
import com.pixelmc.pixelmcmanager.maintenance.MaintenanceScheduler;
import com.pixelmc.pixelmcmanager.maintenance.StopServerScheduler;
import com.pixelmc.pixelmcmanager.restart.IdleRestartScheduler;
import com.pixelmc.pixelmcmanager.whitelist.WhitelistGate;

import net.minecraft.network.chat.Component;

/**
 * Evaluates server join restrictions during login handshake before player entities, saves,
 * advancements, or join broadcasts are created.
 */
public final class LoginAdmissionGate {
    private static volatile LoginAdmissionGate active;

    private final StopServerScheduler stopServerScheduler;
    private final BridgeAgent bridge;
    private final IdleRestartScheduler restartScheduler;
    private final MaintenanceScheduler maintenanceScheduler;
    private final WhitelistGate whitelistGate;

    public LoginAdmissionGate(
            StopServerScheduler stopServerScheduler,
            BridgeAgent bridge,
            IdleRestartScheduler restartScheduler,
            MaintenanceScheduler maintenanceScheduler,
            WhitelistGate whitelistGate) {
        this.stopServerScheduler = stopServerScheduler;
        this.bridge = bridge;
        this.restartScheduler = restartScheduler;
        this.maintenanceScheduler = maintenanceScheduler;
        this.whitelistGate = whitelistGate;
    }

    public static void install(LoginAdmissionGate gate) {
        active = gate;
    }

    public static Component checkLogin(GameProfile profile) {
        LoginAdmissionGate gate = active;
        if (gate == null) {
            return null;
        }
        return gate.evaluate(profile);
    }

    public Component evaluate(GameProfile profile) {
        if (stopServerScheduler != null) {
            Component rejection = stopServerScheduler.checkJoinRejection();
            if (rejection != null) {
                return rejection;
            }
        }
        if (bridge != null) {
            Component rejection = bridge.checkMobileJoinRejection();
            if (rejection != null) {
                return rejection;
            }
        }
        if (restartScheduler != null) {
            Component rejection = restartScheduler.checkRestartJoinRejection();
            if (rejection != null) {
                return rejection;
            }
        }
        if (maintenanceScheduler != null) {
            Component rejection = maintenanceScheduler.checkMaintenanceJoinRejection();
            if (rejection != null) {
                return rejection;
            }
        }
        if (whitelistGate != null) {
            return whitelistGate.checkJoinRejection(profile);
        }
        return null;
    }
}
