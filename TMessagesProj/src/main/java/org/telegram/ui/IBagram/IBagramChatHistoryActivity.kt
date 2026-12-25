package org.telegram.ui.IBagram

import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.GradientDrawable
import android.text.style.CharacterStyle
import android.text.style.URLSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.DialogObject
import org.telegram.messenger.LocaleController
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.messenger.browser.Browser
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BackDrawable
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.ChatActionCell
import org.telegram.ui.Cells.ChatMessageCell
import org.telegram.ui.ChatActivity
import org.telegram.ui.Components.AvatarDrawable
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.ChatAvatarContainer
import org.telegram.ui.Components.ItemOptions
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.SizeNotifierFrameLayout
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl
import org.telegram.ui.PhotoViewer
import org.telegram.utils.glass.BaseFragmentSimpleGlass
import java.util.Calendar
import kotlin.math.abs

/**
 * Native Telegram 13.4 Chat-style history viewer for a single contact or chat ([dialogId]).
 * Modeled directly after `ChatActivity` & `ChannelAdminLogActivity`:
 * - Full Edge-to-Edge Telegram chat wallpaper (`SizeNotifierFrameLayout`) behind all chrome.
 * - Floating Liquid Glass chat `ActionBar` (`actionBar.setupGlass` + `ChatAvatarContainer.setGlassMode()`).
 * - Floating glass filter pills (`All`, `Deleted`, `View-Once`, `Edited`) when multiple types exist.
 * - Real `ChatMessageCell` bubbles & `ChatActionCell` date headers scrolling smoothly behind top & bottom glass.
 * - Floating Liquid Glass bottom pill to jump directly into the live chat.
 */
