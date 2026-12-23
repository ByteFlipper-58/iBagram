package org.telegram.ui.Clips

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.Components.CubicBezierInterpolator
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.blur3.BlurredBackgroundDrawableViewFactory
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable
import kotlin.math.abs

class ClipsTopTabsView(context: Context) : FrameLayout(context) {

    fun interface OnTabSelectedListener {
        fun onTabSelected(index: Int, reselected: Boolean)
    }

    fun interface OnAddedLongPressListener {
        fun onAddedLongPress()
    }

    private val tabViews = arrayOfNulls<TextView>(2)
    private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x38FFFFFF }
    private val indicatorStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x28FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = maxOf(1f, AndroidUtilities.dpf2(0.5f))
    }
    private val indicatorRect = RectF()
    private val chevronDrawable: Drawable? = ContextCompat.getDrawable(context, R.drawable.clips_chevron_down_16)
        ?.mutate()
        ?.apply { setBounds(0, dp(0.5f), dp(14), dp(14.5f)) }

    var selectedTab: Int = 0
        private set
    private var indicatorPosition = 0f
    private var hasDropdownChevron = false
    private var animator: ValueAnimator? = null
    private var listener: OnTabSelectedListener? = null
    private var addedLongPressListener: OnAddedLongPressListener? = null
    private var glassDrawable: BlurredBackgroundDrawable? = null

    init {
        setWillNotDraw(false)
        val pad = dp(3)
        setPadding(pad, pad, pad, pad)
        background = GradientDrawable().apply {
            setColor(0x5C16161C)
            cornerRadius = dp(19f).toFloat()
            setStroke(maxOf(1, dp(0.6f)), 0x3DFFFFFF)
        }

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val labels = arrayOf(
            LocaleController.getString(R.string.ClipsForYou),
            LocaleController.getString(R.string.ClipsAdded),
        )
        for (i in 0..1) {
            val tv = TextView(context).apply {
                text = labels[i]
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                typeface = AndroidUtilities.bold()
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(154)
                gravity = Gravity.CENTER
                setPadding(dp(18), 0, dp(18), 0)
                minWidth = dp(82)
                compoundDrawablePadding = dp(4)
                setOnClickListener { selectTab(i, animated = true, notify = true) }
                if (i == 1) {
                    setOnLongClickListener {
                        addedLongPressListener?.let { cb ->
                            ClipsGlass.performHaptic(this@ClipsTopTabsView, true)
                            cb.onAddedLongPress()
                            return@setOnLongClickListener true
                        }
                        false
                    }
                }
            }
            tabViews[i] = tv
            row.addView(tv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 32, Gravity.CENTER_VERTICAL))
        }
        addView(row, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 32, Gravity.CENTER))
        updateTextColors()
    }

    fun setupGlass(factory: BlurredBackgroundDrawableViewFactory?) {
        glassDrawable = ClipsGlass.applyGlass(this, factory, ClipsGlass.darkPill(), 19f)
    }

    fun setOnTabSelectedListener(listener: OnTabSelectedListener?) {
        this.listener = listener
    }

    fun setOnAddedLongPressListener(listener: OnAddedLongPressListener?) {
        this.addedLongPressListener = listener
    }

    fun setAddedLabel(label: String, showChevron: Boolean) {
        val addedTab = tabViews[1] ?: return
        val textChanged = !TextUtils.equals(addedTab.text, label)
        val chevronChanged = hasDropdownChevron != showChevron
        if (!textChanged && !chevronChanged) return

        hasDropdownChevron = showChevron
        addedTab.text = label
        addedTab.setPadding(dp(18), 0, if (showChevron) dp(13) else dp(18), 0)
        addedTab.setCompoundDrawablesRelative(null, null, if (showChevron) chevronDrawable else null, null)
        updateTextColors()
        requestLayout()
        invalidate()
    }

    fun selectTab(index: Int, animated: Boolean, notify: Boolean) {
        val clamped = if (index == 1) 1 else 0
        val reselected = clamped == selectedTab
        selectedTab = clamped
        if (notify) ClipsGlass.performHaptic(this, false)

        animator?.cancel()
        animator = null
        if (animated) {
            animator = ValueAnimator.ofFloat(indicatorPosition, clamped.toFloat()).apply {
                duration = 260L
                interpolator = CubicBezierInterpolator.EASE_OUT_QUINT
                addUpdateListener { a ->
                    indicatorPosition = a.animatedValue as Float
                    updateTextColors()
                    invalidate()
                }
                start()
            }
        } else {
            indicatorPosition = clamped.toFloat()
            updateTextColors()
            invalidate()
        }
        if (notify) listener?.onTabSelected(clamped, reselected)
    }

    private fun updateTextColors() {
        for (i in 0..1) {
            val active = 1f - minOf(1f, abs(indicatorPosition - i))
            val alpha = (0xB0 + (0xFF - 0xB0) * active).toInt()
            val color = Color.argb(alpha, 255, 255, 255)
            tabViews[i]?.setTextColor(color)
            if (i == 1) {
                chevronDrawable?.colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
            }
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        val t0 = tabViews[0]
        val t1 = tabViews[1]
        if (t0 != null && t1 != null && t0.width > 0 && t1.width > 0) {
            val p = indicatorPosition
            val left = paddingLeft + AndroidUtilities.lerp(t0.left.toFloat(), t1.left.toFloat(), p)
            val right = paddingLeft + AndroidUtilities.lerp(t0.right.toFloat(), t1.right.toFloat(), p)
            val top = paddingTop.toFloat()
            val bottom = (height - paddingBottom).toFloat()
            val r = (bottom - top) / 2f
            indicatorRect.set(left, top, right, bottom)
            canvas.drawRoundRect(indicatorRect, r, r, indicatorPaint)
            canvas.drawRoundRect(indicatorRect, r, r, indicatorStrokePaint)
        }
        super.dispatchDraw(canvas)
    }
}
