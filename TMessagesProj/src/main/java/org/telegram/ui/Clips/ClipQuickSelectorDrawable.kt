package org.telegram.ui.Clips

import android.animation.Animator
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Property
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import androidx.core.math.MathUtils
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.DialogObject
import org.telegram.messenger.Emoji
import org.telegram.messenger.ImageReceiver
import org.telegram.messenger.MessagesController
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.messenger.UserObject
import org.telegram.ui.Components.AnimationProperties
import org.telegram.ui.Components.AvatarDrawable
import org.telegram.ui.Components.CubicBezierInterpolator
import org.telegram.ui.Components.quickforward.BlurVisibilityDrawable
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Unified Telegram Quick-Share metaball selector engine powering both:
 * 1) Heart long-press Quick Reactions (6 bouncy emoji slots with hover lift + halo)
 * 2) Share long-press Quick Contacts (up to 5 avatars + floating blurred name pill)
 *
 * Shares the exact metaball path geometry, jump/tilt anchor animation, staggered pop-in,
 * BlurVisibilityDrawable dissolve, and smooth quadratic Bezier fly-back with zero code duplication.
 */
class ClipQuickSelectorDrawable(
    private val parent: ClipQuickSelectorOverlay,
    private val anchorView: View,
    private val anchorIconDrawable: Drawable?,
    private val setAnchorHidden: (Boolean) -> Unit,
    private val itemRadiusDp: Int,
    private val gapDp: Int,
    private val paddingHDp: Int,
    private val paddingVDp: Int,
    private val cells: List<SlotCell>,
    private val onCommitSelection: (index: Int, impactX: Float, impactY: Float) -> Unit,
    private val onFinish: () -> Unit,
) : Drawable(), Animator.AnimatorListener {

    interface SlotCell {
        val selectedFactor: Float
        fun bindHost(drawable: ClipQuickSelectorDrawable)
        fun drawSlot(
            canvas: Canvas,
            hardMinX: Float,
            hardMaxX: Float,
            softMinX: Float,
            softMaxX: Float,
            cx: Float,
            cy: Float,
            radius: Float,
            alpha: Float,
            hideBecauseFlying: Boolean,
        )
        fun drawFlying(canvas: Canvas, cx: Float, cy: Float, radius: Float, alpha: Float)
        fun flyStartYOffset(): Float = 0f
        fun flyStartRadius(baseRadiusPx: Float): Float = baseRadiusPx
        fun setSelected(selected: Boolean, animated: Boolean)
        fun setFullVisible(fullVisible: Boolean, animated: Boolean)
        fun recycle()
    }

    private val itemSizeDp = itemRadiusDp * 2
    private val bubbleHeightDp = itemSizeDp + paddingVDp * 2

    private val tmpRectF = RectF()
    private val tmpRect = Rect()
    private val tmpCoords = IntArray(2)

    private val paintBubbleBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintBubbleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f).toFloat()
        color = 0x28FFFFFF
    }

    private val shaderMatrix = Matrix()
    private val path = Path()
    private val linearGradient: LinearGradient

    private val bubbleStart = RectF()
    private val buttonCurrent = RectF()
    private val bubbleCurrent = RectF()
    private val ballLeft = RectF()
    private val ballRight = RectF()

    private val shadowDrawable: Drawable? = ContextCompat.getDrawable(parent.context, R.drawable.reactions_bubble_shadow)
        ?.mutate()
        ?.apply { colorFilter = PorterDuffColorFilter(0xB8000000.toInt(), PorterDuff.Mode.MULTIPLY) }

    private var bubbleOffset = 0f
    private var openProgress = 0f
    private var closeProgress = 0f

    private var openAnimationCompleted = false
    private var closeAnimationCompleted = false
    private var closeAnimationStarted = false
    private var closeAnimationDrawable: BlurVisibilityDrawable? = null

    private var ballsAllowed = true
    var selectedIndex = -1
        private set
    private var selectionCommitted = false
    private var isReady = false
    var isDestroyed = false
        private set

    private val openAnimation: ObjectAnimator = ObjectAnimator.ofFloat(this, OPEN_FACTOR, 1f).setDuration(OPEN_DURATION.toLong())
    private val closeAnimation: ObjectAnimator = ObjectAnimator.ofFloat(this, CLOSE_FACTOR, 1f).setDuration(CLOSE_DURATION.toLong())

    init {
        cells.forEach { it.bindHost(this) }
        val bubbleColor = 0xF01C1D24.toInt()
        linearGradient = LinearGradient(
            0f, 0f, 0f, dp(100f).toFloat(),
            intArrayOf(bubbleColor, bubbleColor and 0x00FFFFFF),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        paintBubbleBg.shader = linearGradient

        setAnchorHidden(true)
        parent.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)

        openAnimation.interpolator = Interpolators.LINEAR
        openAnimation.addListener(this)
        closeAnimation.interpolator = Interpolators.LINEAR
        closeAnimation.addListener(this)
    }

    val isActive: Boolean
        get() = !closeAnimationStarted && !isDestroyed

    private fun getBubbleWidth(): Int {
        if (cells.isEmpty()) return dp(bubbleHeightDp.toFloat())
        return dp(((itemSizeDp + gapDp) * cells.size - gapDp + paddingHDp * 2).toFloat())
    }

    fun isPointNearBubble(localX: Float, localY: Float): Boolean =
        localX >= bubbleCurrent.left - dp(12) &&
            localX <= bubbleCurrent.right + dp(12) &&
            localY >= bubbleCurrent.top - dp(44) &&
            localY <= bubbleCurrent.bottom + dp(20)

    private fun calculateCoords() {
        anchorView.getLocationInWindow(tmpCoords)
        val x1 = tmpCoords[0]
        val y1 = tmpCoords[1]
        parent.getLocationInWindow(tmpCoords)
        val x2 = tmpCoords[0]
        val y2 = tmpCoords[1]

        val r = dp(16f).toFloat()
        val buttonCx = (x1 - x2) + anchorView.width / 2f
        val buttonCy = (y1 - y2) + anchorView.height / 2f
        bubbleStart.set(buttonCx - r, buttonCy - r, buttonCx + r, buttonCy + r)

        val padding = dp(10f).toFloat()
        val parentW = parent.measuredWidth.toFloat()
        bubbleOffset = when {
            bubbleStart.right + dp(48) + padding > parentW -> maxOf(0f, parentW - padding - bubbleStart.right)
            bubbleStart.right + dp(48) - getBubbleWidth() - padding < 0 -> maxOf(0f, padding + getBubbleWidth() - bubbleStart.right)
            else -> dp(48f).toFloat()
        }
    }

    private fun prepare() {
        calculateCoords()
        calculateOpeningPositions()
        openAnimation.start()
        isReady = true
    }

    fun onTouchMoveLocal(localX: Float, localY: Float) {
        if (closeAnimationStarted || isDestroyed || openProgress < 0.42f || cells.isEmpty()) return
        val x = localX - bubbleCurrent.left
        val y = localY - bubbleCurrent.top
        val insideY = y > -dp(48) && y < bubbleCurrent.height() + dp(26)
        val insideX = x >= -dp(10) && x <= bubbleCurrent.width() + dp(10)
        val index = if (insideX && insideY) {
            val raw = floor((x - (dp(paddingHDp.toFloat()) - dp(gapDp.toFloat()) / 2f)) / dp((itemSizeDp + gapDp).toFloat())).toInt()
            MathUtils.clamp(raw, 0, cells.size - 1)
        } else {
            -1
        }
        setIndex(index)
    }

    fun hitTestLocal(localX: Float, localY: Float): Int {
        if (cells.isEmpty()) return -1
        val x = localX - bubbleCurrent.left
        val y = localY - bubbleCurrent.top
        if (x < -dp(8) || x > bubbleCurrent.width() + dp(8) || y <= -dp(28) || y >= bubbleCurrent.height() + dp(16)) {
            return -1
        }
        val raw = floor((x - (dp(paddingHDp.toFloat()) - dp(gapDp.toFloat()) / 2f)) / dp((itemSizeDp + gapDp).toFloat())).toInt()
        return MathUtils.clamp(raw, 0, cells.size - 1)
    }

    fun selectAndClose(index: Int) {
        if (closeAnimationStarted || isDestroyed) return
        if (index in cells.indices) {
            selectedIndex = index
            for (i in cells.indices) {
                cells[i].setSelected(i == index, false)
                cells[i].setFullVisible(i == index, false)
            }
        } else {
            selectedIndex = -1
        }
        close(selectedIndex != -1)
    }

    fun close(commitSelection: Boolean) {
        if (closeAnimationStarted || isDestroyed) return
        if (!commitSelection) selectedIndex = -1
        closeAnimationStarted = true

        if (!openAnimationCompleted) {
            openAnimationCompleted = true
            openAnimation.cancel()
            setAnchorHidden(false)
        }

        if (openProgress >= 0.42f && bubbleCurrent.width() > dp(16) && bubbleCurrent.height() > dp(16) && !isDestroyed) {
            closeAnimationDrawable = BlurVisibilityDrawable { canvas, alpha ->
                canvas.save()
                canvas.translate(-bubbleCurrent.left, -bubbleCurrent.top + dp(BLUR_TOP_EXTRA_DP.toFloat()))
                drawInternal(canvas, alpha, renderToBlurBuffer = true)
                canvas.restore()
            }.apply {
                render(
                    maxOf(1, ceil(bubbleCurrent.width()).toInt()),
                    maxOf(1, ceil(bubbleCurrent.height() + dp(BLUR_TOP_EXTRA_DP.toFloat())).toInt()),
                    dp(BLUR_RADIUS_DP.toFloat()),
                    4f,
                )
            }
        }
        closeAnimation.start()
        invalidateSelf()
    }

    fun destroy() {
        setAnchorHidden(false)
        if (!isDestroyed) {
            isDestroyed = true
            openAnimation.cancel()
            closeAnimation.cancel()
            commitSelectionIfNeeded()
            closeAnimationDrawable?.recycle()
            closeAnimationDrawable = null
            cells.forEach { it.recycle() }
        }
    }

    private fun commitSelectionIfNeeded() {
        if (!selectionCommitted && selectedIndex in cells.indices) {
            selectionCommitted = true
            onCommitSelection(selectedIndex, bubbleStart.centerX(), bubbleStart.centerY())
        }
    }

    override fun draw(canvas: Canvas) = drawInternal(canvas, 255, renderToBlurBuffer = false)

    private fun drawInternal(canvas: Canvas, alphaValue: Int, renderToBlurBuffer: Boolean) {
        if (!isReady) prepare()
        if (isDestroyed) return

        val blurDrawable = closeAnimationDrawable
        if (blurDrawable != null && !renderToBlurBuffer) {
            blurDrawable.setBounds(
                bubbleCurrent.left.toInt(),
                (bubbleCurrent.top - dp(BLUR_TOP_EXTRA_DP.toFloat())).toInt(),
                bubbleCurrent.right.toInt(),
                bubbleCurrent.bottom.toInt(),
            )
            blurDrawable.alpha = ((1f - Interpolators.closeAlpha.getInterpolation(closeProgress)) * 255).toInt()
            blurDrawable.draw(canvas)

            if (selectedIndex in cells.indices) {
                val cell = cells[selectedIndex]
                val flyAlpha = 1f - Interpolators.closeItemAlpha.getInterpolation(closeProgress)
                val t = Interpolators.closeItemPosition.getInterpolation(closeProgress)

                val x1 = getCellCenterX(selectedIndex)
                val y1 = bubbleCurrent.centerY() + cell.flyStartYOffset()
                val x2 = bubbleStart.centerX()
                val y2 = bubbleStart.centerY()
                val x3 = (x1 + x2) / 2f
                val y3 = minOf(y1, y2) - dp(CLOSE_JUMP_HEIGHT_DP.toFloat())

                val inv = 1f - t
                val ctrlX = 2f * x3 - 0.5f * (x1 + x2)
                val ctrlY = 2f * y3 - 0.5f * (y1 + y2)
                val x = inv * inv * x1 + 2f * inv * t * ctrlX + t * t * x2
                val y = inv * inv * y1 + 2f * inv * t * ctrlY + t * t * y2
                val r = fromTo(cell.flyStartRadius(dp(itemRadiusDp.toFloat()).toFloat()), dp(12.5f).toFloat(), t)

                cell.drawFlying(canvas, x, y, r, flyAlpha)
            }
            return
        }

        val alpha = if (!renderToBlurBuffer) (1f - closeProgress) else alphaValue / 255f
        val ms = fromTo(0.3f, 0.075f, Interpolators.bgScale.getInterpolation(openProgress))
        shaderMatrix.reset()
        shaderMatrix.setScale(ms, ms)
        shaderMatrix.postTranslate(0f, bubbleCurrent.bottom)
        linearGradient.setLocalMatrix(shaderMatrix)
        paintBubbleBg.alpha = (Interpolators.bgOpacity.getInterpolation(openProgress) * 255 * alpha).toInt()

        shadowDrawable?.let { shadow ->
            tmpRectF.set(bubbleCurrent)
            tmpRectF.inset(-dp(8f).toFloat(), -dp(8f).toFloat())
            tmpRectF.round(tmpRect)
            shadow.alpha = (alpha * 255).toInt()
            shadow.bounds = tmpRect
            shadow.draw(canvas)
        }

        if (ballsAllowed && !openAnimationCompleted) {
            canvas.drawPath(path, paintBubbleBg)
        } else {
            val r1 = minOf(bubbleCurrent.width(), bubbleCurrent.height()) / 2f
            val r2 = minOf(buttonCurrent.width(), buttonCurrent.height()) / 2f
            canvas.drawRoundRect(bubbleCurrent, r1, r1, paintBubbleBg)
            if (!openAnimationCompleted) canvas.drawRoundRect(buttonCurrent, r2, r2, paintBubbleBg)
        }

        if (openProgress > 0.55f) {
            val strokeFactor = MathUtils.clamp((openProgress - 0.55f) / 0.45f, 0f, 1f)
            paintBubbleStroke.alpha = (0x28 * strokeFactor * alpha).toInt()
            val r1 = minOf(bubbleCurrent.width(), bubbleCurrent.height()) / 2f
            canvas.drawRoundRect(bubbleCurrent, r1, r1, paintBubbleStroke)
        }

        if (!openAnimationCompleted && anchorIconDrawable != null) {
            val rot = Interpolators.buttonRotationUp.getInterpolation(openProgress) -
                Interpolators.buttonRotationDown.getInterpolation(openProgress)
            val degrees = rot * -40f
            val half = dp(26) / 2
            val cx = buttonCurrent.centerX().toInt()
            val cy = buttonCurrent.centerY().toInt()
            canvas.save()
            canvas.rotate(degrees, cx.toFloat(), cy.toFloat())
            anchorIconDrawable.alpha = (alpha * 255).toInt()
            anchorIconDrawable.setBounds(cx - half, cy - half, cx + half, cy + half)
            anchorIconDrawable.draw(canvas)
            canvas.restore()
        }

        val radiusOffset = dp(2f) * Interpolators.itemOvershootCancel.getInterpolation(openProgress)
        val radiusNear = dp((itemSizeDp + 2).toFloat()) * Interpolators.item1.getInterpolation(openProgress) / 2f - radiusOffset
        val radiusMid = dp((itemSizeDp + 2).toFloat()) * Interpolators.item2.getInterpolation(openProgress) / 2f - radiusOffset
        val radiusFar = dp((itemSizeDp + 2).toFloat()) * Interpolators.item3.getInterpolation(openProgress) / 2f - radiusOffset

        val hardMinX = dp(TEXT_PADDING_EXTERNAL_DP.toFloat()).toFloat()
        val hardMaxX = parent.measuredWidth - hardMinX
        for (pass in 0..1) {
            for (i in cells.indices) {
                if ((pass == 0 && i == selectedIndex) || (pass == 1 && i != selectedIndex)) continue
                val distFromRight = (cells.size - 1) - i
                val radius = when {
                    distFromRight <= 1 -> radiusNear
                    distFromRight <= 3 -> radiusMid
                    else -> radiusFar
                }
                if (radius <= 0.5f) continue
                cells[i].drawSlot(
                    canvas = canvas,
                    hardMinX = hardMinX,
                    hardMaxX = hardMaxX,
                    softMinX = bubbleCurrent.left,
                    softMaxX = bubbleCurrent.right,
                    cx = getCellCenterX(i),
                    cy = bubbleCurrent.centerY(),
                    radius = radius,
                    alpha = alpha,
                    hideBecauseFlying = i == selectedIndex && closeAnimationStarted,
                )
            }
        }
    }

    private fun getCellCenterX(index: Int): Float {
        val offset = index - (cells.size / 2f - 0.5f)
        return bubbleCurrent.centerX() + dp((itemSizeDp + gapDp).toFloat()) * offset
    }

    private fun calculateOpeningPositions() {
        val overshoot = 1f - Interpolators.overshootCancel.getInterpolation(openProgress)
        val buttonJump = (Interpolators.buttonJumpUp.getInterpolation(openProgress) -
            Interpolators.buttonJumpDown.getInterpolation(openProgress)) * dp(13)
        buttonCurrent.set(bubbleStart)
        buttonCurrent.offset(0f, -buttonJump)

        val bubbleHalfHeight = fromTo(
            buttonCurrent.height(),
            dp(bubbleHeightDp.toFloat()) + dp(2) * overshoot,
            Interpolators.heightExpansion.getInterpolation(openProgress),
        ) / 2f

        val bubbleWidth = maxOf(
            fromTo(
                buttonCurrent.width(),
                getBubbleWidth() + dp(10) * overshoot,
                Interpolators.widthExpansion.getInterpolation(openProgress),
            ),
            bubbleHalfHeight * 2f,
        )

        val bubbleRight = bubbleStart.centerX() + bubbleHalfHeight +
            minOf(dp(-12) + bubbleOffset, (bubbleWidth - maxOf(buttonCurrent.width(), bubbleHalfHeight * 2f)) / 2f) *
            Interpolators.widthExpansion.getInterpolation(openProgress)

        val targetCY = bubbleStart.bottom - bubbleHalfHeight - 1f -
            (dp(44) + dp(6) * overshoot) * Interpolators.bubbleY.getInterpolation(openProgress)
        val bubbleCY = maxOf(dp(56) + bubbleHalfHeight, targetCY)

        bubbleCurrent.set(bubbleRight - bubbleWidth, bubbleCY - bubbleHalfHeight, bubbleRight, bubbleCY + bubbleHalfHeight)

        if (ballsAllowed && !openAnimationCompleted) {
            val radSg = fromTo(dp(5f).toFloat(), dp(3f).toFloat(), Interpolators.ballsRadius.getInterpolation(openProgress))
            var ncy = bubbleCurrent.bottom + radSg
            val dx = findOtherLeg((buttonCurrent.width() / 2f + radSg).toDouble(), abs(ncy - buttonCurrent.centerY()).toDouble()).toFloat()
            var ncx = buttonCurrent.centerX() - dx

            val ballLeftOnCircle = ncx < bubbleCurrent.left + bubbleCurrent.height() / 2f
            if (ballLeftOnCircle) {
                val f = findIntersectionWithGravity(
                    buttonCurrent.centerX(), buttonCurrent.centerY(), buttonCurrent.height() / 2f + radSg,
                    bubbleCurrent.left + bubbleCurrent.height() / 2f, bubbleCurrent.centerY(), bubbleCurrent.height() / 2f + radSg,
                    left = true,
                )
                if (f != null) {
                    ncx = f.x
                    ncy = f.y
                } else {
                    ballsAllowed = false
                }
            }
            ballLeft.set(ncx - radSg, ncy - radSg, ncx + radSg, ncy + radSg)

            ncy = bubbleCurrent.bottom + radSg
            ncx = buttonCurrent.centerX() + dx
            val ballRightOnCircle = ncx > bubbleCurrent.right - bubbleCurrent.height() / 2f
            if (ballRightOnCircle) {
                val f = findIntersectionWithGravity(
                    buttonCurrent.centerX(), buttonCurrent.centerY(), buttonCurrent.height() / 2f + radSg,
                    bubbleCurrent.right - bubbleCurrent.height() / 2f, bubbleCurrent.centerY(), bubbleCurrent.height() / 2f + radSg,
                    left = false,
                )
                if (f != null) {
                    ncx = f.x
                    ncy = f.y
                } else {
                    ballsAllowed = false
                }
            }
            ballRight.set(ncx - radSg, ncy - radSg, ncx + radSg, ncy + radSg)

            val bdx = abs(ballLeft.centerX() - ballRight.centerX())
            val bdy = abs(ballLeft.centerY() - ballRight.centerY())
            if (sqrt((bdx * bdx + bdy * bdy).toDouble()) <= (ballLeft.width() + ballRight.width()) / 2f) {
                ballsAllowed = false
            }
            if (ballsAllowed) {
                buildPath(ballLeftOnCircle, ballRightOnCircle)
            }
        }
    }

    private fun setIndex(index: Int) {
        if (selectedIndex == index) return
        if (index != -1) {
            parent.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)
        }
        selectedIndex = index
        for (i in cells.indices) {
            cells[i].setSelected(index == i, true)
            cells[i].setFullVisible(index == i || index == -1, true)
        }
    }

    private fun buildPath(ballLeftOnCircle: Boolean, ballRightOnCircle: Boolean) {
        path.reset()
        val br = calculateAngle(buttonCurrent.centerX(), buttonCurrent.centerY(), ballRight.centerX(), ballRight.centerY())
        val bl = calculateAngle(buttonCurrent.centerX(), buttonCurrent.centerY(), ballLeft.centerX(), ballLeft.centerY())

        arcTo(buttonCurrent, br, bl, clockwise = false, strictMode = false)
        val bl2 = if (ballLeftOnCircle) {
            calculateAngle(ballLeft.centerX(), ballLeft.centerY(), bubbleCurrent.left + bubbleCurrent.height() / 2f, bubbleCurrent.centerY())
        } else {
            -90f
        }
        arcTo(ballLeft, reverseAngle(bl), bl2, clockwise = true, strictMode = true)
        if (!ballLeftOnCircle) {
            path.lineTo(bubbleCurrent.left + bubbleCurrent.height() / 2f, bubbleCurrent.bottom)
        }
        tmpRectF.set(bubbleCurrent.left, bubbleCurrent.top, bubbleCurrent.left + bubbleCurrent.height(), bubbleCurrent.bottom)
        arcTo(tmpRectF, reverseAngle(bl2), -90f, clockwise = false, strictMode = false)
        path.lineTo(bubbleCurrent.right - bubbleCurrent.height() / 2f, bubbleCurrent.top)

        val br2 = if (ballRightOnCircle) {
            calculateAngle(ballRight.centerX(), ballRight.centerY(), bubbleCurrent.right - bubbleCurrent.height() / 2f, bubbleCurrent.centerY())
        } else {
            -90f
        }
        tmpRectF.set(bubbleCurrent.right - bubbleCurrent.height(), bubbleCurrent.top, bubbleCurrent.right, bubbleCurrent.bottom)
        arcTo(tmpRectF, -90f, reverseAngle(br2), clockwise = false, strictMode = false)
        if (!ballRightOnCircle) {
            path.lineTo(ballRight.centerX(), bubbleCurrent.bottom)
        }
        arcTo(ballRight, br2, reverseAngle(br), clockwise = true, strictMode = true)
        path.close()
    }

    private fun arcTo(rectF: RectF, startAngle: Float, endAngle: Float, clockwise: Boolean, strictMode: Boolean) {
        var sweepAngle = endAngle - startAngle
        if (clockwise) {
            if (sweepAngle > 0f) sweepAngle -= 360f
        } else {
            if (sweepAngle < 0f) sweepAngle += 360f
        }
        if (abs(sweepAngle) > 270f && strictMode) ballsAllowed = false
        path.arcTo(rectF, startAngle, sweepAngle)
    }

    override fun onAnimationStart(animation: Animator) {}
    override fun onAnimationCancel(animation: Animator) {}
    override fun onAnimationRepeat(animation: Animator) {}

    override fun onAnimationEnd(animation: Animator) {
        if (isDestroyed) return
        if (animation === openAnimation) {
            setAnchorHidden(false)
            openAnimationCompleted = true
            invalidateSelf()
            if (closeAnimationCompleted) onFinish()
        } else if (animation === closeAnimation) {
            closeAnimationCompleted = true
            commitSelectionIfNeeded()
            invalidateSelf()
            if (openAnimationCompleted) onFinish()
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    /** Emoji reaction slot with lift, soft glow halo, and active marker. */
    class EmojiSlotCell(
        val emoji: String,
        private val isCurrentlyChosen: Boolean,
    ) : BaseSlotCell() {
        private val emojiDrawable: Drawable? = Emoji.getEmojiDrawable(emoji)
        private val paintHover = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26FFFFFF }
        private val paintActive = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt() }
        private var blurredDrawable: BlurVisibilityDrawable? = null

        override fun flyStartYOffset(): Float = -dp(10) * selectedFactor
        override fun flyStartRadius(baseRadiusPx: Float): Float = baseRadiusPx * (1f + 0.35f * selectedFactor)

        override fun drawSlot(
            canvas: Canvas,
            hardMinX: Float,
            hardMaxX: Float,
            softMinX: Float,
            softMaxX: Float,
            cx: Float,
            cy: Float,
            radius: Float,
            alpha: Float,
            hideBecauseFlying: Boolean,
        ) {
            if (hideBecauseFlying) return
            if (isCurrentlyChosen) {
                paintActive.alpha = (0x34 * alpha * (1f - selectedFactor * 0.5f)).toInt()
                canvas.drawCircle(cx, cy, radius * 0.96f, paintActive)
            }
            if (selectedFactor > 0.01f) {
                paintHover.alpha = (0x38 * selectedFactor * alpha).toInt()
                canvas.drawCircle(cx, cy - dp(10) * selectedFactor, radius * (0.95f + 0.32f * selectedFactor), paintHover)
            }
            val liftedY = cy - dp(10) * selectedFactor
            val drawRadius = radius * (1f + 0.42f * selectedFactor)
            val cellAlpha = (0.55f + 0.45f * alphaFactor) * alpha
            drawEmojiAt(canvas, cx, liftedY, drawRadius, cellAlpha)
        }

        override fun drawFlying(canvas: Canvas, cx: Float, cy: Float, radius: Float, alpha: Float) {
            val itemPx = dp(REACTION_ITEM_RADIUS_DP * 2f)
            if (blurredDrawable == null) {
                blurredDrawable = BlurVisibilityDrawable { c, a ->
                    val r = dp(REACTION_ITEM_RADIUS_DP.toFloat()).toFloat()
                    drawEmojiAt(c, r, r, r, a / 255f)
                }.apply {
                    render(itemPx, itemPx, dp(BLUR_RADIUS_DP.toFloat()), 4f)
                }
            }
            val scale = radius / dp(REACTION_ITEM_RADIUS_DP.toFloat())
            canvas.save()
            canvas.translate(cx - radius, cy - radius)
            canvas.scale(scale, scale)
            blurredDrawable?.apply {
                setBounds(0, 0, itemPx, itemPx)
                setAlpha(MathUtils.clamp((alpha * 255).toInt(), 0, 255))
                draw(canvas)
            }
            canvas.restore()
        }

        private fun drawEmojiAt(canvas: Canvas, cx: Float, cy: Float, radius: Float, alpha: Float) {
            val d = emojiDrawable ?: return
            val half = radius * 0.74f
            d.alpha = MathUtils.clamp((alpha * 255).toInt(), 0, 255)
            d.setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
            d.draw(canvas)
        }

        override fun recycle() {
            super.recycle()
            blurredDrawable?.recycle()
            blurredDrawable = null
        }
    }

    /** Contact avatar slot with Telegram ImageReceiver + floating BlurVisibilityDrawable name pill. */
    class ContactSlotCell(
        parentView: View,
        currentAccount: Int,
        val dialogId: Long,
    ) : BaseSlotCell() {
        val displayName: String = ClipsShareDialogsHelper.getDisplayName(currentAccount, dialogId)
        private val imageReceiver = ImageReceiver(parentView).apply { setCurrentAccount(currentAccount) }
        private val avatarDrawable = AvatarDrawable()
        private val paintLabelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD814161D.toInt() }
        private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(12.5f).toFloat()
            typeface = AndroidUtilities.bold()
        }
        private val pillRect = RectF()
        private var textLayout: StaticLayout? = null
        private var blurredAvatarDrawable: BlurVisibilityDrawable? = null
        private var blurredTextDrawable: BlurVisibilityDrawable? = null
        private var bgX1 = 0f
        private var bgY = 0f

        init {
            val selfId = UserConfig.getInstance(currentAccount).clientUserId
            val mc = MessagesController.getInstance(currentAccount)
            avatarDrawable.setScaleSize(1f)
            when {
                dialogId == selfId -> {
                    avatarDrawable.avatarType = AvatarDrawable.AVATAR_TYPE_SAVED
                    avatarDrawable.setScaleSize(0.75f)
                    imageReceiver.setImage(null, null, null, null, avatarDrawable, 0, null, mc.getUser(selfId), 0)
                }
                DialogObject.isUserDialog(dialogId) -> {
                    val user = mc.getUser(dialogId)
                    avatarDrawable.setInfo(currentAccount, user)
                    if (user != null && UserObject.isUserSelf(user)) {
                        avatarDrawable.avatarType = AvatarDrawable.AVATAR_TYPE_SAVED
                        avatarDrawable.setScaleSize(0.75f)
                        imageReceiver.setImage(null, null, null, null, avatarDrawable, 0, null, user, 0)
                    } else {
                        imageReceiver.setForUserOrChat(user, avatarDrawable)
                    }
                }
                else -> {
                    val chat = mc.getChat(-dialogId)
                    avatarDrawable.setInfo(currentAccount, chat)
                    imageReceiver.setForUserOrChat(chat, avatarDrawable)
                }
            }
            val sizePx = dp(SHARE_AVATAR_RADIUS_DP * 2f)
            imageReceiver.setRoundRadius(dp(SHARE_AVATAR_RADIUS_DP.toFloat()))
            imageReceiver.setImageCoords(0f, 0f, sizePx.toFloat(), sizePx.toFloat())
            imageReceiver.onAttachedToWindow()

            if (displayName.isNotEmpty()) {
                val pad = dp((TEXT_PADDING_INTERNAL_DP * 2 + TEXT_PADDING_EXTERNAL_DP * 2).toFloat())
                val maxW = maxOf(dp(64), AndroidUtilities.displaySize.x - pad)
                val title = TextUtils.ellipsize(displayName, labelPaint, maxW.toFloat(), TextUtils.TruncateAt.END)
                val width = maxOf(1, ceil(labelPaint.measureText(title, 0, title.length)).toInt())
                @Suppress("DEPRECATION")
                textLayout = StaticLayout(title, labelPaint, width, Layout.Alignment.ALIGN_NORMAL, 1.0f, 0.0f, false)
            }
        }

        override fun flyStartRadius(baseRadiusPx: Float): Float = baseRadiusPx + dp(2f)

        override fun drawSlot(
            canvas: Canvas,
            hardMinX: Float,
            hardMaxX: Float,
            softMinX: Float,
            softMaxX: Float,
            cx: Float,
            cy: Float,
            radius: Float,
            alpha: Float,
            hideBecauseFlying: Boolean,
        ) {
            if (!hideBecauseFlying) {
                drawAvatarImpl(canvas, cx, cy, radius + dp(2.5f) * selectedFactor, alpha)
            }
            val layout = textLayout ?: return
            if (selectedFactor > 0.01f) {
                val s = 0.85f + 0.15f * selectedFactor
                canvas.save()
                canvas.scale(s, s, cx, cy)

                val textAlpha = selectedFactor * alpha
                val pillW = layout.width + dp(TEXT_PADDING_INTERNAL_DP.toFloat()) * 2f
                val pillCx = clampCenterX(clampCenterX(cx, pillW, softMinX, softMaxX), pillW, hardMinX, hardMaxX)
                val pillH = dp(24)
                bgX1 = pillCx - pillW / 2f
                bgY = cy - dp(58)

                if (blurredTextDrawable == null && host?.isDestroyed != true) {
                    blurredTextDrawable = BlurVisibilityDrawable { c, a ->
                        c.save()
                        c.translate(-bgX1, -bgY)
                        drawTextPill(c, layout, bgX1, bgY, a / 255f)
                        c.restore()
                    }.apply {
                        render(maxOf(1, ceil(pillW).toInt()), pillH, dp(TEXT_BLUR_RADIUS_DP.toFloat()), 3f)
                    }
                }
                blurredTextDrawable?.apply {
                    setBounds(bgX1.toInt(), bgY.toInt(), (bgX1 + pillW).toInt(), (bgY + pillH).toInt())
                    setAlpha(MathUtils.clamp((textAlpha * 255).toInt(), 0, 255))
                    draw(canvas)
                }
                canvas.restore()
            }
        }

        override fun drawFlying(canvas: Canvas, cx: Float, cy: Float, radius: Float, alpha: Float) {
            val avatarPx = dp(SHARE_AVATAR_RADIUS_DP * 2f)
            if (blurredAvatarDrawable == null) {
                blurredAvatarDrawable = BlurVisibilityDrawable { c, a ->
                    val r = dp(SHARE_AVATAR_RADIUS_DP.toFloat()).toFloat()
                    drawAvatarImpl(c, r, r, r, a / 255f)
                }.apply {
                    render(avatarPx, avatarPx, dp(BLUR_RADIUS_DP.toFloat()), 4f)
                }
            }
            val scale = radius / dp(SHARE_AVATAR_RADIUS_DP.toFloat())
            canvas.save()
            canvas.translate(cx - radius, cy - radius)
            canvas.scale(scale, scale)
            blurredAvatarDrawable?.apply {
                setBounds(0, 0, avatarPx, avatarPx)
                setAlpha(MathUtils.clamp((alpha * 255).toInt(), 0, 255))
                draw(canvas)
            }
            canvas.restore()
        }

        private fun drawAvatarImpl(canvas: Canvas, cx: Float, cy: Float, radius: Float, alpha: Float) {
            val scale = radius / dp(SHARE_AVATAR_RADIUS_DP.toFloat())
            canvas.save()
            canvas.translate(cx - radius, cy - radius)
            canvas.scale(scale, scale)
            imageReceiver.alpha = (0.72f + 0.28f * alphaFactor) * alpha
            imageReceiver.draw(canvas)
            canvas.restore()
        }

        private fun drawTextPill(canvas: Canvas, layout: StaticLayout, x: Float, y: Float, textAlpha: Float) {
            val pillH = dp(24)
            val r = pillH / 2f
            pillRect.set(x, y, x + layout.width + dp(TEXT_PADDING_INTERNAL_DP.toFloat()) * 2f, y + pillH)
            paintLabelBg.alpha = MathUtils.clamp((0xE0 * textAlpha).toInt(), 0, 255)
            canvas.drawRoundRect(pillRect, r, r, paintLabelBg)
            canvas.save()
            canvas.translate(x + dp(TEXT_PADDING_INTERNAL_DP.toFloat()), y + (pillH - layout.height) / 2f)
            val prev = layout.paint.alpha
            layout.paint.alpha = MathUtils.clamp((255 * textAlpha).toInt(), 0, 255)
            layout.draw(canvas)
            layout.paint.alpha = prev
            canvas.restore()
        }

        override fun recycle() {
            super.recycle()
            imageReceiver.onDetachedFromWindow()
            blurredTextDrawable?.recycle()
            blurredTextDrawable = null
            blurredAvatarDrawable?.recycle()
            blurredAvatarDrawable = null
        }

        private fun clampCenterX(x: Float, width: Float, minX: Float, maxX: Float): Float {
            val half = width / 2f
            val left = x - half
            val right = x + half
            val maxW = maxX - minX
            if (width > maxW) {
                val cx = (minX + maxX) / 2f
                val overLeft = maxOf(0f, minX - left)
                val overRight = maxOf(0f, right - maxX)
                return if (overLeft + overRight < 0.1f) cx else cx + (width - maxW) / 2f * ((overLeft - overRight) / (overLeft + overRight))
            }
            return when {
                left < minX -> minX + half
                right > maxX -> maxX - half
                else -> x
            }
        }
    }

    abstract class BaseSlotCell : SlotCell, ValueAnimator.AnimatorUpdateListener {
        protected var host: ClipQuickSelectorDrawable? = null
        private var alphaAnimator: ValueAnimator? = null
        protected var alphaFactor = 1f
        private var alphaValue = true

        private var selectedAnimator: ValueAnimator? = null
        override var selectedFactor = 0f
            protected set
        private var selectedValue = false

        override fun bindHost(drawable: ClipQuickSelectorDrawable) {
            host = drawable
        }

        override fun setSelected(selected: Boolean, animated: Boolean) {
            if (selectedValue == selected) return
            selectedAnimator?.cancel()
            selectedValue = selected
            if (animated) {
                selectedAnimator = ValueAnimator.ofFloat(selectedFactor, if (selected) 1f else 0f).apply {
                    duration = HOVER_DURATION
                    interpolator = Interpolators.DECELERATE
                    addUpdateListener(this@BaseSlotCell)
                    start()
                }
            } else {
                selectedFactor = if (selected) 1f else 0f
                host?.invalidateSelf()
            }
        }

        override fun setFullVisible(fullVisible: Boolean, animated: Boolean) {
            if (alphaValue == fullVisible) return
            alphaAnimator?.cancel()
            alphaValue = fullVisible
            if (animated) {
                alphaAnimator = ValueAnimator.ofFloat(alphaFactor, if (fullVisible) 1f else 0f).apply {
                    duration = HOVER_DURATION
                    interpolator = Interpolators.DECELERATE
                    addUpdateListener(this@BaseSlotCell)
                    start()
                }
            } else {
                alphaFactor = if (fullVisible) 1f else 0f
                host?.invalidateSelf()
            }
        }

        override fun onAnimationUpdate(animation: ValueAnimator) {
            if (animation === selectedAnimator) {
                selectedFactor = animation.animatedValue as Float
            } else if (animation === alphaAnimator) {
                alphaFactor = animation.animatedValue as Float
            }
            host?.invalidateSelf()
        }

        override fun recycle() {
            selectedAnimator?.cancel()
            alphaAnimator?.cancel()
        }
    }

    private object Interpolators {
        val DECELERATE: Interpolator = DecelerateInterpolator()
        val LINEAR: Interpolator = LinearInterpolator()

        val closeAlpha = window(DecelerateInterpolator(), 0, CLOSE_DURATION, CLOSE_DURATION)
        val closeItemPosition = window(CubicBezierInterpolator.EASE_OUT_QUINT, 0, CLOSE_DURATION, CLOSE_DURATION)
        val closeItemAlpha = window(DecelerateInterpolator(), CLOSE_DURATION * 10 / 12, CLOSE_DURATION, CLOSE_DURATION)

        val buttonRotationUp = window(CubicBezierInterpolator(.7, -0.6, .4, 1.0), 0, 200, OPEN_DURATION)
        val buttonRotationDown = window(CubicBezierInterpolator(.7, -0.6, .4, 1.0), 200, 400, OPEN_DURATION, reverse = true)
        val buttonJumpUp = window(DecelerateInterpolator(), 0, 150, OPEN_DURATION)
        val buttonJumpDown = window(DecelerateInterpolator(), 210, 425, OPEN_DURATION)
        val bgOpacity = window(CubicBezierInterpolator.EASE_OUT_QUINT, 0, 320, OPEN_DURATION)
        val bgScale = window(CubicBezierInterpolator.EASE_OUT_QUINT, 40, 320, OPEN_DURATION)
        val heightExpansion = window(DecelerateInterpolator(), 0, 250, OPEN_DURATION)
        val widthExpansion = window(CubicBezierInterpolator.EASE_OUT_QUINT, 0, 460, OPEN_DURATION)
        val bubbleY = window(CubicBezierInterpolator.EASE_OUT_QUINT, 0, 325, OPEN_DURATION)
        val ballsRadius = window(DecelerateInterpolator(), 150, 250, OPEN_DURATION)
        val overshootCancel = window(DecelerateInterpolator(), 200, 480, OPEN_DURATION)
        val item1 = window(CubicBezierInterpolator.EASE_OUT_QUINT, 60, 320, OPEN_DURATION)
        val item2 = window(CubicBezierInterpolator.EASE_OUT_QUINT, 90, 380, OPEN_DURATION)
        val item3 = window(CubicBezierInterpolator.EASE_OUT_QUINT, 110, 440, OPEN_DURATION)
        val itemOvershootCancel = window(DecelerateInterpolator(), 200, 460, OPEN_DURATION)

        private fun window(base: Interpolator, startMs: Int, endMs: Int, durationMs: Int, reverse: Boolean = false): Interpolator {
            val start = startMs / durationMs.toFloat()
            val end = endMs / durationMs.toFloat()
            return Interpolator { input ->
                val value = MathUtils.clamp((input - start) / (end - start), 0f, 1f)
                if (reverse) 1f - base.getInterpolation(1f - value) else base.getInterpolation(value)
            }
        }
    }

    companion object {
        const val REACTION_ITEM_RADIUS_DP = 19
        const val SHARE_AVATAR_RADIUS_DP = 21

        private const val OPEN_DURATION = 560
        private const val CLOSE_DURATION = 240
        private const val HOVER_DURATION = 180L
        private const val CLOSE_JUMP_HEIGHT_DP = 18
        private const val BLUR_RADIUS_DP = 10
        private const val TEXT_BLUR_RADIUS_DP = 4
        private const val TEXT_PADDING_INTERNAL_DP = 10
        private const val TEXT_PADDING_EXTERNAL_DP = 16
        private const val BLUR_TOP_EXTRA_DP = 38

        private val OPEN_FACTOR: Property<ClipQuickSelectorDrawable, Float> =
            object : AnimationProperties.FloatProperty<ClipQuickSelectorDrawable>("openFactor") {
                override fun get(d: ClipQuickSelectorDrawable): Float = d.openProgress
                override fun setValue(d: ClipQuickSelectorDrawable, value: Float) {
                    d.openProgress = value
                    d.calculateOpeningPositions()
                    d.invalidateSelf()
                }
            }

        private val CLOSE_FACTOR: Property<ClipQuickSelectorDrawable, Float> =
            object : AnimationProperties.FloatProperty<ClipQuickSelectorDrawable>("closeFactor") {
                override fun get(d: ClipQuickSelectorDrawable): Float = d.closeProgress
                override fun setValue(d: ClipQuickSelectorDrawable, value: Float) {
                    d.closeProgress = value
                    d.invalidateSelf()
                }
            }

        private fun fromTo(start: Float, end: Float, progress: Float): Float = start + (end - start) * progress
        private fun reverseAngle(angle: Float): Float = if (angle <= 0f) angle + 180f else angle - 180f
        private fun findOtherLeg(hypotenuse: Double, leg: Double): Double =
            if (hypotenuse <= leg) 0.0 else sqrt(hypotenuse * hypotenuse - leg * leg)

        private fun calculateAngle(x1: Float, y1: Float, x2: Float, y2: Float): Float =
            Math.toDegrees(atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())).toFloat()

        private fun findIntersectionWithGravity(
            x1: Float, y1: Float, r1: Float,
            x2: Float, y2: Float, r2: Float,
            left: Boolean,
        ): PointF? {
            val dx = (x2 - x1).toDouble()
            val dy = (y2 - y1).toDouble()
            val d = sqrt(dx * dx + dy * dy).toFloat()
            if (d <= 0.001f || d > r1 + r2 || d < abs(r1 - r2)) return null
            val a = (r1 * r1 - r2 * r2 + d * d) / (2f * d)
            val hSq = r1 * r1 - a * a
            if (hSq < 0f) return null
            val h = sqrt(hSq.toDouble()).toFloat()
            val px = x1 + a * (x2 - x1) / d
            val py = y1 + a * (y2 - y1) / d
            val ix1 = px + h * (y2 - y1) / d
            val iy1 = py - h * (x2 - x1) / d
            val ix2 = px - h * (y2 - y1) / d
            val iy2 = py + h * (x2 - x1) / d
            if (ix1 != ix2 && ix1 < ix2) return if (left) PointF(ix1, iy1) else PointF(ix2, iy2)
            return if (iy1 > iy2) PointF(ix1, iy1) else PointF(ix2, iy2)
        }
    }
}
