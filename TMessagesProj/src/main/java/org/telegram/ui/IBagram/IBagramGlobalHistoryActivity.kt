package org.telegram.ui.IBagram

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.DialogObject
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.LocaleController
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.AvatarDrawable
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.ItemOptions
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.Components.UniversalFragment
import org.telegram.ui.Components.UniversalRecyclerView
import org.telegram.utils.glass.BaseFragmentSimpleGlass

/**
 * Native Telegram Chats-style "All Message History" screen:
 * Full-bleed `windowBackgroundWhite` list with edge-to-edge 72dp `DialogCell`-style rows
 * showing ONLY contacts and chats that have locally preserved deleted, edited, or view-once messages.
 * Tapping any chat opens [IBagramChatHistoryActivity] in native Telegram chat view.
 */
class IBagramGlobalHistoryActivity : UniversalFragment(), NotificationCenter.NotificationCenterDelegate {

    private val dialogs = ArrayList<IBagramHistoryController.DialogHistorySummary>()
    private var searchQuery = ""
    private var loadedOnce = false

    private var isUnlocked = !IBagramHistoryPreferences.isHistoryLockEnabled
    private var lockPromptTriggered = false
    private var lockOverlay: FrameLayout? = null
    private var emptyView: LinearLayout? = null
    private var emptyTitleView: TextView? = null
    private var emptySubtitleView: TextView? = null
    private var searchMenuItem: ActionBarMenuItem? = null
    private var moreMenuItem: ActionBarMenuItem? = null
    private var whiteGlass: BaseFragmentSimpleGlass? = null

    override fun useSimpleActionBar(): Boolean = true

    override fun getBaseSimpleGlass(): BaseFragmentSimpleGlass {
        if (whiteGlass == null) {
            whiteGlass = BaseFragmentSimpleGlass(glassEngine) { getThemedColor(Theme.key_windowBackgroundWhite) }
        }
        return whiteGlass!!
    }

