package org.telegram.ui.Clips

import android.graphics.drawable.GradientDrawable
import android.view.HapticFeedbackConstants
import android.view.View
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.Components.blur3.BlurredBackgroundDrawableViewFactory
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable
import org.telegram.ui.Components.blur3.drawable.color.BlurredBackgroundColorProvider

internal fun dp(value: Int): Int = AndroidUtilities.dp(value.toFloat())
internal fun dp(value: Float): Int = AndroidUtilities.dp(value)

object ClipsGlass {

    fun darkPill(): BlurredBackgroundColorProvider = Preset(0x5C16161C, 0x3DFFFFFF, 0x1AFFFFFF, 0x38000000)

    fun joinUnjoined(): BlurredBackgroundColorProvider = Preset(0x4DFFFFFF, 0x55FFFFFF, 0x26FFFFFF, 0x28000000)

    fun joinJoined(): BlurredBackgroundColorProvider = Preset(0x3816161C, 0x44FFFFFF, 0x22FFFFFF, 0x20000000)

    fun toastPill(): BlurredBackgroundColorProvider = Preset(0x78181820, 0x40FFFFFF, 0x1CFFFFFF, 0x40000000)

    fun applyGlass(
        view: View,
        factory: BlurredBackgroundDrawableViewFactory?,
        provider: BlurredBackgroundColorProvider,
        radiusDp: Float,
    ): BlurredBackgroundDrawable? {
        if (factory != null) {
            return factory.create(view, provider).apply {
                setRadius(dp(radiusDp).toFloat())
                updateColors()
                view.background = this
            }
        }
        view.background = buildFallbackDrawable(provider, radiusDp)
        return null
    }

    fun updateGlassProvider(
        view: View,
        drawable: BlurredBackgroundDrawable?,
        provider: BlurredBackgroundColorProvider,
        radiusDp: Float,
    ) {
        if (drawable != null) {
            drawable.setColorProvider(provider)
            drawable.updateColors()
            view.invalidate()
            return
        }
        view.background = buildFallbackDrawable(provider, radiusDp)
    }

    fun performHaptic(view: View?, strong: Boolean) {
        if (view == null) return
        try {
            view.performHapticFeedback(
                if (strong) HapticFeedbackConstants.KEYBOARD_TAP else HapticFeedbackConstants.CLOCK_TICK,
                HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING,
            )
        } catch (_: Throwable) {
        }
    }

    private fun buildFallbackDrawable(provider: BlurredBackgroundColorProvider, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(provider.backgroundColor)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(maxOf(1, dp(0.6f)), provider.strokeColorTop)
        }

    private class Preset(
        private val bg: Int,
        private val strokeTop: Int,
        private val strokeBottom: Int,
        private val shadow: Int,
    ) : BlurredBackgroundColorProvider {
        override fun getShadowColor(): Int = shadow
        override fun getBackgroundColor(): Int = bg
        override fun getStrokeColorTop(): Int = strokeTop
        override fun getStrokeColorBottom(): Int = strokeBottom
    }
}
