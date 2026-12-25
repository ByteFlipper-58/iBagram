package org.telegram.ui.IBagram

import android.content.Context
import android.graphics.Canvas
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ChatObject
import org.telegram.messenger.ContactsController
import org.telegram.messenger.DialogObject
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.LocaleController
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLObject
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.ActionBarMenuItem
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
import java.util.Locale

/**
 * Clean Telegram-native settings screen for automatically forwarding captured
 * deleted messages, edited messages, and view-once/TTL media to Saved Messages
 * and/or multiple selected channels, groups, or private chats.
 */
class IBagramHistoryAutoForwardActivity : UniversalFragment() {

    override fun useSimpleActionBar(): Boolean = true

    override fun createView(context: Context): View {
        setHasOwnBackground(true)
        fragmentView = super.createView(context)
        listView.setSections()
        listView.setSectionsDrawBackground(true)
        return fragmentView
    }

    override fun onResume() {
        super.onResume()
        listView?.adapter?.update(true)
    }

    override fun getListViewForSimpleGlass(): RecyclerListView = listView

    @Suppress("OVERRIDE_DEPRECATION")
    override fun isSupportEdgeToEdge(): Boolean = true

    override fun getTitle(): CharSequence = getString(R.string.IBagramAutoForwardTitle)

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val enabled = IBagramHistoryPreferences.isAutoForwardEnabled(currentAccount)
        val selfId = UserConfig.getInstance(currentAccount).getClientUserId()
        val allTargets = IBagramHistoryPreferences.getAutoForwardDialogIds(currentAccount)
        val includeSaved = selfId != 0L && allTargets.contains(selfId)
        val extraTargets = allTargets.filter { it != 0L && it != selfId }

        items.add(
            UItem.asCheck(ID_ENABLED, getString(R.string.IBagramAutoForwardEnable))
                .setChecked(enabled)
        )
        items.add(UItem.asShadow(getString(R.string.IBagramAutoForwardIntro)))

        if (!enabled) {
            return
        }

        // Destination section: Saved Messages include/exclude toggle + multi-selected chats/channels
        items.add(UItem.asHeader(getString(R.string.IBagramAutoForwardDestinationSection)))
        if (selfId != 0L) {
            items.add(
                DescribedCheckRow.of(
                    id = ID_INCLUDE_SAVED,
                    title = getString(R.string.IBagramAutoForwardIncludeSaved),
                    subtitle = getString(R.string.IBagramAutoForwardIncludeSavedInfo),
                    checked = includeSaved,
                )
            )
        }
        for (did in extraTargets) {
            items.add(AutoForwardTargetRow.of(ID_EXTRA_TARGET, did, currentAccount, selected = false, showRemove = true))
        }
        val extraCountBadge = if (extraTargets.isNotEmpty()) {
            LocaleController.formatString(R.string.IBagramAutoForwardSelectedCount, extraTargets.size)
        } else ""
        items.add(
            DescribedButtonRow.of(
                id = ID_CHOOSE_CHATS,
                iconRes = R.drawable.msg_groups,
                title = getString(R.string.IBagramAutoForwardChooseChats),
                subtitle = getString(R.string.IBagramAutoForwardChooseChatsInfo),
                value = extraCountBadge,
            )
        )
        items.add(
            UItem.asShadow(
                if (allTargets.isEmpty()) getString(R.string.IBagramAutoForwardNoTargetsHint) else null
            )
        )