    override fun onFragmentCreate(): Boolean {
        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.ibagramMessagesMarkedDeleted)
        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.ibagramHistoryUpdated)
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.ibagramMessagesMarkedDeleted)
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.ibagramHistoryUpdated)
        super.onFragmentDestroy()
    }

    override fun createView(context: Context): View {
        setHasOwnBackground(true)
        fragmentView = super.createView(context)
        val surfaceColor = getThemedColor(Theme.key_windowBackgroundWhite)
        fragmentView.setBackgroundColor(surfaceColor)
        listView.setBackgroundColor(surfaceColor)

        val menu = simpleActionBar.createMenu()
        val searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search)
        searchMenuItem = searchItem
        searchItem.setIsSearchField(true)
            .setActionBarMenuItemSearchListener(object : ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                override fun onSearchCollapse() {
                    if (searchQuery.isNotEmpty()) {
                        searchQuery = ""
                        reloadDialogs()
                    }
                }

                override fun onTextChanged(editText: EditText) {
                    val next = editText.text.toString().trim()
                    if (next != searchQuery) {
                        searchQuery = next
                        reloadDialogs()
                    }
                }
            })
            .setSearchFieldHint(getString(R.string.IBagramGlobalHistorySearchHint))

        val moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other)
        moreMenuItem = moreItem
        moreItem.addSubItem(MENU_EXPORT_TXT, R.drawable.msg_share, getString(R.string.IBagramHistoryExportTxt))
        moreItem.addSubItem(MENU_EXPORT_JSON, R.drawable.msg_download, getString(R.string.IBagramHistoryExportJson))
        moreItem.addSubItem(MENU_CLEAR_ALL, R.drawable.msg_delete, getString(R.string.IBagramHistoryClearAll))

        simpleActionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                when (id) {
                    -1 -> finishFragment()
                    MENU_EXPORT_TXT -> exportHistory(asJson = false)
                    MENU_EXPORT_JSON -> exportHistory(asJson = true)
                    MENU_CLEAR_ALL -> confirmClearAll()
                }
            }
        })

        val empty = createEmptyView(context)
        emptyView = empty
        (fragmentView as? ViewGroup)?.addView(
            empty,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.CENTER, 32f, 0f, 32f, 0f),
        )

        if (!isUnlocked) {
            searchMenuItem?.visibility = View.GONE
            moreMenuItem?.visibility = View.GONE
            listView.visibility = View.INVISIBLE
            empty.visibility = View.GONE
            val overlay = IBagramHistoryLockHelper.createLockOverlay(context, resourceProvider) {
                promptUnlock()
            }
            lockOverlay = overlay
            (fragmentView as? ViewGroup)?.addView(
                overlay,
                LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()),
            )
        } else {
            reloadDialogs()
        }
        return fragmentView
    }

    override fun onTransitionAnimationEnd(isOpen: Boolean, backward: Boolean) {
        super.onTransitionAnimationEnd(isOpen, backward)
        if (isOpen && !isUnlocked && !lockPromptTriggered) {
            lockPromptTriggered = true
            promptUnlock()
        }
    }

    private fun createEmptyView(context: Context): LinearLayout {
        val accent = getThemedColor(Theme.key_featuredStickers_addButton)
        val primary = getThemedColor(Theme.key_windowBackgroundWhiteBlackText)
        val secondary = getThemedColor(Theme.key_windowBackgroundWhiteGrayText)

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE

            val iconBg = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ColorUtils.setAlphaComponent(accent, 26))
                }
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.msg_recent)
                        colorFilter = PorterDuffColorFilter(accent, PorterDuff.Mode.SRC_IN)
                    },
                    LayoutHelper.createFrame(34, 34, Gravity.CENTER),
                )
            }
            addView(iconBg, LayoutHelper.createLinear(76, 76, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 16))

            val titleTv = TextView(context).apply {
                text = getString(R.string.IBagramGlobalHistoryEmptyTitle)
                setTextColor(primary)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
                typeface = AndroidUtilities.bold()
                gravity = Gravity.CENTER
            }
            emptyTitleView = titleTv
            addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

            val subTv = TextView(context).apply {
                text = getString(R.string.IBagramGlobalHistoryEmptySubtitle)
                setTextColor(secondary)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                gravity = Gravity.CENTER
                setLineSpacing(AndroidUtilities.dp(2f).toFloat(), 1f)
            }
            emptySubtitleView = subTv
            addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 8f, 0f, 0f))
        }
    }

    private fun updateEmptyState() {
        val empty = emptyView ?: return
        if (!isUnlocked || !loadedOnce) {
            empty.visibility = View.GONE
            return
        }
        val isEmpty = dialogs.isEmpty()
        empty.visibility = if (isEmpty) View.VISIBLE else View.GONE
        if (isEmpty) {
            if (searchQuery.isNotEmpty()) {
                emptyTitleView?.text = getString(R.string.NoResult)
                emptySubtitleView?.visibility = View.GONE
            } else {
                emptyTitleView?.text = getString(R.string.IBagramGlobalHistoryEmptyTitle)
                emptySubtitleView?.text = getString(R.string.IBagramGlobalHistoryEmptySubtitle)
                emptySubtitleView?.visibility = View.VISIBLE
            }
        }
    }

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
        listView.visibility = View.VISIBLE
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
        reloadDialogs()
    }

    private fun reloadDialogs() {
        if (!isUnlocked) return
        val q = searchQuery
        IBagramHistoryController.getInstance(currentAccount).loadDialogsWithHistory(q) { loaded ->
            if (isFinishing || q != searchQuery) return@loadDialogsWithHistory
            dialogs.clear()
            dialogs.addAll(loaded)
            loadedOnce = true
            listView?.adapter?.update(true)
            updateEmptyState()
        }
    }

    override fun getListViewForSimpleGlass(): RecyclerListView = listView

    @Suppress("OVERRIDE_DEPRECATION")
    override fun isSupportEdgeToEdge(): Boolean = true

    override fun getTitle(): CharSequence = getString(R.string.IBagramGlobalHistoryTitle)

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        if (!isUnlocked || dialogs.isEmpty()) return
        for (summary in dialogs) {
            items.add(HistoryDialogRow.of(currentAccount, summary))
        }
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        val summary = item.`object` as? IBagramHistoryController.DialogHistorySummary ?: return
        presentFragment(IBagramChatHistoryActivity(summary.dialogId, unlockedAlready = true))
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean {
        val summary = item.`object` as? IBagramHistoryController.DialogHistorySummary ?: return false
        ItemOptions.makeOptions(this, view)
            .setScrimViewBackground(Theme.createRoundRectDrawable(0, getThemedColor(Theme.key_windowBackgroundWhite)))
            .setDimAlpha(0x33)
            .add(R.drawable.msg_log, getString(R.string.IBagramHistoryOpenDetails)) {
                presentFragment(IBagramChatHistoryActivity(summary.dialogId, unlockedAlready = true))
            }
            .add(R.drawable.msg_viewintopic, getString(R.string.IBagramHistoryGoToChat)) {
                openDialogChat(summary.dialogId)
            }
            .add(R.drawable.msg_delete, getString(R.string.IBagramHistoryClearChatTitle), true) {
                confirmClearSingleChat(summary)
            }
            .show()
        return true
    }

    private fun confirmClearSingleChat(summary: IBagramHistoryController.DialogHistorySummary) {
        val activity = parentActivity ?: return
        val dialog = AlertDialog.Builder(activity, resourceProvider)
            .setTitle(summary.title)
            .setMessage(getString(R.string.IBagramHistoryClearChatConfirm))
            .setPositiveButton(getString(R.string.Clear)) { _, _ ->
                IBagramHistoryController.getInstance(currentAccount).clearDialogHistory(summary.dialogId) {
                    if (!isFinishing) {
                        reloadDialogs()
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

    private fun confirmClearAll() {
        val activity = parentActivity ?: return
        if (dialogs.isEmpty()) {
            BulletinFactory.of(this)
                .createSimpleBulletin(R.raw.chats_infotip, getString(R.string.IBagramGlobalHistoryEmptyTitle))
                .show()
            return
        }
        val dialog = AlertDialog.Builder(activity, resourceProvider)
            .setTitle(getString(R.string.IBagramHistoryClearAllTitle))
            .setMessage(getString(R.string.IBagramHistoryClearAllConfirm))
            .setPositiveButton(getString(R.string.Clear)) { _, _ ->
                IBagramHistoryController.getInstance(currentAccount).clearAllHistory {
                    if (!isFinishing) {
                        reloadDialogs()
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
        IBagramHistoryController.getInstance(currentAccount).exportHistoryToFile(activity, 0L, asJson) { file ->
            if (!isFinishing) {
                shareExportedHistoryFile(file, if (asJson) "application/json" else "text/plain")
            }
        }
    }

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (id == NotificationCenter.ibagramMessagesMarkedDeleted || id == NotificationCenter.ibagramHistoryUpdated) {
            reloadDialogs()
        }
    }

    /* ==================== Native Telegram DialogCell-Style Row (Full Width, 72dp) ==================== */

    class HistoryDialogCell(
        context: Context,
        private val resourcesProvider: Theme.ResourcesProvider?,
    ) : LinearLayout(context) {

        private val avatarView: BackupImageView
        private val avatarDrawable = AvatarDrawable()
        private val lockIconView: ImageView
        private val titleView: TextView
        private val dateView: TextView
        private val previewView: TextView
        private val countBadgeView: TextView
        private val countBadgeBg = GradientDrawable()
        private var needDivider = false

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(13), 0, dp(14), 0)
            background = Theme.getSelectorDrawable(false)
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(72),
            )

            avatarView = BackupImageView(context).apply {
                setRoundRadius(dp(27))
            }
            addView(avatarView, LayoutHelper.createLinear(54, 54, Gravity.CENTER_VERTICAL, 0, 0, 12, 0))

            val col = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val topRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            lockIconView = ImageView(context).apply {
                setImageResource(R.drawable.ic_lock_white)
                visibility = View.GONE
            }
            topRow.addView(lockIconView, LayoutHelper.createLinear(14, 14, Gravity.CENTER_VERTICAL, 0, 0, 4, 0))

            titleView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16.5f)
                typeface = AndroidUtilities.bold()
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            topRow.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0))

            dateView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                isSingleLine = true
            }
            topRow.addView(dateView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT))
            col.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

            val bottomRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            previewView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            bottomRow.addView(previewView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0))

            countBadgeView = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                typeface = AndroidUtilities.bold()
                gravity = Gravity.CENTER
                isSingleLine = true
                minWidth = dp(23)
                setPadding(dp(7), 0, dp(7), 0)
                countBadgeBg.cornerRadius = dp(11.5f).toFloat()
                background = countBadgeBg
            }
            bottomRow.addView(countBadgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 23))
            col.addView(bottomRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 3f, 0f, 0f))

            addView(col, LayoutHelper.createLinear(0, LayoutHelper.MATCH_PARENT, 1f))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(dp(72) + if (needDivider) 1 else 0, MeasureSpec.EXACTLY),
            )
        }

        fun bind(account: Int, summary: IBagramHistoryController.DialogHistorySummary, divider: Boolean) {
            needDivider = divider
            setWillNotDraw(!divider)

            val controller = IBagramHistoryController.getInstance(account)
            if (summary.isSavedMessages) {
                avatarDrawable.setAvatarType(AvatarDrawable.AVATAR_TYPE_SAVED)
                avatarView.setImage(null, null, avatarDrawable, null)
            } else {
                val peerObj = controller.resolveDialogPeerObject(summary.dialogId)
                if (peerObj != null) {
                    avatarDrawable.setInfo(account, peerObj)
                    val loc = ImageLocation.getForUserOrChat(peerObj, ImageLocation.TYPE_SMALL)
                    avatarView.setImage(loc, "50_50", avatarDrawable, peerObj)
                } else {
                    avatarDrawable.setInfo(summary.dialogId, summary.title, null)
                    avatarView.setImageDrawable(avatarDrawable)
                }
            }

            val nameColor = if (summary.isSecret) {
                Theme.getColor(Theme.key_chats_secretName, resourcesProvider)
            } else {
                Theme.getColor(Theme.key_chats_name, resourcesProvider)
            }
            titleView.setTextColor(nameColor)
            titleView.text = summary.title

            if (summary.isSecret) {
                lockIconView.visibility = View.VISIBLE
                lockIconView.colorFilter = PorterDuffColorFilter(
                    Theme.getColor(Theme.key_chats_secretIcon, resourcesProvider),
                    PorterDuff.Mode.SRC_IN,
                )
            } else {
                lockIconView.visibility = View.GONE
            }

            dateView.setTextColor(Theme.getColor(Theme.key_chats_date, resourcesProvider))
            dateView.text = if (summary.lastEventAtSec > 0L) {
                LocaleController.stringForMessageListDate(summary.lastEventAtSec)
            } else ""

            val msgColor = Theme.getColor(Theme.key_chats_message, resourcesProvider)
            val senderColor = Theme.getColor(Theme.key_chats_nameMessage, resourcesProvider)
            previewView.setTextColor(msgColor)
            previewView.text = buildPreviewSpannable(account, controller, summary, senderColor)

            val badgeColor = Theme.getColor(Theme.key_chats_unreadCounter, resourcesProvider)
            countBadgeBg.setColor(badgeColor)
            countBadgeView.text = summary.uniqueTotalCount.toString()
        }

        private fun buildPreviewSpannable(
            account: Int,
            controller: IBagramHistoryController,
            summary: IBagramHistoryController.DialogHistorySummary,
            senderColor: Int,
        ): CharSequence {
            val sb = SpannableStringBuilder()
            val (tagText, tagColor) = when (summary.lastEventType) {
                IBagramHistoryController.EVENT_VIEW_ONCE -> {
                    getString(R.string.IBagramHistoryPrefixViewOnce) to 0xFFE68A00.toInt()
                }
                IBagramHistoryController.EVENT_EDITED -> {
                    getString(R.string.IBagramHistoryPrefixEdited) to Theme.getColor(Theme.key_featuredStickers_addButton, resourcesProvider)
                }
                else -> {
                    getString(R.string.IBagramHistoryPrefixDeleted) to Theme.getColor(Theme.key_text_RedBold, resourcesProvider)
                }
            }
            sb.append(tagText).append(": ")
            sb.setSpan(ForegroundColorSpan(tagColor), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            if (DialogObject.isChatDialog(summary.dialogId) && summary.lastSenderId != 0L) {
                val senderName = if (summary.lastSenderId == UserConfig.getInstance(account).getClientUserId()) {
                    getString(R.string.IBagramAutoForwardYou)
                } else {
                    controller.resolveSenderName(summary.dialogId, summary.lastSenderId)
                }
                if (senderName.isNotEmpty() && senderName != summary.title) {
                    val start = sb.length
                    sb.append(senderName).append(": ")
                    sb.setSpan(ForegroundColorSpan(senderColor), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }

            val clean = summary.lastPreviewText.replace('\n', ' ').trim()
            val body = when {
                summary.lastMediaTag.isNotEmpty() && clean.isNotEmpty() -> "${summary.lastMediaTag}, $clean"
                summary.lastMediaTag.isNotEmpty() -> summary.lastMediaTag
                clean.isNotEmpty() -> clean
                else -> getString(R.string.IBagramHistoryNoText)
            }
            sb.append(body)
            return sb
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (needDivider) {
                val dividerPaint = Theme.dividerPaint
                canvas.drawLine(
                    dp(79f).toFloat(),
                    (measuredHeight - 1).toFloat(),
                    measuredWidth.toFloat(),
                    (measuredHeight - 1).toFloat(),
                    dividerPaint,
                )
            }
        }
    }

    class HistoryDialogRow : UItem.UItemFactory<HistoryDialogCell>() {
        override fun createView(
            context: Context,
            listView: RecyclerListView,
            currentAccount: Int,
            classGuid: Int,
            resourcesProvider: Theme.ResourcesProvider?,
        ): HistoryDialogCell = HistoryDialogCell(context, resourcesProvider)

        override fun bindView(
            view: View,
            item: UItem,
            divider: Boolean,
            adapter: UniversalAdapter,
            listView: UniversalRecyclerView,
        ) {
            val summary = item.`object` as? IBagramHistoryController.DialogHistorySummary ?: return
            (view as HistoryDialogCell).bind(item.intValue, summary, divider)
        }

        override fun isClickable(): Boolean = true
        override fun equals(a: UItem, b: UItem): Boolean = a.dialogId == b.dialogId
        override fun contentsEquals(a: UItem, b: UItem): Boolean = a.`object` == b.`object`

        companion object {
            init {
                setup(HistoryDialogRow())
            }

            fun of(account: Int, summary: IBagramHistoryController.DialogHistorySummary): UItem =
                UItem.ofFactory(HistoryDialogRow::class.java).apply {
                    dialogId = summary.dialogId
                    intValue = account
                    `object` = summary
                }
        }
    }

    companion object {
        private const val MENU_SEARCH = 10
        private const val MENU_MORE = 11
        private const val MENU_EXPORT_TXT = 12
        private const val MENU_EXPORT_JSON = 13
        private const val MENU_CLEAR_ALL = 14
    }
}
