package dev.fluxkey.ime

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Differentiated eyes-free tactile grammar using modern Android VibrationEffect.Composition
 * with explicit hardware primitive capability probing, pre-allocated immutable effects (0 allocs/tap),
 * and API 33+ VibrationAttributes.USAGE_TOUCH.
 */
class HapticsEngine(context: Context) {
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private val hasLowTick: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        vibrator?.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK) == true
    private val hasTick: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        vibrator?.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK) == true
    private val hasClick: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        vibrator?.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK) == true
    private val hasThud: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        vibrator?.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_THUD) == true

    private val touchAttrs: VibrationAttributes? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        VibrationAttributes.Builder()
            .setUsage(VibrationAttributes.USAGE_TOUCH)
            .build()
    } else {
        null
    }

    private val tapEffect: VibrationEffect = when {
        hasLowTick && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.45f)
                .compose()
        hasTick && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.35f)
                .compose()
        else -> VibrationEffect.createOneShot(8L, 68)
    }

    private val autocorrectEffect: VibrationEffect = if (hasTick && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        VibrationEffect.startComposition()
            .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.35f)
            .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.55f, 24)
            .compose()
    } else {
        VibrationEffect.createOneShot(12L, 95)
    }

    private val deleteWordEffect: VibrationEffect = when {
        hasThud && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.72f)
                .compose()
        hasClick && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.75f)
                .compose()
        else -> VibrationEffect.createOneShot(18L, 145)
    }

    private val learnOrUndoEffect: VibrationEffect = if (hasClick && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        VibrationEffect.startComposition()
            .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.55f)
            .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.85f, 38)
            .compose()
    } else {
        VibrationEffect.createOneShot(20L, 160)
    }

    private val cursorTickEffect: VibrationEffect = when {
        hasLowTick && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.25f)
                .compose()
        else -> VibrationEffect.createOneShot(5L, 45)
    }

    var enabled: Boolean = true

    private fun play(effect: VibrationEffect) {
        if (!enabled) return
        val v = vibrator ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && touchAttrs != null) {
            v.vibrate(effect, touchAttrs)
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(effect)
        }
    }

    fun tap() = play(tapEffect)
    fun autocorrect() = play(autocorrectEffect)
    fun deleteWord() = play(deleteWordEffect)
    fun learnOrUndo() = play(learnOrUndoEffect)
    fun cursorTick() = play(cursorTickEffect)
}