        // Events & delivery section
        items.add(UItem.asHeader(getString(R.string.IBagramAutoForwardEventsSection)))
        items.add(
            UItem.asCheck(ID_SEND_DELETED, getString(R.string.IBagramAutoForwardDeleted))
                .setChecked(IBagramHistoryPreferences.isAutoForwardDeletedEnabled)
        )
        items.add(
            UItem.asCheck(ID_SEND_EDITED, getString(R.string.IBagramAutoForwardEdited))
                .setChecked(IBagramHistoryPreferences.isAutoForwardEditedEnabled)
        )
        items.add(
            UItem.asCheck(ID_SEND_VIEW_ONCE, getString(R.string.IBagramAutoForwardViewOnce))
                .setChecked(IBagramHistoryPreferences.isAutoForwardViewOnceEnabled)
        )
        items.add(
            UItem.asCheck(ID_SEND_MEDIA, getString(R.string.IBagramAutoForwardMedia))
                .setChecked(IBagramHistoryPreferences.isAutoForwardMediaEnabled)
        )
        items.add(
            UItem.asCheck(ID_SEND_SILENT, getString(R.string.IBagramAutoForwardSilent))
                .setChecked(IBagramHistoryPreferences.isAutoForwardSilentEnabled)
        )
        items.add(UItem.asShadow(getString(R.string.IBagramAutoForwardFooter)))

        // Verification action
        items.add(UItem.asButton(ID_TEST_SEND, R.drawable.msg_send, getString(R.string.IBagramAutoForwardTestButton)))
        items.add(UItem.asShadow(null))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            ID_ENABLED -> {
                val next = !IBagramHistoryPreferences.isAutoForwardEnabled(currentAccount)
                IBagramHistoryPreferences.setAutoForwardEnabled(currentAccount, next)
                listView?.adapter?.update(true)
            }

            ID_INCLUDE_SAVED -> {
                val next = !IBagramHistoryPreferences.isAutoForwardSavedMessagesIncluded(currentAccount)
                IBagramHistoryPreferences.setAutoForwardSavedMessagesIncluded(currentAccount, next)
                listView?.adapter?.update(true)
            }

            ID_EXTRA_TARGET -> {
                val did = item.dialogId
                if (did != 0L) {
                    showTargetOptions(view, did)
                }
            }

            ID_CHOOSE_CHATS -> {
                presentFragment(IBagramAutoForwardTargetPickerActivity())
            }

            ID_SEND_DELETED -> {
                IBagramHistoryPreferences.isAutoForwardDeletedEnabled =
                    !IBagramHistoryPreferences.isAutoForwardDeletedEnabled
                listView?.adapter?.update(true)
            }

            ID_SEND_EDITED -> {
                IBagramHistoryPreferences.isAutoForwardEditedEnabled =
                    !IBagramHistoryPreferences.isAutoForwardEditedEnabled
                listView?.adapter?.update(true)
            }

            ID_SEND_VIEW_ONCE -> {
                IBagramHistoryPreferences.isAutoForwardViewOnceEnabled =
                    !IBagramHistoryPreferences.isAutoForwardViewOnceEnabled
                listView?.adapter?.update(true)
            }

            ID_SEND_MEDIA -> {
                IBagramHistoryPreferences.isAutoForwardMediaEnabled =
                    !IBagramHistoryPreferences.isAutoForwardMediaEnabled
                listView?.adapter?.update(true)
            }

            ID_SEND_SILENT -> {
                IBagramHistoryPreferences.isAutoForwardSilentEnabled =
                    !IBagramHistoryPreferences.isAutoForwardSilentEnabled
                listView?.adapter?.update(true)
            }

