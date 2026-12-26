package dev.litmus.server.fabric.mixin;

import carpet.helpers.TickSpeed;
import dev.litmus.server.fabric.LitmusServerMod;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Carpet keeps players ticking while paused. Managed fakes must follow simulation time. */
@Pseudo
@Mixin(targets = "carpet.patches.EntityPlayerMPFake")
public abstract class ManagedFakeTickMixin {
    // @Pseudo needs both the development and intermediary names. Keep server-level
    // commands and observations running, and let Carpet's requested steps through.
    @Inject(method = {"tick", "method_5773"}, at = @At("HEAD"), cancellable = true)
    private void litmus$freezeManagedPlayer(CallbackInfo ci) {
        if (TickSpeed.isPaused() && !TickSpeed.process_entities
                && LitmusServerMod.isManagedBot((ServerPlayer) (Object) this)) {
            ci.cancel();
        }
    }
}
