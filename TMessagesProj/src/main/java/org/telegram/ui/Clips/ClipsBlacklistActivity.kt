package org.telegram.ui.Clips

import android.content.Context
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ChatObject
import org.telegram.messenger.LocaleController
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.MessagesController
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.messenger.Utilities
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.ManageChatUserCell
import org.telegram.ui.ChatActivity
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.ItemOptions
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.Components.UniversalFragment
import org.telegram.ui.Components.UniversalRecyclerView
import java.util.Locale

class ClipsBlacklistActivity : UniversalFragment() {

    private val blacklisted = ArrayList<Long>()
    private var query = ""
    private var searchItem: ActionBarMenuItem? = null
    private var searching = false

    override fun useSimpleActionBar(): Boolean = true

    override fun onFragmentCreate(): Boolean {
        reloadBlacklist()
        return super.onFragmentCreate()
    }

    private fun reloadBlacklist() {
        blacklisted.clear()
        val ids = ClipsPreferences.getInstance(currentAccount).getBlacklistedChannels()
        val mc = messagesController
        for (chatId in ids) {
            if (chatId <= 0L) continue
            if (mc.getChat(chatId) == null) {
                messagesStorage.getChatSync(chatId)?.let { mc.putChat(it, true) }
            }
            blacklisted.add(chatId)
        }
        blacklisted.sortWith { a, b ->
            val ta = mc.getChat(a)?.title ?: a.toString()
            val tb = mc.getChat(b)?.title ?: b.toString()
            ta.compareTo(tb, ignoreCase = true)
        }
    }