class IBagramChatHistoryActivity @JvmOverloads constructor(
    private val dialogId: Long = 0L,
    unlockedAlready: Boolean = false,
) : BaseFragment(), NotificationCenter.NotificationCenterDelegate {

    private sealed class ChatRow {
        data class DateHeader(val dayKey: Long, val messageObject: MessageObject) : ChatRow()
        data class MessageRow(
            val item: IBagramHistoryController.ChatHistoryMessageItem,
            val messageObject: MessageObject,
            val pinnedTop: Boolean,
            val pinnedBottom: Boolean,
        ) : ChatRow()
    }

    private data class FilterChipHolder(
        val filterId: Int,
        val view: TextView,
        val glassDrawable: BlurredBackgroundDrawable,
        val activeDrawable: GradientDrawable,
    )

    private val rows = ArrayList<ChatRow>()
    private var selectedFilter = IBagramHistoryController.FILTER_ALL
    private var searchQuery = ""
    private var totalDeleted = 0
    private var totalViewOnce = 0
    private var totalEdited = 0
    private var totalUnique = 0
    private var loadedOnce = false
    private var filterBarVisible = false

    private var isUnlocked = unlockedAlready || !IBagramHistoryPreferences.isHistoryLockEnabled
    private var lockPromptTriggered = false

    private var rootLayout: FrameLayout? = null
    private var wallpaperLayer: SizeNotifierFrameLayout? = null
    private var chatGlass: BaseFragmentSimpleGlass? = null
    private var avatarContainer: ChatAvatarContainer? = null
    private var searchMenuItem: ActionBarMenuItem? = null
    private var moreMenuItem: ActionBarMenuItem? = null
    private var filterBarContainer: HorizontalScrollView? = null
    private val filterChips = ArrayList<FilterChipHolder>()
    private var chatListView: RecyclerListView? = null
    private var chatAdapter: ChatHistoryAdapter? = null
    private var emptyContainer: FrameLayout? = null
    private var emptyTextView: TextView? = null
    private var bottomPill: LinearLayout? = null
    private var lockOverlay: FrameLayout? = null

    @Suppress("DEPRECATION")
    private var statusBarInset = AndroidUtilities.statusBarHeight
    @Suppress("DEPRECATION")
    private var navBarInset = AndroidUtilities.navigationBarHeight

    override fun onFragmentCreate(): Boolean {
        val nc = NotificationCenter.getInstance(currentAccount)
        nc.addWeakObserver(this, NotificationCenter.ibagramMessagesMarkedDeleted)
        nc.addWeakObserver(this, NotificationCenter.ibagramHistoryUpdated)
        nc.addWeakObserver(this, NotificationCenter.messagePlayingDidStart)
        nc.addWeakObserver(this, NotificationCenter.messagePlayingPlayStateChanged)
        nc.addWeakObserver(this, NotificationCenter.messagePlayingDidReset)
        nc.addWeakObserver(this, NotificationCenter.messagePlayingProgressDidChanged)
        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.didSetNewWallpapper)
        NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.emojiLoaded)
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        val nc = NotificationCenter.getInstance(currentAccount)
        nc.removeObserver(this, NotificationCenter.ibagramMessagesMarkedDeleted)
        nc.removeObserver(this, NotificationCenter.ibagramHistoryUpdated)
        nc.removeObserver(this, NotificationCenter.messagePlayingDidStart)
        nc.removeObserver(this, NotificationCenter.messagePlayingPlayStateChanged)
        nc.removeObserver(this, NotificationCenter.messagePlayingDidReset)
        nc.removeObserver(this, NotificationCenter.messagePlayingProgressDidChanged)
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.didSetNewWallpapper)
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.emojiLoaded)
        super.onFragmentDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun isSupportEdgeToEdge(): Boolean = true

    override fun createView(context: Context): View {
        setHasOwnBackground(true)
        Theme.createChatResources(context, false)

        val root = FrameLayout(context)
        rootLayout = root

        val glass = BaseFragmentSimpleGlass(glassEngine) {
            Theme.getColor(Theme.key_chat_wallpaper, resourceProvider)
        }
        chatGlass = glass
        glass.setViews(root, null, resourceProvider)

        // 1. Full Edge-to-Edge chat wallpaper layer holding the message list & empty pill
        val wpLayer = SizeNotifierFrameLayout(context).apply {
            setOccupyStatusBar(!AndroidUtilities.isTablet())
            setBackgroundImage(Theme.getCachedWallpaper(), Theme.isWallpaperMotion())
        }
        wallpaperLayer = wpLayer
        root.addView(wpLayer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))

        val lm = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false).apply {
            stackFromEnd = true
        }
        val adapter = ChatHistoryAdapter(context)
        chatAdapter = adapter

        val list = object : RecyclerListView(context, resourceProvider) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                super.onLayout(changed, l, t, r, b)
                updateCellsParentSize()
            }
        }.apply {
            layoutManager = lm
            setAdapter(adapter)
            clipToPadding = false
            itemAnimator = null
            setOnItemClickListener { view, position ->
                if (view is ChatMessageCell) {
                    val row = rows.getOrNull(position) as? ChatRow.MessageRow ?: return@setOnItemClickListener
                    openTimelineSheet(row.item)
                }
            }
            setOnItemLongClickListener { view, position ->
                if (view is ChatMessageCell) {
                    val row = rows.getOrNull(position) as? ChatRow.MessageRow ?: return@setOnItemLongClickListener false
                    showMessageOptions(view, row.item)
                    true
                } else {
                    false
                }
            }
        }
        chatListView = list
        wpLayer.addView(list, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))

        // Telegram-native service pill empty state over chat wallpaper
        val emptyWrap = FrameLayout(context).apply {
            visibility = View.GONE
        }
        val emptyTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            gravity = Gravity.CENTER
            setTextColor(Theme.getColor(Theme.key_chat_serviceText, resourceProvider))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = Theme.createServiceDrawable(dp(14), this, wpLayer)
        }
        emptyTextView = emptyTv
        emptyWrap.addView(emptyTv, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.CENTER, 24f, 0f, 24f, 0f))
        emptyContainer = emptyWrap
        wpLayer.addView(emptyWrap, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))

        // Wire glass capture directly to the wallpaper + scrolling messages layer
        glass.setClipView(wpLayer)
        glass.setCapture { canvas, position ->
            canvas.save()
            canvas.clipRect(position)
            wpLayer.draw(canvas)
            canvas.restore()
        }
        glassEngine.addScrolledView(list)

        // 2. Floating Liquid Glass filter chips strip (directly under the glass header)
        val filterRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val filterScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(dp(12), dp(2), dp(12), dp(2))
            visibility = View.GONE
            addView(filterRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        filterBarContainer = filterScroll
        filterChips.clear()
        val chipIds = intArrayOf(
            IBagramHistoryController.FILTER_ALL,
            IBagramHistoryController.FILTER_DELETED,
            IBagramHistoryController.FILTER_VIEW_ONCE,
            IBagramHistoryController.FILTER_EDITED,
        )
        val topGlassColors = BlurredBackgroundProviderImpl.topPanelChatActivity(resourceProvider)
        for (i in chipIds.indices) {
            val fid = chipIds[i]
            val chipView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                typeface = AndroidUtilities.bold()
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener {
                    if (selectedFilter != fid) {
                        selectedFilter = fid
                        updateFilterBar()
                        reloadTimeline(scrollToBottom = true)
                    }
                }
            }
            val glassBg = glass.factory.create(chipView, topGlassColors).setRadius(dp(17).toFloat())
            val activeBg = GradientDrawable().apply {
                setColor(Theme.getColor(Theme.key_featuredStickers_addButton, resourceProvider))
                cornerRadius = dp(17f).toFloat()
            }
            filterChips.add(FilterChipHolder(fid, chipView, glassBg, activeBg))
            filterRow.addView(
                chipView,
                LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT,
                    34,
                    Gravity.CENTER_VERTICAL,
                    0,
                    0,
                    if (i < chipIds.lastIndex) 8 else 0,
                    0,
                ),
            )
        }
        root.addView(
            filterScroll,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.TOP, 0f, 0f, 0f, 0f),
        )

        // 3. Native Telegram 13.4 Liquid Glass floating Chat ActionBar
        actionBar.setAddToContainer(false)
        actionBar.setCastShadows(false)
        actionBar.setBackground(null)
        actionBar.setAllowOverlayTitle(false)
        actionBar.setOccupyStatusBar(!AndroidUtilities.isTablet())
        actionBar.setBackButtonDrawable(BackDrawable(false))

        val header = ChatAvatarContainer(context, null, false, resourceProvider).apply {
            setGlassMode()
            setOccupyStatusBar(!AndroidUtilities.isTablet())
            setActionBar(actionBar)
            setOnClickListener { openOriginalChat() }
        }
        avatarContainer = header
        actionBar.setChatAvatarContainer(header)
        actionBar.addView(
            header,
            0,
            LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT.toFloat(), Gravity.TOP or Gravity.LEFT, 54f, 0f, 52f, 0f),
        )
        bindHeaderPeer()

        val menu = actionBar.createMenu()
        val searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search)
        searchMenuItem = searchItem
        searchItem.setIsSearchField(true)
            .setActionBarMenuItemSearchListener(object : ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                override fun onSearchExpand() {
                    avatarContainer?.visibility = View.GONE
                }

                override fun onSearchCollapse() {
                    avatarContainer?.visibility = View.VISIBLE
                    if (searchQuery.isNotEmpty()) {
                        searchQuery = ""
                        reloadTimeline(scrollToBottom = false)
                    }
                }

                override fun onTextChanged(editText: EditText) {
                    val next = editText.text.toString().trim()
                    if (next != searchQuery) {
                        searchQuery = next
                        reloadTimeline(scrollToBottom = false)
                    }
                }
            })
            .setSearchFieldHint(getString(R.string.IBagramChatHistorySearchHint))
        searchItem.setSearchPaddingStart(7)

        val moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other)
        moreMenuItem = moreItem
        moreItem.addSubItem(MENU_OPEN_CHAT, R.drawable.msg_viewintopic, getString(R.string.IBagramHistoryGoToChat))
        moreItem.addSubItem(MENU_EXPORT_TXT, R.drawable.msg_share, getString(R.string.IBagramHistoryExportTxt))
        moreItem.addSubItem(MENU_EXPORT_JSON, R.drawable.msg_download, getString(R.string.IBagramHistoryExportJson))
        moreItem.addSubItem(MENU_CHAT_EXCEPTION, R.drawable.msg_info, getExceptionMenuLabel())
        moreItem.addSubItem(MENU_PURGE_DELETED_CHAT, R.drawable.msg_clear, getString(R.string.IBagramClearDeletedInChat))
        moreItem.addSubItem(MENU_CLEAR_CHAT, R.drawable.msg_delete, getString(R.string.IBagramHistoryClearChatTitle))

        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                when (id) {
                    -1 -> finishFragment()
                    MENU_OPEN_CHAT -> openOriginalChat()
                    MENU_EXPORT_TXT -> exportHistory(asJson = false)
                    MENU_EXPORT_JSON -> exportHistory(asJson = true)
                    MENU_CHAT_EXCEPTION -> showChatExceptionPicker()
                    MENU_PURGE_DELETED_CHAT -> confirmPurgeDeletedFromChat()
                    MENU_CLEAR_CHAT -> confirmClearHistory()
                }
            }
        })

        actionBar.setupGlass(glass.factory, topGlassColors, false)
        actionBar.setMenuGlass(glass.menuFactory, glass.menuGlassSource)
        AndroidUtilities.removeFromParent(actionBar)
        root.addView(actionBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP))

        // 4. Floating Liquid Glass bottom pill ("Open original chat") — matches Telegram 13.4 chat bottom island
        val accentColor = Theme.getColor(Theme.key_chat_fieldOverlayText, resourceProvider)
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(22), 0, dp(22), 0)
            background = glass.factory.create(this, BlurredBackgroundProviderImpl.bottomPanelChatActivity(resourceProvider))
                .setRadius(dp(23).toFloat())
            foreground = Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 23, 23)
            setOnClickListener { openOriginalChat() }

            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.msg_viewintopic)
                    colorFilter = PorterDuffColorFilter(accentColor, PorterDuff.Mode.SRC_IN)
                },
                LayoutHelper.createLinear(19, 19, Gravity.CENTER_VERTICAL, 0, 0, 8, 0),
            )
            addView(
                TextView(context).apply {
                    text = getString(R.string.IBagramHistoryOpenOriginalChat)
                    setTextColor(accentColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                    typeface = AndroidUtilities.bold()
                    isSingleLine = true
                },
                LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT),
            )
        }
        bottomPill = pill
        root.addView(
            pill,
            LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 46f, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 16f, 0f, 16f, 12f),
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            @Suppress("DEPRECATION")
            val resolvedTop = if (top > 0) top else AndroidUtilities.statusBarHeight
            if (resolvedTop != statusBarInset || bottom != navBarInset) {
                statusBarInset = resolvedTop
                navBarInset = bottom
                applyChromeInsets()
            }
            insets
        }
        applyChromeInsets()

        if (!isUnlocked) {
            searchMenuItem?.visibility = View.GONE
            moreMenuItem?.visibility = View.GONE
            wpLayer.visibility = View.INVISIBLE
            filterScroll.visibility = View.GONE
            pill.visibility = View.GONE
            val overlay = IBagramHistoryLockHelper.createLockOverlay(context, resourceProvider) {
                promptUnlock()
            }
            lockOverlay = overlay
            root.addView(overlay, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
        } else {
            reloadTimeline(scrollToBottom = true)
        }

        fragmentView = root
        return root
    }

    private fun applyChromeInsets() {
        val topInset = if (AndroidUtilities.isTablet()) 0 else statusBarInset
        val pillTop = BaseFragmentSimpleGlass.getPillGlassTop(topInset)

        filterBarContainer?.let { fb ->
            (fb.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                if (lp.topMargin != pillTop) {
                    lp.topMargin = pillTop
                    fb.layoutParams = lp
                }
            }
        }

        bottomPill?.let { bp ->
            (bp.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                val targetBottom = navBarInset + dp(10)
                if (lp.bottomMargin != targetBottom) {
                    lp.bottomMargin = targetBottom
                    bp.layoutParams = lp
                }
            }
        }

        val listTopPadding = if (filterBarVisible) {
            pillTop + dp(38) + dp(8)
        } else {
            topInset + ActionBar.getCurrentActionBarHeight() + dp(8)
        }
        val listBottomPadding = navBarInset + dp(68)
        chatListView?.setPadding(0, listTopPadding, 0, listBottomPadding)
        glassEngine.invalidate()
    }

    override fun onTransitionAnimationEnd(isOpen: Boolean, backward: Boolean) {
        super.onTransitionAnimationEnd(isOpen, backward)
        if (isOpen && !isUnlocked && !lockPromptTriggered) {
            lockPromptTriggered = true
            promptUnlock()
        } else if (isOpen) {
            glassEngine.invalidate()
        }
    }

    private fun bindHeaderPeer() {
        val header = avatarContainer ?: return
        val controller = IBagramHistoryController.getInstance(currentAccount)
        val selfId = UserConfig.getInstance(currentAccount).getClientUserId()
        val title = controller.resolveDialogTitle(dialogId).ifEmpty { getString(R.string.IBagramChatHistoryTitle) }
        header.setTitle(title)

        if (DialogObject.isEncryptedDialog(dialogId)) {
            val lock = ContextCompat.getDrawable(header.context, R.drawable.ic_lock_white)?.mutate()
            lock?.colorFilter = PorterDuffColorFilter(
                Theme.getColor(Theme.key_actionBarDefaultTitle, resourceProvider),
                PorterDuff.Mode.SRC_IN,
            )
            header.setTitleIcons(lock, null)
        } else {
            header.setTitleIcons(null, null)
        }

        if (dialogId == selfId) {
            val avatarDrawable = AvatarDrawable().apply {
                setAvatarType(AvatarDrawable.AVATAR_TYPE_SAVED)
            }
            header.avatarImageView.setImage(null, null, avatarDrawable, null)
        } else {
            when (val peer = controller.resolveDialogPeerObject(dialogId)) {
                is TLRPC.User -> header.setUserAvatar(peer, false)
                is TLRPC.Chat -> header.setChatAvatar(peer)
                else -> {
                    val fallback = AvatarDrawable().apply {
                        setInfo(dialogId, title, null)
                    }
                    header.avatarImageView.setImageDrawable(fallback)
                }
            }
        }
    }

    private fun updateHeaderSubtitle() {
        val header = avatarContainer ?: return
        val activeCategories = (if (totalDeleted > 0) 1 else 0) +
            (if (totalViewOnce > 0) 1 else 0) +
            (if (totalEdited > 0) 1 else 0)

        val subtitle = when {
            totalUnique <= 0 -> getString(R.string.IBagramChatHistoryTitle)
            activeCategories == 1 && totalDeleted > 0 -> LocaleController.formatString(R.string.IBagramHistoryChatCountDeleted, totalDeleted)
            activeCategories == 1 && totalViewOnce > 0 -> LocaleController.formatString(R.string.IBagramHistoryChatCountViewOnce, totalViewOnce)
            activeCategories == 1 && totalEdited > 0 -> LocaleController.formatString(R.string.IBagramHistoryChatCountEdited, totalEdited)
            else -> LocaleController.formatPluralString("Messages", totalUnique)
        }
        header.setSubtitle(subtitle)
    }

    private fun updateFilterBar() {
        val scroll = filterBarContainer ?: return
        val activeCategories = (if (totalDeleted > 0) 1 else 0) +
            (if (totalViewOnce > 0) 1 else 0) +
            (if (totalEdited > 0) 1 else 0)

        val shouldShow = isUnlocked && activeCategories >= 2
        filterBarVisible = shouldShow
        scroll.visibility = if (shouldShow) View.VISIBLE else View.GONE
        if (!shouldShow) {
            if (selectedFilter != IBagramHistoryController.FILTER_ALL) {
                selectedFilter = IBagramHistoryController.FILTER_ALL
            }
            applyChromeInsets()
            return
        }

        val inactiveTextColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider)
        for (holder in filterChips) {
            val (label, count) = when (holder.filterId) {
                IBagramHistoryController.FILTER_ALL -> getString(R.string.IBagramHistoryTabAllShort) to totalUnique
                IBagramHistoryController.FILTER_DELETED -> getString(R.string.IBagramHistoryTabDeletedShort) to totalDeleted
                IBagramHistoryController.FILTER_VIEW_ONCE -> getString(R.string.IBagramHistoryTabViewOnceShort) to totalViewOnce
                IBagramHistoryController.FILTER_EDITED -> getString(R.string.IBagramHistoryTabEditedShort) to totalEdited
                else -> "" to 0
            }
            if (holder.filterId != IBagramHistoryController.FILTER_ALL && count <= 0) {
                holder.view.visibility = View.GONE
                continue
            }
            holder.view.visibility = View.VISIBLE
            holder.view.text = "$label  $count"
            val selected = selectedFilter == holder.filterId
            holder.view.setTextColor(if (selected) Color.WHITE else inactiveTextColor)
            holder.view.background = if (selected) holder.activeDrawable else holder.glassDrawable
        }
        applyChromeInsets()
    }

    private fun reloadTimeline(scrollToBottom: Boolean) {
        if (!isUnlocked) return
        val q = searchQuery
        val f = selectedFilter
        IBagramHistoryController.getInstance(currentAccount).loadDialogChatTimeline(dialogId, f, q) { timeline ->
            if (isFinishing || q != searchQuery || f != selectedFilter) return@loadDialogChatTimeline
            totalDeleted = timeline.totalDeleted
            totalViewOnce = timeline.totalViewOnce
            totalEdited = timeline.totalEdited
            totalUnique = timeline.totalUnique
            loadedOnce = true

            bindHeaderPeer()
            updateHeaderSubtitle()
            updateFilterBar()

            rows.clear()
            val cal = Calendar.getInstance()
            var lastDayKey = -1L

            val messageObjects = ArrayList<Pair<IBagramHistoryController.ChatHistoryMessageItem, MessageObject>>(timeline.items.size)
            for (item in timeline.items) {
                val mo = MessageObject(currentAccount, item.message, false, true)
                messageObjects.add(item to mo)
            }

            for (idx in messageObjects.indices) {
                val (item, mo) = messageObjects[idx]
                val tsMs = item.msgDateSec.toLong() * 1000L
                cal.timeInMillis = tsMs
                val dayKey = cal.get(Calendar.YEAR) * 10000L + cal.get(Calendar.DAY_OF_YEAR)
                if (dayKey != lastDayKey) {
                    lastDayKey = dayKey
                    val dateMsg = TLRPC.TL_message().apply {
                        message = LocaleController.formatDateChat(item.msgDateSec.toLong())
                        id = 0
                        date = item.msgDateSec
                    }
                    val dateObj = MessageObject(currentAccount, dateMsg, false, false).apply {
                        type = 10
                        contentType = 1
                        isDateObject = true
                    }
                    rows.add(ChatRow.DateHeader(dayKey, dateObj))
                }

                val prevPair = messageObjects.getOrNull(idx - 1)
                val nextPair = messageObjects.getOrNull(idx + 1)
                val pinnedTop = prevPair != null &&
                    sameDay(prevPair.first.msgDateSec, item.msgDateSec) &&
                    prevPair.second.isOutOwner == mo.isOutOwner &&
                    prevPair.second.fromChatId == mo.fromChatId &&
                    abs(prevPair.first.msgDateSec - item.msgDateSec) <= 300
                val pinnedBottom = nextPair != null &&
                    sameDay(nextPair.first.msgDateSec, item.msgDateSec) &&
                    nextPair.second.isOutOwner == mo.isOutOwner &&
                    nextPair.second.fromChatId == mo.fromChatId &&
                    abs(nextPair.first.msgDateSec - item.msgDateSec) <= 300

                rows.add(ChatRow.MessageRow(item, mo, pinnedTop, pinnedBottom))
            }

            chatAdapter?.notifyDataSetChanged()
            if (scrollToBottom && rows.isNotEmpty()) {
                chatListView?.scrollToPosition(rows.size - 1)
            }
            updateEmptyState()
            chatListView?.post { glassEngine.invalidate() }
        }
    }

    private fun sameDay(secA: Int, secB: Int): Boolean {
        val c1 = Calendar.getInstance().apply { timeInMillis = secA.toLong() * 1000L }
        val c2 = Calendar.getInstance().apply { timeInMillis = secB.toLong() * 1000L }
        return c1.get(Calendar.YEAR) == c2.get(Calendar.YEAR) &&
            c1.get(Calendar.DAY_OF_YEAR) == c2.get(Calendar.DAY_OF_YEAR)
    }

    private fun updateEmptyState() {
        val wrap = emptyContainer ?: return
        val tv = emptyTextView ?: return
        if (!isUnlocked || !loadedOnce) {
            wrap.visibility = View.GONE
            return
        }
        if (rows.isEmpty()) {
            wrap.visibility = View.VISIBLE
            tv.text = when {
                searchQuery.isNotEmpty() -> getString(R.string.NoResult)
                selectedFilter != IBagramHistoryController.FILTER_ALL -> getString(R.string.IBagramHistoryChatFilterEmpty)
                else -> getString(R.string.IBagramChatHistoryEmpty)
            }
        } else {
            wrap.visibility = View.GONE
        }
    }

    private fun updateCellsParentSize() {
        val list = chatListView ?: return
        val w = list.measuredWidth
        val h = list.measuredHeight
        if (w <= 0 || h <= 0) return
        for (i in 0 until list.childCount) {
            val child = list.getChildAt(i)
            if (child is ChatMessageCell) {
                child.setParentViewSize(w, h)
            }
        }
    }

    private fun updateVisiblePlaybackCells() {
        val list = chatListView ?: return
        for (i in 0 until list.childCount) {
            val child = list.getChildAt(i)
            if (child is ChatMessageCell) {
                child.updateButtonState(false, true, false)
                child.invalidate()
            }
        }
    }

    /* ==================== Lock Handling ==================== */

    private fun promptUnlock() {
        val activity = parentActivity ?: return
        if (!IBagramHistoryLockHelper.canAuthenticate(activity)) {
            unlockAndReveal()
            return
        }
        IBagramHistoryLockHelper.authenticate(
            activity = activity,
            title = getString(R.string.IBagramHistoryUnlockPromptTitle),
            subtitle = getString(R.string.IBagramHistoryUnlockPromptSubtitle),
            onSuccess = {
                if (!isFinishing) {
                    unlockAndReveal()
                }
            },
            onFailure = { err ->
                if (!isFinishing && !err.isNullOrEmpty()) {
                    BulletinFactory.of(this).createErrorBulletin(err).show()
                }
            },
        )
    }

    private fun unlockAndReveal() {
        isUnlocked = true
        searchMenuItem?.visibility = View.VISIBLE
        moreMenuItem?.visibility = View.VISIBLE
        wallpaperLayer?.visibility = View.VISIBLE
        bottomPill?.visibility = View.VISIBLE
        lockOverlay?.let { overlay ->
            overlay.animate()
                .alpha(0f)
                .setDuration(180)
                .withEndAction {
                    overlay.visibility = View.GONE
                    (overlay.parent as? ViewGroup)?.removeView(overlay)
                }
                .start()
        }
        lockOverlay = null
        reloadTimeline(scrollToBottom = true)
    }

    /* ==================== Actions & Menus ==================== */

    private fun openTimelineSheet(entry: IBagramHistoryController.ChatHistoryMessageItem) {
        val activity = parentActivity ?: return
        val sheet = IBagramEditHistorySheet(
            context = activity,
            account = currentAccount,
            dialogId = entry.dialogId,
            messageId = entry.messageId,
            resourcesProvider = resourceProvider,
            onJumpToMessage = { jumpToMessageInChat(entry.dialogId, entry.messageId) },
            onDeleteLocal = if (entry.isDeleted || entry.isViewOnce) {
                { deleteSingleEntry(entry) }
            } else null,
        )
        showDialog(sheet)
    }

    private fun showMessageOptions(anchor: View, entry: IBagramHistoryController.ChatHistoryMessageItem) {
        val opts = ItemOptions.makeOptions(this, anchor)
            .setScrimViewBackground(Theme.createRoundRectDrawable(dp(16), Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider)))
            .setDimAlpha(0x33)
            .add(R.drawable.msg_log, getString(R.string.IBagramHistoryOpenDetails)) {
                openTimelineSheet(entry)
            }
            .add(R.drawable.msg_viewintopic, getString(R.string.IBagramHistoryGoToChat)) {
                jumpToMessageInChat(entry.dialogId, entry.messageId)
            }
        if (entry.previewText.isNotEmpty()) {
            opts.add(R.drawable.msg_copy, getString(R.string.Copy)) {
                AndroidUtilities.addToClipboard(entry.previewText)
                BulletinFactory.of(this)
                    .createCopyBulletin(getString(R.string.MessageCopied))
                    .show()
            }
        }
        opts.add(R.drawable.msg_delete, getString(R.string.IBagramHistoryDeleteEntry), true) {
            deleteSingleEntry(entry)
        }
        opts.show()
    }

    private fun deleteSingleEntry(entry: IBagramHistoryController.ChatHistoryMessageItem) {
        val controller = IBagramHistoryController.getInstance(currentAccount)
        if (entry.isDeleted || entry.isViewOnce) {
            val ids = ArrayList<Int>(1).apply { add(entry.messageId) }
            messagesController.deleteMessages(ids, null, null, entry.dialogId, 0, false, ChatActivity.MODE_DEFAULT, true)
            controller.removeDeletedMessagesLocally(entry.dialogId, ids) {
                if (!isFinishing) reloadTimeline(scrollToBottom = false)
            }
        } else {
            controller.removeEditHistoryForMessage(entry.dialogId, entry.messageId) {
                if (!isFinishing) reloadTimeline(scrollToBottom = false)
            }
        }
        BulletinFactory.of(this)
            .createSimpleBulletin(R.raw.ic_delete, getString(R.string.IBagramHistoryEntryDeleted))
            .show()
    }

    private fun openOriginalChat(scrollToMessageId: Int = 0) {
        openDialogChat(dialogId, scrollToMessageId)
    }

    private fun jumpToMessageInChat(targetDialogId: Long, messageId: Int) {
        openDialogChat(targetDialogId, messageId)
    }

    private fun getExceptionMenuLabel(): String = when (IBagramHistoryPreferences.getChatException(currentAccount, dialogId)) {
        IBagramHistoryPreferences.EXCEPTION_EXCLUDE -> getString(R.string.IBagramHistoryChatRuleExcluded)
        IBagramHistoryPreferences.EXCEPTION_INCLUDE -> getString(R.string.IBagramHistoryChatRuleIncluded)
        else -> getString(R.string.IBagramHistoryChatRuleDefault)
    }

    private fun showChatExceptionPicker() {
        val activity = parentActivity ?: return
        val modes = intArrayOf(
            IBagramHistoryPreferences.EXCEPTION_NONE,
            IBagramHistoryPreferences.EXCEPTION_EXCLUDE,
            IBagramHistoryPreferences.EXCEPTION_INCLUDE,
        )
        val labels = arrayOf<CharSequence>(
            getString(R.string.IBagramHistoryChatRuleDefault),
            getString(R.string.IBagramHistoryChatRuleExcluded),
            getString(R.string.IBagramHistoryChatRuleIncluded),
        )
        val dialog = AlertDialog.Builder(activity, resourceProvider)
            .setTitle(getString(R.string.IBagramHistoryExceptionsTitle))
            .setItems(labels) { _, which ->
                IBagramHistoryPreferences.setChatException(currentAccount, dialogId, modes[which])
                BulletinFactory.of(this)
                    .createSimpleBulletin(R.raw.chats_infotip, labels[which].toString())
                    .show()
            }
            .create()
        showDialog(dialog)
    }

    private fun confirmPurgeDeletedFromChat() {
        val activity = parentActivity ?: return
        val controller = IBagramHistoryController.getInstance(currentAccount)
        val count = controller.getDialogDeletedCount(dialogId)
        if (count <= 0) {
            BulletinFactory.of(this)
                .createSimpleBulletin(R.raw.chats_infotip, getString(R.string.IBagramChatHistoryNoDeleted))
                .show()
            return
        }
        val dialog = AlertDialog.Builder(activity, resourceProvider)
            .setTitle(getString(R.string.IBagramClearDeletedInChat))
            .setMessage(LocaleController.formatString(R.string.IBagramClearDeletedInChatConfirm, count))
            .setPositiveButton(getString(R.string.Clear)) { _, _ ->
                controller.getDialogDeletedMessageIds(dialogId) { ids ->
                    if (ids.isNotEmpty()) {
                        messagesController.deleteMessages(ids, null, null, dialogId, 0, false, ChatActivity.MODE_DEFAULT, true)
                    }
                    controller.purgeDeletedMessagesForDialog(dialogId) {
                        if (!isFinishing) {
                            reloadTimeline(scrollToBottom = false)
                            BulletinFactory.of(this)
                                .createSimpleBulletin(R.raw.ic_delete, getString(R.string.IBagramClearDeletedInChatDone))
                                .show()
                        }
                    }
                }
            }
            .setNegativeButton(getString(R.string.Cancel), null)
            .create()
        showDialog(dialog)
        dialog.redPositive()
    }

    private fun confirmClearHistory() {
        val activity = parentActivity ?: return
        if (totalUnique <= 0) {
            BulletinFactory.of(this)
                .createSimpleBulletin(R.raw.chats_infotip, getString(R.string.IBagramChatHistoryEmpty))
                .show()
            return
        }
        val dialog = AlertDialog.Builder(activity, resourceProvider)
            .setTitle(getString(R.string.IBagramHistoryClearChatTitle))
            .setMessage(getString(R.string.IBagramHistoryClearChatConfirm))
            .setPositiveButton(getString(R.string.Clear)) { _, _ ->
                IBagramHistoryController.getInstance(currentAccount).clearDialogHistory(dialogId) {
                    if (!isFinishing) {
                        reloadTimeline(scrollToBottom = false)
                        BulletinFactory.of(this)
                            .createSimpleBulletin(R.raw.ic_delete, getString(R.string.IBagramHistoryCleared))
                            .show()
                    }
                }
            }
            .setNegativeButton(getString(R.string.Cancel), null)
            .create()
        showDialog(dialog)
        dialog.redPositive()
    }

    private fun exportHistory(asJson: Boolean) {
        val activity = parentActivity ?: return
        IBagramHistoryController.getInstance(currentAccount).exportHistoryToFile(activity, dialogId, asJson) { file ->
            if (isFinishing) return@exportHistoryToFile
            shareExportedHistoryFile(file, if (asJson) "application/json" else "text/plain")
        }
    }

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        when (id) {
            NotificationCenter.ibagramMessagesMarkedDeleted,
            NotificationCenter.ibagramHistoryUpdated -> {
                val did = if (args.isNotEmpty() && args[0] is Long) args[0] as Long else 0L
                if (did == 0L || did == dialogId) {
                    reloadTimeline(scrollToBottom = false)
                }
            }
            NotificationCenter.didSetNewWallpapper -> {
                wallpaperLayer?.setBackgroundImage(Theme.getCachedWallpaper(), Theme.isWallpaperMotion())
                glassEngine.invalidate()
            }
            NotificationCenter.emojiLoaded -> {
                chatListView?.invalidateViews()
            }
            NotificationCenter.messagePlayingDidStart,
            NotificationCenter.messagePlayingPlayStateChanged,
            NotificationCenter.messagePlayingDidReset,
            NotificationCenter.messagePlayingProgressDidChanged -> {
                updateVisiblePlaybackCells()
            }
        }
    }

    /* ==================== Native ChatMessageCell / ChatActionCell Adapter ==================== */

    private inner class ChatHistoryAdapter(
        private val context: Context,
    ) : RecyclerListView.SelectionAdapter() {

        private val isGroupOrChannel = DialogObject.isChatDialog(dialogId)

        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean =
            holder.itemViewType == VIEW_TYPE_MESSAGE

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is ChatRow.DateHeader -> VIEW_TYPE_DATE
            is ChatRow.MessageRow -> VIEW_TYPE_MESSAGE
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val view: View = if (viewType == VIEW_TYPE_DATE) {
                ChatActionCell(context, false, resourceProvider)
            } else {
                ChatMessageCell(context, currentAccount, false, null, resourceProvider).apply {
                    isChat = isGroupOrChannel
                    setFullyDraw(true)
                    setDelegate(createMessageCellDelegate())
                }
            }
            view.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            return RecyclerListView.Holder(view)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is ChatRow.DateHeader -> {
                    val cell = holder.itemView as ChatActionCell
                    cell.setMessageObject(row.messageObject)
                    cell.alpha = 1f
                }
                is ChatRow.MessageRow -> {
                    val cell = holder.itemView as ChatMessageCell
                    cell.isChat = isGroupOrChannel
                    chatListView?.let { lv ->
                        if (lv.measuredWidth > 0 && lv.measuredHeight > 0) {
                            cell.setParentViewSize(lv.measuredWidth, lv.measuredHeight)
                        }
                    }
                    cell.setMessageObject(row.messageObject, null, row.pinnedBottom, row.pinnedTop, false)
                    cell.setHighlighted(false)
                    cell.setHighlightedText(searchQuery)
                }
            }
        }

        private fun createMessageCellDelegate(): ChatMessageCell.ChatMessageCellDelegate =
            object : ChatMessageCell.ChatMessageCellDelegate {
                override fun canPerformActions(): Boolean = true

                override fun canDrawOutboundsContent(): Boolean = true

                override fun didPressTime(cell: ChatMessageCell) {
                    val mo = cell.messageObject ?: return
                    findEntryForMessage(mo)?.let { openTimelineSheet(it) }
                }

                override fun didPressImage(cell: ChatMessageCell, x: Float, y: Float, fullPreview: Boolean) {
                    val mo = cell.messageObject ?: return
                    val activity = parentActivity ?: return
                    val isVisual = mo.isPhoto || mo.isVideo || mo.isGif
                    if (isVisual) {
                        try {
                            PhotoViewer.getInstance().setParentActivity(activity, resourceProvider)
                            if (PhotoViewer.getInstance().openPhoto(mo, dialogId, 0L, 0L, null, false)) {
                                return
                            }
                        } catch (_: Throwable) {
                        }
                    }
                    findEntryForMessage(mo)?.let { openTimelineSheet(it) }
                }

                override fun needPlayMessage(cell: ChatMessageCell, messageObject: MessageObject, muted: Boolean): Boolean {
                    if (messageObject.isVoice || messageObject.isRoundVideo) {
                        val started = MediaController.getInstance().playMessage(messageObject, muted)
                        MediaController.getInstance().setVoiceMessagesPlaylist(null, false)
                        return started
                    } else if (messageObject.isMusic) {
                        val playlist = ArrayList<MessageObject>(1).apply { add(messageObject) }
                        return MediaController.getInstance().setPlaylist(playlist, messageObject, 0L)
                    }
                    return false
                }

                override fun didPressUrl(cell: ChatMessageCell, url: CharacterStyle, longPress: Boolean) {
                    val rawUrl = (url as? URLSpan)?.url ?: return
                    if (longPress) {
                        AndroidUtilities.addToClipboard(rawUrl)
                        BulletinFactory.of(this@IBagramChatHistoryActivity)
                            .createCopyBulletin(getString(R.string.LinkCopied))
                            .show()
                    } else {
                        parentActivity?.let { Browser.openUrl(it, rawUrl) }
                    }
                }
            }

        private fun findEntryForMessage(mo: MessageObject): IBagramHistoryController.ChatHistoryMessageItem? {
            for (r in rows) {
                if (r is ChatRow.MessageRow && r.item.messageId == mo.id) {
                    return r.item
                }
            }
            return null
        }
    }

    companion object {
        private const val VIEW_TYPE_MESSAGE = 0
        private const val VIEW_TYPE_DATE = 1

        private const val MENU_SEARCH = 10
        private const val MENU_MORE = 11
        private const val MENU_OPEN_CHAT = 12
        private const val MENU_EXPORT_TXT = 13
        private const val MENU_EXPORT_JSON = 14
        private const val MENU_CHAT_EXCEPTION = 15
        private const val MENU_PURGE_DELETED_CHAT = 16
        private const val MENU_CLEAR_CHAT = 17
    }
}
