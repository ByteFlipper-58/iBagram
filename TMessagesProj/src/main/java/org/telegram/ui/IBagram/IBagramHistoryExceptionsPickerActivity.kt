package org.telegram.ui.IBagram

import android.content.Context
import android.text.TextUtils
import android.view.View
import android.widget.EditText
import org.telegram.messenger.ChatObject
import org.telegram.messenger.ContactsController
import org.telegram.messenger.DialogObject
import org.telegram.messenger.LocaleController
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLObject
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.ManageChatUserCell
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.Components.UniversalFragment
import org.telegram.ui.Components.UniversalRecyclerView
import java.util.Locale

/**
 * Searchable dialog picker for adding private chats, groups, or channels to iBagram's
 * per-chat Message History exceptions list (either Force Exclude or Force Include).
 */
class IBagramHistoryExceptionsPickerActivity(
    private val targetMode: Int,
) : UniversalFragment(), NotificationCenter.NotificationCenterDelegate {

    private val dialogIds = ArrayList<Long>()
    private var query = ""
    private var waitingForDialogs = false

    override fun useSimpleActionBar(): Boolean = true

    override fun onFragmentCreate(): Boolean {
        NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.dialogsNeedReload)
        loadDialogsInitial()
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.dialogsNeedReload)
        super.onFragmentDestroy()
    }

    private fun loadDialogsInitial() {
        val mc = messagesController
        val selfId = UserConfig.getInstance(currentAccount).getClientUserId()
        val seen = HashSet<Long>()
        val found = ArrayList<Pair<Long, String>>()
        mc.allDialogs?.forEach { d ->
            if (d == null || d.id == 0L || d.id == selfId) return@forEach
            if (!DialogObject.isUserDialog(d.id) && !DialogObject.isChatDialog(d.id)) return@forEach
            if (!seen.add(d.id)) return@forEach
            val title = resolveDialogTitle(d.id)
            if (title.isNotEmpty()) {
                found.add(d.id to title)
            }
        }
        found.sortWith(
            compareBy<Pair<Long, String>>(
                { it.second.lowercase(Locale.getDefault()) },
                { it.first },
            )
        )
        dialogIds.clear()
        for ((did, _) in found) {
            dialogIds.add(did)
        }
        if (dialogIds.isEmpty() && !mc.isLoadingDialogs(0) && !waitingForDialogs) {
            waitingForDialogs = true
            mc.loadDialogs(0, 0, 100, true)
        }
    }

    override fun createView(context: Context): View {
        setHasOwnBackground(true)
        fragmentView = super.createView(context)
        listView.setSections()
        listView.setSectionsDrawBackground(true)

        simpleActionBar.createMenu()
            .addItem(0, R.drawable.outline_header_search)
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

        return fragmentView
    }

    override fun getListViewForSimpleGlass(): RecyclerListView = listView

    @Suppress("OVERRIDE_DEPRECATION")
    override fun isSupportEdgeToEdge(): Boolean = true

    override fun getTitle(): CharSequence = getString(
        if (targetMode == IBagramHistoryPreferences.EXCEPTION_EXCLUDE) {
            R.string.IBagramHistoryExceptionsAddExclude
        } else {
            R.string.IBagramHistoryExceptionsAddInclude
        }
    )

    private fun resolveDialogTitle(dialogId: Long): String {
        val mc = messagesController
        return when {
            DialogObject.isUserDialog(dialogId) -> {
                val u = mc.getUser(dialogId) ?: return ""
                ContactsController.formatName(u.first_name, u.last_name).trim()
            }
            DialogObject.isChatDialog(dialogId) -> {
                val c = mc.getChat(-dialogId) ?: return ""
                if (ChatObject.isNotInChat(c)) "" else c.title.orEmpty().trim()
            }
            else -> ""
        }
    }

    private fun matchesQuery(dialogId: Long): Boolean {
        if (query.isEmpty()) return true
        if (resolveDialogTitle(dialogId).lowercase(Locale.getDefault()).contains(query)) return true
        val mc = messagesController
        if (DialogObject.isChatDialog(dialogId)) {
            val username = ChatObject.getPublicUsername(mc.getChat(-dialogId))
            if (username?.lowercase(Locale.getDefault())?.contains(query) == true) return true
        } else if (DialogObject.isUserDialog(dialogId)) {
            val u = mc.getUser(dialogId)
            if (u?.username?.lowercase(Locale.getDefault())?.contains(query) == true) return true
        }
        return false
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        var shown = 0
        for (did in dialogIds) {
            if (IBagramHistoryPreferences.getChatException(currentAccount, did) == targetMode) continue
            if (!matchesQuery(did)) continue
            items.add(PickerDialogRow.of(did, currentAccount))
            shown++
        }
        if (shown == 0) {
            val label = if (query.isNotEmpty()) getString(R.string.NoResult) else getString(R.string.IBagramHistoryExceptionsEmpty)
            items.add(UItem.asButton(ID_EMPTY, label).setEnabled(false))
        }
        items.add(UItem.asShadow(getString(R.string.IBagramHistoryExceptionsInfo)))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        val did = item.dialogId
        if (did == 0L) return
        IBagramHistoryPreferences.setChatException(currentAccount, did, targetMode)
        listView?.adapter?.update(true)

        val name = resolveDialogTitle(did).ifEmpty { "ID $did" }
        val resId = if (targetMode == IBagramHistoryPreferences.EXCEPTION_EXCLUDE) {
            R.string.IBagramHistoryExceptionsAddedExclude
        } else {
            R.string.IBagramHistoryExceptionsAddedInclude
        }
        BulletinFactory.of(this)
            .createSimpleBulletin(R.raw.news_thumb_up, LocaleController.formatString(resId, name))
            .show()
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean = false

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (account != currentAccount || id != NotificationCenter.dialogsNeedReload) return
        if (waitingForDialogs || dialogIds.isEmpty()) {
            waitingForDialogs = false
            loadDialogsInitial()
            listView?.adapter?.update(true)
        }
    }

    class PickerDialogRow : UItem.UItemFactory<ManageChatUserCell>() {
        override fun createView(
            context: Context,
            listView: RecyclerListView,
            currentAccount: Int,
            classGuid: Int,
            resourcesProvider: Theme.ResourcesProvider?,
        ): ManageChatUserCell = ManageChatUserCell(context, 6, 2, false, resourcesProvider)

        override fun bindView(
            view: View,
            item: UItem,
            divider: Boolean,
            adapter: UniversalAdapter,
            listView: UniversalRecyclerView,
        ) {
            val cell = view as ManageChatUserCell
            val did = item.dialogId
            val account = if (item.intValue >= 0) item.intValue else UserConfig.selectedAccount
            val mc = MessagesController.getInstance(account)
            val peerObj: TLObject?
            val title: String
            val status: String
            if (DialogObject.isUserDialog(did)) {
                val u = mc.getUser(did)
                peerObj = u
                title = if (u != null) ContactsController.formatName(u.first_name, u.last_name).trim() else "ID $did"
                status = if (!TextUtils.isEmpty(u?.username)) "@${u!!.username}" else getString(R.string.IBagramHistoryScopePrivate)
            } else {
                val c = mc.getChat(-did)
                peerObj = c
                title = c?.title.orEmpty()
                status = when {
                    c == null -> getString(R.string.IBagramHistoryScopeGroups)
                    ChatObject.isChannelAndNotMegaGroup(c) -> getString(R.string.IBagramHistoryScopeChannels)
                    else -> getString(R.string.IBagramHistoryScopeGroups)
                }
            }
            cell.setData(peerObj, title, status, divider)
        }

        override fun isClickable(): Boolean = true
        override fun equals(a: UItem, b: UItem): Boolean = a.dialogId == b.dialogId
        override fun contentsEquals(a: UItem, b: UItem): Boolean = a.dialogId == b.dialogId

        companion object {
            init {
                setup(PickerDialogRow())
            }

            fun of(dialogId: Long, account: Int): UItem =
                UItem.ofFactory(PickerDialogRow::class.java).apply {
                    this.dialogId = dialogId
                    this.intValue = account
                }
        }
    }

    companion object {
        private const val ID_EMPTY = -10
    }
}
