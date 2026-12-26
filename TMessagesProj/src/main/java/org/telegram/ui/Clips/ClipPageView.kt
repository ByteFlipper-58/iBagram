package org.telegram.ui.Clips

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.transition.AutoTransition
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ChatObject
import org.telegram.messenger.Emoji
import org.telegram.messenger.FileLoader
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MessagesController
import org.telegram.messenger.R
import org.telegram.tgnet.TLRPC
import org.telegram.ui.Components.AnimatedTextView
import org.telegram.ui.Components.AvatarDrawable
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.CubicBezierInterpolator
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RadialProgressView
import org.telegram.ui.Components.ScaleStateListAnimator
import org.telegram.ui.Components.blur3.BlurredBackgroundDrawableViewFactory
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable
import org.telegram.utils.glass.GlassEngine

@SuppressLint("ClickableViewAccessibility")
class ClipPageView(
    context: Context,
    private val currentAccount: Int,
    private val delegate: Delegate,
) : FrameLayout(context) {

    interface Delegate {
        fun onTogglePlayPause(item: ClipItem)
        fun onDoubleTapLike(item: ClipItem, pageView: ClipPageView, x: Float, y: Float)
        fun onLikeClick(item: ClipItem, pageView: ClipPageView)
        fun onLikeQuickReactionStart(item: ClipItem, pageView: ClipPageView, heartAnchor: View)
        fun onShareQuickStart(item: ClipItem, pageView: ClipPageView, shareAnchor: View)
        fun onQuickSelectorMove(rawX: Float, rawY: Float)
        fun onQuickSelectorEnd(rawX: Float, rawY: Float, canceled: Boolean)
        fun onCommentsClick(item: ClipItem, pageView: ClipPageView)
        fun onBookmarkClick(item: ClipItem, pageView: ClipPageView)
        fun onShareClick(item: ClipItem)
        fun onMoreClick(item: ClipItem, anchor: View)
        fun onOpenChannel(item: ClipItem)
        fun onToggleJoin(item: ClipItem, joinButton: TextView)
        fun onSeekTo(progress: Float)
        fun onScrubStateChanged(scrubbing: Boolean)
        fun onSpeedBoostChanged(active: Boolean)
        fun onClearModePinch(hideUi: Boolean)
    }

    private val videoLayerContainer: FrameLayout
    private val ambientBgView: BackupImageView
    private val ambientDimView: View
    private val thumbView: BackupImageView
    val textureView: TextureView

    private val centerPlayIndicator: FrameLayout
    private val centerPlayIcon: ImageView
    private val bufferingSpinner: RadialProgressView
    private var bufferingRequested = false
    private val showBufferingRunnable = Runnable {
        if (!bufferingRequested) return@Runnable
        bufferingSpinner.animate().cancel()
        if (bufferingSpinner.visibility != VISIBLE) {
            bufferingSpinner.alpha = 0f
            bufferingSpinner.visibility = VISIBLE
        }
        bufferingSpinner.animate().alpha(1f).setDuration(180).start()
    }

    private val controlsContainer: FrameLayout
    private val actionRail: LinearLayout
    private val likeIconSlot: FrameLayout
    private val likeIcon: ImageView
    private val likeEmojiView: TextView
    private val likeCount: AnimatedTextView
    private val commentIcon: ImageView
    private val commentCount: AnimatedTextView
    private val bookmarkIcon: ImageView
    private val shareIcon: ImageView
    private val shareCount: AnimatedTextView
    private val moreIcon: ImageView

    private val bottomInfoContainer: LinearLayout
    private val headerRow: ChannelHeaderRow
    private val channelAvatar: BackupImageView
    private val channelTitle: TextView
    private val channelSubscribers: TextView
    val joinButton: TextView
    private val captionView: TextView
    private val metaRow: LinearLayout
    private val metaText: TextView

    private val progressBar: ProgressScrubView
    private val timecodePill: TextView

    private val cancelLikeLongPress: () -> Unit
    private val cancelShareLongPress: () -> Unit

    private var railGlassDrawable: BlurredBackgroundDrawable? = null
    private var joinGlassDrawable: BlurredBackgroundDrawable? = null
    private var attachedGlassEngine: GlassEngine? = null

    var boundItem: ClipItem? = null
        private set
    private var bottomBarInset = 0
    private var collapsedBottomInfoHeight = 0
    private var videoWidth = 0
    private var videoHeight = 0
    private var captionExpanded = false
    private var fullCaption: CharSequence? = null
    private var lastCaptionMeasuredWidth = 0
    private var joined = false
    private var controlsVisible = true
    private var isPausedState = false
    private var lastDurationMs = 0L
    private var lastReportedProgress = 0f

    private var holdingSpeedBoost = false
    private var pinchTriggeredThisGesture = false
    private var scalingInProgress = false

    val moreButton: View
        get() = moreIcon

    val likeButton: View
        get() = if (likeIcon.visibility == VISIBLE) likeIcon else likeEmojiView

    val likeAnchorView: View
        get() = likeIconSlot

    init {
        setBackgroundColor(Color.BLACK)

        // Dedicated video layer container for clean blur3 backdrop capture (zero UI recursion)
        videoLayerContainer = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
        }

        ambientBgView = BackupImageView(context).apply {
            imageReceiver.setAspectFit(false)
            visibility = GONE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRenderEffect(RenderEffect.createBlurEffect(dp(26f).toFloat(), dp(26f).toFloat(), Shader.TileMode.CLAMP))
            }
        }
        videoLayerContainer.addView(ambientBgView, LayoutHelper.createFrameMatchParent())

        ambientDimView = View(context).apply {
            setBackgroundColor(0x55000000)
            visibility = GONE
        }
        videoLayerContainer.addView(ambientDimView, LayoutHelper.createFrameMatchParent())

        thumbView = BackupImageView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        videoLayerContainer.addView(thumbView, LayoutHelper.createFrameMatchParent())

        textureView = TextureView(context).apply {
            alpha = 0f
        }
        videoLayerContainer.addView(textureView, LayoutHelper.createFrameMatchParent())
        addView(videoLayerContainer, LayoutHelper.createFrameMatchParent())

        // Subtle top and bottom scrims for text legibility
        addView(
            View(context).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0x70000000, 0x00000000),
                )
            },
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 128, Gravity.TOP),
        )
        addView(
            View(context).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0x00000000, 0x5E000000, 0xC8000000.toInt()),
                )
            },
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 290, Gravity.BOTTOM),
        )

        // Center transient play/pause indicator
        centerPlayIcon = ImageView(context).apply {
            setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            setImageResource(R.drawable.filled_gift_play_24)
        }
        centerPlayIndicator = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x80141418.toInt())
            }
            alpha = 0f
            addView(centerPlayIcon, LayoutHelper.createFrame(28, 28, Gravity.CENTER))
        }
        addView(centerPlayIndicator, LayoutHelper.createFrame(58, 58, Gravity.CENTER))

        bufferingSpinner = RadialProgressView(context).apply {
            setSize(dp(32))
            setProgressColor(0xD9FFFFFF.toInt())
            alpha = 0f
            visibility = GONE
        }
        addView(bufferingSpinner, LayoutHelper.createFrame(44, 44, Gravity.CENTER))

        // Gestures: single tap, double tap, long-press 2x speed hold, pinch Clear Mode
        val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scalingInProgress = true
                pinchTriggeredThisGesture = false
                if (holdingSpeedBoost) {
                    holdingSpeedBoost = false
                    delegate.onSpeedBoostChanged(false)
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (pinchTriggeredThisGesture) return true
                val sf = detector.scaleFactor
                if (sf > 1.16f) {
                    pinchTriggeredThisGesture = true
                    delegate.onClearModePinch(true)
                } else if (sf < 0.86f) {
                    pinchTriggeredThisGesture = true
                    delegate.onClearModePinch(false)
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                scalingInProgress = false
                pinchTriggeredThisGesture = false
            }
        })

        val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                val item = boundItem
                if (item != null && !scalingInProgress) {
                    delegate.onTogglePlayPause(item)
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val item = boundItem
                if (item != null && !scalingInProgress) {
                    delegate.onDoubleTapLike(item, this@ClipPageView, e.x, e.y)
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (boundItem != null && !scalingInProgress && !holdingSpeedBoost) {
                    holdingSpeedBoost = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    delegate.onSpeedBoostChanged(true)
                }
            }
        })

        addView(
            View(context).apply {
                setOnTouchListener { _, event ->
                    val action = event.actionMasked
                    if (event.pointerCount >= 2 || scalingInProgress) {
                        scaleDetector.onTouchEvent(event)
                    }
                    if (!scalingInProgress && event.pointerCount == 1) {
                        gestureDetector.onTouchEvent(event)
                    }
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                        scalingInProgress = false
                        pinchTriggeredThisGesture = false
                        if (holdingSpeedBoost) {
                            holdingSpeedBoost = false
                            delegate.onSpeedBoostChanged(false)
                            return@setOnTouchListener true
                        }
                    }
                    true
                }
            },
            LayoutHelper.createFrameMatchParent(),
        )

        controlsContainer = FrameLayout(context)
        addView(controlsContainer, LayoutHelper.createFrameMatchParent())

        // Right-side Liquid Glass action rail (positioned above channel header & Join pill)
        actionRail = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(9), 0, dp(7))
            ClipsGlass.applyGlass(this, null, ClipsGlass.darkPill(), 25f)
        }

        // Like (tap toggles heart; long-press opens Quick-Share style metaball reaction selector)
        val likeGroup = createRailGroup(context)
        likeIcon = ImageView(context).apply {
            setImageResource(R.drawable.clips_heart_28)
            setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
        }
        likeEmojiView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
            gravity = Gravity.CENTER
            visibility = GONE
        }
        likeIconSlot = FrameLayout(context).apply {
            addView(likeIcon, LayoutHelper.createFrame(26, 26, Gravity.CENTER))
            addView(likeEmojiView, LayoutHelper.createFrame(28, 28, Gravity.CENTER))
        }
        likeGroup.addView(likeIconSlot, LayoutHelper.createLinear(28, 28, Gravity.CENTER_HORIZONTAL))
        likeCount = createRailCounter(context)
        likeGroup.addView(likeCount, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 16, Gravity.CENTER_HORIZONTAL, 0, 1, 0, 0))
        cancelLikeLongPress = attachQuickLongPress(
            target = likeGroup,
            onTap = { boundItem?.let { delegate.onLikeClick(it, this) } },
            onLongPressStart = { boundItem?.let { delegate.onLikeQuickReactionStart(it, this, likeIconSlot) } },
        )
        actionRail.addView(likeGroup, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 0f, 0f, 6f))

        // Comments
        val commentGroup = createRailGroup(context)
        commentIcon = ImageView(context).apply {
            setImageResource(R.drawable.clips_comment_28)
            setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
        }
        commentGroup.addView(commentIcon, LayoutHelper.createLinear(26, 26, Gravity.CENTER_HORIZONTAL))
        commentCount = createRailCounter(context)
        commentGroup.addView(commentCount, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 16, Gravity.CENTER_HORIZONTAL, 0, 2, 0, 0))
        commentGroup.setOnClickListener { boundItem?.let { delegate.onCommentsClick(it, this) } }
        actionRail.addView(commentGroup, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 0f, 0f, 6f))

        // Save to Favorites / Saved Messages (between Comments and Share)
        bookmarkIcon = ImageView(context).apply {
            setImageResource(R.drawable.clips_bookmark_28)
            setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
        }
        val bookmarkGroup = FrameLayout(context).apply {
            setPadding(0, dp(4), 0, dp(4))
            ScaleStateListAnimator.apply(this, 0.08f, 1.25f)
            addView(bookmarkIcon, LayoutHelper.createFrame(25, 25, Gravity.CENTER))
            setOnClickListener { boundItem?.let { delegate.onBookmarkClick(it, this@ClipPageView) } }
        }
        actionRail.addView(bookmarkGroup, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 36, 0f, 0f, 0f, 6f))

        // Share (short tap opens ShareAlert; long-press opens Quick-Share contacts selector)
        val shareGroup = createRailGroup(context)
        shareIcon = ImageView(context).apply {
            setImageResource(R.drawable.clips_share_28)
            setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
        }
        shareGroup.addView(shareIcon, LayoutHelper.createLinear(26, 26, Gravity.CENTER_HORIZONTAL))
        shareCount = createRailCounter(context)
        shareGroup.addView(shareCount, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 16, Gravity.CENTER_HORIZONTAL, 0, 2, 0, 0))
        cancelShareLongPress = attachQuickLongPress(
            target = shareGroup,
            onTap = { boundItem?.let { delegate.onShareClick(it) } },
            onLongPressStart = { boundItem?.let { delegate.onShareQuickStart(it, this, shareIcon) } },
        )
        actionRail.addView(shareGroup, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 0f, 0f, 4f))

        // More (...)
        moreIcon = ImageView(context).apply {
            setImageResource(R.drawable.clips_more_28)
            setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
        }
        val moreGroup = FrameLayout(context).apply {
            setPadding(0, dp(4), 0, dp(4))
            ScaleStateListAnimator.apply(this, 0.08f, 1.25f)
            addView(moreIcon, LayoutHelper.createFrame(26, 26, Gravity.CENTER))
            setOnClickListener {
                boundItem?.let { item ->
                    ClipsGlass.performHaptic(this, false)
                    delegate.onMoreClick(item, moreIcon)
                }
            }
        }
        actionRail.addView(moreGroup, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 32))

        controlsContainer.addView(
            actionRail,
            LayoutHelper.createFrame(50, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.BOTTOM or Gravity.RIGHT, 0f, 0f, 10f, 178f),
        )

        // Bottom-left channel header + caption + expandable metadata
        bottomInfoContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        headerRow = ChannelHeaderRow(context)

        channelAvatar = BackupImageView(context).apply {
            setRoundRadius(dp(19))
        }
        channelTitle = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            typeface = AndroidUtilities.bold()
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(dp(3f).toFloat(), 0f, dp(1f).toFloat(), 0x80000000.toInt())
        }
        channelSubscribers = TextView(context).apply {
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(dp(2f).toFloat(), 0f, dp(1f).toFloat(), 0x80000000.toInt())
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(channelTitle, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT))
            addView(channelSubscribers, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0f, 1f, 0f, 0f))
        }
        val channelClickArea = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { boundItem?.let { delegate.onOpenChannel(it) } }
            addView(channelAvatar, LayoutHelper.createLinear(38, 38, Gravity.CENTER_VERTICAL, 0, 0, 10, 0))
            addView(titleCol, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL))
        }

        joinButton = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            typeface = AndroidUtilities.bold()
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(14), 0, dp(14), 0)
            ScaleStateListAnimator.apply(this, 0.05f, 1.3f)
            setOnClickListener {
                boundItem?.let { item ->
                    ClipsGlass.performHaptic(this, true)
                    delegate.onToggleJoin(item, this)
                }
            }
        }

        headerRow.addView(channelClickArea)
        headerRow.addView(joinButton, ViewGroup.LayoutParams(LayoutHelper.WRAP_CONTENT, dp(30)))
        bottomInfoContainer.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 0f, 0f, 8f))

        captionView = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setLineSpacing(dp(2f).toFloat(), 1f)
            setShadowLayer(dp(3f).toFloat(), 0f, dp(1f).toFloat(), 0x88000000.toInt())
            setOnClickListener { toggleCaptionExpanded() }
            addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
                val newW = right - left
                if (newW > 0 && newW != lastCaptionMeasuredWidth && !captionExpanded && !TextUtils.isEmpty(fullCaption)) {
                    renderCaption()
                }
            }
        }
        bottomInfoContainer.addView(captionView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

        metaText = TextView(context).apply {
            setTextColor(0xB3FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            isSingleLine = true
            setShadowLayer(dp(2f).toFloat(), 0f, dp(1f).toFloat(), 0x80000000.toInt())
        }
        metaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.filled_poll_view_24)
                    colorFilter = PorterDuffColorFilter(0xB3FFFFFF.toInt(), PorterDuff.Mode.SRC_IN)
                },
                LayoutHelper.createLinear(15, 15, Gravity.CENTER_VERTICAL, 0, 0, 5, 0),
            )
            addView(metaText, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT))
        }
        bottomInfoContainer.addView(metaRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 6f, 0f, 0f))

        bottomInfoContainer.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            if (!captionExpanded) {
                val h = bottom - top
                if (h > 0 && h != collapsedBottomInfoHeight) {
                    collapsedBottomInfoHeight = h
                    updateActionRailPosition()
                }
            }
        }

        controlsContainer.addView(
            bottomInfoContainer,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.BOTTOM or Gravity.LEFT, 14f, 0f, 14f, 86f),
        )

        // Timecode pill shown while scrubbing or paused
        timecodePill = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            typeface = AndroidUtilities.bold()
            setPadding(dp(12), dp(5), dp(12), dp(5))
            alpha = 0f
            visibility = GONE
            ClipsGlass.applyGlass(this, null, ClipsGlass.toastPill(), 14f)
        }
        controlsContainer.addView(
            timecodePill,
            LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0f, 0f, 0f, 92f),
        )

        progressBar = ProgressScrubView(context)
        controlsContainer.addView(
            progressBar,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 22f, Gravity.BOTTOM, 14f, 0f, 14f, 64f),
        )

        addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                applyVideoTransform()
            }
        }
    }

    /**
     * Attaches unified hold-drag-release quick-selector touch handling to a rail button
     * (used by both Heart -> Reactions and Share -> Quick Contacts).
     */
    private fun attachQuickLongPress(
        target: View,
        onTap: () -> Unit,
        onLongPressStart: () -> Unit,
    ): () -> Unit {
        var touchDown = false
        var quickActive = false
        var downRawX = 0f
        var downRawY = 0f

        val longPressRunnable = Runnable {
            if (touchDown && boundItem != null && !quickActive) {
                quickActive = true
                target.isPressed = false
                target.parent?.requestDisallowInterceptTouchEvent(true)
                onLongPressStart()
            }
        }

        target.isClickable = true
        target.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDown = true
                    quickActive = false
                    downRawX = event.rawX
                    downRawY = event.rawY
                    v.isPressed = true
                    AndroidUtilities.cancelRunOnUIThread(longPressRunnable)
                    AndroidUtilities.runOnUIThread(longPressRunnable, 260)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (quickActive) {
                        delegate.onQuickSelectorMove(event.rawX, event.rawY)
                        return@setOnTouchListener true
                    }
                    if (touchDown) {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        val slop = dp(12)
                        if (dx * dx + dy * dy > slop * slop) {
                            AndroidUtilities.cancelRunOnUIThread(longPressRunnable)
                            touchDown = false
                            v.isPressed = false
                            return@setOnTouchListener false
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    AndroidUtilities.cancelRunOnUIThread(longPressRunnable)
                    v.isPressed = false
                    if (quickActive) {
                        quickActive = false
                        touchDown = false
                        delegate.onQuickSelectorEnd(event.rawX, event.rawY, false)
                    } else if (touchDown) {
                        touchDown = false
                        onTap()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    AndroidUtilities.cancelRunOnUIThread(longPressRunnable)
                    v.isPressed = false
                    touchDown = false
                    if (quickActive) {
                        quickActive = false
                        delegate.onQuickSelectorEnd(event.rawX, event.rawY, true)
                    }
                    true
                }
                else -> false
            }
        }

        return {
            AndroidUtilities.cancelRunOnUIThread(longPressRunnable)
            touchDown = false
            quickActive = false
        }
    }

    fun setupGlass(factory: BlurredBackgroundDrawableViewFactory?, engine: GlassEngine?) {
        attachedGlassEngine?.let { oldEngine ->
            railGlassDrawable?.let { oldEngine.unregisterDrawable(it) }
            joinGlassDrawable?.let { oldEngine.unregisterDrawable(it) }
        }
        attachedGlassEngine = engine
        railGlassDrawable = ClipsGlass.applyGlass(actionRail, factory, ClipsGlass.darkPill(), 25f)
        joinGlassDrawable = ClipsGlass.applyGlass(
            joinButton,
            factory,
            if (joined) ClipsGlass.joinJoined() else ClipsGlass.joinUnjoined(),
            15f,
        )
    }

    fun drawVideoLayerToCanvas(canvas: Canvas) {
        videoLayerContainer.draw(canvas)
    }

    private fun createRailGroup(context: Context): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(4), 0, dp(2))
            ScaleStateListAnimator.apply(this, 0.08f, 1.25f)
        }

    private fun createRailCounter(context: Context): AnimatedTextView =
        AnimatedTextView(context, true, true, true).apply {
            setTextColor(Color.WHITE)
            setTextSize(dp(11.5f).toFloat())
            setTypeface(AndroidUtilities.bold())
            setGravity(Gravity.CENTER)
            drawable.setShadowLayer(dp(2f).toFloat(), 0f, dp(1f).toFloat(), 0x66000000)
        }

    fun setBottomBarInset(bottomInsetPx: Int) {
        if (bottomBarInset == bottomInsetPx) return
        bottomBarInset = bottomInsetPx
        updateActionRailPosition()

        (bottomInfoContainer.layoutParams as MarginLayoutParams).also {
            it.bottomMargin = bottomInsetPx + dp(18)
            bottomInfoContainer.layoutParams = it
        }
        (progressBar.layoutParams as MarginLayoutParams).also {
            it.bottomMargin = bottomInsetPx - dp(5)
            progressBar.layoutParams = it
        }
        (timecodePill.layoutParams as MarginLayoutParams).also {
            it.bottomMargin = bottomInsetPx + dp(20)
            timecodePill.layoutParams = it
        }
    }

    private fun updateActionRailPosition() {
        val infoH = if (collapsedBottomInfoHeight > 0) maxOf(dp(64), collapsedBottomInfoHeight) else dp(84)
        val desiredBottom = bottomBarInset + dp(18) + infoH + dp(14)
        val railLp = actionRail.layoutParams as MarginLayoutParams
        if (railLp.bottomMargin == desiredBottom) return
        val apply = Runnable {
            val lp = actionRail.layoutParams as MarginLayoutParams
            if (lp.bottomMargin != desiredBottom) {
                lp.bottomMargin = desiredBottom
                actionRail.layoutParams = lp
            }
        }
        if (actionRail.isInLayout) {
            actionRail.post(apply)
        } else {
            apply.run()
        }
    }

    fun bind(item: ClipItem) {
        boundItem = item
        videoWidth = item.videoWidth
        videoHeight = item.videoHeight
        captionExpanded = false
        collapsedBottomInfoHeight = 0
        lastCaptionMeasuredWidth = 0
        lastReportedProgress = 0f
        lastDurationMs = maxOf(0L, (item.durationSec * 1000.0).toLong())
        isPausedState = false
        cancelLikeLongPress()
        likeIconSlot.visibility = VISIBLE
        cancelShareLongPress()
        shareIcon.visibility = VISIBLE
        updateTimecodeVisibility(false)

        (bottomInfoContainer.layoutParams as MarginLayoutParams).let { lp ->
            if (lp.rightMargin != dp(14)) {
                lp.rightMargin = dp(14)
                bottomInfoContainer.layoutParams = lp
            }
        }
        updateActionRailPosition()

        textureView.animate().cancel()
        textureView.alpha = 0f
        thumbView.visibility = VISIBLE
        thumbView.alpha = 1f
        setBuffering(false)

        val thumb = FileLoader.getClosestPhotoSizeWithSize(item.document.thumbs, 320)
        val stripped = FileLoader.getClosestPhotoSizeWithSize(item.document.thumbs, 40, true, thumb, false)

        if (!item.isVertical) {
            ambientBgView.visibility = VISIBLE
            ambientDimView.visibility = VISIBLE
            val bgLoc = thumb?.let { ImageLocation.getForDocument(it, item.document) }
            val bgStripped = stripped?.let { ImageLocation.getForDocument(it, item.document) }
            ambientBgView.setImage(bgLoc, "50_50_b", bgStripped, "50_50_b", 0, item.messageObject)
        } else {
            ambientBgView.visibility = GONE
            ambientDimView.visibility = GONE
            ambientBgView.imageReceiver.clearImage()
        }

        thumbView.imageReceiver.setAspectFit(!item.isVertical)
        thumbView.setImage(
            thumb?.let { ImageLocation.getForDocument(it, item.document) },
            null,
            stripped?.let { ImageLocation.getForDocument(it, item.document) },
            null,
            0,
            item.messageObject,
        )
        applyVideoTransform()

        val mc = MessagesController.getInstance(currentAccount)
        val chat = mc.getChat(item.channelId) ?: item.chat
        val avatarDrawable = AvatarDrawable().apply { setInfo(currentAccount, chat) }
        channelAvatar.setForUserOrChat(chat, avatarDrawable)
        channelTitle.text = chat?.title.orEmpty()

        var subs = chat?.participants_count ?: 0
        if (subs <= 0) {
            subs = mc.getChatFull(item.channelId)?.participants_count ?: 0
        }
        if (subs > 0) {
            val rounded = IntArray(1)
            val shortNum = LocaleController.formatShortNumber(subs, rounded)
            val label = LocaleController.formatPluralString("Subscribers", rounded[0])
                .replace(rounded[0].toString(), shortNum)
            channelSubscribers.text = label
            channelSubscribers.visibility = VISIBLE
        } else {
            val username = ChatObject.getPublicUsername(chat)
            if (!TextUtils.isEmpty(username)) {
                channelSubscribers.text = "@$username"
                channelSubscribers.visibility = VISIBLE
            } else {
                channelSubscribers.visibility = GONE
            }
        }

        updateJoinState(item.isJoined(currentAccount), animated = false)
        updateReactionState(item.chosenReactionEmoji, item.reactionCount, animated = false)
        updateCommentsCount(item.commentsCount, animated = false)

        val isSaved = item.isSavedToFavorites || ClipsPreferences.getInstance(currentAccount).isSavedFavorite(item.uniqueKey)
        item.isSavedToFavorites = isSaved
        updateBookmarkState(isSaved, animated = false)

        val replies = item.messageObject.messageOwner?.replies
        val chatFull = mc.getChatFull(item.channelId)
        val definitelyNoComments = replies != null && !replies.comments && chatFull != null && chatFull.linked_chat_id == 0L
        val commentAlpha = if (definitelyNoComments) 0.45f else 1f
        commentIcon.alpha = commentAlpha
        commentCount.alpha = commentAlpha

        val shares = item.forwardsCount
        if (shares > 0) {
            shareCount.setText(LocaleController.formatShortNumber(shares, null), false)
            shareCount.visibility = VISIBLE
        } else {
            shareCount.setText("", false)
            shareCount.visibility = GONE
        }

        val rawCaption = item.caption
        if (!TextUtils.isEmpty(rawCaption)) {
            fullCaption = Emoji.replaceEmoji(rawCaption, captionView.paint.fontMetricsInt, false)
            captionView.visibility = VISIBLE
            renderCaption()
        } else {
            fullCaption = null
            captionView.visibility = GONE
        }
        updateMetaRow(item)
        metaRow.visibility = GONE
        progressBar.setProgress(0f, 0f)
        setControlsVisible(true, animated = false)
    }

    fun updateBookmarkState(saved: Boolean, animated: Boolean) {
        bookmarkIcon.colorFilter = PorterDuffColorFilter(if (saved) 0xFFFFD60A.toInt() else Color.WHITE, PorterDuff.Mode.SRC_IN)
        if (animated) {
            bookmarkIcon.animate().cancel()
            bookmarkIcon.scaleX = 0.65f
            bookmarkIcon.scaleY = 0.65f
            bookmarkIcon.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(260)
                .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                .start()
        }
    }

    fun setLikeButtonHiddenForQuickReaction(hidden: Boolean) {
        likeIconSlot.visibility = if (hidden) INVISIBLE else VISIBLE
    }

    fun setShareButtonHiddenForQuickShare(hidden: Boolean) {
        shareIcon.visibility = if (hidden) INVISIBLE else VISIBLE
    }

    private fun updateMetaRow(item: ClipItem) {
        val sb = StringBuilder()
        val views = item.viewsCount
        if (views > 0) {
            sb.append(LocaleController.formatString(R.string.ClipsViewsCount, LocaleController.formatShortNumber(views, null)))
        }
        val date = item.date
        if (date > 0) {
            if (sb.isNotEmpty()) sb.append(" · ")
            sb.append(LocaleController.formatDateTime(date.toLong(), true))
        }
        metaText.text = sb.toString()
    }

    private fun renderCaption() {
        val caption = fullCaption
        if (TextUtils.isEmpty(caption)) return
        if (captionExpanded) {
            captionView.maxLines = 14
            captionView.text = caption
            return
        }
        captionView.maxLines = 2
        var width = captionView.width - captionView.paddingLeft - captionView.paddingRight
        if (width <= 0) {
            width = maxOf(dp(180), AndroidUtilities.displaySize.x - dp(28))
        }
        lastCaptionMeasuredWidth = width
        val layout = StaticLayout.Builder.obtain(caption!!, 0, caption.length, captionView.paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .build()
        if (layout.lineCount <= 2) {
            captionView.text = caption
            return
        }
        val suffix = "… ${LocaleController.getString(R.string.ClipsMore)}"
        val line2Start = layout.getLineStart(1)
        var end = layout.getLineEnd(1)
        while (end > line2Start) {
            val candidate = caption.subSequence(0, end).toString().trim()
            val sb = SpannableStringBuilder(candidate)
            val s = sb.length
            sb.append(suffix)
            sb.setSpan(ForegroundColorSpan(0xAAFFFFFF.toInt()), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val test = StaticLayout.Builder.obtain(sb, 0, sb.length, captionView.paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .build()
            if (test.lineCount <= 2) {
                captionView.text = sb
                return
            }
            end -= if (end > line2Start + 4) 2 else 1
        }
        captionView.text = caption
    }

    private fun toggleCaptionExpanded() {
        if (TextUtils.isEmpty(fullCaption) && metaText.length() == 0) return
        ClipsGlass.performHaptic(captionView, false)
        TransitionManager.beginDelayedTransition(
            controlsContainer,
            AutoTransition().setDuration(220).setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT),
        )
        captionExpanded = !captionExpanded
        (bottomInfoContainer.layoutParams as MarginLayoutParams).also {
            it.rightMargin = if (captionExpanded) dp(68) else dp(14)
            bottomInfoContainer.layoutParams = it
        }
        renderCaption()
        metaRow.visibility = if (captionExpanded && metaText.length() > 0) VISIBLE else GONE
    }

    fun updateJoinState(isJoined: Boolean, animated: Boolean) {
        joined = isJoined
        if (animated) {
            val set = TransitionSet()
                .addTransition(ChangeBounds())
                .addTransition(Fade())
                .setDuration(220)
                .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
            TransitionManager.beginDelayedTransition(headerRow, set)
        }
        joinButton.text = LocaleController.getString(if (isJoined) R.string.ClipsJoined else R.string.ClipsJoin)
        ClipsGlass.updateGlassProvider(
            joinButton,
            joinGlassDrawable,
            if (isJoined) ClipsGlass.joinJoined() else ClipsGlass.joinUnjoined(),
            15f,
        )
        if (animated) {
            joinButton.animate().cancel()
            joinButton.scaleX = 0.92f
            joinButton.scaleY = 0.92f
            joinButton.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(200)
                .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                .start()
        }
    }

    fun updateReactionState(emoji: String?, count: Int, animated: Boolean) {
        val isHeart = emoji == null || ClipItem.isHeartEmoji(emoji)
        if (isHeart) {
            likeEmojiView.visibility = GONE
            likeIcon.visibility = VISIBLE
            likeIcon.colorFilter = PorterDuffColorFilter(
                if (emoji != null) 0xFFFF375F.toInt() else Color.WHITE,
                PorterDuff.Mode.SRC_IN,
            )
            if (animated) {
                likeIcon.animate().cancel()
                val startScale = if (emoji != null) 0.62f else 0.85f
                likeIcon.scaleX = startScale
                likeIcon.scaleY = startScale
                likeIcon.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(280)
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                    .start()
            }
        } else {
            likeIcon.visibility = GONE
            likeEmojiView.visibility = VISIBLE
            likeEmojiView.text = Emoji.replaceEmoji(emoji, likeEmojiView.paint.fontMetricsInt, false)
            if (animated) {
                likeEmojiView.animate().cancel()
                likeEmojiView.scaleX = 0.55f
                likeEmojiView.scaleY = 0.55f
                likeEmojiView.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(280)
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                    .start()
            }
        }
        if (count > 0) {
            likeCount.setText(LocaleController.formatShortNumber(count, null), animated)
            likeCount.visibility = VISIBLE
        } else {
            likeCount.setText("", false)
            likeCount.visibility = GONE
        }
    }

    fun updateCommentsCount(count: Int, animated: Boolean = true) {
        if (count > 0) {
            commentCount.setText(LocaleController.formatShortNumber(count, null), animated)
            commentCount.visibility = VISIBLE
        } else {
            commentCount.setText("", false)
            commentCount.visibility = GONE
        }
    }

    fun setVideoSize(width: Int, height: Int) {
        if (width > 0 && height > 0 && (videoWidth != width || videoHeight != height)) {
            videoWidth = width
            videoHeight = height
            applyVideoTransform()
        }
    }

    fun setVideoFirstFrameRendered(rendered: Boolean) {
        textureView.animate().cancel()
        if (rendered) {
            setBuffering(false)
            textureView.animate().alpha(1f).setDuration(140).start()
        } else {
            textureView.alpha = 0f
        }
    }

    fun setBuffering(buffering: Boolean) {
        if (bufferingRequested == buffering) return
        bufferingRequested = buffering
        AndroidUtilities.cancelRunOnUIThread(showBufferingRunnable)
        if (buffering) {
            AndroidUtilities.runOnUIThread(showBufferingRunnable, 550L)
        } else {
            bufferingSpinner.animate().cancel()
            if (bufferingSpinner.visibility == VISIBLE) {
                bufferingSpinner.animate()
                    .alpha(0f)
                    .setDuration(140)
                    .withEndAction {
                        if (!bufferingRequested) bufferingSpinner.visibility = GONE
                    }
                    .start()
            }
        }
    }

    fun setPausedState(paused: Boolean) {
        if (isPausedState != paused) {
            isPausedState = paused
            progressBar.setExpanded(paused)
            updateTimecodeVisibility(paused || progressBar.dragging)
        }
    }

    fun showPlayPausePulse(isPlayingNowPaused: Boolean) {
        setPausedState(isPlayingNowPaused)
        centerPlayIcon.setImageResource(if (isPlayingNowPaused) R.drawable.filled_gift_pause_24 else R.drawable.filled_gift_play_24)
        centerPlayIndicator.animate().cancel()
        centerPlayIndicator.alpha = 0f
        centerPlayIndicator.scaleX = 0.7f
        centerPlayIndicator.scaleY = 0.7f
        AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(centerPlayIndicator, ALPHA, 1f),
                ObjectAnimator.ofFloat(centerPlayIndicator, SCALE_X, 1f),
                ObjectAnimator.ofFloat(centerPlayIndicator, SCALE_Y, 1f),
            )
            duration = 140
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    centerPlayIndicator.animate()
                        .alpha(0f)
                        .scaleX(1.18f)
                        .scaleY(1.18f)
                        .setStartDelay(220)
                        .setDuration(220)
                        .start()
                }
            })
            start()
        }
    }

    fun updateProgress(progress: Float, buffered: Float, durationMs: Long) {
        lastReportedProgress = progress
        if (durationMs > 0) lastDurationMs = durationMs
        progressBar.setProgress(progress, buffered)
        if (progressBar.dragging || isPausedState) {
            updateTimecodeText(progress)
        }
    }

    private fun updateTimecodeText(progress: Float) {
        if (lastDurationMs <= 0) return
        val curSec = maxOf(0, ((lastDurationMs * progress.coerceIn(0f, 1f)) / 1000L).toInt())
        val totSec = maxOf(0, (lastDurationMs / 1000L).toInt())
        timecodePill.text = "${AndroidUtilities.formatShortDuration(curSec)} / ${AndroidUtilities.formatShortDuration(totSec)}"
    }

    private fun updateTimecodeVisibility(visible: Boolean) {
        if (visible && lastDurationMs > 0) {
            updateTimecodeText(if (progressBar.dragging) progressBar.progress else lastReportedProgress)
            timecodePill.visibility = VISIBLE
            timecodePill.animate().cancel()
            timecodePill.animate().alpha(1f).setDuration(150).start()
        } else {
            timecodePill.animate().cancel()
            timecodePill.animate().alpha(0f).setDuration(150).withEndAction {
                if (!progressBar.dragging && !isPausedState) {
                    timecodePill.visibility = GONE
                }
            }.start()
        }
    }

    fun setControlsAlpha(alpha: Float, animated: Boolean) {
        controlsContainer.animate().cancel()
        if (animated) {
            controlsContainer.animate().alpha(alpha).setDuration(180).start()
        } else {
            controlsContainer.alpha = alpha
        }
    }

    fun setControlsVisible(visible: Boolean, animated: Boolean) {
        if (controlsVisible == visible && animated) return
        controlsVisible = visible
        setControlsAlpha(if (visible) 1f else 0f, animated)
    }

    private fun applyVideoTransform() {
        val viewW = width
        val viewH = height
        if (viewW <= 0 || viewH <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val viewAspect = viewW / viewH.toFloat()
        val videoAspect = videoWidth / videoHeight.toFloat()
        var scaleX = 1f
        var scaleY = 1f
        val crop = boundItem?.isVertical == true
        if (crop) {
            if (videoAspect > viewAspect) {
                scaleX = videoAspect / viewAspect
            } else {
                scaleY = viewAspect / videoAspect
            }
        } else {
            if (videoAspect > viewAspect) {
                scaleY = viewAspect / videoAspect
            } else {
                scaleX = videoAspect / viewAspect
            }
        }
        val matrix = Matrix().apply {
            setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
        }
        textureView.setTransform(matrix)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        setBuffering(false)
        cancelLikeLongPress()
        likeIconSlot.visibility = VISIBLE
        cancelShareLongPress()
        shareIcon.visibility = VISIBLE
    }

    /** Header row positioning the Join pill directly beside the channel name/subscribers block. */
    private class ChannelHeaderRow(context: Context) : ViewGroup(context) {
        private val gap = dp(10)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxW = MeasureSpec.getSize(widthMeasureSpec)
            val info = getChildAt(0)
            val join = getChildAt(1)
            var joinW = 0
            var joinH = dp(30)
            if (join != null && join.visibility != GONE) {
                join.measure(
                    MeasureSpec.makeMeasureSpec(maxW / 2, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(dp(30), MeasureSpec.EXACTLY),
                )
                joinW = join.measuredWidth
                joinH = join.measuredHeight
            }
            val infoMaxW = maxOf(0, maxW - if (joinW > 0) joinW + gap else 0)
            var infoH = 0
            if (info != null && info.visibility != GONE) {
                info.measure(
                    MeasureSpec.makeMeasureSpec(infoMaxW, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                infoH = info.measuredHeight
            }
            setMeasuredDimension(maxW, maxOf(infoH, joinH))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val h = b - t
            val info = getChildAt(0)
            val join = getChildAt(1)
            var x = 0
            if (info != null && info.visibility != GONE) {
                val ih = info.measuredHeight
                val iw = info.measuredWidth
                val it = (h - ih) / 2
                info.layout(0, it, iw, it + ih)
                x = iw + gap
            }
            if (join != null && join.visibility != GONE) {
                val jh = join.measuredHeight
                val jw = join.measuredWidth
                val jt = (h - jh) / 2
                join.layout(x, jt, x + jw, jt + jh)
            }
        }
    }

    private inner class ProgressScrubView(context: Context) : View(context) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x22FFFFFF
            strokeCap = Paint.Cap.ROUND
        }
        private val bufferPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x40FFFFFF
            strokeCap = Paint.Cap.ROUND
        }
        private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xAAFFFFFF.toInt()
            strokeCap = Paint.Cap.ROUND
        }

        var progress = 0f
            private set
        private var buffered = 0f
        var dragging = false
            private set
        private var expanded = false

        fun setExpanded(expanded: Boolean) {
            this.expanded = expanded
            invalidate()
        }

        fun setProgress(progress: Float, buffered: Float) {
            if (dragging) return
            this.progress = progress.coerceIn(0f, 1f)
            this.buffered = buffered.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (width <= 0) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    delegate.onScrubStateChanged(true)
                    updateDragProgress(event.x)
                    updateTimecodeVisibility(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragging) {
                        updateDragProgress(event.x)
                        updateTimecodeText(progress)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        delegate.onScrubStateChanged(false)
                        delegate.onSeekTo(progress)
                        updateTimecodeVisibility(isPausedState)
                        invalidate()
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun updateDragProgress(x: Float) {
            progress = (x / width.toFloat()).coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cy = height / 2f
            val thick = dragging || expanded
            val stroke = dp(if (thick) 4.5f else 1.5f).toFloat()
            val pad = stroke / 2f
            val end = width - pad
            val len = maxOf(0f, end - pad)
            trackPaint.color = if (thick) 0x40FFFFFF else 0x22FFFFFF
            progressPaint.color = if (thick) Color.WHITE else 0xAAFFFFFF.toInt()
            trackPaint.strokeWidth = stroke
            bufferPaint.strokeWidth = stroke
            progressPaint.strokeWidth = stroke
            canvas.drawLine(pad, cy, end, cy, trackPaint)
            if (buffered > 0f) {
                canvas.drawLine(pad, cy, pad + len * buffered, cy, bufferPaint)
            }
            if (progress > 0f) {
                canvas.drawLine(pad, cy, pad + len * progress, cy, progressPaint)
            }
            if (dragging) {
                canvas.drawCircle(pad + len * progress, cy, dp(6.5f).toFloat(), progressPaint)
            }
        }
    }
}