            ID_TEST_SEND -> {
                val targets = IBagramHistoryPreferences.getEffectiveAutoForwardDialogIds(currentAccount)
                if (targets.isEmpty()) {
                    BulletinFactory.of(this)
                        .createErrorBulletin(getString(R.string.IBagramAutoForwardNoTargetsToast))
                        .show()
                    return
                }
                IBagramHistoryAutoForwarder.getInstance(currentAccount).sendTestMessages(targets) { sent, total ->
                    if (isFinishing) return@sendTestMessages
                    when {
                        sent <= 0 -> {
                            BulletinFactory.of(this)
                                .createErrorBulletin(getString(R.string.IBagramAutoForwardTestFailed))
                                .show()
                        }
                        total == 1 -> {
                            val targetName = IBagramHistoryAutoForwarder.resolveTargetTitle(currentAccount, targets[0])
                            BulletinFactory.of(this)
                                .createSimpleBulletin(
                                    R.raw.news_thumb_up,
                                    LocaleController.formatString(R.string.IBagramAutoForwardTestSent, targetName),
                                )
                                .show()
                        }
                        else -> {
                            BulletinFactory.of(this)
                                .createSimpleBulletin(
                                    R.raw.news_thumb_up,
                                    LocaleController.formatString(R.string.IBagramAutoForwardTestSentMulti, sent, total),
                                )
                                .show()
                        }
                    }
                }
            }
        }
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean {
        if (item.id == ID_EXTRA_TARGET && item.dialogId != 0L) {
            showTargetOptions(view, item.dialogId)
            return true
        }
        return false
    }

    private fun showTargetOptions(anchor: View, dialogId: Long) {
        ItemOptions.makeOptions(this, anchor)
            .setScrimViewBackground(Theme.createRoundRectDrawable(dp(16), getThemedColor(Theme.key_windowBackgroundWhite)))
            .setDimAlpha(0x33)
            .add(R.drawable.msg_viewintopic, getString(R.string.IBagramHistoryGoToChat)) {
                openDialogChat(dialogId)
            }
            .add(R.drawable.msg_delete, getString(R.string.IBagramAutoForwardRemoveTarget), true) {
                IBagramHistoryPreferences.removeAutoForwardDialogId(currentAccount, dialogId)
                listView?.adapter?.update(true)
            }
            .show()
    }

    companion object {
        private const val ID_ENABLED = 1
        private const val ID_INCLUDE_SAVED = 2
        private const val ID_EXTRA_TARGET = 3
        private const val ID_CHOOSE_CHATS = 4
        private const val ID_SEND_DELETED = 5
        private const val ID_SEND_EDITED = 6
        private const val ID_SEND_VIEW_ONCE = 7
        private const val ID_SEND_MEDIA = 8
        private const val ID_SEND_SILENT = 9
        private const val ID_TEST_SEND = 10
    }
}

/**
 * Searchable multi-select picker listing Saved Messages, writable channels & groups, and private chats
 * as auto-forward destinations. Tapping toggles each destination immediately; tap Done or Back to return.
 */
