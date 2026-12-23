package org.telegram.ui.Clips

import android.content.Context
import android.text.TextUtils
import android.view.View
import android.widget.EditText
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ChatObject
import org.telegram.messenger.LocaleController
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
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

class ClipsBlacklistPickerActivity : UniversalFragment(), NotificationCenter.NotificationCenterDelegate {

    // Stable, deterministically ordered channel IDs so live message updates never reshuffle rows
    private val channelIds = ArrayList<Long>()
    private var query = ""
    private var waitingForDialogs = false

    override fun useSimpleActionBar(): Boolean = true

    override fun onFragmentCreate(): Boolean {
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.dialogsNeedReload)
        loadChannelsInitial()
        return super.onFragmentCreate()
    }

    private fun loadChannelsInitial() {
        val mc = messagesController
        val seen = HashSet<Long>()
        val found = ArrayList<TLRPC.Chat>()
        mc.allDialogs?.forEach { d ->
            if (d == null || d.id >= 0) return@forEach
            val cid = -d.id
            if (!seen.add(cid)) return@forEach
            val chat = mc.getChat(cid)
            if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat) && !ChatObject.isNotInChat(chat)) {
                found.add(chat)
            }
        }
        // Sort alphabetically (case-insensitive) with chat.id tie-breaker so rows never jump on new posts
        found.sortWith(
            compareBy<TLRPC.Chat>(
                { it.title?.lowercase(Locale.getDefault()).orEmpty() },
                { it.id },
            ),
        )
        channelIds.clear()
        for (chat in found) {
            channelIds.add(chat.id)
        }
        if (channelIds.isEmpty() && !mc.isLoadingDialogs(0) && !waitingForDialogs) {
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
    override fun isSupportEdgeToEdge(): Boolean = true
    override fun getTitle(): CharSequence = getString(R.string.ClipsBlacklistPickerTitle)

    private fun matchesQuery(chat: TLRPC.Chat): Boolean {
        if (query.isEmpty()) return true
        if (chat.title?.lowercase(Locale.getDefault())?.contains(query) == true) return true
        return ChatObject.getPublicUsername(chat)?.lowercase(Locale.getDefault())?.contains(query) == true
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val prefs = ClipsPreferences.getInstance(currentAccount)
        val mc = messagesController
        var shown = 0
        for (cid in channelIds) {
            // Hide channels that are already in the blacklist
            if (prefs.isBlacklisted(cid)) continue
            val chat = mc.getChat(cid) ?: continue
            if (!matchesQuery(chat)) continue
            items.add(PickerChannelRow.of(cid, currentAccount))
            shown++
        }
        if (shown == 0) {
            val emptyLabel = if (query.isNotEmpty()) {
                getString(R.string.NoResult)
            } else {
                getString(R.string.ClipsBlacklistPickerAllAdded)
            }
            items.add(UItem.asButton(ID_EMPTY, emptyLabel).setEnabled(false))
        }
        items.add(UItem.asShadow(getString(R.string.ClipsBlacklistInfo)))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        val chatId = item.dialogId
        if (chatId <= 0L) return
        val prefs = ClipsPreferences.getInstance(currentAccount)
        if (prefs.isBlacklisted(chatId)) return

        prefs.addToBlacklist(chatId)
        listView?.adapter?.update(true)

        val chat = messagesController.getChat(chatId)
        val name = chat?.title?.takeIf { !TextUtils.isEmpty(it) }
            ?: LocaleController.formatString(R.string.ClipsBlacklistChannelFallback, chatId)
        BulletinFactory.of(this).createSimpleBulletin(
            R.raw.news_thumb_up,
            AndroidUtilities.replaceTags(LocaleController.formatString(R.string.ClipsBlacklistAdded, name)),
        ).show()
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean = false

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (account != currentAccount || id != NotificationCenter.dialogsNeedReload) return
        // Only populate once if dialogs were not yet loaded on open; never reshuffle an already visible list
        if (waitingForDialogs || channelIds.isEmpty()) {
            waitingForDialogs = false
            loadChannelsInitial()
            listView?.adapter?.update(true)
        }
    }

    override fun onFragmentDestroy() {
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.dialogsNeedReload)
        super.onFragmentDestroy()
    }

    class PickerChannelRow : UItem.UItemFactory<ManageChatUserCell>() {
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
            val chatId = item.dialogId
            val account = if (item.intValue >= 0) item.intValue else UserConfig.selectedAccount
            val mc = MessagesController.getInstance(account)
            val chat = mc.getChat(chatId)
            val dialog = mc.dialogs_dict.get(-chatId)
            var status: CharSequence = if (chat != null && chat.participants_count > 0) {
                LocaleController.formatPluralStringComma("Subscribers", chat.participants_count)
            } else {
                val username = ChatObject.getPublicUsername(chat)
                if (!TextUtils.isEmpty(username)) "@$username" else getString(R.string.ChannelPublic)
            }
            if (dialog != null && dialog.folder_id == 1) {
                status = "$status · ${getString(R.string.ClipsBlacklistArchivedTag)}"
            }
            val title = chat?.title?.takeIf { !TextUtils.isEmpty(it) }
                ?: LocaleController.formatString(R.string.ClipsBlacklistChannelFallback, chatId)
            cell.setData(chat, title, status, divider)
        }

        override fun isClickable(): Boolean = true
        override fun equals(a: UItem, b: UItem): Boolean = a.dialogId == b.dialogId
        override fun contentsEquals(a: UItem, b: UItem): Boolean = a.dialogId == b.dialogId

        companion object {
            init {
                setup(PickerChannelRow())
            }

            fun of(chatId: Long, currentAccount: Int): UItem =
                UItem.ofFactory(PickerChannelRow::class.java).apply {
                    dialogId = chatId
                    intValue = currentAccount
                }
        }
    }

    companion object {
        private const val ID_EMPTY = -1
    }
}
