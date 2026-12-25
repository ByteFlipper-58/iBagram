package org.telegram.ui.IBagram

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.webkit.MimeTypeMap
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.core.view.NestedScrollingParent2
import androidx.core.view.NestedScrollingParentHelper
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.Emoji
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaController
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.R
import org.telegram.messenger.Utilities
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.BottomSheet
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.CubicBezierInterpolator
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.ScaleStateListAnimator
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl
import org.telegram.ui.PhotoViewer
import org.telegram.ui.Stories.recorder.ButtonWithCounterView
import org.telegram.utils.glass.BaseFragmentSimpleGlass
import org.telegram.utils.glass.fade.GlassFadeBlurredDrawable
import org.telegram.utils.glass.fade.GlassFadeRangeParams
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * Full-screen expandable, Edge-to-Edge native Telegram 13.4 bottom sheet for Message History:
 * - Renders every revision cleanly "as in chat" (formatted text, Telegram entities, emojis).
 * - Smoothly expands to 100% full screen via drag or scrolling up (morphing top corners 28dp -> 0dp,
 *   applying status bar inset & light/dark status bar icons), and collapses/dismisses on downward pull.
 * - Top & bottom progressive blur-fade curtains via Telegram's `BaseFragmentSimpleGlass` +
 *   `GlassFadeBlurredDrawable`, with cards scrolling visibly behind BOTH the top header and the
 *   floating bottom "Copy All" / "Go to Message" button.
 * - Includes built-in inline Voice Note & Round Video (circle) players, media previews, Open & Save.
 */