class IBagramAutoForwardTargetPickerActivity :
    UniversalFragment(),
    NotificationCenter.NotificationCenterDelegate {

    private val channelAndGroupIds = ArrayList<Long>()
    private val privateUserIds = ArrayList<Long>()
    private var query = ""
    private var waitingForDialogs = false

    override fun useSimpleActionBar(): Boolean = true

    override fun onFragmentCreate(): Boolean {
        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.dialogsNeedReload)
        loadWritableDialogs()
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.dialogsNeedReload)
        super.onFragmentDestroy()
    }

    private fun loadWritableDialogs() {
        val mc = messagesController
        val selfId = UserConfig.getInstance(currentAccount).getClientUserId()
        val seen = HashSet<Long>()
        val channels = ArrayList<Pair<Long, String>>()
        val groups = ArrayList<Pair<Long, String>>()
        val users = ArrayList<Pair<Long, String>>()

        mc.allDialogs?.forEach { d ->
            if (d == null || d.id == 0L || d.id == selfId) return@forEach
            if (DialogObject.isEncryptedDialog(d.id)) return@forEach
            if (!seen.add(d.id)) return@forEach
            when {
                DialogObject.isChatDialog(d.id) -> {
                    val chat = mc.getChat(-d.id) ?: return@forEach
                    if (ChatObject.isNotInChat(chat)) return@forEach
                    val title = chat.title.orEmpty().trim()
                    if (title.isEmpty()) return@forEach
                    if (ChatObject.isChannelAndNotMegaGroup(chat)) {
                        if (ChatObject.canPost(chat)) {
                            channels.add(d.id to title)
                        }
                    } else if (ChatObject.canSendMessages(chat)) {
                        groups.add(d.id to title)
                    }
                }

                DialogObject.isUserDialog(d.id) -> {
                    val user = mc.getUser(d.id) ?: return@forEach
                    if (user.deleted) return@forEach
                    val name = ContactsController.formatName(user.first_name, user.last_name).trim()
                    if (name.isNotEmpty()) {
                        users.add(d.id to name)
                    }
                }
            }
        }

        val nameComparator = compareBy<Pair<Long, String>>(
            { it.second.lowercase(Locale.getDefault()) },
            { it.first },
        )
        channels.sortWith(nameComparator)
        groups.sortWith(nameComparator)
        users.sortWith(nameComparator)

        channelAndGroupIds.clear()
        for ((did, _) in channels) channelAndGroupIds.add(did)
        for ((did, _) in groups) channelAndGroupIds.add(did)

        privateUserIds.clear()
        for ((did, _) in users) privateUserIds.add(did)

        if (channelAndGroupIds.isEmpty() && privateUserIds.isEmpty() && !mc.isLoadingDialogs(0) && !waitingForDialogs) {
            waitingForDialogs = true
            mc.loadDialogs(0, 0, 100, true)
        }
    }

    override fun createView(context: Context): View {
        setHasOwnBackground(true)
        fragmentView = super.createView(context)
        listView.setSections()
        listView.setSectionsDrawBackground(true)

        val menu = simpleActionBar.createMenu()
        menu.addItem(MENU_SEARCH, R.drawable.outline_header_search)
            .setIsSearchField(true)
            .setActionBarMenuItemSearchListener(object : ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                override fun onSearchCollapse() {
                    query = ""
                    listView?.adapter?.update(true)
                }

                override fun onTextChanged(editText: EditText) {
                    query = editText.text.toString().trim().lowercase(Locale.getDefault())
                    listView?.adapter?.update(true)
                }
            })
            .setSearchFieldHint(getString(R.string.Search))

        menu.addItem(MENU_DONE, R.drawable.ic_ab_done)

        simpleActionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                when (id) {
                    -1, MENU_DONE -> finishFragment()
                }
            }
        })

        updateTitle()
        return fragmentView
    }

    private fun updateTitle() {
        val count = IBagramHistoryPreferences.getAutoForwardDialogIds(currentAccount).size
        simpleActionBar?.setTitle(
            if (count > 0) LocaleController.formatString(R.string.IBagramAutoForwardPickerSelectedCount, count)
            else getString(R.string.IBagramAutoForwardPickerTitle)
        )
    }

    override fun getListViewForSimpleGlass(): RecyclerListView = listView

    @Suppress("OVERRIDE_DEPRECATION")
    override fun isSupportEdgeToEdge(): Boolean = true

    override fun getTitle(): CharSequence {
        val count = IBagramHistoryPreferences.getAutoForwardDialogIds(currentAccount).size
        return if (count > 0) {
            LocaleController.formatString(R.string.IBagramAutoForwardPickerSelectedCount, count)
        } else {
            getString(R.string.IBagramAutoForwardPickerTitle)
        }
    }

    private fun matchesQuery(dialogId: Long): Boolean {
        if (query.isEmpty()) return true
        val title = IBagramHistoryAutoForwarder.resolveTargetTitle(currentAccount, dialogId)
        if (title.lowercase(Locale.getDefault()).contains(query)) return true
        val mc = messagesController
        if (DialogObject.isChatDialog(dialogId)) {
            val username = ChatObject.getPublicUsername(mc.getChat(-dialogId))
            if (username?.lowercase(Locale.getDefault())?.contains(query) == true) return true
        } else if (DialogObject.isUserDialog(dialogId)) {
            val user = mc.getUser(dialogId)
            if (user?.username?.lowercase(Locale.getDefault())?.contains(query) == true) return true
        }
        return false
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val selfId = UserConfig.getInstance(currentAccount).getClientUserId()
        val selectedIds = IBagramHistoryPreferences.getAutoForwardDialogIds(currentAccount).toHashSet()
        var shownAny = false

        // Saved Messages toggleable at top
        if (selfId != 0L && matchesQuery(selfId)) {
            items.add(AutoForwardTargetRow.of(ID_TARGET_ITEM, selfId, currentAccount, selected = selectedIds.contains(selfId)))
            items.add(UItem.asShadow(null))
            shownAny = true
        }

        // Writable channels and groups
        val matchedChats = channelAndGroupIds.filter { matchesQuery(it) }
        if (matchedChats.isNotEmpty()) {
            items.add(UItem.asHeader(getString(R.string.IBagramAutoForwardPickerChannelsGroups)))
            for (did in matchedChats) {
                items.add(AutoForwardTargetRow.of(ID_TARGET_ITEM, did, currentAccount, selected = selectedIds.contains(did)))
            }
            items.add(UItem.asShadow(null))
            shownAny = true
        }

        // Private chats
        val matchedUsers = privateUserIds.filter { matchesQuery(it) }
        if (matchedUsers.isNotEmpty()) {
            items.add(UItem.asHeader(getString(R.string.IBagramHistoryScopePrivate)))
            for (did in matchedUsers) {
                items.add(AutoForwardTargetRow.of(ID_TARGET_ITEM, did, currentAccount, selected = selectedIds.contains(did)))
            }
            items.add(UItem.asShadow(null))
            shownAny = true
        }

        if (!shownAny) {
            items.add(UItem.asButton(ID_EMPTY, getString(R.string.NoResult)).setEnabled(false))
        }
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        val did = item.dialogId
        if (did == 0L) return
        IBagramHistoryPreferences.toggleAutoForwardDialogId(currentAccount, did)
        if (!IBagramHistoryPreferences.isAutoForwardEnabled(currentAccount)) {
            IBagramHistoryPreferences.setAutoForwardEnabled(currentAccount, true)
        }
        updateTitle()
        listView?.adapter?.update(true)
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean = false

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (account != currentAccount || id != NotificationCenter.dialogsNeedReload) return
        if (waitingForDialogs || (channelAndGroupIds.isEmpty() && privateUserIds.isEmpty())) {
            waitingForDialogs = false
            loadWritableDialogs()
            listView?.adapter?.update(true)
        }
    }

    companion object {
        private const val MENU_SEARCH = 1
        private const val MENU_DONE = 2
        private const val ID_TARGET_ITEM = 100
        private const val ID_EMPTY = -10
    }
}

