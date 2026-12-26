package dev.litmus.server.fabric.mixin;

import dev.litmus.server.fabric.LitmusServerMod;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keep vanilla death (drops, statistics and events), but not Carpet's heal and logout. */
@Pseudo
@Mixin(targets = "carpet.patches.EntityPlayerMPFake")
public abstract class ManagedFakeDeathMixin {
    // @Pseudo doesn't remap the selector: Mojang development and intermediary runtime names.
    @Inject(method = {"die", "method_6078"}, cancellable = true, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;die(Lnet/minecraft/world/damagesource/DamageSource;)V",
            shift = At.Shift.AFTER))
    private void litmus$awaitRespawn(DamageSource source, CallbackInfo ci) {
        if (LitmusServerMod.stopManagedBotOnDeath((ServerPlayer) (Object) this)) {
            ci.cancel();
        }
    }
}
