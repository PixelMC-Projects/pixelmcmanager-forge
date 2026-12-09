package com.pixelmc.pixelmcmanager.mixin;

import com.mojang.authlib.GameProfile;
import com.pixelmc.pixelmcmanager.event.LoginAdmissionGate;

import net.minecraft.network.chat.Component;
import net.minecraft.server.players.PlayerList;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.net.SocketAddress;

@Mixin(PlayerList.class)
public abstract class PlayerListMixin {
    @Inject(method = "canPlayerLogin", at = @At("RETURN"), cancellable = true)
    private void pixelmcmanager$checkLoginAdmission(
            SocketAddress address, GameProfile profile, CallbackInfoReturnable<Component> cir) {
        if (cir.getReturnValue() != null) {
            return;
        }
        Component rejection = LoginAdmissionGate.checkLogin(profile);
        if (rejection != null) {
            cir.setReturnValue(rejection);
        }
    }
}