/**
 * Telegram-native dialog cell for auto-forward destination rows, rendering either the authentic
 * Saved Messages bookmark avatar or a channel/group/user avatar with a selected check or remove icon.
 */
class AutoForwardTargetCell(
    context: Context,
    private val resourcesProvider: Theme.ResourcesProvider?,
) : FrameLayout(context) {

    private val avatarDrawable = AvatarDrawable()
    private val avatarView = BackupImageView(context).apply {
        setRoundRadius(dp(21))
    }
    private val titleView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
        typeface = AndroidUtilities.bold()
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider))
    }
    private val subtitleView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3, resourcesProvider))
    }
    private val trailingIconView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER
        visibility = View.GONE
    }
    private var needDivider = false

    init {
        setWillNotDraw(false)
        addView(
            avatarView,
            LayoutHelper.createFrame(42, 42f, Gravity.CENTER_VERTICAL or Gravity.LEFT, 16f, 0f, 0f, 0f),
        )
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
            addView(
                subtitleView,
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 1.5f, 0f, 0f),
            )
        }
        addView(
            textCol,
            LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT,
                LayoutHelper.WRAP_CONTENT.toFloat(),
                Gravity.CENTER_VERTICAL,
                72f,
                0f,
                52f,
                0f,
            ),
        )
        addView(
            trailingIconView,
            LayoutHelper.createFrame(24, 24f, Gravity.CENTER_VERTICAL or Gravity.RIGHT, 0f, 0f, 18f, 0f),
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dp(58) + if (needDivider) 1 else 0, MeasureSpec.EXACTLY),
        )
    }

    fun bind(account: Int, dialogId: Long, selected: Boolean, showRemove: Boolean, divider: Boolean) {
        needDivider = divider
        setWillNotDraw(!divider)

        val selfId = UserConfig.getInstance(account).getClientUserId()
        val mc = MessagesController.getInstance(account)
        val title: String
        val subtitle: String

        if (selfId != 0L && dialogId == selfId) {
            title = getString(R.string.SavedMessages)
            subtitle = getString(R.string.IBagramAutoForwardSavedSubtitle)
            avatarDrawable.setAvatarType(AvatarDrawable.AVATAR_TYPE_SAVED)
            avatarView.setImage(null, null, avatarDrawable, null)
        } else {
            val peerObj: TLObject? = when {
                DialogObject.isChatDialog(dialogId) -> mc.getChat(-dialogId)
                DialogObject.isUserDialog(dialogId) -> mc.getUser(dialogId)
                else -> null
            }
            title = IBagramHistoryAutoForwarder.resolveTargetTitle(account, dialogId)
            subtitle = when {
                DialogObject.isChatDialog(dialogId) -> {
                    val chat = mc.getChat(-dialogId)
                    if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat)) {
                        getString(R.string.IBagramAutoForwardChannelSubtitle)
                    } else {
                        getString(R.string.IBagramAutoForwardGroupSubtitle)
                    }
                }
                else -> getString(R.string.IBagramHistoryScopePrivate)
            }
            if (peerObj != null) {
                avatarDrawable.setInfo(account, peerObj)
                val loc = ImageLocation.getForUserOrChat(peerObj, ImageLocation.TYPE_SMALL)
                avatarView.setImage(loc, "50_50", avatarDrawable, peerObj)
            } else {
                avatarDrawable.setInfo(dialogId, title, null)
                avatarView.setImageDrawable(avatarDrawable)
            }
        }

        titleView.text = title
        subtitleView.text = subtitle

        when {
            selected -> {
                trailingIconView.visibility = View.VISIBLE
                trailingIconView.setImageResource(R.drawable.checkbig)
                trailingIconView.colorFilter = PorterDuffColorFilter(
                    Theme.getColor(Theme.key_featuredStickers_addButton, resourcesProvider),
                    PorterDuff.Mode.MULTIPLY,
                )
            }
            showRemove -> {
                trailingIconView.visibility = View.VISIBLE
                trailingIconView.setImageResource(R.drawable.ic_ab_other)
                trailingIconView.colorFilter = PorterDuffColorFilter(
                    Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon, resourcesProvider),
                    PorterDuff.Mode.MULTIPLY,
                )
            }
            else -> {
                trailingIconView.visibility = View.GONE
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (needDivider) {
            canvas.drawLine(
                dp(72f).toFloat(),
                (measuredHeight - 1).toFloat(),
                measuredWidth.toFloat(),
                (measuredHeight - 1).toFloat(),
                Theme.dividerPaint,
            )
        }
    }
}

