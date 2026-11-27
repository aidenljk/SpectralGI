package dev.spectralgi.mixin;

import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Title screen: a button that opens the Spectral GI render queue (offline renders need no world). */
@Mixin(TitleScreen.class)
abstract class TitleMixin extends Screen {
    protected TitleMixin(Text title) { super(title); }

    @Inject(method = "method_25426", at = @At("TAIL"), remap = false)
    private void spectralgi$queueButton(CallbackInfo ci) {
        addDrawableChild(ButtonWidget.builder(dev.spectralgi.Lang.text("spectralgi.queue.open"),
                b -> dev.spectralgi.SpectralClient.openRenderQueue(this)).dimensions(4, 4, 120, 20).build());
        if (Boolean.getBoolean("spectralgi.qaTitleQueue")) dev.spectralgi.RenderQueue.qaColdStart();
        if (Boolean.getBoolean("spectralgi.qaQueueUi")) dev.spectralgi.QueueQa.start();
    }
}