    override fun createView(context: Context): View {
        setHasOwnBackground(true)
        fragmentView = super.createView(context)
        listView.setSections()
        listView.setSectionsDrawBackground(true)

        val menu = simpleActionBar.createMenu()
        searchItem = menu.addItem(0, R.drawable.outline_header_search)
            .setIsSearchField(true)
            .setActionBarMenuItemSearchListener(object : ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                override fun onSearchExpand() {
                    searching = true
                    listView?.adapter?.update(true)
                }

                override fun onSearchCollapse() {
                    searching = false
                    query = ""
                    listView?.adapter?.update(true)
                    updateSearchVisibility()
                }

                override fun onTextChanged(editText: EditText) {
                    query = editText.text.toString().trim().lowercase(Locale.ROOT)
                    listView?.adapter?.update(true)
                }
            }).apply {
                setSearchFieldHint(getString(R.string.Search))
            }
        updateSearchVisibility()
        return fragmentView
    }

    private fun updateSearchVisibility() {
        val item = searchItem ?: return
        if (searching) return
        item.visibility = if (blacklisted.isNotEmpty()) View.VISIBLE else View.GONE
    }

    override fun getListViewForSimpleGlass(): RecyclerListView = listView
    override fun isSupportEdgeToEdge(): Boolean = true
    override fun getTitle(): CharSequence = getString(R.string.ClipsBlacklistTitle)

    private fun matchesQuery(chatId: Long): Boolean {
        if (query.isEmpty()) return true
        val chat = messagesController.getChat(chatId) ?: return chatId.toString().contains(query)
        if (chat.title?.lowercase(Locale.ROOT)?.contains(query) == true) return true
        val username = ChatObject.getPublicUsername(chat)
        return username?.lowercase(Locale.ROOT)?.contains(query) == true
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        if (!searching) {
            items.add(UItem.asButton(ID_ADD_CHANNEL, R.drawable.msg_add, getString(R.string.ClipsBlacklistAdd)).accent())
        }
        var shown = 0
        for (chatId in blacklisted) {
            if (!matchesQuery(chatId)) continue
            items.add(BlacklistChannelRow.of(chatId, currentAccount, Utilities.Callback2 { cid, anchor -> showRowMenu(cid, anchor) }))
            shown++
        }
        if (shown == 0) {
            val emptyText = if (query.isEmpty()) getString(R.string.ClipsBlacklistEmpty) else getString(R.string.NoResult)
            items.add(UItem.asButton(ID_EMPTY, emptyText).setEnabled(false))
        }
        if (!searching && blacklisted.size >= 2) {
            items.add(UItem.asShadow(null))
            items.add(UItem.asButton(ID_CLEAR_ALL, R.drawable.msg_delete, getString(R.string.ClipsBlacklistClearAll)).red())
        }
        items.add(UItem.asShadow(getString(R.string.ClipsBlacklistInfo)))
    }

    private fun showRowMenu(chatId: Long, anchor: View) {
        ItemOptions.makeOptions(this, anchor)
            .setScrimViewBackground(Theme.createRoundRectDrawable(dp(16), getThemedColor(Theme.key_windowBackgroundWhite)))
            .setDimAlpha(0x33)
            .setGravity(Gravity.RIGHT)
            .add(R.drawable.msg_delete, getString(R.string.ClipsBlacklistRemove), true) { removeChannel(chatId) }
            .add(R.drawable.msg_viewintopic, getString(R.string.OpenChannel2)) { openChannel(chatId) }
            .show()
    }

    private fun removeChannel(chatId: Long) {
        ClipsPreferences.getInstance(currentAccount).removeFromBlacklist(chatId)
        blacklisted.remove(chatId)
        updateSearchVisibility()
        listView?.adapter?.update(true)
        val chat = messagesController.getChat(chatId)
        val name = chat?.title?.takeIf { !TextUtils.isEmpty(it) }
            ?: LocaleController.formatString(R.string.ClipsBlacklistChannelFallback, chatId)
        BulletinFactory.of(this).createSimpleBulletin(
            R.raw.news_thumb_up,
            AndroidUtilities.replaceTags(LocaleController.formatString(R.string.ClipsBlacklistRemoved, name)),
        ).show()
    }

    private fun openChannel(chatId: Long) {
        val args = Bundle().apply { putLong("chat_id", chatId) }
        if (messagesController.checkCanOpenChat(args, this)) {
            presentFragment(ChatActivity(args))
        }
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when {
            item.id == ID_ADD_CHANNEL -> presentFragment(ClipsBlacklistPickerActivity())
            item.id == ID_CLEAR_ALL -> {
                val dialog = AlertDialog.Builder(parentActivity, resourceProvider)
                    .setTitle(getString(R.string.ClipsBlacklistClearAll))
                    .setMessage(getString(R.string.ClipsBlacklistClearConfirm))
                    .setPositiveButton(getString(R.string.ClipsBlacklistClearAll)) { _, _ ->
                        ClipsPreferences.getInstance(currentAccount).clearBlacklist()
                        blacklisted.clear()
                        updateSearchVisibility()
                        listView?.adapter?.update(true)
                    }
                    .setNegativeButton(getString(R.string.Cancel), null)
                    .create()
                showDialog(dialog)
                (dialog.getButton(AlertDialog.BUTTON_POSITIVE) as? TextView)
                    ?.setTextColor(getThemedColor(Theme.key_text_RedBold))
            }
            item.dialogId > 0L -> showRowMenu(item.dialogId, view)
        }
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean = false

    override fun onResume() {
        super.onResume()
        reloadBlacklist()
        updateSearchVisibility()
        listView?.adapter?.update(true)
    }

    class BlacklistChannelRow : UItem.UItemFactory<ManageChatUserCell>() {
        override fun createView(
            context: Context,
            listView: RecyclerListView,
            currentAccount: Int,
            classGuid: Int,
            resourcesProvider: Theme.ResourcesProvider?,
        ): ManageChatUserCell {
            val cell = ManageChatUserCell(context, 6, 2, true, resourcesProvider)
            val optionsDesc = getString(R.string.AccDescrUserOptions)
            for (i in 0 until cell.childCount) {
                val child = cell.getChildAt(i)
                if (child is ImageView && optionsDesc.contentEquals(child.contentDescription.toString())) {
                    val lp = child.layoutParams as FrameLayout.LayoutParams
                    lp.width = dp(50)
                    child.layoutParams = lp
                    child.translationX = if (LocaleController.isRTL) dp(2.7f).toFloat() else -dp(2.7f).toFloat()
                    child.background = Theme.createSelectorDrawable(
                        Theme.getColor(Theme.key_listSelector, resourcesProvider),
                        Theme.RIPPLE_MASK_CIRCLE_20DP,
                    )
                }
            }
            return cell
        }

        @Suppress("UNCHECKED_CAST")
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
            val menu = item.`object` as? Utilities.Callback2<Long, View>
            cell.setDelegate { c, click ->
                if (click) menu?.run(chatId, c)
                true
            }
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
                setup(BlacklistChannelRow())
            }

            fun of(chatId: Long, account: Int, menu: Utilities.Callback2<Long, View>): UItem =
                UItem.ofFactory(BlacklistChannelRow::class.java).apply {
                    dialogId = chatId
                    intValue = account
                    `object` = menu
                }
        }
    }

    companion object {
        private const val ID_ADD_CHANNEL = -10
        private const val ID_CLEAR_ALL = -11
        private const val ID_EMPTY = -12
    }
}