class AutoForwardTargetRow : UItem.UItemFactory<AutoForwardTargetCell>() {
    override fun createView(
        context: Context,
        listView: RecyclerListView,
        currentAccount: Int,
        classGuid: Int,
        resourcesProvider: Theme.ResourcesProvider?,
    ): AutoForwardTargetCell = AutoForwardTargetCell(context, resourcesProvider)

    override fun bindView(
        view: View,
        item: UItem,
        divider: Boolean,
        adapter: UniversalAdapter,
        listView: UniversalRecyclerView,
    ) {
        val showRemove = (item.`object` as? Boolean) == true
        (view as AutoForwardTargetCell).bind(
            account = item.intValue,
            dialogId = item.dialogId,
            selected = item.checked,
            showRemove = showRemove,
            divider = divider,
        )
    }

    override fun isClickable(): Boolean = true
    override fun equals(a: UItem, b: UItem): Boolean = a.id == b.id && a.dialogId == b.dialogId
    override fun contentsEquals(a: UItem, b: UItem): Boolean =
        a.checked == b.checked && a.dialogId == b.dialogId && a.`object` == b.`object`

    companion object {
        init {
            setup(AutoForwardTargetRow())
        }

        fun of(
            id: Int,
            dialogId: Long,
            account: Int,
            selected: Boolean,
            showRemove: Boolean = false,
        ): UItem = UItem.ofFactory(AutoForwardTargetRow::class.java).apply {
            this.id = id
            this.dialogId = dialogId
            this.intValue = account
            this.checked = selected
            this.`object` = showRemove
        }
    }
}