class IBagramEditHistorySheet private constructor(
    context: Context,
    private val account: Int,
    private val dialogId: Long,
    private val messageId: Int,
    private val initialMessage: TLRPC.Message?,
    resourcesProvider: Theme.ResourcesProvider? = null,
    private val onJumpToMessage: (() -> Unit)? = null,
    private val onDeleteLocal: (() -> Unit)? = null,
) : BottomSheet(context, false, resourcesProvider) {

    @JvmOverloads
    constructor(
        context: Context,
        account: Int,
        messageObject: MessageObject,
        resourcesProvider: Theme.ResourcesProvider? = null,
    ) : this(
        context = context,
        account = account,
        dialogId = messageObject.dialogId,
        messageId = messageObject.id,
        initialMessage = messageObject.messageOwner,
        resourcesProvider = resourcesProvider,
        onJumpToMessage = null,
        onDeleteLocal = null,
    )

    @JvmOverloads
    constructor(
        context: Context,
        account: Int,
        dialogId: Long,
        messageId: Int,
        resourcesProvider: Theme.ResourcesProvider? = null,
        onJumpToMessage: (() -> Unit)? = null,
        onDeleteLocal: (() -> Unit)? = null,
    ) : this(
        context = context,
        account = account,
        dialogId = dialogId,
        messageId = messageId,
        initialMessage = null,
        resourcesProvider = resourcesProvider,
        onJumpToMessage = onJumpToMessage,
        onDeleteLocal = onDeleteLocal,
    )

    private sealed class SheetItem {
        data class StatusBanner(
            val isViewOnce: Boolean,
            val isDeleted: Boolean,
            val timestampSec: Long,
            val deltaSec: Long,
            val hasPreservedMedia: Boolean,
        ) : SheetItem()

        data class VersionCard(
            val key: String,
            val badge: String,
            val isCurrent: Boolean,
            val isOriginal: Boolean,
            val isDeletedFinal: Boolean,
            val isViewOnce: Boolean,
            val timestampSec: Long,
            val deltaFromOlderSec: Long,
            val text: String,
            val mediaTag: String,
            val mediaPath: String,
            val message: TLRPC.Message?,
            val entities: ArrayList<TLRPC.MessageEntity>,
        ) : SheetItem()
    }

    private val items = ArrayList<SheetItem>()
    private val versionCards = ArrayList<SheetItem.VersionCard>()
    private var timelineData: IBagramHistoryController.FullTimelineData? = null

    @Volatile
    private var sheetDismissed = false

    private var lastBottomInset = 0
    private var rootHeight = 0
    private var collapsedTop = 0f
    private var sheetTop = 0f
    private var sheetTopInitialized = false
    private var currentCornerPx = 0f
    private var sheetAnimator: ValueAnimator? = null
    private var lastLightStatusBar: Boolean? = null

    // Single coordinated inline media player (voice notes + round videos)
    private var activeMediaPlayer: MediaPlayer? = null
    private var activePlayKey: String? = null
    private var activePlayPaused = false
    private var activeRoundMuted = false
    private var activeSurface: Surface? = null
    private var activeProgressRunnable: Runnable? = null
    private var activePlaybackListener: ((positionMs: Int, durationMs: Int, playing: Boolean) -> Unit)? = null

    private val rootContainer: ExpandableSheetRoot
    private val sheetCard: FrameLayout
    private val sheetCardBg: GradientDrawable
    private val simpleGlass: BaseFragmentSimpleGlass
    private val grabberView: View
    private val topHeaderOverlay: LinearLayout
    private val titleView: TextView
    private val subtitleView: TextView
    private val listView: RecyclerListView
    private val emptyView: TextView
    private val bottomFooterOverlay: LinearLayout
    private val primaryButton: ButtonWithCounterView
    private val secondaryButton: TextView
    private val adapter: SheetAdapter

    private val sheetCanvasColor: Int
        get() = getThemedColor(Theme.key_windowBackgroundGray)

    private val cardSurfaceColor: Int
        get() = getThemedColor(Theme.key_windowBackgroundWhite)

    private val isLightSheet: Boolean
        get() = AndroidUtilities.computePerceivedBrightness(cardSurfaceColor) > 0.721f

    private val primaryTextColor: Int
        get() = getThemedColor(Theme.key_windowBackgroundWhiteBlackText)

    private val secondaryTextColor: Int
        get() = getThemedColor(Theme.key_windowBackgroundWhiteGrayText)

    private val accentColor: Int
        get() = getThemedColor(Theme.key_featuredStickers_addButton)

    private val chipBgColor: Int
        get() = ColorUtils.setAlphaComponent(primaryTextColor, if (isLightSheet) 14 else 24)

    private val selectorColor: Int
        get() = getThemedColor(Theme.key_listSelector)

    private val redColor: Int
        get() = getThemedColor(Theme.key_text_RedBold)

    private val amberColor: Int
        get() = if (isLightSheet) 0xFFE68A00.toInt() else 0xFFFFB74D.toInt()

    init {
        this.currentAccount = account
        backgroundPaddingLeft = 0
        backgroundPaddingTop = 0
        setApplyTopPadding(false)
        setApplyBottomPadding(false)
        useBackgroundTopPadding = false
        occupyNavigationBar = true
        occupyNavigationBarWithoutKeyboard = true
        setBackgroundColor(Color.TRANSPARENT)

        simpleGlass = BaseFragmentSimpleGlass(glassEngine) { sheetCanvasColor }
        currentCornerPx = dp(28f).toFloat()

        rootContainer = ExpandableSheetRoot(context)

        sheetCardBg = GradientDrawable().apply {
            setColor(sheetCanvasColor)
            cornerRadii = floatArrayOf(currentCornerPx, currentCornerPx, currentCornerPx, currentCornerPx, 0f, 0f, 0f, 0f)
        }

        sheetCard = FrameLayout(context).apply {
            isClickable = true
            background = sheetCardBg
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val r = currentCornerPx
                    if (r <= 0.5f) {
                        outline.setRect(0, 0, view.width, view.height)
                    } else {
                        outline.setRoundRect(0, 0, view.width, view.height + r.toInt(), r)
                    }
                }
            }
        }
        rootContainer.addView(sheetCard, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))

        // Layer 0: Full-height RecyclerListView scrolling visibly behind top header & bottom CTA
        adapter = SheetAdapter()
        listView = RecyclerListView(context, resourcesProvider).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false)
            this.adapter = this@IBagramEditHistorySheet.adapter
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setSelectorType(9)
            setSelectorDrawableColor(0)
            setPadding(dp(16), dp(80), dp(16), dp(96))
            setOnItemClickListener { _, position ->
                val item = items.getOrNull(position) as? SheetItem.VersionCard ?: return@setOnItemClickListener
                if (item.text.isNotEmpty()) {
                    copySingleVersion(item)
                } else if (item.mediaTag.isNotEmpty()) {
                    openMediaForVersion(item)
                }
            }
        }
        emptyView = TextView(context).apply {
            text = LocaleController.getString(R.string.IBagramEditHistoryEmpty)
            setTextColor(secondaryTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(112), dp(24), dp(96))
            visibility = View.GONE
        }
        sheetCard.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
        sheetCard.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP))

        // Layer 1: Native Telegram 13.4 Liquid Glass Floating Toolbar over progressive blur-fade curtain
        topHeaderOverlay = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(12))
        }
        val topFade = simpleGlass.createActionBarFadeDrawable(topHeaderOverlay)
        if (topFade is GlassFadeBlurredDrawable) {
            topFade.setMaskRange(GlassFadeRangeParams.FILL)
            topFade.setOverlayRange(GlassFadeRangeParams.FILL)
            topFade.setOverlayOnlyRange(GlassFadeRangeParams.FILL)
            topFade.setOverlayAlpha(185)
            topFade.setOverlayOnlyAlpha(235)
        }
        topHeaderOverlay.background = topFade

        grabberView = View(context).apply {
            background = GradientDrawable().apply {
                setColor(getThemedColor(Theme.key_sheet_scrollUp))
                cornerRadius = dp(2f).toFloat()
            }
        }
        topHeaderOverlay.addView(grabberView, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 8))

        val glassProvider = BlurredBackgroundProviderImpl.simpleActionBar(resourcesProvider)
        val topBar = FrameLayout(context).apply {
            setPadding(dp(14), 0, dp(14), 0)
            clipChildren = false
            clipToPadding = false
        }

        val titlePill = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = dp(44)
            setPadding(dp(20), dp(4), dp(20), dp(4))
            background = simpleGlass.factory.create(this, glassProvider).apply {
                setRadius(dp(22f).toFloat())
            }
        }
        titleView = TextView(context).apply {
            text = LocaleController.getString(R.string.IBagramEditHistory)
            setTextColor(primaryTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f)
            typeface = AndroidUtilities.bold()
            gravity = Gravity.CENTER
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitleView = TextView(context).apply {
            text = LocaleController.getString(R.string.Loading)
            setTextColor(secondaryTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            gravity = Gravity.CENTER
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        titlePill.addView(titleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
        titlePill.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 0))
        topBar.addView(
            titlePill,
            LayoutHelper.createFrame(
                LayoutHelper.WRAP_CONTENT,
                LayoutHelper.WRAP_CONTENT.toFloat(),
                Gravity.CENTER,
                54f,
                0f,
                54f,
                0f,
            ),
        )

        val closeCircleBtn = FrameLayout(context).apply {
            isClickable = true
            isFocusable = true
            background = simpleGlass.factory.create(this, glassProvider).apply {
                setRadius(dp(22f).toFloat())
            }
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.clips_close_24)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    colorFilter = PorterDuffColorFilter(primaryTextColor, PorterDuff.Mode.SRC_IN)
                },
                LayoutHelper.createFrame(20, 20, Gravity.CENTER),
            )
            ScaleStateListAnimator.apply(this, 0.08f, 1.3f)
            setOnClickListener { dismiss() }
        }
        topBar.addView(closeCircleBtn, LayoutHelper.createFrame(44, 44, Gravity.RIGHT or Gravity.CENTER_VERTICAL))
        topHeaderOverlay.addView(topBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48))

        sheetCard.addView(topHeaderOverlay, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP))

        // Layer 2: Floating Bottom Action Bar over scrolling content with progressive blur-fade curtain
        bottomFooterOverlay = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(26), dp(16), dp(14))
            visibility = View.GONE
        }
        val bottomFade = simpleGlass.createNavigationBarFadeDrawable(bottomFooterOverlay)
        if (bottomFade is GlassFadeBlurredDrawable) {
            bottomFade.setMaskRange(GlassFadeRangeParams.FILL)
            bottomFade.setOverlayRange(GlassFadeRangeParams.FILL)
            bottomFade.setOverlayOnlyRange(GlassFadeRangeParams.FILL)
            bottomFade.setOverlayAlpha(185)
            bottomFade.setOverlayOnlyAlpha(235)
        }
        bottomFooterOverlay.background = bottomFade

        primaryButton = ButtonWithCounterView(context, resourcesProvider).apply {
            setRound()
        }
        bottomFooterOverlay.addView(primaryButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48))

        secondaryButton = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            typeface = AndroidUtilities.bold()
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(2))
            visibility = View.GONE
        }
        bottomFooterOverlay.addView(secondaryButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 4f, 0f, 0f))

        sheetCard.addView(bottomFooterOverlay, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM))

        topHeaderOverlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncListPaddings() }
        bottomFooterOverlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncListPaddings() }

        glassEngine.setRoot(sheetCard)
        simpleGlass.setViews(sheetCard, listView, null, resourcesProvider)

        setCustomView(rootContainer)
        loadTimeline()
    }

    override fun canDismissWithSwipe(): Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        backgroundPaddingLeft = 0
        backgroundPaddingTop = 0
        containerView?.apply {
            background = null
            setPadding(0, 0, 0, 0)
            clipChildren = false
            clipToPadding = false
        }
        container?.clipChildren = false
        setOverlayNavBarColor(Color.TRANSPARENT)
        AndroidUtilities.setLightNavigationBar(this, isLightSheet)
        applyBottomInset()
    }

    override fun onOpenAnimationEnd() {
        super.onOpenAnimationEnd()
        glassEngine.invalidate()
    }

    override fun onInsetsChanged() {
        super.onInsetsChanged()
        applyBottomInset()
    }

    private fun applyBottomInset() {
        val inset = getSystemBottomInset()
        if (lastBottomInset != inset) {
            lastBottomInset = inset
            bottomFooterOverlay.setPadding(dp(16), dp(26), dp(16), dp(14) + inset)
            syncListPaddings()
            glassEngine.invalidate()
        }
    }

    private fun syncListPaddings() {
        val topPad = topHeaderOverlay.height.takeIf { it > 0 }?.plus(dp(2))?.coerceAtLeast(dp(76)) ?: dp(88)
        val footerH = if (bottomFooterOverlay.visibility == View.VISIBLE && bottomFooterOverlay.height > 0) {
            bottomFooterOverlay.height - dp(6)
        } else {
            dp(20) + lastBottomInset
        }
        val effectiveSheetOffset = sheetTop.coerceIn(0f, collapsedTop).toInt()
        val botPad = (footerH + effectiveSheetOffset).coerceAtLeast(dp(20) + lastBottomInset)
        if (listView.paddingTop != topPad || listView.paddingBottom != botPad) {
            listView.setPadding(dp(16), topPad, dp(16), botPad)
        }
    }

    private fun applySheetTop(newTop: Float) {
        val maxTop = if (rootHeight > 0) rootHeight.toFloat() else AndroidUtilities.displaySize.y.toFloat()
        sheetTop = newTop.coerceIn(0f, maxTop)
        sheetCard.translationY = sheetTop

        // Pin bottom floating CTA + blur-fade to screen bottom during expansion;
        // once pulled below collapsedTop (dismiss gesture), glide the entire sheet down together.
        val footerCounter = -sheetTop.coerceAtMost(collapsedTop)
        bottomFooterOverlay.translationY = footerCounter

        // Smooth morph to full screen (28dp -> 0dp corners, status bar padding, grabber fade)
        @Suppress("DEPRECATION")
        val statusBarH = AndroidUtilities.statusBarHeight
        val morphRange = (statusBarH * 2).coerceAtLeast(dp(48)).toFloat()
        val fullProgress = (1f - (sheetTop / morphRange)).coerceIn(0f, 1f)

        val nextCorner = dp(28f) * (1f - fullProgress)
        if (abs(nextCorner - currentCornerPx) > 0.4f) {
            currentCornerPx = nextCorner
            sheetCardBg.cornerRadii = floatArrayOf(nextCorner, nextCorner, nextCorner, nextCorner, 0f, 0f, 0f, 0f)
            sheetCard.invalidateOutline()
        }

        val targetTopPad = dp(8) + (statusBarH * fullProgress).toInt()
        if (topHeaderOverlay.paddingTop != targetTopPad) {
            topHeaderOverlay.setPadding(0, targetTopPad, 0, dp(12))
        }
        grabberView.alpha = (1f - fullProgress * 1.4f).coerceIn(0f, 1f)

        val wantLightStatusBar = fullProgress > 0.55f && isLightSheet
        if (lastLightStatusBar != wantLightStatusBar) {
            lastLightStatusBar = wantLightStatusBar
            window?.decorView?.let { AndroidUtilities.setLightStatusBar(it, wantLightStatusBar) }
        }

        syncListPaddings()
        glassEngine.invalidate()
    }

    private fun animateSheetTopTo(target: Float, dismissAfter: Boolean = false) {
        sheetAnimator?.cancel()
        val start = sheetTop
        if (abs(target - start) < 1f) {
            applySheetTop(target)
            if (dismissAfter) dismiss()
            return
        }
        sheetAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = if (dismissAfter) 220L else 280L
            interpolator = CubicBezierInterpolator.EASE_OUT_QUINT
            addUpdateListener { anim ->
                applySheetTop(anim.animatedValue as Float)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    sheetAnimator = null
                    if (dismissAfter && !sheetDismissed && !isDismissed) {
                        dismiss()
                    }
                }
            })
            start()
        }
    }

    private fun settleSheetPosition(velocityY: Float) {
        if (sheetTop > collapsedTop + dp(72) || (sheetTop > collapsedTop + dp(12) && velocityY > 900f)) {
            animateSheetTopTo(rootHeight.toFloat().coerceAtLeast(AndroidUtilities.displaySize.y.toFloat()), dismissAfter = true)
            return
        }
        if (sheetTop < collapsedTop) {
            val expand = when {
                velocityY < -700f -> true
                velocityY > 700f -> false
                else -> sheetTop < collapsedTop * 0.55f
            }
            animateSheetTopTo(if (expand) 0f else collapsedTop)
        } else {
            animateSheetTopTo(collapsedTop)
        }
    }

    override fun dismiss() {
        sheetDismissed = true
        sheetAnimator?.cancel()
        stopActivePlayback()
        super.dismiss()
    }

    override fun dismissInternal() {
        sheetDismissed = true
        sheetAnimator?.cancel()
        stopActivePlayback()
        super.dismissInternal()
    }

    /**
     * Full-screen container supporting:
     * - Smooth nested scroll expansion to full screen (`sheetTop = 0`) and collapse/dismiss
     * - Header drag to expand/collapse/dismiss + tap grabber to toggle full screen
     * - Tap transparent backdrop above `sheetTop` to dismiss
     */
    private inner class ExpandableSheetRoot(context: Context) : FrameLayout(context), NestedScrollingParent2 {
        private val nestedHelper = NestedScrollingParentHelper(this)
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var headerDragging = false
        private var headerDownX = 0f
        private var headerDownY = 0f
        private var headerLastY = 0f
        private var velocityTracker: VelocityTracker? = null

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val h = MeasureSpec.getSize(heightMeasureSpec).takeIf { it > 0 } ?: AndroidUtilities.displaySize.y
            setMeasuredDimension(w, h)
            sheetCard.measure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
            )
            if (rootHeight != h) {
                rootHeight = h
                collapsedTop = (h * 0.40f).coerceIn(dp(120).toFloat(), h * 0.50f)
                if (!sheetTopInitialized) {
                    sheetTopInitialized = true
                    applySheetTop(collapsedTop)
                } else if (sheetTop > 1f) {
                    applySheetTop(sheetTop.coerceAtMost(collapsedTop))
                }
            }
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.action == MotionEvent.ACTION_DOWN && ev.y < sheetTop) {
                dismiss()
                return true
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            val inHeader = ev.y >= sheetTop && ev.y <= sheetTop + topHeaderOverlay.height.coerceAtLeast(dp(64))
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    headerDragging = false
                    if (inHeader) {
                        headerDownX = ev.x
                        headerDownY = ev.y
                        headerLastY = ev.y
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (velocityTracker != null) {
                        velocityTracker?.addMovement(ev)
                        val dy = ev.y - headerDownY
                        val dx = ev.x - headerDownX
                        if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                            headerDragging = true
                            headerLastY = ev.y
                            sheetAnimator?.cancel()
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!headerDragging && velocityTracker != null) {
                        // Tap on grabber pill toggles full-screen <-> sheet cleanly
                        val inGrabber = ev.y >= sheetTop && ev.y <= sheetTop + dp(26) &&
                            abs(ev.x - width / 2f) < dp(56)
                        if (inGrabber && ev.actionMasked == MotionEvent.ACTION_UP) {
                            animateSheetTopTo(if (sheetTop > dp(16)) 0f else collapsedTop)
                        }
                    }
                    velocityTracker?.recycle()
                    velocityTracker = null
                    headerDragging = false
                }
            }
            return super.onInterceptTouchEvent(ev)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (!headerDragging) return super.onTouchEvent(ev)
            velocityTracker?.addMovement(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.y - headerLastY
                    headerLastY = ev.y
                    applySheetTop(sheetTop + dy)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    var vy = 0f
                    velocityTracker?.let {
                        it.computeCurrentVelocity(1000)
                        vy = it.yVelocity
                        it.recycle()
                    }
                    velocityTracker = null
                    headerDragging = false
                    settleSheetPosition(vy)
                }
            }
            return true
        }

        /* ---------- NestedScrollingParent2 ---------- */

        override fun onStartNestedScroll(child: View, target: View, axes: Int, type: Int): Boolean {
            val vertical = (axes and ViewCompat.SCROLL_AXIS_VERTICAL) != 0
            if (vertical && type == ViewCompat.TYPE_TOUCH) {
                sheetAnimator?.cancel()
            }
            return vertical
        }

        override fun onNestedScrollAccepted(child: View, target: View, axes: Int, type: Int) {
            nestedHelper.onNestedScrollAccepted(child, target, axes, type)
        }

        override fun onNestedPreScroll(target: View, dx: Int, dy: Int, consumed: IntArray, type: Int) {
            if (dy > 0 && sheetTop > 0f) {
                // Scrolling UP: expand sheet smoothly toward full screen before scrolling list
                val consumeY = minOf(dy.toFloat(), sheetTop)
                applySheetTop(sheetTop - consumeY)
                consumed[1] = consumeY.toInt()
            } else if (dy < 0 && !listView.canScrollVertically(-1)) {
                // Scrolling DOWN at top of list: collapse sheet (and allow dismiss pull on touch)
                if (type == ViewCompat.TYPE_TOUCH) {
                    applySheetTop(sheetTop - dy)
                    consumed[1] = dy
                } else if (sheetTop < collapsedTop) {
                    val maxDelta = collapsedTop - sheetTop
                    val consumeY = minOf((-dy).toFloat(), maxDelta)
                    applySheetTop(sheetTop + consumeY)
                    consumed[1] = -consumeY.toInt()
                }
            }
        }

        override fun onNestedScroll(target: View, dxConsumed: Int, dyConsumed: Int, dxUnconsumed: Int, dyUnconsumed: Int, type: Int) {
            if (dyUnconsumed < 0 && !listView.canScrollVertically(-1) && type == ViewCompat.TYPE_TOUCH) {
                applySheetTop(sheetTop - dyUnconsumed)
            }
        }

        override fun onNestedPreFling(target: View, velocityX: Float, velocityY: Float): Boolean {
            if (velocityY > 600f && sheetTop > 0f) {
                animateSheetTopTo(0f)
                return true
            }
            if (velocityY < -600f && !listView.canScrollVertically(-1)) {
                settleSheetPosition(-velocityY)
                return true
            }
            return false
        }

        override fun onStopNestedScroll(target: View, type: Int) {
            nestedHelper.onStopNestedScroll(target, type)
            if (type == ViewCompat.TYPE_TOUCH && sheetTop > 0f && abs(sheetTop - collapsedTop) > 1f) {
                settleSheetPosition(0f)
            }
        }
    }

    /* ==================== Single Coordinated Inline Media Player ==================== */

    private fun stopActivePlayback() {
        activeProgressRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        activeProgressRunnable = null
        val prevListener = activePlaybackListener
        activePlaybackListener = null
        activePlayKey = null
        activePlayPaused = false
        try {
            activeMediaPlayer?.apply {
                if (isPlaying) stop()
                reset()
                release()
            }
        } catch (_: Throwable) {
        }
        activeMediaPlayer = null
        try {
            activeSurface?.release()
        } catch (_: Throwable) {
        }
        activeSurface = null
        prevListener?.invoke(0, 0, false)
    }

    private fun toggleInlinePlayback(
        key: String,
        file: File,
        surface: Surface? = null,
        muted: Boolean = false,
        listener: (positionMs: Int, durationMs: Int, playing: Boolean) -> Unit,
    ) {
        if (activePlayKey == key && activeMediaPlayer != null) {
            val mp = activeMediaPlayer!!
            activePlaybackListener = listener
            try {
                if (mp.isPlaying) {
                    mp.pause()
                    activePlayPaused = true
                    activeProgressRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
                    listener(mp.currentPosition, mp.duration.coerceAtLeast(1), false)
                } else {
                    if (surface != null && surface.isValid) {
                        mp.setSurface(surface)
                    }
                    mp.start()
                    activePlayPaused = false
                    startProgressTicker()
                    listener(mp.currentPosition, mp.duration.coerceAtLeast(1), true)
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramEditHistorySheet: toggle playback failed", e)
                stopActivePlayback()
            }
            return
        }

        stopActivePlayback()
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                if (surface != null && surface.isValid) {
                    setSurface(surface)
                }
                val vol = if (muted) 0f else 1f
                setVolume(vol, vol)
                setOnPreparedListener { player ->
                    if (sheetDismissed || activeMediaPlayer != player) {
                        runCatching { player.release() }
                        return@setOnPreparedListener
                    }
                    player.start()
                    activePlayPaused = false
                    startProgressTicker()
                    activePlaybackListener?.invoke(0, player.duration.coerceAtLeast(1), true)
                }
                setOnCompletionListener { player ->
                    if (activeMediaPlayer == player) {
                        val dur = runCatching { player.duration }.getOrDefault(0)
                        activeProgressRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
                        activePlayPaused = true
                        runCatching { player.seekTo(0) }
                        activePlaybackListener?.invoke(0, dur, false)
                    }
                }
                setOnErrorListener { _, _, _ ->
                    stopActivePlayback()
                    true
                }
                prepareAsync()
            }
            activeMediaPlayer = mp
            activePlayKey = key
            activePlayPaused = false
            activeRoundMuted = muted
            activeSurface = surface
            activePlaybackListener = listener
        } catch (e: Throwable) {
            FileLog.e("IBagramEditHistorySheet: failed starting inline player", e)
            stopActivePlayback()
            BulletinFactory.of(container, resourcesProvider)
                .createErrorBulletin(LocaleController.getString(R.string.IBagramHistoryMediaNotCached))
                .show()
        }
    }

    private fun seekInlinePlayback(key: String, positionMs: Int) {
        if (activePlayKey != key) return
        try {
            activeMediaPlayer?.seekTo(positionMs)
        } catch (_: Throwable) {
        }
    }

    private fun setRoundMuted(key: String, muted: Boolean) {
        activeRoundMuted = muted
        if (activePlayKey == key) {
            val vol = if (muted) 0f else 1f
            runCatching { activeMediaPlayer?.setVolume(vol, vol) }
        }
    }

    private fun startProgressTicker() {
        activeProgressRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        val ticker = object : Runnable {
            override fun run() {
                val mp = activeMediaPlayer ?: return
                if (sheetDismissed || activePlayPaused) return
                try {
                    if (mp.isPlaying) {
                        val pos = mp.currentPosition
                        val dur = mp.duration.coerceAtLeast(1)
                        activePlaybackListener?.invoke(pos, dur, true)
                        AndroidUtilities.runOnUIThread(this, 60L)
                    }
                } catch (_: Throwable) {
                }
            }
        }
        activeProgressRunnable = ticker
        AndroidUtilities.runOnUIThread(ticker, 60L)
    }

    private fun createHeaderCircleButton(context: Context, iconRes: Int, iconSizeDp: Int): FrameLayout =
        FrameLayout(context).apply {
            background = Theme.createSimpleSelectorCircleDrawable(dp(36), chipBgColor, selectorColor)
            ScaleStateListAnimator.apply(this, 0.08f, 1.25f)
            addView(
                ImageView(context).apply {
                    setImageResource(iconRes)
                    colorFilter = PorterDuffColorFilter(primaryTextColor, PorterDuff.Mode.SRC_IN)
                },
                LayoutHelper.createFrame(iconSizeDp, iconSizeDp, Gravity.CENTER),
            )
        }

    private fun loadTimeline() {
        val controller = IBagramHistoryController.getInstance(account)
        controller.loadFullMessageTimeline(
            dialogId = dialogId,
            messageId = messageId,
            liveMessage = initialMessage,
        ) { data ->
            if (sheetDismissed || isDismissed) return@loadFullMessageTimeline
            timelineData = data
            items.clear()
            versionCards.clear()

            val currentMsg = data.currentMessage
            val deletedRec = data.deletedRecord
            val revisions = data.revisions
            val isViewOnce = deletedRec?.isViewOnce == true || controller.isViewOncePreserved(dialogId, messageId)
            val isDeleted = controller.isMessageDeleted(dialogId, messageId) || (deletedRec != null && !deletedRec.isViewOnce)

            data class RawVersion(
                val timestampSec: Long,
                val text: String,
                val mediaTag: String,
                val mediaPath: String,
                val message: TLRPC.Message?,
                val entities: ArrayList<TLRPC.MessageEntity>,
            )

            val raw = ArrayList<RawVersion>()
            if (currentMsg != null) {
                val curText = IBagramHistoryController.extractMessageText(currentMsg)
                val curMedia = IBagramHistoryController.extractMediaTag(currentMsg)
                val curMediaPath = currentMsg.attachPath.orEmpty().ifEmpty { deletedRec?.mediaPath.orEmpty() }
                val curEntities = ArrayList<TLRPC.MessageEntity>(currentMsg.entities ?: emptyList())
                val curTs = (if (currentMsg.edit_date > 0) currentMsg.edit_date else currentMsg.date).toLong()
                val topMatchesCurrent = revisions.firstOrNull()?.let {
                    it.text == curText &&
                        it.mediaTag == curMedia &&
                        !IBagramHistoryController.describeEntityDiff(it.entities, it.text, curEntities, curText).hasChanges
                } ?: false
                if (!topMatchesCurrent && (curText.isNotEmpty() || curMedia.isNotEmpty())) {
                    raw.add(RawVersion(curTs, curText, curMedia, curMediaPath, currentMsg, curEntities))
                }
            } else if (deletedRec != null && revisions.isEmpty()) {
                raw.add(
                    RawVersion(
                        timestampSec = deletedRec.msgDateSec.toLong(),
                        text = deletedRec.previewText,
                        mediaTag = deletedRec.mediaTag,
                        mediaPath = deletedRec.mediaPath,
                        message = deletedRec.message,
                        entities = ArrayList(),
                    )
                )
            }

            for (rev in revisions) {
                val ts = if (rev.editDateSec > 0) rev.editDateSec.toLong() else rev.savedAtSec
                raw.add(RawVersion(ts, rev.text, rev.mediaTag, rev.mediaPath, rev.message, rev.entities))
            }

            val totalVersions = raw.size
            for (idx in raw.indices) {
                val cur = raw[idx]
                val older = raw.getOrNull(idx + 1)
                val isFirst = idx == 0
                val isOriginal = idx == totalVersions - 1
                val editNum = totalVersions - idx - 1
                val badge = when {
                    isFirst && isViewOnce && totalVersions == 1 ->
                        LocaleController.getString(R.string.IBagramViewOnceSavedBadge)
                    isFirst && isDeleted && totalVersions == 1 ->
                        LocaleController.getString(R.string.IBagramEditHistoryDeletedOriginal)
                    isFirst && isDeleted ->
                        LocaleController.getString(R.string.IBagramEditHistoryFinalBeforeDelete)
                    isFirst ->
                        LocaleController.getString(R.string.IBagramEditHistoryCurrent)
                    isOriginal ->
                        LocaleController.getString(R.string.IBagramEditHistoryOriginal)
                    else ->
                        LocaleController.formatString(R.string.IBagramEditHistoryEditNum, editNum)
                }
                val delta = if (older != null && cur.timestampSec > 0L && older.timestampSec > 0L && cur.timestampSec >= older.timestampSec) {
                    cur.timestampSec - older.timestampSec
                } else {
                    -1L
                }
                versionCards.add(
                    SheetItem.VersionCard(
                        key = "${dialogId}_${messageId}_v$idx",
                        badge = badge,
                        isCurrent = isFirst,
                        isOriginal = isOriginal,
                        isDeletedFinal = isFirst && isDeleted,
                        isViewOnce = isFirst && isViewOnce,
                        timestampSec = cur.timestampSec,
                        deltaFromOlderSec = delta,
                        text = cur.text,
                        mediaTag = cur.mediaTag,
                        mediaPath = cur.mediaPath,
                        message = cur.message,
                        entities = cur.entities,
                    )
                )
            }

            if (deletedRec != null && (isDeleted || isViewOnce)) {
                val latestTs = versionCards.firstOrNull()?.timestampSec ?: deletedRec.msgDateSec.toLong()
                val delta = if (latestTs > 0L && deletedRec.deletedAtSec >= latestTs) {
                    deletedRec.deletedAtSec - latestTs
                } else -1L
                val hasMedia = deletedRec.mediaPath.isNotEmpty() && File(deletedRec.mediaPath).exists()
                items.add(
                    SheetItem.StatusBanner(
                        isViewOnce = isViewOnce,
                        isDeleted = isDeleted,
                        timestampSec = deletedRec.deletedAtSec,
                        deltaSec = delta,
                        hasPreservedMedia = hasMedia,
                    )
                )
            }
            items.addAll(versionCards)

            val senderName = controller.resolveSenderName(dialogId, data.senderId)
            titleView.text = when {
                versionCards.size >= 2 -> LocaleController.getString(R.string.IBagramEditHistory)
                isViewOnce -> LocaleController.getString(R.string.IBagramViewOnceTitle)
                isDeleted -> LocaleController.getString(R.string.IBagramEditHistoryDeletedOriginal)
                else -> LocaleController.getString(R.string.IBagramEditHistory)
            }
            val subParts = ArrayList<String>()
            if (senderName.isNotEmpty()) subParts.add(senderName)
            if (versionCards.size >= 2) {
                subParts.add(LocaleController.formatString(R.string.IBagramEditHistoryCount, versionCards.size))
            } else if (isViewOnce) {
                subParts.add(LocaleController.getString(R.string.IBagramViewOnceSavedBadge))
            } else if (isDeleted) {
                subParts.add(LocaleController.getString(R.string.IBagramDeletedMark))
            }
            subtitleView.text = subParts.joinToString(" · ")

            val hasVersions = versionCards.isNotEmpty()
            emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            listView.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE

            configureFooter(hasVersions, isDeleted)
            adapter.notifyDataSetChanged()
            sheetCard.post {
                syncListPaddings()
                glassEngine.invalidate()
            }
        }
    }

    private fun configureFooter(hasVersions: Boolean, isDeleted: Boolean) {
        if (!hasVersions) {
            bottomFooterOverlay.visibility = View.GONE
            return
        }
        bottomFooterOverlay.visibility = View.VISIBLE

        if (onJumpToMessage != null) {
            primaryButton.setText(LocaleController.getString(R.string.IBagramHistoryGoToChat), false)
            primaryButton.setOnClickListener {
                dismiss()
                onJumpToMessage.invoke()
            }
            if (isDeleted && onDeleteLocal != null) {
                secondaryButton.visibility = View.VISIBLE
                secondaryButton.text = LocaleController.getString(R.string.IBagramDeleteLocally)
                secondaryButton.setTextColor(redColor)
                secondaryButton.setOnClickListener {
                    dismiss()
                    onDeleteLocal.invoke()
                }
            } else {
                secondaryButton.visibility = View.GONE
            }
        } else {
            primaryButton.setText(LocaleController.getString(R.string.IBagramEditHistoryCopyAll), false)
            primaryButton.setOnClickListener { copyFullTimeline() }
            secondaryButton.visibility = View.GONE
        }
    }

    /* ==================== Media Open & Save ==================== */

    private fun resolvePlayableFile(entry: SheetItem.VersionCard): File? {
        if (entry.mediaPath.isNotEmpty()) {
            val f = File(entry.mediaPath)
            if (f.exists() && f.length() > 0L) return f
        }
        return IBagramHistoryController.getInstance(account).resolveExistingMediaFile(entry.message)
    }

    private fun openMediaForVersion(entry: SheetItem.VersionCard) {
        val activity = AndroidUtilities.findActivity(context) ?: return
        val file = resolvePlayableFile(entry)
        val msg = entry.message
        if (msg != null && (
                msg.media is TLRPC.TL_messageMediaPhoto ||
                    MessageObject.isVideoDocument(MessageObject.getDocument(msg)) ||
                    MessageObject.isGifDocument(MessageObject.getDocument(msg))
                )
        ) {
            try {
                if (file != null && TextUtils.isEmpty(msg.attachPath)) {
                    msg.attachPath = file.absolutePath
                }
                val mo = MessageObject(account, msg, false, false)
                PhotoViewer.getInstance().setParentActivity(activity, resourcesProvider)
                if (PhotoViewer.getInstance().openPhoto(mo, 0L, 0L, 0L, null, false)) {
                    return
                }
            } catch (_: Throwable) {
            }
        }

        if (file == null || !file.exists()) {
            BulletinFactory.of(container, resourcesProvider)
                .createErrorBulletin(LocaleController.getString(R.string.IBagramHistoryMediaNotCached))
                .show()
            return
        }

        val mime = guessMimeType(file, msg)
        try {
            if (AndroidUtilities.openForView(file, file.name, mime, activity, resourcesProvider, false)) {
                return
            }
        } catch (_: Throwable) {
        }
        try {
            val uri = FileProvider.getUriForFile(activity, ApplicationLoader.getApplicationId() + ".provider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(intent, entry.mediaTag.ifEmpty { file.name }))
        } catch (_: Throwable) {
            BulletinFactory.of(container, resourcesProvider)
                .createErrorBulletin(LocaleController.getString(R.string.NoHandleAppInstalled))
                .show()
        }
    }

    private fun saveMediaForVersion(entry: SheetItem.VersionCard) {
        val file = resolvePlayableFile(entry)
        if (file == null || !file.exists()) {
            BulletinFactory.of(container, resourcesProvider)
                .createErrorBulletin(LocaleController.getString(R.string.IBagramHistoryMediaNotCached))
                .show()
            return
        }
        val msg = entry.message
        val mime = guessMimeType(file, msg)
        val saveType = when {
            mime.startsWith("image/") -> 0
            mime.startsWith("video/") -> 1
            mime.startsWith("audio/") -> 3
            else -> 2
        }
        MediaController.saveFile(
            file.absolutePath,
            context,
            saveType,
            file.name,
            mime,
            { _ ->
                if (!sheetDismissed && !isDismissed) {
                    val label = if (saveType == 0 || saveType == 1) {
                        LocaleController.getString(R.string.IBagramHistoryMediaSavedGallery)
                    } else {
                        LocaleController.getString(R.string.IBagramHistoryMediaSavedDownloads)
                    }
                    BulletinFactory.of(container, resourcesProvider)
                        .createSimpleBulletin(R.raw.ic_download, label)
                        .show()
                }
            },
        )
    }

    private fun guessMimeType(file: File, msg: TLRPC.Message?): String {
        val docMime = MessageObject.getDocument(msg)?.mime_type
        if (!TextUtils.isEmpty(docMime)) return docMime!!
        val ext = file.extension.lowercase(Locale.US)
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return when {
            msg?.media is TLRPC.TL_messageMediaPhoto -> "image/jpeg"
            else -> "*/*"
        }
    }

    private fun copySingleVersion(entry: SheetItem.VersionCard) {
        val textToCopy = entry.text.ifEmpty {
            if (entry.mediaTag.isNotEmpty()) "[${entry.mediaTag}]" else ""
        }
        if (textToCopy.isEmpty()) return
        AndroidUtilities.addToClipboard(textToCopy)
        BulletinFactory.of(container, resourcesProvider)
            .createCopyBulletin(LocaleController.getString(R.string.MessageCopied))
            .show()
    }

    private fun copyFullTimeline() {
        if (versionCards.isEmpty()) return
        val sb = StringBuilder()
        sb.append(titleView.text)
        if (!TextUtils.isEmpty(subtitleView.text)) {
            sb.append(" — ").append(subtitleView.text)
        }
        sb.append("\n\n")
        for (entry in versionCards) {
            sb.append("• ").append(entry.badge)
            if (entry.timestampSec > 0L) {
                sb.append(" (").append(LocaleController.formatDateTime(entry.timestampSec, true)).append(")")
            }
            sb.append('\n')
            if (entry.mediaTag.isNotEmpty()) {
                sb.append("[").append(entry.mediaTag).append("] ")
            }
            sb.append(entry.text.ifEmpty { LocaleController.getString(R.string.IBagramHistoryNoText) })
            sb.append("\n\n")
        }
        AndroidUtilities.addToClipboard(sb.toString().trim())
        BulletinFactory.of(container, resourcesProvider)
            .createCopyBulletin(LocaleController.getString(R.string.IBagramEditHistoryCopiedAll))
            .show()
    }

    private fun formatDelta(deltaSec: Long): String {
        if (deltaSec < 0L) return ""
        return when {
            deltaSec < 60L -> LocaleController.formatString(R.string.IBagramDeltaSec, deltaSec.toInt())
            deltaSec < 3600L -> LocaleController.formatString(R.string.IBagramDeltaMin, (deltaSec / 60L).toInt())
            deltaSec < 86400L -> {
                val h = (deltaSec / 3600L).toInt()
                val m = ((deltaSec % 3600L) / 60L).toInt()
                if (m > 0) LocaleController.formatString(R.string.IBagramDeltaHourMin, h, m)
                else LocaleController.formatString(R.string.IBagramDeltaHour, h)
            }
            else -> LocaleController.formatString(R.string.IBagramDeltaDay, (deltaSec / 86400L).toInt())
        }
    }

    private fun formatMediaDuration(ms: Int): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val m = totalSec / 60
        val s = totalSec % 60
        return String.format(Locale.US, "%d:%02d", m, s)
    }

    /* ==================== Adapter & Clean Chat-Style Cards ==================== */

    private inner class SheetAdapter : RecyclerListView.SelectionAdapter() {
        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean =
            holder.itemViewType == TYPE_VERSION

        override fun getItemCount(): Int = items.size

        override fun getItemViewType(position: Int): Int = when (items[position]) {
            is SheetItem.StatusBanner -> TYPE_STATUS
            is SheetItem.VersionCard -> TYPE_VERSION
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val view: View = if (viewType == TYPE_STATUS) {
                StatusBannerCardView(parent.context)
            } else {
                VersionCardView(parent.context)
            }
            view.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(10)
            }
            return RecyclerListView.Holder(view)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = items[position]) {
                is SheetItem.StatusBanner -> (holder.itemView as StatusBannerCardView).bind(item)
                is SheetItem.VersionCard -> {
                    val largeMediaHero = versionCards.size == 1
                    (holder.itemView as VersionCardView).bind(item, largeMediaHero)
                }
            }
        }
    }

    private inner class StatusBannerCardView(context: Context) : LinearLayout(context) {
        private val iconBg: FrameLayout
        private val iconView: ImageView
        private val titleText: TextView
        private val subText: TextView

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(cardSurfaceColor)
                cornerRadius = dp(16f).toFloat()
            }

            iconBg = FrameLayout(context)
            iconView = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            iconBg.addView(iconView, LayoutHelper.createFrame(20, 20, Gravity.CENTER))
            addView(iconBg, LayoutHelper.createLinear(38, 38, Gravity.CENTER_VERTICAL, 0, 0, 12, 0))

            val col = LinearLayout(context).apply { orientation = VERTICAL }
            titleText = TextView(context).apply {
                setTextColor(primaryTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                typeface = AndroidUtilities.bold()
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            subText = TextView(context).apply {
                setTextColor(secondaryTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(titleText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
            col.addView(subText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 1.5f, 0f, 0f))
            addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f))
        }

        fun bind(banner: SheetItem.StatusBanner) {
            val accentTint = if (banner.isDeleted) redColor else amberColor
            iconBg.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ColorUtils.setAlphaComponent(accentTint, if (isLightSheet) 26 else 40))
            }
            iconView.setImageResource(if (banner.isDeleted) R.drawable.msg_delete else R.drawable.msg_mini_fireon)
            iconView.colorFilter = PorterDuffColorFilter(accentTint, PorterDuff.Mode.SRC_IN)

            titleText.text = when {
                banner.isDeleted && banner.isViewOnce -> LocaleController.getString(R.string.IBagramViewOnceDeletedTitle)
                banner.isViewOnce -> LocaleController.getString(R.string.IBagramViewOnceBannerTitle)
                else -> LocaleController.getString(R.string.IBagramEditHistoryDeletedEventTitle)
            }
            val dateStr = LocaleController.formatDateTime(banner.timestampSec, true)
            val delta = formatDelta(banner.deltaSec)
            val parts = ArrayList<String>()
            parts.add(dateStr)
            if (delta.isNotEmpty()) parts.add("+$delta")
            if (banner.hasPreservedMedia) parts.add(LocaleController.getString(R.string.IBagramEditHistoryMediaPreserved))
            subText.text = parts.joinToString(" · ")
        }
    }

    /** Custom circular progress ring overlaid on the inline round video player. */
    private inner class RoundProgressRingView(context: Context) : View(context) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(3f).toFloat()
            color = 0x44FFFFFF
        }
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(3f).toFloat()
            strokeCap = Paint.Cap.ROUND
            color = accentColor
        }
        private val ovalRect = RectF()
        var progress: Float = 0f
            set(value) {
                val clamped = value.coerceIn(0f, 1f)
                if (field != clamped) {
                    field = clamped
                    invalidate()
                }
            }

        override fun onDraw(canvas: Canvas) {
            val inset = dp(2.5f).toFloat()
            ovalRect.set(inset, inset, width - inset, height - inset)
            if (progress > 0f) {
                canvas.drawArc(ovalRect, 0f, 360f, false, trackPaint)
                canvas.drawArc(ovalRect, -90f, 360f * progress, false, arcPaint)
            }
        }
    }

    private inner class VersionCardView(context: Context) : LinearLayout(context) {
        private val statusDot: View
        private val badgeView: TextView
        private val dateView: TextView
        private val copyIconBtn: ImageView
        private val mediaContainer: LinearLayout

        // Inline Voice Player
        private val voicePlayerRow: LinearLayout
        private val voicePlayBtn: FrameLayout
        private val voicePlayIcon: ImageView
        private val voiceSeekBar: SeekBar
        private val voiceTimeView: TextView

        // Inline Round Video Player (кружок)
        private val roundPlayerWrapper: LinearLayout
        private val roundCircleFrame: FrameLayout
        private val roundTextureView: TextureView
        private val roundThumbImage: BackupImageView
        private val roundProgressRing: RoundProgressRingView
        private val roundPlayBadge: FrameLayout
        private val roundBottomOverlay: LinearLayout
        private val roundTimeView: TextView
        private val roundMuteBtn: ImageView

        // Standard Photo / Video / Document Previews
        private val heroMediaFrame: FrameLayout
        private val heroMediaImage: BackupImageView
        private val heroPlayOverlay: FrameLayout
        private val compactMediaRow: LinearLayout
        private val compactThumbFrame: FrameLayout
        private val compactThumbImage: BackupImageView
        private val compactPlayOverlay: ImageView
        private val mediaTitleView: TextView
        private val mediaSubView: TextView
        private val mediaOpenBtn: TextView
        private val mediaSaveBtn: TextView

        private val bodyView: TextView

        private var boundEntry: SheetItem.VersionCard? = null
        private var boundPlayableFile: File? = null
        private var boundDocDurationSec: Int = 0
        private var userSeeking = false

        init {
            orientation = VERTICAL
            setPadding(dp(16), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(cardSurfaceColor)
                cornerRadius = dp(16f).toFloat()
            }

            val topRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            statusDot = View(context)
            topRow.addView(statusDot, LayoutHelper.createLinear(8, 8, Gravity.CENTER_VERTICAL, 0, 0, 8, 0))

            badgeView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                typeface = AndroidUtilities.bold()
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            topRow.addView(badgeView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0))

            dateView = TextView(context).apply {
                setTextColor(secondaryTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                isSingleLine = true
            }
            topRow.addView(dateView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0f, 0f, 4f, 0f))

            copyIconBtn = ImageView(context).apply {
                setImageResource(R.drawable.msg_copy)
                colorFilter = PorterDuffColorFilter(secondaryTextColor, PorterDuff.Mode.SRC_IN)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(5), dp(5), dp(5), dp(5))
                background = Theme.createSelectorDrawable(selectorColor, Theme.RIPPLE_MASK_CIRCLE_20DP)
                setOnClickListener { boundEntry?.let { copySingleVersion(it) } }
            }
            topRow.addView(copyIconBtn, LayoutHelper.createLinear(28, 28, Gravity.CENTER_VERTICAL))
            addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

            // Media Attachment Container
            mediaContainer = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = GradientDrawable().apply {
                    setColor(ColorUtils.setAlphaComponent(primaryTextColor, if (isLightSheet) 8 else 16))
                    cornerRadius = dp(12f).toFloat()
                }
                visibility = View.GONE
            }

            // 1. Inline Voice Note / Audio Player
            voicePlayerRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(4), dp(6), dp(4))
                visibility = View.GONE
            }
            voicePlayBtn = FrameLayout(context).apply {
                background = Theme.createSimpleSelectorCircleDrawable(
                    dp(42),
                    accentColor,
                    ColorUtils.blendARGB(accentColor, Color.BLACK, 0.14f),
                )
                ScaleStateListAnimator.apply(this, 0.08f, 1.25f)
                setOnClickListener { handleVoicePlayTap() }
            }
            voicePlayIcon = ImageView(context).apply {
                setImageResource(R.drawable.filled_gift_play_24)
                colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            }
            voicePlayBtn.addView(voicePlayIcon, LayoutHelper.createFrame(22, 22, Gravity.CENTER))
            voicePlayerRow.addView(voicePlayBtn, LayoutHelper.createLinear(42, 42, Gravity.CENTER_VERTICAL, 0, 0, 10, 0))

            val voiceCol = LinearLayout(context).apply { orientation = VERTICAL }
            voiceSeekBar = SeekBar(context).apply {
                max = 1000
                progressTintList = ColorStateList.valueOf(accentColor)
                thumbTintList = ColorStateList.valueOf(accentColor)
                progressBackgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primaryTextColor, 40))
                setPadding(dp(6), dp(2), dp(6), dp(2))
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser && activePlayKey == boundEntry?.key) {
                            val dur = runCatching { activeMediaPlayer?.duration ?: 0 }.getOrDefault(0)
                            if (dur > 0) {
                                val target = (progress.toLong() * dur / 1000L).toInt()
                                voiceTimeView.text = "${formatMediaDuration(target)} / ${formatMediaDuration(dur)}"
                            }
                        }
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar?) {
                        userSeeking = true
                    }

                    override fun onStopTrackingTouch(seekBar: SeekBar?) {
                        userSeeking = false
                        val entry = boundEntry ?: return
                        val dur = runCatching { activeMediaPlayer?.duration ?: 0 }.getOrDefault(0)
                        if (activePlayKey == entry.key && dur > 0) {
                            val target = ((seekBar?.progress ?: 0).toLong() * dur / 1000L).toInt()
                            seekInlinePlayback(entry.key, target)
                        }
                    }
                })
            }
            voiceTimeView = TextView(context).apply {
                setTextColor(secondaryTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setPadding(dp(6), 0, 0, 0)
            }
            voiceCol.addView(voiceSeekBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
            voiceCol.addView(voiceTimeView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 1f, 0f, 0f))
            voicePlayerRow.addView(voiceCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f))
            mediaContainer.addView(voicePlayerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 0f, 0f, 6f))

            // 2. Inline Round Video (кружок) Player
            roundPlayerWrapper = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(4), 0, dp(6))
                visibility = View.GONE
            }
            roundCircleFrame = FrameLayout(context).apply {
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
                setOnClickListener { handleRoundPlayTap() }
            }
            roundTextureView = TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                        val entry = boundEntry ?: return
                        if (activePlayKey == entry.key && activeMediaPlayer != null) {
                            try {
                                activeSurface?.release()
                                val surf = Surface(st)
                                activeSurface = surf
                                activeMediaPlayer?.setSurface(surf)
                            } catch (_: Throwable) {
                            }
                        }
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        if (activePlayKey == boundEntry?.key) {
                            stopActivePlayback()
                        }
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
            roundCircleFrame.addView(roundTextureView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))

            roundThumbImage = BackupImageView(context).apply {
                setRoundRadius(dp(90))
            }
            roundCircleFrame.addView(roundThumbImage, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))

            roundProgressRing = RoundProgressRingView(context)
            roundCircleFrame.addView(roundProgressRing, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))

            roundPlayBadge = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x99000000.toInt())
                }
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.filled_gift_play_24)
                        colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
                    },
                    LayoutHelper.createFrame(24, 24, Gravity.CENTER),
                )
            }
            roundCircleFrame.addView(roundPlayBadge, LayoutHelper.createFrame(48, 48, Gravity.CENTER))

            roundBottomOverlay = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = GradientDrawable().apply {
                    setColor(0x99000000.toInt())
                    cornerRadius = dp(10f).toFloat()
                }
            }
            roundTimeView = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                typeface = AndroidUtilities.bold()
            }
            roundMuteBtn = ImageView(context).apply {
                setImageResource(R.drawable.msg_unmute)
                colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
                setPadding(dp(4), dp(2), 0, dp(2))
                setOnClickListener {
                    val key = boundEntry?.key ?: return@setOnClickListener
                    val nextMuted = !activeRoundMuted
                    setRoundMuted(key, nextMuted)
                    setImageResource(if (nextMuted) R.drawable.msg_mute else R.drawable.msg_unmute)
                }
            }
            roundBottomOverlay.addView(roundTimeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT))
            roundBottomOverlay.addView(roundMuteBtn, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 2, 0, 0, 0))
            roundCircleFrame.addView(roundBottomOverlay, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0f, 0f, 0f, 10f))

            roundPlayerWrapper.addView(roundCircleFrame, LayoutHelper.createLinear(176, 176, Gravity.CENTER_HORIZONTAL))
            mediaContainer.addView(roundPlayerWrapper, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 0f, 0f, 6f))

            // 3. Standard Hero Visual Preview (Photo / Video / GIF)
            heroMediaFrame = FrameLayout(context).apply {
                visibility = View.GONE
                setOnClickListener { boundEntry?.let { openMediaForVersion(it) } }
            }
            heroMediaImage = BackupImageView(context).apply {
                setRoundRadius(dp(10))
            }
            heroMediaFrame.addView(heroMediaImage, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 190f))

            heroPlayOverlay = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x99000000.toInt())
                }
                visibility = View.GONE
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.msg_video)
                        colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
                    },
                    LayoutHelper.createFrame(24, 24, Gravity.CENTER),
                )
            }
            heroMediaFrame.addView(heroPlayOverlay, LayoutHelper.createFrame(48, 48, Gravity.CENTER))
            mediaContainer.addView(heroMediaFrame, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 190, 0f, 0f, 0f, 8f))

            // 4. Compact Media Metadata Row
            compactMediaRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            compactThumbFrame = FrameLayout(context).apply {
                setOnClickListener { boundEntry?.let { openMediaForVersion(it) } }
            }
            compactThumbImage = BackupImageView(context).apply {
                setRoundRadius(dp(10))
            }
            compactThumbFrame.addView(compactThumbImage, LayoutHelper.createFrame(52, 52f))
            compactPlayOverlay = ImageView(context).apply {
                setImageResource(R.drawable.msg_video)
                colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
                setPadding(dp(5), dp(5), dp(5), dp(5))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x99000000.toInt())
                }
                visibility = View.GONE
            }
            compactThumbFrame.addView(compactPlayOverlay, LayoutHelper.createFrame(24, 24, Gravity.CENTER))
            compactMediaRow.addView(compactThumbFrame, LayoutHelper.createLinear(52, 52, Gravity.CENTER_VERTICAL, 0, 0, 10, 0))

            val mediaInfoCol = LinearLayout(context).apply { orientation = VERTICAL }
            mediaTitleView = TextView(context).apply {
                setTextColor(primaryTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                typeface = AndroidUtilities.bold()
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            mediaSubView = TextView(context).apply {
                setTextColor(secondaryTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            mediaInfoCol.addView(mediaTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
            mediaInfoCol.addView(mediaSubView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 1.5f, 0f, 0f))
            compactMediaRow.addView(mediaInfoCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f))
            mediaContainer.addView(compactMediaRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

            // Media Action Pills (Open & Save)
            val mediaActionsRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            mediaOpenBtn = createMediaActionPill(context, LocaleController.getString(R.string.IBagramHistoryOpenMedia), accentColor) {
                boundEntry?.let { openMediaForVersion(it) }
            }
            mediaSaveBtn = createMediaActionPill(context, LocaleController.getString(R.string.IBagramHistorySaveMedia), primaryTextColor) {
                boundEntry?.let { saveMediaForVersion(it) }
            }
            mediaActionsRow.addView(mediaOpenBtn, LayoutHelper.createLinear(0, 34, 1f, 0, 0, 6, 0))
            mediaActionsRow.addView(mediaSaveBtn, LayoutHelper.createLinear(0, 34, 1f, 6, 0, 0, 0))
            mediaContainer.addView(mediaActionsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 8f, 0f, 0f))

            addView(mediaContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 10f, 0f, 0f))

            // Body Text (always rendered cleanly "as in chat")
            bodyView = TextView(context).apply {
                setTextColor(primaryTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f)
                setLineSpacing(dp(3f).toFloat(), 1.0f)
            }
            addView(bodyView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 8f, 0f, 0f))
        }

        private fun handleVoicePlayTap() {
            val entry = boundEntry ?: return
            val file = boundPlayableFile ?: return
            toggleInlinePlayback(entry.key, file, surface = null, muted = false) { posMs, durMs, playing ->
                if (boundEntry?.key != entry.key) return@toggleInlinePlayback
                voicePlayIcon.setImageResource(if (playing) R.drawable.filled_gift_pause_24 else R.drawable.filled_gift_play_24)
                val totalMs = if (durMs > 0) durMs else boundDocDurationSec * 1000
                if (!userSeeking && totalMs > 0) {
                    voiceSeekBar.progress = ((posMs.toLong() * 1000L) / totalMs).toInt().coerceIn(0, 1000)
                }
                voiceTimeView.text = if (totalMs > 0) {
                    "${formatMediaDuration(posMs)} / ${formatMediaDuration(totalMs)}"
                } else {
                    formatMediaDuration(posMs)
                }
            }
        }

        private fun handleRoundPlayTap() {
            val entry = boundEntry ?: return
            val file = boundPlayableFile ?: return
            val st = roundTextureView.surfaceTexture
            val surface = if (st != null) Surface(st) else null
            toggleInlinePlayback(entry.key, file, surface = surface, muted = activeRoundMuted) { posMs, durMs, playing ->
                if (boundEntry?.key != entry.key) return@toggleInlinePlayback
                roundPlayBadge.visibility = if (playing) View.GONE else View.VISIBLE
                roundThumbImage.visibility = if (playing) View.INVISIBLE else View.VISIBLE
                if (playing) {
                    applyCenterCropMatrix(roundTextureView)
                }
                val totalMs = if (durMs > 0) durMs else boundDocDurationSec * 1000
                roundProgressRing.progress = if (totalMs > 0) posMs.toFloat() / totalMs.toFloat() else 0f
                val displayMs = if (playing && totalMs > posMs) totalMs - posMs else totalMs
                roundTimeView.text = formatMediaDuration(displayMs)
            }
        }

        private fun applyCenterCropMatrix(tv: TextureView) {
            val mp = activeMediaPlayer ?: return
            val vw = runCatching { mp.videoWidth }.getOrDefault(0)
            val vh = runCatching { mp.videoHeight }.getOrDefault(0)
            val tw = tv.width
            val th = tv.height
            if (vw <= 0 || vh <= 0 || tw <= 0 || th <= 0) return
            val scaleX = tw.toFloat() / vw.toFloat()
            val scaleY = th.toFloat() / vh.toFloat()
            val maxScale = maxOf(scaleX, scaleY)
            val m = Matrix()
            m.setScale(vw * maxScale / tw, vh * maxScale / th, tw / 2f, th / 2f)
            tv.setTransform(m)
        }

        private fun createMediaActionPill(
            context: Context,
            label: String,
            fgColor: Int,
            onClick: () -> Unit,
        ): TextView {
            val bg = if (fgColor == accentColor) {
                ColorUtils.setAlphaComponent(accentColor, if (isLightSheet) 24 else 40)
            } else {
                ColorUtils.setAlphaComponent(primaryTextColor, if (isLightSheet) 12 else 22)
            }
            return TextView(context).apply {
                text = label
                setTextColor(fgColor)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                typeface = AndroidUtilities.bold()
                gravity = Gravity.CENTER
                isSingleLine = true
                background = Theme.createSimpleSelectorRoundRectDrawable(
                    dp(9),
                    bg,
                    ColorUtils.blendARGB(bg, primaryTextColor, 0.10f),
                )
                ScaleStateListAnimator.apply(this, 0.04f, 1.2f)
                setOnClickListener { onClick() }
            }
        }

        fun bind(entry: SheetItem.VersionCard, largeMediaHero: Boolean) {
            boundEntry = entry

            val dotColor = when {
                entry.isDeletedFinal -> redColor
                entry.isViewOnce -> amberColor
                entry.isCurrent -> accentColor
                else -> ColorUtils.setAlphaComponent(secondaryTextColor, 140)
            }
            statusDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
            }

            val delta = formatDelta(entry.deltaFromOlderSec)
            val labelSb = SpannableStringBuilder(entry.badge)
            val titleColor = when {
                entry.isDeletedFinal -> redColor
                entry.isViewOnce -> amberColor
                entry.isCurrent -> accentColor
                else -> primaryTextColor
            }
            labelSb.setSpan(ForegroundColorSpan(titleColor), 0, labelSb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (delta.isNotEmpty()) {
                val ds = labelSb.length
                labelSb.append("  +").append(delta)
                labelSb.setSpan(ForegroundColorSpan(secondaryTextColor), ds, labelSb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            badgeView.text = labelSb

            dateView.text = if (entry.timestampSec > 0L) {
                LocaleController.formatDateTime(entry.timestampSec, true)
            } else ""

            copyIconBtn.visibility = if (entry.text.isNotEmpty()) View.VISIBLE else View.GONE

            if (entry.mediaTag.isNotEmpty()) {
                mediaContainer.visibility = View.VISIBLE
                bindMediaPreview(entry, largeMediaHero)
            } else {
                mediaContainer.visibility = View.GONE
            }

            val formatted = buildFormattedText(entry.text, entry.entities)
            if (formatted.isEmpty()) {
                bodyView.visibility = View.GONE
            } else {
                bodyView.visibility = View.VISIBLE
                bodyView.text = Emoji.replaceEmoji(formatted, bodyView.paint.fontMetricsInt, false)
            }
        }

        private fun bindMediaPreview(entry: SheetItem.VersionCard, largeMediaHero: Boolean) {
            val file = resolvePlayableFile(entry)
            boundPlayableFile = file
            val msg = entry.message
            val doc = MessageObject.getDocument(msg)
            val photo = MessageObject.getPhoto(msg)
            val ext = file?.extension?.lowercase(Locale.US).orEmpty()
            val canPlayFile = file != null && file.exists() && file.length() > 0L

            val isRound = MessageObject.isRoundVideoDocument(doc)
            val isVoiceOrAudio = MessageObject.isVoiceDocument(doc) ||
                MessageObject.isMusicDocument(doc) ||
                (doc == null && ext in setOf("ogg", "opus", "m4a", "mp3", "wav"))
            val isVideo = !isRound && (MessageObject.isVideoDocument(doc) || MessageObject.isGifDocument(doc))
            val isVisual = !isRound && !isVoiceOrAudio && (
                photo != null || isVideo || MessageObject.isStickerDocument(doc) ||
                    ext in setOf("jpg", "jpeg", "png", "webp", "mp4", "gif")
                )

            boundDocDurationSec = extractDurationSec(doc)

            val isActiveCard = activePlayKey == entry.key && activeMediaPlayer != null && !activePlayPaused
            val curPosMs = if (activePlayKey == entry.key) runCatching { activeMediaPlayer?.currentPosition ?: 0 }.getOrDefault(0) else 0
            val curDurMs = if (activePlayKey == entry.key) runCatching { activeMediaPlayer?.duration ?: 0 }.getOrDefault(0) else boundDocDurationSec * 1000

            val showInlineVoice = isVoiceOrAudio && canPlayFile
            voicePlayerRow.visibility = if (showInlineVoice) View.VISIBLE else View.GONE
            if (showInlineVoice) {
                voicePlayIcon.setImageResource(if (isActiveCard) R.drawable.filled_gift_pause_24 else R.drawable.filled_gift_play_24)
                voiceSeekBar.progress = if (curDurMs > 0) ((curPosMs.toLong() * 1000L) / curDurMs).toInt().coerceIn(0, 1000) else 0
                voiceTimeView.text = if (curDurMs > 0) {
                    "${formatMediaDuration(curPosMs)} / ${formatMediaDuration(curDurMs)}"
                } else {
                    LocaleController.getString(R.string.IBagramInlinePlayerReady)
                }
            }

            val showInlineRound = isRound && canPlayFile
            roundPlayerWrapper.visibility = if (showInlineRound) View.VISIBLE else View.GONE
            if (showInlineRound) {
                roundPlayBadge.visibility = if (isActiveCard) View.GONE else View.VISIBLE
                roundThumbImage.visibility = if (isActiveCard) View.INVISIBLE else View.VISIBLE
                roundProgressRing.progress = if (curDurMs > 0) curPosMs.toFloat() / curDurMs.toFloat() else 0f
                roundTimeView.text = formatMediaDuration(if (curDurMs > 0) curDurMs else boundDocDurationSec * 1000)
                roundMuteBtn.setImageResource(if (activeRoundMuted) R.drawable.msg_mute else R.drawable.msg_unmute)
                loadThumbnailInto(roundThumbImage, file, msg, isVideo = true, large = true)
            }

            mediaTitleView.text = entry.mediaTag

            val subParts = ArrayList<String>()
            if (file != null && canPlayFile) {
                subParts.add(AndroidUtilities.formatFileSize(file.length()))
                subParts.add(LocaleController.getString(R.string.IBagramEditHistoryMediaPreserved))
            } else if (entry.mediaTag.isNotEmpty()) {
                subParts.add(LocaleController.getString(R.string.IBagramHistoryMediaNotCached))
            }
            mediaSubView.text = subParts.joinToString(" · ")

            val showOpenBtn = !showInlineVoice && !showInlineRound && (canPlayFile || (isVisual && msg != null))
            mediaOpenBtn.visibility = if (showOpenBtn) View.VISIBLE else View.GONE
            mediaSaveBtn.visibility = if (canPlayFile) View.VISIBLE else View.GONE

            val showHero = !showInlineRound && !showInlineVoice && largeMediaHero && isVisual && (canPlayFile || photo != null || doc != null)
            heroMediaFrame.visibility = if (showHero) View.VISIBLE else View.GONE
            compactThumbFrame.visibility = if (!showHero && !showInlineRound && !showInlineVoice && isVisual) View.VISIBLE else View.GONE
            compactMediaRow.visibility = if (showInlineVoice || showInlineRound) View.GONE else View.VISIBLE

            val targetImage = if (showHero) heroMediaImage else compactThumbImage
            if (showHero) {
                heroPlayOverlay.visibility = if (isVideo) View.VISIBLE else View.GONE
            } else {
                compactPlayOverlay.visibility = if (isVideo) View.VISIBLE else View.GONE
            }

            if (isVisual) {
                loadThumbnailInto(targetImage, file, msg, isVideo, showHero)
            }
        }

        private fun extractDurationSec(doc: TLRPC.Document?): Int {
            if (doc?.attributes == null) return 0
            for (attr in doc.attributes) {
                when (attr) {
                    is TLRPC.TL_documentAttributeAudio -> return attr.duration.toInt().coerceAtLeast(0)
                    is TLRPC.TL_documentAttributeVideo -> return attr.duration.toInt().coerceAtLeast(0)
                }
            }
            return 0
        }

        private fun loadThumbnailInto(
            imageView: BackupImageView,
            file: File?,
            msg: TLRPC.Message?,
            isVideo: Boolean,
            large: Boolean,
        ) {
            val placeholder = GradientDrawable().apply {
                setColor(ColorUtils.setAlphaComponent(primaryTextColor, 18))
                cornerRadius = dp(10f).toFloat()
            }
            val filter = if (large) "360_220" else "96_96"

            if (file != null && file.exists() && !isVideo) {
                imageView.setImage(ImageLocation.getForPath(file.absolutePath), filter, placeholder, null)
                return
            }
            if (file != null && file.exists() && isVideo) {
                imageView.setImageDrawable(placeholder)
                val path = file.absolutePath
                imageView.tag = path
                Utilities.globalQueue.postRunnable {
                    val bmp = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            ThumbnailUtils.createVideoThumbnail(File(path), Size(480, 320), null)
                        } else {
                            @Suppress("DEPRECATION")
                            ThumbnailUtils.createVideoThumbnail(path, MediaStore.Images.Thumbnails.MINI_KIND)
                        }
                    } catch (_: Throwable) {
                        null
                    }
                    if (bmp != null) {
                        AndroidUtilities.runOnUIThread {
                            if (imageView.tag == path && !sheetDismissed) {
                                imageView.setImageBitmap(bmp)
                            }
                        }
                    }
                }
                return
            }
            val photo = MessageObject.getPhoto(msg)
            if (photo != null && !photo.sizes.isNullOrEmpty()) {
                val size = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, if (large) 480 else 120)
                if (size != null) {
                    imageView.setImage(ImageLocation.getForPhoto(size, photo), filter, placeholder, msg)
                    return
                }
            }
            val doc = MessageObject.getDocument(msg)
            if (doc != null && !doc.thumbs.isNullOrEmpty()) {
                val thumb = FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, if (large) 320 else 120)
                if (thumb != null) {
                    imageView.setImage(ImageLocation.getForDocument(thumb, doc), filter, placeholder, msg)
                    return
                }
            }
            imageView.setImageDrawable(placeholder)
        }
    }

    private fun buildFormattedText(text: String, entities: ArrayList<TLRPC.MessageEntity>): CharSequence {
        if (text.isEmpty()) return ""
        val sb = SpannableStringBuilder(text)
        if (entities.isNotEmpty()) {
            try {
                MediaDataController.addTextStyleRuns(entities, text, sb)
            } catch (_: Throwable) {
            }
            for (e in entities) {
                if (e is TLRPC.TL_messageEntityTextUrl || e is TLRPC.TL_messageEntityUrl) {
                    val start = e.offset.coerceIn(0, sb.length)
                    val end = (e.offset + e.length).coerceIn(start, sb.length)
                    if (end > start) {
                        sb.setSpan(ForegroundColorSpan(accentColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            }
        }
        return sb
    }

    companion object {
        private const val TYPE_STATUS = 0
        private const val TYPE_VERSION = 1
    }
}
