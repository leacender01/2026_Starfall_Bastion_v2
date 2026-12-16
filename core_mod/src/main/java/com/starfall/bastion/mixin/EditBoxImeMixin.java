package com.starfall.bastion.mixin;

import com.starfall.bastion.util.TextNormalizer;
import net.minecraft.client.gui.components.EditBox;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(value = EditBox.class, remap = false)
public abstract class EditBoxImeMixin {

    @Shadow
    public abstract String getValue();

    @ModifyVariable(method = "charTyped", at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private char starfall$normalizeFullWidthChar(char codePoint) {
        return TextNormalizer.normalizeTypedChar(codePoint, this.getValue());
    }

    @ModifyVariable(method = "insertText", at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private String starfall$normalizeFullWidthInsert(String textToWrite) {
        return TextNormalizer.normalizeInsertedText(textToWrite, this.getValue());
    }
}
