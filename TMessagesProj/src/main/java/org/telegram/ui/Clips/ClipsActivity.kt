package org.telegram.ui.Clips

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ChatObject
import org.telegram.messenger.FileLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaController
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.SendMessagesHelper
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.RadioColorCell
import org.telegram.ui.ChatActivity
import org.telegram.ui.Components.Bulletin
import org.telegram.ui.Components.CubicBezierInterpolator
import org.telegram.ui.Components.ItemOptions
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RadialProgressView
import org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble
import org.telegram.ui.Components.ScaleStateListAnimator
import org.telegram.ui.Components.ShareAlert
import org.telegram.ui.Components.VideoPlayer
import org.telegram.ui.DialogsActivity
import org.telegram.ui.MainTabsActivity
import org.telegram.ui.ReportBottomSheet
import org.telegram.ui.Stories.DarkThemeResourceProvider
import org.telegram.utils.glass.BaseFragmentSimpleGlass
import org.telegram.utils.glass.source.GlassSourceRenderNode
import java.io.File

class ClipsActivity : BaseFragment(),
    MainTabsActivity.TabFragmentDelegate,
    ClipsFeedController.Listener,
    NotificationCenter.NotificationCenterDelegate,
    ClipPageView.Delegate {

    private val darkResourcesProvider: Theme.ResourcesProvider = DarkThemeResourceProvider()

    private var clipsGlass: BaseFragmentSimpleGlass? = null
    private lateinit var preferences: ClipsPreferences
    private lateinit var feedController: ClipsFeedController
    private lateinit var preloader: ClipsPreloader

    private var rootView: FrameLayout? = null
    private var recyclerView: RecyclerView? = null
    private var layoutManager: LinearLayoutManager? = null
    private var snapHelper: PagerSnapHelper? = null
    private var adapter: ClipsAdapter? = null
    private var topTabsView: ClipsTopTabsView? = null
    private var heartBurstOverlay: HeartBurstOverlayView? = null
    private var commentsOverlay: ClipCommentsOverlay? = null
    private var quickSelectorOverlay: ClipQuickSelectorOverlay? = null

    private var speedBadgeView: TextView? = null
    private var glassToastView: LinearLayout? = null
    private var glassToastIcon: ImageView? = null
    private var glassToastText: TextView? = null
    private var clearModeExitPill: LinearLayout? = null

    private val pendingSavedForwardKeys = ArrayList<String>()
    private val pendingUnsaveKeys = HashSet<String>()
    private var pendingSaveFileName: String? = null
    private var pendingSaveDoc: TLRPC.Document? = null

    private var emptyStateContainer: LinearLayout? = null
    private var emptyTitle: TextView? = null
    private var loadingSpinner: RadialProgressView? = null

    private var videoPlayer: VideoPlayer? = null
    private var activePageView: ClipPageView? = null
    private var activePlayingDocId: Long = 0L
    private var appliedVideoQuality: Int = ClipsPreferences.QUALITY_AUTO
    private var errorRecoveryClipKey: String? = null
    private var errorRecoveryStage: Int = 0
    private var refreshMessageReqId: Int = -1
    private var lastKickstartedClipKey: String? = null
    private var currentTab = 0
    private var currentPosition = RecyclerView.NO_POSITION
    private var statusBarHeight = 0
    private var navigationBarHeight = 0
    private var imeHeight = 0
    private var isResumed = false
    private var isScrubbing = false
    private var speedBoostActive = false
    private var clearMode = false
    private var handingOffToPip = false
    private var destroyed = false
    private var pendingFocusTab = -1
    private var pendingFocusIndex = -1
    private var glassTickCounter = 0

    private var watchSessionItem: ClipItem? = null
    private var watchSessionTab: Int = ClipsFeedController.TAB_FOR_YOU
    private var watchSessionStartedAtMs: Long = 0L
    private var watchSessionAccumulatedMs: Long = 0L
    private var watchSessionMaxProgress: Float = 0f
    private var watchSessionLastProgress: Float = 0f
    private var watchSessionLoops: Int = 0
    private var watchSessionMarkedWatched: Boolean = false

    private var bulletinDelegate: Bulletin.Delegate? = null

    private val hideGlassToastRunnable = Runnable { hideGlassToast() }

    private val progressTicker = object : Runnable {
        override fun run() {
            val player = videoPlayer
            val page = activePageView
            if (destroyed || !isResumed || player == null || page == null) return
            val duration = player.duration
            if (duration > 0 && duration != C.TIME_UNSET) {
                val progress = (player.currentPosition / duration.toFloat()).coerceIn(0f, 1f)
                val buffered = player.bufferedPercentage / 100f
                page.updateProgress(progress, buffered, duration)
                if (watchSessionItem != null && player.isPlaying) {
                    if (watchSessionLastProgress > 0.75f && progress < 0.25f) {
                        watchSessionLoops++
                        watchSessionMaxProgress = 1f
                    }
                    if (progress > watchSessionMaxProgress) {
                        watchSessionMaxProgress = progress
                    }
                    watchSessionLastProgress = progress
                    if (!watchSessionMarkedWatched) {
                        val elapsed = currentWatchElapsedMs()
                        if (elapsed >= 1500L || progress >= 0.25f) {
                            watchSessionMarkedWatched = true
                            watchSessionItem?.let { feedController.onClipMarkedWatched(it) }
                        }
                    }
                }
            }
            glassTickCounter++
            if ((glassTickCounter and 1) == 0 && player.isPlaying) {
                glassEngine.invalidate()
            }
            if (player.isPlaying) {
                AndroidUtilities.runOnUIThread(this, 60)
            }
        }
    }

    private fun currentWatchElapsedMs(): Long {
        val running = if (watchSessionStartedAtMs > 0L) {
            (SystemClock.uptimeMillis() - watchSessionStartedAtMs).coerceAtLeast(0L)
        } else {
            0L
        }
        return watchSessionAccumulatedMs + running
    }

    private fun startWatchSession(tab: Int, item: ClipItem) {
        if (watchSessionItem?.uniqueKey == item.uniqueKey && watchSessionTab == tab) {
            resumeWatchTimer()
            return
        }
        flushWatchSession()
        watchSessionItem = item
        watchSessionTab = tab
        watchSessionAccumulatedMs = 0L
        watchSessionStartedAtMs = SystemClock.uptimeMillis()
        watchSessionMaxProgress = 0f
        watchSessionLastProgress = 0f
        watchSessionLoops = 0
        watchSessionMarkedWatched = false
    }

    private fun pauseWatchTimer() {
        if (watchSessionStartedAtMs > 0L) {
            watchSessionAccumulatedMs += (SystemClock.uptimeMillis() - watchSessionStartedAtMs).coerceAtLeast(0L)
            watchSessionStartedAtMs = 0L
        }
    }

    private fun resumeWatchTimer() {
        if (watchSessionItem != null && watchSessionStartedAtMs == 0L) {
            watchSessionStartedAtMs = SystemClock.uptimeMillis()
        }
    }

    private fun flushWatchSession() {
        val item = watchSessionItem ?: return
        pauseWatchTimer()
        val elapsedMs = watchSessionAccumulatedMs
        val ratio = watchSessionMaxProgress
        val loops = watchSessionLoops
        val tab = watchSessionTab
        watchSessionItem = null
        watchSessionAccumulatedMs = 0L
        watchSessionStartedAtMs = 0L
        watchSessionMaxProgress = 0f
        watchSessionLastProgress = 0f
        watchSessionLoops = 0
        watchSessionMarkedWatched = false
        feedController.onClipWatchFinished(tab, item, elapsedMs, ratio, loops)
    }

    private val preferencesChangeListener = ClipsPreferences.ChangeListener { account, _ ->
        if (destroyed || account != currentAccount) return@ChangeListener
        videoPlayer?.setLooping(!preferences.isAutoScrollEnabled)
        val newQuality = preferences.videoQuality
        val qualityChanged = newQuality != appliedVideoQuality
        if (qualityChanged) {
            appliedVideoQuality = newQuality
            val player = videoPlayer
            val activeItem = activePageView?.boundItem
            if (player != null && activeItem != null) {
                activePlayingDocId = ClipsMediaManager.reapplyQualityOnPlayer(currentAccount, player, activeItem).id
            }
        }
        val items = feedController.getItems(currentTab)
        if (isResumed && currentPosition in items.indices) {
            preloader.schedulePreload(
                items = items,
                currentPosition = currentPosition,
                activePlayingDocId = activePlayingDocId,
                protectedDocId = pendingSaveDoc?.id ?: 0L,
                immediate = true,
            )
        } else if (!preloader.shouldPreloadVideos(preferences)) {
            preloader.cancelAll(
                exceptDocId = activePlayingDocId,
                protectedDocId = pendingSaveDoc?.id ?: 0L,
            )
        }
    }

    override fun getResourceProvider(): Theme.ResourcesProvider = darkResourcesProvider

    override fun getGlassSource(): GlassSourceRenderNode? = clipsGlass?.glassSource

    override fun getFrostedGlassSource(): GlassSourceRenderNode? = clipsGlass?.frostedGlassSource

    override fun onFragmentCreate(): Boolean {
        if (!super.onFragmentCreate()) return false
        preferences = ClipsPreferences.getInstance(currentAccount)
        appliedVideoQuality = preferences.videoQuality
        preloader = ClipsPreloader(currentAccount)
        ClipsPreferences.addChangeListener(preferencesChangeListener)
        currentTab = if (pendingFocusTab >= 0) pendingFocusTab else preferences.selectedTab
        feedController = ClipsFeedController(currentAccount, preferences).also {
            it.addListener(this)
        }
        val nc = NotificationCenter.getInstance(currentAccount)
        nc.addObserver(this, NotificationCenter.chatInfoDidLoad)
        nc.addObserver(this, NotificationCenter.updateInterfaces)
        nc.addObserver(this, NotificationCenter.dialogFiltersUpdated)
        nc.addObserver(this, NotificationCenter.messageReceivedByServer)
        nc.addObserver(this, NotificationCenter.fileLoaded)
        nc.addObserver(this, NotificationCenter.fileLoadFailed)
        return true
    }

    override fun createActionBar(context: Context): ActionBar? = null

    override fun isLightStatusBar(): Boolean = false

    override fun isSupportEdgeToEdge(): Boolean = true

    override fun hasOwnBackground(): Boolean = true

    override fun createView(context: Context): View {
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
        }
        rootView = root
        fragmentView = root

        // Liquid Glass engine capturing ONLY visible ClipPageView video layers (no UI recursion)
        val glass = getBaseSimpleGlass().also { clipsGlass = it }
        glass.setCaptureIgnoresBlurSetting(true)
        glass.setViews(root, null, darkResourcesProvider)
        glassEngine.setRoot(root)
        glass.setCapture { canvas, position ->
            val rv = recyclerView ?: return@setCapture
            for (i in 0 until rv.childCount) {
                val child = rv.getChildAt(i)
                if (child is ClipPageView && child.visibility == View.VISIBLE) {
                    val top = child.y
                    val bottom = top + child.height
                    if (bottom >= position.top && top <= position.bottom) {
                        canvas.save()
                        canvas.translate(child.x, top)
                        child.drawVideoLayerToCanvas(canvas)
                        canvas.restore()
                    }
                }
            }
        }

        val rv = object : RecyclerView(context) {
            override fun canScrollVertically(direction: Int): Boolean {
                if (commentsOverlay?.isShowing == true) return false
                if (quickSelectorOverlay?.isActive == true) return false
                return super.canScrollVertically(direction)
            }
        }.apply {
            setBackgroundColor(Color.BLACK)
            overScrollMode = View.OVER_SCROLL_NEVER
            setItemViewCacheSize(2)
        }
        recyclerView = rv
        layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false).also {
            rv.layoutManager = it
        }
        snapHelper = PagerSnapHelper().also { it.attachToRecyclerView(rv) }
        adapter = ClipsAdapter().also { rv.adapter = it }
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0) glassEngine.invalidate()
            }

            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                when (newState) {
                    RecyclerView.SCROLL_STATE_SETTLING -> kickstartIncomingClipStream()
                    RecyclerView.SCROLL_STATE_IDLE -> {
                        updateActiveClipFromSnap()
                        glassEngine.invalidate()
                    }
                }
            }
        })
        root.addView(rv, LayoutHelper.createFrameMatchParent())

        // Loading spinner & empty state
        loadingSpinner = RadialProgressView(context).apply {
            setSize(dp(34))
            setProgressColor(Color.WHITE)
            visibility = View.GONE
        }
        root.addView(loadingSpinner, LayoutHelper.createFrame(44, 44, Gravity.CENTER))

        emptyTitle = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            typeface = AndroidUtilities.bold()
            gravity = Gravity.CENTER
        }
        val emptySubtitle = TextView(context).apply {
            setTextColor(0x99FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            gravity = Gravity.CENTER
            text = LocaleController.getString(R.string.ClipsEmptySubtitle)
        }
        val emptyRetryButton = TextView(context).apply {
            text = LocaleController.getString(R.string.Retry)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            typeface = AndroidUtilities.bold()
            setPadding(dp(22), dp(9), dp(22), dp(9))
            ClipsGlass.applyGlass(this, glass.factory, ClipsGlass.darkPill(), 19f)
            ScaleStateListAnimator.apply(this)
            setOnClickListener { feedController.loadTab(currentTab, true) }
        }
        emptyStateContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(32), 0, dp(32), 0)
            visibility = View.GONE
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.tabs_clips_24)
                    colorFilter = PorterDuffColorFilter(0x80FFFFFF.toInt(), PorterDuff.Mode.SRC_IN)
                },
                LayoutHelper.createLinear(56, 56, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 14),
            )
            addView(emptyTitle, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 6))
            addView(emptySubtitle, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 18))
            addView(emptyRetryButton, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
        }
        root.addView(emptyStateContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER))

        // Floating top tabs pill (For you / Added) with Liquid Glass + folder selector
        topTabsView = ClipsTopTabsView(context).apply {
            setupGlass(glass.factory)
            selectTab(currentTab, animated = false, notify = false)
            setOnTabSelectedListener { index, reselected ->
                if (reselected) {
                    if (index == ClipsFeedController.TAB_ADDED && feedController.getAvailableChannelFolders().isNotEmpty()) {
                        showAddedFolderPicker()
                    } else {
                        onParentScrollToTop()
                    }
                    return@setOnTabSelectedListener
                }
                switchFeedTab(index)
            }
            setOnAddedLongPressListener { showAddedFolderPicker() }
        }
        updateAddedTabLabel()
        root.addView(
            topTabsView,
            LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 38f, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0f, 10f, 0f, 0f),
        )

        // 2x Speed badge below top tabs
        speedBadgeView = TextView(context).apply {
            text = LocaleController.getString(R.string.ClipsSpeed2x)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            typeface = AndroidUtilities.bold()
            setPadding(dp(14), dp(5), dp(14), dp(5))
            ClipsGlass.applyGlass(this, glass.factory, ClipsGlass.toastPill(), 16f)
            alpha = 0f
            visibility = View.GONE
        }
        root.addView(
            speedBadgeView,
            LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0f, 56f, 0f, 0f),
        )

        // Compact floating glass toast
        glassToastIcon = ImageView(context).apply {
            colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
        }
        glassToastText = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            typeface = AndroidUtilities.bold()
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        glassToastView = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(9), dp(16), dp(9))
            ClipsGlass.applyGlass(this, glass.factory, ClipsGlass.toastPill(), 20f)
            addView(glassToastIcon, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 0, 0, 8, 0))
            addView(glassToastText, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT))
            alpha = 0f
            visibility = View.GONE
        }
        root.addView(
            glassToastView,
            LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 16f, 0f, 16f, 86f),
        )

        // Clear Mode exit pill
        clearModeExitPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(14), dp(7))
            alpha = 0f
            visibility = View.GONE
            ClipsGlass.applyGlass(this, glass.factory, ClipsGlass.darkPill(), 18f)
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.msg_views)
                    colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
                },
                LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 0, 0, 6, 0),
            )
            addView(
                TextView(context).apply {
                    text = LocaleController.getString(R.string.ClipsShowControls)
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                    typeface = AndroidUtilities.bold()
                },
                LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT),
            )
            ScaleStateListAnimator.apply(this)
            setOnClickListener { setClearMode(false) }
        }
        root.addView(
            clearModeExitPill,
            LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.BOTTOM or Gravity.RIGHT, 0f, 0f, 14f, 24f),
        )

        // Heart & emoji particle burst overlay
        heartBurstOverlay = HeartBurstOverlayView(context).also {
            root.addView(it, LayoutHelper.createFrameMatchParent())
        }

        // Unified metaball Quick-Selector overlay (Heart reactions + Share contacts)
        quickSelectorOverlay = ClipQuickSelectorOverlay(context).apply {
            setListener(object : ClipQuickSelectorOverlay.Listener {
                override fun onReactionPicked(item: ClipItem, pageView: ClipPageView, emoji: String, impactX: Float, impactY: Float) {
                    ClipsGlass.performHaptic(pageView, true)
                    val nowChosen = performReaction(item, pageView, emoji, forceSet = true)
                    if (nowChosen != null) {
                        heartBurstOverlay?.burstEmojiAt(impactX, impactY, nowChosen, true)
                    }
                }

                override fun onQuickSharePicked(item: ClipItem, pageView: ClipPageView, dialogId: Long) {
                    forwardClipToDialogs(item, pageView, arrayListOf(dialogId), comment = null)
                }
            })
        }
        root.addView(quickSelectorOverlay, LayoutHelper.createFrameMatchParent())

        // Live-style comments overlay (keeps topTabsView visible)
        commentsOverlay = ClipCommentsOverlay(context, currentAccount, object : ClipCommentsOverlay.Delegate {
            override fun onDismissed() {
                if (!clearMode) {
                    activePageView?.setControlsVisible(true, animated = true)
                    setMainTabsVisible(true)
                }
            }

            override fun onCommentSent(item: ClipItem) {
                activePageView?.takeIf { it.boundItem === item }?.updateCommentsCount(item.commentsCount, animated = true)
            }
        }).apply {
            setupGlass(glass.factory)
        }
        root.addView(commentsOverlay, LayoutHelper.createFrameMatchParent())

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val system = AndroidUtilities.getDefaultWindowInsets(insets, false)
            statusBarHeight = system.top
            navigationBarHeight = system.bottom
            imeHeight = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom

            topTabsView?.let { tabs ->
                val lp = tabs.layoutParams as FrameLayout.LayoutParams
                val desiredTop = statusBarHeight + dp(10)
                if (lp.topMargin != desiredTop) {
                    lp.topMargin = desiredTop
                    tabs.layoutParams = lp
                }
            }
            speedBadgeView?.let { badge ->
                val lp = badge.layoutParams as FrameLayout.LayoutParams
                lp.topMargin = statusBarHeight + dp(56)
                badge.layoutParams = lp
            }
            glassToastView?.let { toast ->
                val lp = toast.layoutParams as FrameLayout.LayoutParams
                lp.bottomMargin = getBottomBarInset() + dp(14)
                toast.layoutParams = lp
            }
            clearModeExitPill?.let { pill ->
                val lp = pill.layoutParams as FrameLayout.LayoutParams
                lp.bottomMargin = navigationBarHeight + dp(18)
                pill.layoutParams = lp
            }
            commentsOverlay?.setInsets(navigationBarHeight, imeHeight)
            updateVisiblePageInsets()
            WindowInsetsCompat.CONSUMED
        }

        bulletinDelegate = object : Bulletin.Delegate {
            override fun getBottomOffset(tag: Int): Int =
                navigationBarHeight + dp((DialogsActivity.MAIN_TABS_HEIGHT + DialogsActivity.MAIN_TABS_MARGIN + 10).toFloat())
        }.also { Bulletin.addDelegate(root, it) }

        updateEmptyState()
        if (!feedController.isLoaded(currentTab) && !feedController.isLoading(currentTab)) {
            feedController.loadTab(currentTab, false)
        }
        return root
    }

    private fun getBottomBarInset(): Int =
        navigationBarHeight + dp((DialogsActivity.MAIN_TABS_HEIGHT + DialogsActivity.MAIN_TABS_MARGIN).toFloat())

    private fun updateVisiblePageInsets() {
        val rv = recyclerView ?: return
        val inset = getBottomBarInset()
        for (i in 0 until rv.childCount) {
            (rv.getChildAt(i) as? ClipPageView)?.setBottomBarInset(inset)
        }
    }

    private fun updateAddedTabLabel() {
        val tabs = topTabsView ?: return
        val folders = feedController.getAvailableChannelFolders()
        val active = feedController.getActiveAddedFolder()
        val label = active?.name?.takeIf { it.isNotEmpty() } ?: LocaleController.getString(R.string.ClipsAdded)
        tabs.setAddedLabel(label, folders.isNotEmpty())
    }

    private fun showAddedFolderPicker() {
        val root = rootView ?: return
        val tabs = topTabsView ?: return
        val folders = feedController.getAvailableChannelFolders()
        if (folders.isEmpty()) return

        val options = ItemOptions.makeOptions(root, darkResourcesProvider, tabs)
        val activeId = feedController.addedFolderId
        options.addChecked(activeId < 0, R.drawable.msg_folders, LocaleController.getString(R.string.ClipsAllChannels)) {
            feedController.setAddedFolderId(-1)
            updateAddedTabLabel()
            ClipsGlass.performHaptic(tabs, false)
            showGlassToast(R.drawable.msg_folders, LocaleController.getString(R.string.ClipsAllChannels))
            if (currentTab != ClipsFeedController.TAB_ADDED) {
                tabs.selectTab(ClipsFeedController.TAB_ADDED, animated = true, notify = true)
            }
        }
        options.addGap()
        for (filter in folders) {
            options.addChecked(filter.id == activeId, R.drawable.msg_folders_channels, filter.name) {
                feedController.setAddedFolderId(filter.id)
                updateAddedTabLabel()
                ClipsGlass.performHaptic(tabs, false)
                showGlassToast(R.drawable.msg_folders_channels, LocaleController.formatString(R.string.ClipsFolderSelected, filter.name))
                if (currentTab != ClipsFeedController.TAB_ADDED) {
                    tabs.selectTab(ClipsFeedController.TAB_ADDED, animated = true, notify = true)
                }
            }
        }
        options.setBlur(true)
        options.show()
    }

    private fun showGlassToast(iconRes: Int, text: CharSequence) {
        val toast = glassToastView ?: return
        AndroidUtilities.cancelRunOnUIThread(hideGlassToastRunnable)
        glassToastIcon?.setImageResource(iconRes)
        glassToastText?.text = text
        toast.animate().cancel()
        if (toast.visibility != View.VISIBLE) {
            toast.alpha = 0f
            toast.translationY = dp(16f).toFloat()
            toast.visibility = View.VISIBLE
        }
        toast.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(220)
            .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
            .start()
        AndroidUtilities.runOnUIThread(hideGlassToastRunnable, 2200)
    }

    private fun hideGlassToast() {
        val toast = glassToastView ?: return
        if (toast.visibility != View.VISIBLE) return
        toast.animate().cancel()
        toast.animate()
            .alpha(0f)
            .translationY(dp(12f).toFloat())
            .setDuration(200)
            .withEndAction { toast.visibility = View.GONE }
            .start()
    }

    private fun setClearMode(enabled: Boolean) {
        if (clearMode == enabled) return
        clearMode = enabled
        ClipsGlass.performHaptic(rootView, false)
        activePageView?.setControlsVisible(!enabled, animated = true)
        recyclerView?.let { rv ->
            for (i in 0 until rv.childCount) {
                val child = rv.getChildAt(i)
                if (child is ClipPageView && child !== activePageView) {
                    child.setControlsVisible(!enabled, animated = false)
                }
            }
        }
        topTabsView?.let { tabs ->
            tabs.animate().alpha(if (enabled) 0f else 1f).setDuration(200).start()
            tabs.isEnabled = !enabled
        }
        setMainTabsVisible(!enabled)
        clearModeExitPill?.let { pill ->
            pill.animate().cancel()
            if (enabled) {
                pill.alpha = 0f
                pill.visibility = View.VISIBLE
                pill.animate().alpha(0.75f).setDuration(220).start()
            } else {
                pill.animate().alpha(0f).setDuration(180).withEndAction {
                    if (!clearMode) pill.visibility = View.GONE
                }.start()
            }
        }
    }

    private fun dismissQuickSelector() {
        quickSelectorOverlay?.dismiss()
    }

    fun focusClip(feedTab: Int, clipIndex: Int) {
        pendingFocusTab = if (feedTab == ClipsFeedController.TAB_ADDED) ClipsFeedController.TAB_ADDED else ClipsFeedController.TAB_FOR_YOU
        pendingFocusIndex = maxOf(0, clipIndex)
        if (topTabsView != null && currentTab != pendingFocusTab) {
            currentTab = pendingFocusTab
            topTabsView?.selectTab(currentTab, animated = false, notify = false)
            adapter?.notifyDataSetChanged()
        }
        applyPendingFocusIfReady()
    }

    private fun applyPendingFocusIfReady() {
        val rv = recyclerView ?: return
        val lm = layoutManager ?: return
        if (pendingFocusIndex < 0) return
        val items = feedController.getItems(currentTab)
        if (pendingFocusIndex < items.size) {
            val target = pendingFocusIndex
            pendingFocusIndex = -1
            pendingFocusTab = -1
            lm.scrollToPositionWithOffset(target, 0)
            currentPosition = target
            rv.post {
                if (destroyed) return@post
                if (!tryAbsorbFromPip()) {
                    bindAndPlayAt(target)
                }
            }
        }
    }

    private fun switchFeedTab(tab: Int) {
        if (currentTab == tab) return
        flushWatchSession()
        dismissQuickSelector()
        commentsOverlay?.takeIf { it.isShowing }?.dismiss()
        preloader.cancelAll(protectedDocId = pendingSaveDoc?.id ?: 0L)
        stopActivePlayback(release = true)
        currentTab = tab
        preferences.selectedTab = tab
        currentPosition = RecyclerView.NO_POSITION
        adapter?.notifyDataSetChanged()
        updateEmptyState()
        if (!feedController.isLoaded(tab) && !feedController.isLoading(tab)) {
            feedController.loadTab(tab, false)
        } else if (feedController.getItems(tab).isNotEmpty()) {
            layoutManager?.scrollToPositionWithOffset(0, 0)
            recyclerView?.post { updateActiveClipFromSnap() }
        }
    }

    private fun updateEmptyState() {
        val empty = emptyStateContainer ?: return
        val spinner = loadingSpinner ?: return
        val rv = recyclerView ?: return
        val items = feedController.getItems(currentTab)
        val loading = feedController.isLoading(currentTab)
        val loaded = feedController.isLoaded(currentTab)
        when {
            items.isNotEmpty() -> {
                spinner.visibility = View.GONE
                empty.visibility = View.GONE
                rv.visibility = View.VISIBLE
            }
            loading || !loaded -> {
                rv.visibility = View.INVISIBLE
                empty.visibility = View.GONE
                spinner.visibility = View.VISIBLE
            }
            else -> {
                rv.visibility = View.INVISIBLE
                spinner.visibility = View.GONE
                emptyTitle?.text = LocaleController.getString(
                    if (currentTab == ClipsFeedController.TAB_FOR_YOU) R.string.ClipsEmptyForYou else R.string.ClipsEmptyAdded,
                )
                empty.visibility = View.VISIBLE
            }
        }
    }

    private fun cancelPendingRefreshRequest() {
        if (refreshMessageReqId != -1) {
            ConnectionsManager.getInstance(currentAccount).cancelRequest(refreshMessageReqId, false)
            refreshMessageReqId = -1
        }
    }

    private fun kickstartIncomingClipStream() {
        if (destroyed || !isResumed) return
        val lm = layoutManager ?: return
        val snap = snapHelper ?: return
        val items = feedController.getItems(currentTab)
        if (items.isEmpty()) return
        val snapView = snap.findSnapView(lm) ?: return
        val pos = lm.getPosition(snapView)
        if (pos == RecyclerView.NO_POSITION || pos == currentPosition || pos !in items.indices) return
        val incoming = items[pos]
        if (lastKickstartedClipKey == incoming.uniqueKey) return
        lastKickstartedClipKey = incoming.uniqueKey
        ClipsMediaManager.kickstartStream(currentAccount, incoming)
    }

    private fun updateActiveClipFromSnap() {
        val rv = recyclerView ?: return
        val lm = layoutManager ?: return
        val snap = snapHelper ?: return
        if (destroyed) return
        val items = feedController.getItems(currentTab)
        if (items.isEmpty()) return

        val snapView = snap.findSnapView(lm) ?: lm.findViewByPosition(0) ?: return
        val pos = lm.getPosition(snapView)
        if (pos == RecyclerView.NO_POSITION || pos >= items.size) return

        if (pos != currentPosition || activePageView !== snapView || videoPlayer == null) {
            if (currentPosition != RecyclerView.NO_POSITION && currentPosition != pos) {
                ClipsGlass.performHaptic(rv, false)
            }
            currentPosition = pos
            bindAndPlayAt(pos)
        }
    }

    private fun bindAndPlayAt(position: Int) {
        val lm = layoutManager ?: return
        if (destroyed || !isResumed) return
        val items = feedController.getItems(currentTab)
        if (position !in items.indices) return
        val pageView = lm.findViewByPosition(position) as? ClipPageView ?: return
        val item = items[position]

        cancelPendingRefreshRequest()
        errorRecoveryClipKey = item.uniqueKey
        errorRecoveryStage = 0
        lastKickstartedClipKey = item.uniqueKey

        activePageView?.takeIf { it !== pageView }?.apply {
            setVideoFirstFrameRendered(false)
            setBuffering(false)
            updateProgress(0f, 0f, 0L)
            setPausedState(false)
        }
        activePageView = pageView
        pageView.setBuffering(false)
        pageView.setControlsVisible(!clearMode, animated = false)

        val player = ensureVideoPlayer()
        player.setTextureView(null)
        player.setTextureView(pageView.textureView)
        player.setLooping(!preferences.isAutoScrollEnabled)
        player.setPlaybackSpeed(if (speedBoostActive) 2.0f else 1.0f)
        appliedVideoQuality = preferences.videoQuality
        activePlayingDocId = ClipsMediaManager.prepareClipOnPlayer(currentAccount, player, item).id
        startWatchSession(currentTab, item)
        restartProgressTicker()
        glassEngine.invalidate()

        prefetchNext(items, position, immediate = false)
        feedController.maybeLoadMore(currentTab, position)
    }

    private fun tryAbsorbFromPip(): Boolean {
        val pip = ClipsPipController.getInstance()
        val lm = layoutManager ?: return false
        if (!pip.isActive) return false

        val pipTab = pip.activeTab
        val pipIndex = pip.activeIndex
        if (currentTab != pipTab) {
            currentTab = pipTab
            topTabsView?.selectTab(pipTab, animated = false, notify = false)
            adapter?.notifyDataSetChanged()
        }
        val items = feedController.getItems(currentTab)
        if (pipIndex !in items.indices) return false

        lm.scrollToPositionWithOffset(pipIndex, 0)
        currentPosition = pipIndex
        val pageView = lm.findViewByPosition(pipIndex) as? ClipPageView
        if (pageView == null) {
            recyclerView?.post { tryAbsorbFromPip() }
            return true
        }
        activePageView = pageView

        val pipRect = RectF()
        val hasRect = pip.getLastFloatingRect(pipRect)
        val absorbed = pip.absorbIntoClips(pageView.textureView) ?: return false

        if (videoPlayer != null && videoPlayer !== absorbed) {
            videoPlayer?.releasePlayer(true)
        }
        videoPlayer = absorbed.apply {
            setDelegate(mainPlayerDelegate)
            setLooping(!preferences.isAutoScrollEnabled)
            setPlaybackSpeed(1.0f)
            if (isResumed && !isPlaying) play()
        }
        appliedVideoQuality = preferences.videoQuality
        activePlayingDocId = absorbed.currentDocument?.id ?: items[pipIndex].document.id
        startWatchSession(currentTab, items[pipIndex])
        pageView.setVideoFirstFrameRendered(true)
        pageView.setPausedState(false)
        val root = rootView
        if (hasRect && root != null && root.width > 0 && root.height > 0) {
            animateExpandFromPip(pageView, pipRect)
        }
        restartProgressTicker()
        glassEngine.invalidate()
        prefetchNext(items, pipIndex, immediate = true)
        return true
    }

    private fun animateExpandFromPip(pageView: ClipPageView, pipScreenRect: RectF) {
        val root = rootView ?: return
        val rootLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc)
        val targetW = root.width.toFloat()
        val targetH = root.height.toFloat()
        val sx = (pipScreenRect.width() / targetW).coerceIn(0.15f, 1f)
        val sy = (pipScreenRect.height() / targetH).coerceIn(0.15f, 1f)
        val startScale = maxOf(sx, sy)
        val cx = pipScreenRect.centerX() - rootLoc[0]
        val cy = pipScreenRect.centerY() - rootLoc[1]
        val tx = cx - targetW / 2f
        val ty = cy - targetH / 2f

        pageView.pivotX = targetW / 2f
        pageView.pivotY = targetH / 2f
        pageView.scaleX = startScale
        pageView.scaleY = startScale
        pageView.translationX = tx
        pageView.translationY = ty
        pageView.clipToOutline = true
        pageView.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(18f).toFloat())
            }
        }
        if (!clearMode) {
            pageView.setControlsAlpha(0f, animated = false)
            topTabsView?.apply {
                alpha = 0f
                animate().alpha(1f).setStartDelay(100).setDuration(180).start()
            }
        }
        pageView.animate()
            .scaleX(1f)
            .scaleY(1f)
            .translationX(0f)
            .translationY(0f)
            .setDuration(280)
            .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
            .withEndAction {
                pageView.outlineProvider = ViewOutlineProvider.BACKGROUND
                pageView.clipToOutline = false
                if (!clearMode) pageView.setControlsAlpha(1f, animated = true)
                glassEngine.invalidate()
            }
            .start()
    }

    private fun ensureVideoPlayer(): VideoPlayer =
        videoPlayer ?: VideoPlayer().also {
            it.setDelegate(mainPlayerDelegate)
            videoPlayer = it
        }

    private fun stopActivePlayback(release: Boolean) {
        cancelPendingRefreshRequest()
        AndroidUtilities.cancelRunOnUIThread(progressTicker)
        if (speedBoostActive) {
            speedBoostActive = false
            updateSpeedBadge(false)
        }
        activePageView?.setBuffering(false)
        activePageView?.setVideoFirstFrameRendered(false)
        videoPlayer?.let { player ->
            player.setPlaybackSpeed(1.0f)
            player.setTextureView(null)
            if (release) {
                player.releasePlayer(true)
                videoPlayer = null
                activePlayingDocId = 0L
            } else {
                player.pause()
            }
        }
    }

    private fun restartProgressTicker() {
        AndroidUtilities.cancelRunOnUIThread(progressTicker)
        AndroidUtilities.runOnUIThread(progressTicker, 60)
    }

    private fun prefetchNext(items: ArrayList<ClipItem>, position: Int, immediate: Boolean = false) {
        preloader.schedulePreload(
            items = items,
            currentPosition = position,
            activePlayingDocId = activePlayingDocId,
            protectedDocId = pendingSaveDoc?.id ?: 0L,
            immediate = immediate,
        )
    }

    private fun updateSpeedBadge(visible: Boolean) {
        val badge = speedBadgeView ?: return
        badge.animate().cancel()
        if (visible) {
            badge.scaleX = 0.85f
            badge.scaleY = 0.85f
            badge.visibility = View.VISIBLE
            badge.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(140)
                .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                .start()
        } else {
            badge.animate()
                .alpha(0f)
                .scaleX(0.9f)
                .scaleY(0.9f)
                .setDuration(140)
                .withEndAction { if (!speedBoostActive) badge.visibility = View.GONE }
                .start()
        }
    }

    private fun recreatePlayerForPage(page: ClipPageView): VideoPlayer {
        videoPlayer?.let { old ->
            old.setTextureView(null)
            old.releasePlayer(true)
            videoPlayer = null
        }
        return ensureVideoPlayer().apply {
            setTextureView(page.textureView)
            setLooping(!preferences.isAutoScrollEnabled)
            setPlaybackSpeed(if (speedBoostActive) 2.0f else 1.0f)
        }
    }

    private fun recoverFromPlaybackError() {
        if (destroyed || !isResumed) return
        val page = activePageView ?: return
        val item = page.boundItem ?: return
        if (errorRecoveryClipKey != item.uniqueKey) {
            errorRecoveryClipKey = item.uniqueKey
            errorRecoveryStage = 0
        }
        when (errorRecoveryStage) {
            0 -> {
                // Stage 1: bypass HLS / alt_documents and retry direct progressive stream of original document
                errorRecoveryStage = 1
                page.setBuffering(true)
                val freshPlayer = recreatePlayerForPage(page)
                activePlayingDocId = ClipsMediaManager.prepareDirectFallback(currentAccount, freshPlayer, item).id
            }
            1 -> {
                // Stage 2: refresh message from Telegram to renew expired file_reference / alt_documents
                errorRecoveryStage = 2
                refreshClipAndRetry(item, page)
            }
            else -> {
                page.setBuffering(false)
            }
        }
    }

    private fun refreshClipAndRetry(item: ClipItem, page: ClipPageView) {
        cancelPendingRefreshRequest()
        val mc = MessagesController.getInstance(currentAccount)
        val cachedChat = mc.getChat(item.channelId)
        val bestChat = when {
            cachedChat != null && !cachedChat.min && cachedChat.access_hash != 0L -> cachedChat
            item.chat != null && !item.chat.min && item.chat.access_hash != 0L -> item.chat
            else -> cachedChat ?: item.chat
        }
        val inputChannel = bestChat?.let { MessagesController.getInputChannel(it) }
        if (inputChannel == null || inputChannel is TLRPC.TL_inputChannelEmpty) {
            page.setBuffering(false)
            return
        }
        val expectedKey = item.uniqueKey
        val expectedTab = currentTab
        val expectedPos = currentPosition
        val req = TLRPC.TL_channels_getMessages().apply {
            channel = inputChannel
            id.add(item.messageId)
        }
        page.setBuffering(true)
        refreshMessageReqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, _ ->
            AndroidUtilities.runOnUIThread {
                refreshMessageReqId = -1
                if (destroyed || !isResumed) return@runOnUIThread
                if (activePageView !== page || page.boundItem?.uniqueKey != expectedKey) return@runOnUIThread
                if (response is TLRPC.messages_Messages) {
                    mc.putUsers(response.users, false)
                    mc.putChats(response.chats, false)
                    val refreshedMsg = response.messages?.firstOrNull {
                        it != null && it !is TLRPC.TL_messageEmpty && it.id == item.messageId
                    }
                    val refreshedChat = response.chats?.firstOrNull { it != null && it.id == item.channelId } ?: bestChat
                    val refreshedItem = ClipItem.fromMessage(currentAccount, refreshedMsg, refreshedChat, item.fromForYou)
                    if (refreshedItem != null) {
                        refreshedItem.recommendationId = item.recommendationId
                        refreshedItem.recommendationRank = item.recommendationRank
                        refreshedItem.isDiscoverySource = item.isDiscoverySource
                        refreshedItem.isSavedToFavorites = item.isSavedToFavorites
                        val tabItems = feedController.getItems(expectedTab)
                        if (expectedPos in tabItems.indices && tabItems[expectedPos].uniqueKey == expectedKey) {
                            tabItems[expectedPos] = refreshedItem
                        }
                        val freshPlayer = recreatePlayerForPage(page)
                        activePlayingDocId = ClipsMediaManager.prepareDirectFallback(currentAccount, freshPlayer, refreshedItem).id
                        return@runOnUIThread
                    }
                }
                page.setBuffering(false)
            }
        }
    }

    private val mainPlayerDelegate = object : VideoPlayer.VideoPlayerDelegate {
        override fun onStateChanged(playWhenReady: Boolean, playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    activePageView?.setBuffering(playWhenReady && isResumed)
                }
                Player.STATE_READY -> {
                    activePageView?.setBuffering(false)
                    if (playWhenReady) {
                        restartProgressTicker()
                        glassEngine.invalidate()
                    }
                }
                Player.STATE_ENDED -> {
                    activePageView?.setBuffering(false)
                    watchSessionMaxProgress = 1f
                    watchSessionLoops++
                    if (!watchSessionMarkedWatched) {
                        watchSessionMarkedWatched = true
                        watchSessionItem?.let { feedController.onClipMarkedWatched(it) }
                    }
                    val player = videoPlayer ?: return
                    if (preferences.isAutoScrollEnabled && !isScrubbing && commentsOverlay?.isShowing != true) {
                        val next = currentPosition + 1
                        val rv = recyclerView
                        if (next < feedController.getItems(currentTab).size && rv != null) {
                            rv.smoothScrollToPosition(next)
                        } else {
                            player.seekTo(0)
                            player.play()
                        }
                    }
                }
                Player.STATE_IDLE -> {
                    activePageView?.setBuffering(false)
                }
            }
        }

        override fun onError(player: VideoPlayer?, e: Exception?) {
            if (player != null && player !== videoPlayer) return
            recoverFromPlaybackError()
        }

        override fun onVideoSizeChanged(width: Int, height: Int, unappliedRotationDegrees: Int, pixelWidthHeightRatio: Float) {
            val page = activePageView ?: return
            if (width <= 0 || height <= 0) return
            val swapped = unappliedRotationDegrees == 90 || unappliedRotationDegrees == 270
            page.setVideoSize(if (swapped) height else width, if (swapped) width else height)
            glassEngine.invalidate()
        }

        override fun onRenderedFirstFrame() {
            activePageView?.setBuffering(false)
            activePageView?.setVideoFirstFrameRendered(true)
            preloader.onActiveFirstFrameRendered()
            glassEngine.invalidate()
        }
    }

    private fun setMainTabsVisible(visible: Boolean) {
        getMainTabsActivity()?.setTabsVisibleByTab(visible)
    }

    private fun getMainTabsActivity(): MainTabsActivity? =
        parentLayout?.fragmentStack?.firstOrNull { it is MainTabsActivity } as? MainTabsActivity

    /* ClipsFeedController.Listener */

    override fun onFeedUpdated(tab: Int, reset: Boolean) {
        updateAddedTabLabel()
        if (tab != currentTab || adapter == null) return
        adapter?.notifyDataSetChanged()
        updateEmptyState()
        if (reset) {
            preloader.cancelAll(protectedDocId = pendingSaveDoc?.id ?: 0L)
            currentPosition = RecyclerView.NO_POSITION
            activePageView = null
            layoutManager?.scrollToPositionWithOffset(0, 0)
        }
        applyPendingFocusIfReady()
        val items = feedController.getItems(currentTab)
        if (isResumed && items.isNotEmpty() && (reset || videoPlayer == null)) {
            recyclerView?.post {
                if (!tryAbsorbFromPip()) {
                    updateActiveClipFromSnap()
                }
            }
        } else if (isResumed && !reset && currentPosition in items.indices) {
            prefetchNext(items, currentPosition, immediate = true)
        }
    }

    override fun onFeedLoadingChanged(tab: Int, loading: Boolean) {
        if (tab == currentTab) updateEmptyState()
    }

    /* ClipPageView.Delegate */

    override fun onTogglePlayPause(item: ClipItem) {
        val player = videoPlayer ?: return
        val wasPlaying = player.isPlaying
        if (wasPlaying) {
            player.pause()
            pauseWatchTimer()
        } else {
            player.play()
            resumeWatchTimer()
            restartProgressTicker()
        }
        activePageView?.showPlayPausePulse(wasPlaying)
    }

    override fun onDoubleTapLike(item: ClipItem, pageView: ClipPageView, x: Float, y: Float) {
        ClipsGlass.performHaptic(pageView, true)
        if (!item.isLikedByMe) {
            performReaction(item, pageView, ClipItem.HEART, forceSet = true)
        }
        heartBurstOverlay?.burstEmojiAt(x, y, ClipItem.HEART, true)
    }

    override fun onLikeClick(item: ClipItem, pageView: ClipPageView) {
        ClipsGlass.performHaptic(pageView, false)
        val targetEmoji = item.chosenReactionEmoji ?: ClipItem.HEART
        val nowChosen = performReaction(item, pageView, targetEmoji, forceSet = false)
        val root = rootView
        if (nowChosen != null && root != null) {
            val loc = IntArray(2)
            val rootLoc = IntArray(2)
            val btn = pageView.likeButton
            btn.getLocationOnScreen(loc)
            root.getLocationOnScreen(rootLoc)
            val cx = loc[0] - rootLoc[0] + btn.width / 2f
            val cy = loc[1] - rootLoc[1] + btn.height / 2f
            heartBurstOverlay?.burstEmojiAt(cx, cy, nowChosen, false)
        }
    }

    override fun onLikeQuickReactionStart(item: ClipItem, pageView: ClipPageView, heartAnchor: View) {
        quickSelectorOverlay?.openReactions(item, pageView, heartAnchor, QUICK_REACTIONS)
    }

    override fun onShareQuickStart(item: ClipItem, pageView: ClipPageView, shareAnchor: View) {
        quickSelectorOverlay?.openQuickShare(currentAccount, item, pageView, shareAnchor)
    }

    override fun onQuickSelectorMove(rawX: Float, rawY: Float) {
        quickSelectorOverlay?.onDragMove(rawX, rawY)
    }

    override fun onQuickSelectorEnd(rawX: Float, rawY: Float, canceled: Boolean) {
        quickSelectorOverlay?.onDragEnd(rawX, rawY, canceled)
    }

    private fun performReaction(item: ClipItem, pageView: ClipPageView, emoji: String, forceSet: Boolean): String? {
        val existing = item.chosenReactionEmoji
        val result = if (forceSet && ClipItem.isSameEmoji(emoji, existing)) {
            emoji
        } else {
            item.setLocalReaction(emoji)
        }
        pageView.updateReactionState(result, item.reactionCount, animated = true)
        val reaction = result?.let { ReactionsLayoutInBubble.VisibleReaction.fromEmojicon(it) }
        val list = if (reaction != null) arrayListOf(reaction) else ArrayList()
        SendMessagesHelper.getInstance(currentAccount).sendReaction(
            item.messageObject,
            list,
            reaction,
            reaction != null,
            false,
            this,
            null,
        )
        if (result != null) {
            feedController.onClipLiked(item)
        }
        return result
    }

    override fun onCommentsClick(item: ClipItem, pageView: ClipPageView) {
        val overlay = commentsOverlay ?: return
        if (overlay.isShowing) return
        dismissQuickSelector()
        feedController.onClipCommentsOpened(item)
        pageView.setControlsVisible(false, animated = true)
        setMainTabsVisible(false)
        overlay.showForClip(item)
    }

    override fun onBookmarkClick(item: ClipItem, pageView: ClipPageView) {
        dismissQuickSelector()
        val selfId = UserConfig.getInstance(currentAccount).clientUserId
        val key = item.uniqueKey
        val alreadySaved = item.isSavedToFavorites || preferences.isSavedFavorite(key)
        if (!alreadySaved) {
            saveClipToFavorites(item, pageView, showToast = true)
        } else {
            val savedMsgId = preferences.removeSavedFavorite(key)
            item.isSavedToFavorites = false
            pageView.updateBookmarkState(saved = false, animated = true)
            ClipsGlass.performHaptic(pageView, false)
            if (savedMsgId > 0) {
                messagesController.deleteMessages(arrayListOf(savedMsgId), null, null, selfId, 0, true, 0)
            } else {
                pendingUnsaveKeys.add(key)
            }
            showGlassToast(R.drawable.msg_fave, LocaleController.getString(R.string.ClipsRemovedFromFavorites))
        }
    }

    private fun saveClipToFavorites(item: ClipItem, pageView: ClipPageView?, showToast: Boolean) {
        val selfId = UserConfig.getInstance(currentAccount).clientUserId
        val key = item.uniqueKey
        pendingUnsaveKeys.remove(key)
        pendingSavedForwardKeys.add(key)
        preferences.markSavedFavorite(key, 0)
        feedController.onClipSaved(item)
        SendMessagesHelper.getInstance(currentAccount).sendMessage(
            arrayListOf(item.messageObject),
            selfId,
            false,
            false,
            true,
            0,
            0,
        )
        item.isSavedToFavorites = true
        if (pageView != null && pageView.boundItem === item) {
            pageView.updateBookmarkState(saved = true, animated = true)
            ClipsGlass.performHaptic(pageView, true)
        } else {
            ClipsGlass.performHaptic(rootView, true)
        }
        if (showToast) {
            showGlassToast(R.drawable.msg_fave, LocaleController.getString(R.string.ClipsSavedToFavorites))
        }
    }

    private fun forwardClipToDialogs(
        item: ClipItem,
        pageView: ClipPageView?,
        dialogIds: ArrayList<Long>,
        comment: String?,
    ) {
        if (dialogIds.isEmpty()) return
        val selfId = UserConfig.getInstance(currentAccount).clientUserId
        val key = item.uniqueKey
        val sentToSelfOnly = dialogIds.size == 1 && dialogIds[0] == selfId
        val sendHelper = SendMessagesHelper.getInstance(currentAccount)

        var parsedComment: String? = null
        var commentEntities: ArrayList<TLRPC.MessageEntity>? = null
        if (!comment.isNullOrBlank()) {
            val arr = arrayOf<CharSequence?>(comment.trim())
            commentEntities = MediaDataController.getInstance(currentAccount).getEntities(arr, true)
            parsedComment = arr[0]?.toString()?.takeIf { it.isNotEmpty() }
        }

        for (targetId in dialogIds) {
            if (targetId == selfId) {
                pendingUnsaveKeys.remove(key)
                pendingSavedForwardKeys.add(key)
                preferences.markSavedFavorite(key, 0)
                item.isSavedToFavorites = true
                pageView?.takeIf { it.boundItem === item }?.updateBookmarkState(saved = true, animated = true)
            }
            if (parsedComment != null) {
                val params = SendMessagesHelper.SendMessageParams.of(
                    parsedComment, targetId, null, null, null, true, commentEntities, null, null, true, 0, 0, null, false,
                )
                sendHelper.sendMessage(params)
            }
            sendHelper.sendMessage(arrayListOf(item.messageObject), targetId, false, false, true, 0, 0)
        }
        if (sentToSelfOnly) {
            feedController.onClipSaved(item)
        } else {
            feedController.onClipShared(item)
        }

        ClipsGlass.performHaptic(rootView, true)
        when {
            sentToSelfOnly -> showGlassToast(R.drawable.msg_fave, LocaleController.getString(R.string.ClipsSavedToFavorites))
            dialogIds.size == 1 -> {
                val name = ClipsShareDialogsHelper.getDisplayName(currentAccount, dialogIds[0])
                showGlassToast(R.drawable.msg_share, LocaleController.formatString(R.string.ClipsSentTo, name))
            }
            else -> showGlassToast(R.drawable.msg_share, LocaleController.formatString(R.string.ClipsSentToMultiple, dialogIds.size))
        }
    }

    private fun saveClipToGallery(item: ClipItem) {
        val activity = parentActivity ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            activity.requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 4)
            return
        }
        feedController.onClipSaved(item)

        val doc = item.document
        val fileLoader = FileLoader.getInstance(currentAccount)
        val attachFile = item.messageObject.messageOwner?.attachPath
            ?.takeIf { it.isNotEmpty() }
            ?.let { File(it) }
            ?.takeIf { it.exists() }
        val localFile = attachFile ?: fileLoader.getPathToAttach(doc, false)

        if (localFile != null && localFile.exists() && (doc.size <= 0L || localFile.length() >= doc.size)) {
            commitVideoFileToGallery(localFile)
        } else {
            pendingSaveFileName = FileLoader.getAttachFileName(doc)
            pendingSaveDoc = doc
            fileLoader.loadFile(doc, item.messageObject, FileLoader.PRIORITY_HIGH, 1)
            ClipsGlass.performHaptic(rootView, false)
            showGlassToast(R.drawable.msg_download, LocaleController.getString(R.string.ClipsSavingVideo))
        }
    }

    private fun commitVideoFileToGallery(file: File) {
        val activity = parentActivity ?: return
        ClipsGlass.performHaptic(rootView, true)
        MediaController.saveFile(file.absolutePath, activity, 1, null, null) { _ ->
            AndroidUtilities.runOnUIThread {
                if (!destroyed) {
                    showGlassToast(R.drawable.msg_download, LocaleController.getString(R.string.VideoSavedHint))
                }
            }
        }
    }

    override fun onShareClick(item: ClipItem) {
        dismissQuickSelector()
        feedController.onClipShared(item)
        val activity = parentActivity ?: return
        val alert = ShareAlert(
            activity,
            arrayListOf(item.messageObject),
            null,
            true,
            item.getShareableLink(currentAccount),
            false,
            darkResourcesProvider,
        )
        showDialog(alert)
    }

    override fun onMoreClick(item: ClipItem, anchor: View) {
        val activity = parentActivity ?: return
        if (rootView == null) return
        dismissQuickSelector()
        val sheet = ClipMoreSheet(
            context = activity,
            account = currentAccount,
            autoScrollEnabled = preferences.isAutoScrollEnabled,
            clearModeEnabled = clearMode,
            qualityLabel = ClipsMediaManager.getQualityShortLabel(preferences.videoQuality),
            resourcesProvider = null,
            sheetDelegate = object : ClipMoreSheet.Delegate {
                override fun onSendToDialogs(dialogIds: ArrayList<Long>, comment: String?) {
                    forwardClipToDialogs(item, activePageView, dialogIds, comment)
                }

                override fun onSaveVideo() = saveClipToGallery(item)

                override fun onCopyLink() {
                    AndroidUtilities.addToClipboard(item.getChannelLink(currentAccount))
                    ClipsGlass.performHaptic(rootView, false)
                    showGlassToast(R.drawable.msg_link2, LocaleController.getString(R.string.LinkCopied))
                }

                override fun onWatchInChats() = launchPipWatchInChats()

                override fun onGoToPost() = onOpenChannel(item)

                override fun onInteresting() {
                    feedController.markInteresting(item)
                    ClipsGlass.performHaptic(rootView, false)
                    showGlassToast(R.drawable.msg_rate_up, LocaleController.getString(R.string.ClipsInterestingDone))
                }

                override fun onNotInterested() {
                    val removedIdx = currentPosition
                    feedController.markNotInterested(item)
                    ClipsGlass.performHaptic(rootView, false)
                    showGlassToast(R.drawable.msg_rate_down, LocaleController.getString(R.string.ClipsNotInterestedDone))
                    val remaining = feedController.getItems(currentTab)
                    if (remaining.isNotEmpty()) {
                        val target = removedIdx.coerceIn(0, remaining.size - 1)
                        layoutManager?.scrollToPositionWithOffset(target, 0)
                        currentPosition = target
                        recyclerView?.post { bindAndPlayAt(target) }
                    } else {
                        preloader.cancelAll(protectedDocId = pendingSaveDoc?.id ?: 0L)
                        stopActivePlayback(release = true)
                        updateEmptyState()
                    }
                }

                override fun onSelectQuality() = showVideoQualityPicker()

                override fun onToggleAutoScroll(): Boolean {
                    val next = !preferences.isAutoScrollEnabled
                    preferences.isAutoScrollEnabled = next
                    videoPlayer?.setLooping(!next)
                    ClipsGlass.performHaptic(rootView, false)
                    showGlassToast(
                        R.drawable.clips_autoscroll_24,
                        LocaleController.getString(if (next) R.string.ClipsAutoScrollOn else R.string.ClipsAutoScrollOff),
                    )
                    return next
                }

                override fun onToggleClearMode() = setClearMode(!clearMode)

                override fun onReport() {
                    ReportBottomSheet.openMessage(this@ClipsActivity, item.messageObject)
                }
            },
        )
        showDialog(sheet)
    }

    private fun showVideoQualityPicker() {
        val activity = parentActivity ?: return
        val currentQuality = preferences.videoQuality
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val dialogRef = arrayOfNulls<AlertDialog>(1)
        for (option in ClipsPreferences.QUALITY_OPTIONS) {
            val cell = RadioColorCell(activity, darkResourcesProvider).apply {
                setPadding(dp(4), 0, dp(4), 0)
                setCheckColor(
                    Theme.getColor(Theme.key_radioBackground, darkResourcesProvider),
                    Theme.getColor(Theme.key_dialogRadioBackgroundChecked, darkResourcesProvider),
                )
                setTextAndValue(ClipsMediaManager.getQualityLabel(option), option == currentQuality)
                background = Theme.createSelectorDrawable(
                    Theme.getColor(Theme.key_listSelector, darkResourcesProvider),
                    Theme.RIPPLE_MASK_ALL,
                )
                setOnClickListener {
                    preferences.videoQuality = option
                    ClipsGlass.performHaptic(rootView, false)
                    showGlassToast(
                        R.drawable.menu_quality_hd_filled,
                        LocaleController.formatString(
                            R.string.ClipsQualitySelectedToast,
                            ClipsMediaManager.getQualityLabel(option),
                        ),
                    )
                    dialogRef[0]?.dismiss()
                }
            }
            list.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(activity, darkResourcesProvider)
            .setTitle(LocaleController.getString(R.string.ClipsVideoQuality))
            .setView(list)
            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
            .create()
        dialogRef[0] = dialog
        showDialog(dialog)
    }

    private fun launchPipWatchInChats() {
        val activity = parentActivity ?: return
        val player = videoPlayer ?: return
        val page = activePageView ?: return
        if (currentPosition < 0) return

        var placeholder: Bitmap? = null
        try {
            val tv = page.textureView
            if (tv.isAvailable && tv.width > 0 && tv.height > 0) {
                placeholder = tv.bitmap
            }
        } catch (_: Throwable) {
        }

        player.setPlaybackSpeed(1.0f)
        val started = ClipsPipController.getInstance().startPip(
            activity,
            currentAccount,
            feedController,
            currentTab,
            currentPosition,
            player,
            placeholder,
        )
        if (started) {
            handingOffToPip = true
            preloader.cancelAll(exceptDocId = activePlayingDocId, protectedDocId = pendingSaveDoc?.id ?: 0L)
            AndroidUtilities.cancelRunOnUIThread(progressTicker)
            videoPlayer = null
            page.setVideoFirstFrameRendered(false)
            getMainTabsActivity()?.openChatsTab()
        }
    }

    override fun onOpenChannel(item: ClipItem) {
        val args = Bundle().apply {
            putLong("chat_id", item.channelId)
            putInt("message_id", item.messageId)
        }
        presentFragment(ChatActivity(args))
    }

    override fun onToggleJoin(item: ClipItem, joinButton: TextView) {
        val targetChat = messagesController.getChat(item.channelId) ?: item.chat ?: return
        if (ChatObject.isNotInChat(targetChat)) {
            feedController.onChannelSubscribed(item)
            messagesController.addUserToChat(targetChat.id, userConfig.currentUser, 0, null, this) {
                updateChannelJoinStateInVisibleCells(targetChat.id, joined = true)
                feedController.loadTab(ClipsFeedController.TAB_ADDED, true)
            }
            updateChannelJoinStateInVisibleCells(targetChat.id, joined = true)
        } else {
            val activity = parentActivity ?: return
            AlertDialog.Builder(activity, darkResourcesProvider).apply {
                setTitle(LocaleController.getString(R.string.ClipsLeaveChannelTitle))
                setMessage(LocaleController.formatString(R.string.ClipsLeaveChannelText, targetChat.title))
                setPositiveButton(LocaleController.getString(R.string.LeaveChannel)) { _, _ ->
                    messagesController.deleteParticipantFromChat(targetChat.id, userConfig.currentUser)
                    updateChannelJoinStateInVisibleCells(targetChat.id, joined = false)
                }
                setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                showDialog(create())
            }
        }
    }

    private fun updateChannelJoinStateInVisibleCells(channelId: Long, joined: Boolean) {
        val rv = recyclerView ?: return
        for (i in 0 until rv.childCount) {
            val pv = rv.getChildAt(i) as? ClipPageView ?: continue
            if (pv.boundItem?.channelId == channelId) {
                pv.updateJoinState(joined, animated = true)
            }
        }
    }

    override fun onSeekTo(progress: Float) {
        val player = videoPlayer ?: return
        val duration = player.duration
        if (duration > 0 && duration != C.TIME_UNSET) {
            player.seekTo((duration * progress.coerceIn(0f, 1f)).toLong())
        }
    }

    override fun onScrubStateChanged(scrubbing: Boolean) {
        isScrubbing = scrubbing
    }

    override fun onSpeedBoostChanged(active: Boolean) {
        if (speedBoostActive == active) return
        speedBoostActive = active
        videoPlayer?.setPlaybackSpeed(if (active) 2.0f else 1.0f)
        ClipsGlass.performHaptic(rootView, active)
        updateSpeedBadge(active)
        if (!clearMode) {
            activePageView?.setControlsAlpha(if (active) 0.2f else 1f, animated = true)
        }
    }

    override fun onClearModePinch(hideUi: Boolean) = setClearMode(hideUi)

    /* Lifecycle & TabFragmentDelegate */

    override fun onResume() {
        super.onResume()
        isResumed = true
        handingOffToPip = false
        updateAddedTabLabel()
        if (!tryAbsorbFromPip()) {
            val player = videoPlayer
            val items = feedController.getItems(currentTab)
            if (player != null && activePageView != null) {
                player.play()
                resumeWatchTimer()
                restartProgressTicker()
                if (currentPosition in items.indices) {
                    prefetchNext(items, currentPosition, immediate = true)
                }
            } else if (recyclerView != null && items.isNotEmpty()) {
                recyclerView?.post { updateActiveClipFromSnap() }
            } else if (!feedController.isLoaded(currentTab) && !feedController.isLoading(currentTab)) {
                feedController.loadTab(currentTab, false)
            }
        }
    }

    override fun onParentTabAppear() {
        updateAddedTabLabel()
        if (!tryAbsorbFromPip() && isResumed) {
            videoPlayer?.let {
                it.play()
                resumeWatchTimer()
                restartProgressTicker()
                val items = feedController.getItems(currentTab)
                if (currentPosition in items.indices) {
                    prefetchNext(items, currentPosition, immediate = true)
                }
            }
        }
        glassEngine.invalidate()
    }

    override fun onPause() {
        super.onPause()
        isResumed = false
        pauseWatchTimer()
        preferences.flushPendingWrites()
        dismissQuickSelector()
        if (speedBoostActive) onSpeedBoostChanged(false)
        commentsOverlay?.takeIf { it.isShowing }?.dismiss()
        AndroidUtilities.cancelRunOnUIThread(progressTicker)
        preloader.cancelAll(
            exceptDocId = if (handingOffToPip) activePlayingDocId else 0L,
            protectedDocId = pendingSaveDoc?.id ?: 0L,
        )
        if (!handingOffToPip) {
            videoPlayer?.pause()
        }
    }

    override fun onBecomeFullyHidden() {
        super.onBecomeFullyHidden()
        pauseWatchTimer()
        preferences.flushPendingWrites()
        preloader.cancelAll(
            exceptDocId = if (handingOffToPip) activePlayingDocId else 0L,
            protectedDocId = pendingSaveDoc?.id ?: 0L,
        )
        if (!handingOffToPip) {
            videoPlayer?.pause()
        }
    }

    override fun onParentScrollToTop() {
        flushWatchSession()
        layoutManager?.scrollToPositionWithOffset(0, 0)
        feedController.loadTab(currentTab, true)
    }

    override fun canParentTabsSlide(ev: MotionEvent?, forward: Boolean): Boolean =
        !isScrubbing &&
            !speedBoostActive &&
            commentsOverlay?.isShowing != true &&
            quickSelectorOverlay?.isActive != true

    override fun onBackPressed(invoked: Boolean): Boolean {
        if (quickSelectorOverlay?.isActive == true) {
            if (invoked) quickSelectorOverlay?.dismiss()
            return false
        }
        if (commentsOverlay?.isShowing == true) {
            if (invoked) commentsOverlay?.dismiss()
            return false
        }
        if (clearMode) {
            if (invoked) setClearMode(false)
            return false
        }
        return super.onBackPressed(invoked)
    }

    private fun matchSavedClipKey(sentMsg: TLRPC.Message?): String? {
        val fwd = sentMsg?.fwd_from
        if (fwd != null) {
            if (fwd.from_id != null && fwd.channel_post > 0) {
                val fwdDialog = MessageObject.getPeerId(fwd.from_id)
                if (fwdDialog < 0) {
                    val k = "${fwdDialog}_${fwd.channel_post}"
                    pendingSavedForwardKeys.remove(k)
                    return k
                }
            }
            if (fwd.saved_from_peer != null && fwd.saved_from_msg_id > 0) {
                val savedDialog = MessageObject.getPeerId(fwd.saved_from_peer)
                if (savedDialog < 0) {
                    val k = "${savedDialog}_${fwd.saved_from_msg_id}"
                    pendingSavedForwardKeys.remove(k)
                    return k
                }
            }
        }
        return if (pendingSavedForwardKeys.isNotEmpty()) pendingSavedForwardKeys.removeAt(0) else null
    }

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (destroyed || account != currentAccount) return
        when (id) {
            NotificationCenter.chatInfoDidLoad -> {
                val chatFull = args.firstOrNull() as? TLRPC.ChatFull ?: return
                updateChannelJoinStateInVisibleCells(chatFull.id, !ChatObject.isNotInChat(messagesController.getChat(chatFull.id)))
            }
            NotificationCenter.dialogFiltersUpdated -> updateAddedTabLabel()
            NotificationCenter.messageReceivedByServer -> {
                if (args.size >= 4) {
                    val peer = args[3] as? Long ?: return
                    val serverMsgId = args[1] as? Int ?: return
                    val selfId = UserConfig.getInstance(currentAccount).clientUserId
                    if (peer == selfId) {
                        val sentMsg = args[2] as? TLRPC.Message
                        val matchedKey = matchSavedClipKey(sentMsg)
                        if (matchedKey != null && serverMsgId > 0) {
                            if (pendingUnsaveKeys.remove(matchedKey)) {
                                messagesController.deleteMessages(arrayListOf(serverMsgId), null, null, selfId, 0, true, 0)
                            } else if (preferences.isSavedFavorite(matchedKey)) {
                                preferences.updateSavedFavoriteMessageId(matchedKey, serverMsgId)
                            }
                        }
                    }
                }
            }
            NotificationCenter.fileLoaded -> {
                val expected = pendingSaveFileName ?: return
                val fileName = args.firstOrNull() as? String ?: return
                if (fileName == expected) {
                    val doc = pendingSaveDoc
                    pendingSaveFileName = null
                    pendingSaveDoc = null
                    val file = (args.getOrNull(1) as? File)?.takeIf { it.exists() }
                        ?: doc?.let { FileLoader.getInstance(currentAccount).getPathToAttach(it, false) }
                    if (file != null && file.exists()) {
                        commitVideoFileToGallery(file)
                    }
                }
            }
            NotificationCenter.fileLoadFailed -> {
                val expected = pendingSaveFileName ?: return
                val fileName = args.firstOrNull() as? String ?: return
                if (fileName == expected) {
                    pendingSaveFileName = null
                    pendingSaveDoc = null
                }
            }
        }
    }

    override fun onFragmentDestroy() {
        flushWatchSession()
        destroyed = true
        cancelPendingRefreshRequest()
        preloader.cancelAll(
            exceptDocId = if (handingOffToPip) activePlayingDocId else 0L,
            protectedDocId = pendingSaveDoc?.id ?: 0L,
        )
        pendingSaveFileName = null
        pendingSaveDoc = null
        quickSelectorOverlay?.dismissImmediate()
        AndroidUtilities.cancelRunOnUIThread(progressTicker)
        AndroidUtilities.cancelRunOnUIThread(hideGlassToastRunnable)
        ClipsPreferences.removeChangeListener(preferencesChangeListener)
        val nc = NotificationCenter.getInstance(currentAccount)
        nc.removeObserver(this, NotificationCenter.chatInfoDidLoad)
        nc.removeObserver(this, NotificationCenter.updateInterfaces)
        nc.removeObserver(this, NotificationCenter.dialogFiltersUpdated)
        nc.removeObserver(this, NotificationCenter.messageReceivedByServer)
        nc.removeObserver(this, NotificationCenter.fileLoaded)
        nc.removeObserver(this, NotificationCenter.fileLoadFailed)
        rootView?.takeIf { bulletinDelegate != null }?.let { Bulletin.removeDelegate(it) }
        if (!handingOffToPip && !ClipsPipController.getInstance().isActive) {
            stopActivePlayback(release = true)
            feedController.destroy()
        } else {
            feedController.removeListener(this)
        }
        super.onFragmentDestroy()
    }

    private inner class ClipsAdapter : RecyclerView.Adapter<ClipsAdapter.Holder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = ClipPageView(parent.context, currentAccount, this@ClipsActivity).apply {
                setupGlass(clipsGlass?.factory, glassEngine)
                setBottomBarInset(getBottomBarInset())
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val items = feedController.getItems(currentTab)
            if (position in items.indices) {
                holder.pageView.setBottomBarInset(getBottomBarInset())
                holder.pageView.bind(items[position])
                holder.pageView.setControlsVisible(!clearMode, animated = false)
            }
        }

        override fun getItemCount(): Int = feedController.getItems(currentTab).size

        inner class Holder(val pageView: ClipPageView) : RecyclerView.ViewHolder(pageView)
    }

    companion object {
        private val QUICK_REACTIONS = arrayOf("❤", "🔥", "😂", "👍", "🤯", "👏")
    }
}
