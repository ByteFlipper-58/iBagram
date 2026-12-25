package org.telegram.ui.IBagram

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ChatObject
import org.telegram.messenger.ContactsController
import org.telegram.messenger.DialogObject
import org.telegram.messenger.LocaleController
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.MessagesController
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.messenger.Utilities
import org.telegram.tgnet.TLObject
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.ManageChatUserCell
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.ItemOptions
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.Components.UniversalFragment
import org.telegram.ui.Components.UniversalRecyclerView
import java.util.Locale

/**
 * Per-chat exceptions manager for Anti-Delete & Edit History:
 * lets the user force-exclude specific chats (never record) or force-include specific chats
 * (always record even when their dialog category such as channels is disabled).
 */
class IBagramHistoryExceptionsActivity : UniversalFragment() {

    private data class ExceptionItem(
        val dialogId: Long,
        val mode: Int,
    )

    private val entries = ArrayList<ExceptionItem>()
    private var query = ""
    private var searchItem: ActionBarMenuItem? = null
    private var searching = false

    override fun useSimpleActionBar(): Boolean = true

    override fun onFragmentCreate(): Boolean {
        reloadEntries()
        return super.onFragmentCreate()
    }

    private fun reloadEntries() {
        entries.clear()
        val map = IBagramHistoryPreferences.getAllChatExceptions(currentAccount)
        val mc = messagesController
        for ((did, mode) in map) {
            if (did == 0L) continue
            if (DialogObject.isChatDialog(did) && mc.getChat(-did) == null) {
                messagesStorage.getChatSync(-did)?.let { mc.putChat(it, true) }
            } else if (DialogObject.isUserDialog(did) && mc.getUser(did) == null) {
                messagesStorage.getUserSync(did)?.let { mc.putUser(it, true) }
            }
            entries.add(ExceptionItem(did, mode))
        }
        entries.sortWith(
            compareBy<ExceptionItem>(
                { it.mode }, // Excluded first, then Included
                { resolveTitle(it.dialogId).lowercase(Locale.ROOT) },
                { it.dialogId },
            )
        )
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
        item.visibility = if (entries.isNotEmpty()) View.VISIBLE else View.GONE
    }

    override fun getListViewForSimpleGlass(): RecyclerListView = listView

    @Suppress("OVERRIDE_DEPRECATION")
    override fun isSupportEdgeToEdge(): Boolean = true

    override fun getTitle(): CharSequence = getString(R.string.IBagramHistoryExceptionsTitle)

    private fun resolveTitle(dialogId: Long): String {
        val mc = messagesController
        return when {
            DialogObject.isUserDialog(dialogId) -> {
                val u = mc.getUser(dialogId)
                if (u != null) ContactsController.formatName(u.first_name, u.last_name).trim().ifEmpty { "ID $dialogId" }
                else "ID $dialogId"
            }
            DialogObject.isChatDialog(dialogId) -> {
                mc.getChat(-dialogId)?.title?.takeIf { !TextUtils.isEmpty(it) } ?: "Chat ${-dialogId}"
            }
            else -> "Dialog $dialogId"
        }
    }

    private fun matchesQuery(dialogId: Long): Boolean {
        if (query.isEmpty()) return true
        if (resolveTitle(dialogId).lowercase(Locale.ROOT).contains(query)) return true
        val mc = messagesController
        if (DialogObject.isChatDialog(dialogId)) {
            val username = ChatObject.getPublicUsername(mc.getChat(-dialogId))
            if (username?.lowercase(Locale.ROOT)?.contains(query) == true) return true
        } else if (DialogObject.isUserDialog(dialogId)) {
            val u = mc.getUser(dialogId)
            if (u?.username?.lowercase(Locale.ROOT)?.contains(query) == true) return true
        }
        return false
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        if (!searching) {
            items.add(UItem.asButton(ID_ADD_EXCLUDE, R.drawable.msg_add, getString(R.string.IBagramHistoryExceptionsAddExclude)).accent())
            items.add(UItem.asButton(ID_ADD_INCLUDE, R.drawable.msg_add, getString(R.string.IBagramHistoryExceptionsAddInclude)).accent())
            items.add(UItem.asShadow(null))
        }

        val excluded = entries.filter { it.mode == IBagramHistoryPreferences.EXCEPTION_EXCLUDE && matchesQuery(it.dialogId) }
        val included = entries.filter { it.mode == IBagramHistoryPreferences.EXCEPTION_INCLUDE && matchesQuery(it.dialogId) }

        if (excluded.isNotEmpty()) {
            items.add(UItem.asHeader(getString(R.string.IBagramHistoryExceptionsExcludedHeader)))
            for (e in excluded) {
                items.add(
                    ExceptionChatRow.of(
                        dialogId = e.dialogId,
                        account = currentAccount,
                        mode = e.mode,
                        menu = Utilities.Callback2 { did, anchor -> showRowMenu(did, e.mode, anchor) },
                    )
                )
            }
        }

        if (included.isNotEmpty()) {
            if (excluded.isNotEmpty()) {
                items.add(UItem.asShadow(null))
            }
            items.add(UItem.asHeader(getString(R.string.IBagramHistoryExceptionsIncludedHeader)))
            for (e in included) {
                items.add(
                    ExceptionChatRow.of(
                        dialogId = e.dialogId,
                        account = currentAccount,
                        mode = e.mode,
                        menu = Utilities.Callback2 { did, anchor -> showRowMenu(did, e.mode, anchor) },
                    )
                )
            }
        }

        if (excluded.isEmpty() && included.isEmpty()) {
            val emptyText = if (query.isEmpty()) getString(R.string.IBagramHistoryExceptionsEmpty) else getString(R.string.NoResult)
            items.add(UItem.asButton(ID_EMPTY, emptyText).setEnabled(false))
        }

        if (!searching && entries.size >= 2) {
            items.add(UItem.asShadow(null))
            items.add(UItem.asButton(ID_CLEAR_ALL, R.drawable.msg_delete, getString(R.string.IBagramHistoryExceptionsClearAll)).red())
        }
        items.add(UItem.asShadow(getString(R.string.IBagramHistoryExceptionsInfo)))
    }

    private fun showRowMenu(dialogId: Long, currentMode: Int, anchor: View) {
        val switchLabel = if (currentMode == IBagramHistoryPreferences.EXCEPTION_EXCLUDE) {
            getString(R.string.IBagramHistoryExceptionsSwitchToInclude)
        } else {
            getString(R.string.IBagramHistoryExceptionsSwitchToExclude)
        }
        val nextMode = if (currentMode == IBagramHistoryPreferences.EXCEPTION_EXCLUDE) {
            IBagramHistoryPreferences.EXCEPTION_INCLUDE
        } else {
            IBagramHistoryPreferences.EXCEPTION_EXCLUDE
        }
        ItemOptions.makeOptions(this, anchor)
            .setScrimViewBackground(Theme.createRoundRectDrawable(dp(16), getThemedColor(Theme.key_windowBackgroundWhite)))
            .setDimAlpha(0x33)
            .setGravity(Gravity.RIGHT)
            .add(R.drawable.msg_edit, switchLabel) {
                IBagramHistoryPreferences.setChatException(currentAccount, dialogId, nextMode)
                reloadEntries()
                updateSearchVisibility()
                listView?.adapter?.update(true)
            }
            .add(R.drawable.msg_delete, getString(R.string.IBagramHistoryExceptionsRemove), true) {
                IBagramHistoryPreferences.setChatException(currentAccount, dialogId, IBagramHistoryPreferences.EXCEPTION_NONE)
                reloadEntries()
                updateSearchVisibility()
                listView?.adapter?.update(true)
                BulletinFactory.of(this)
                    .createSimpleBulletin(R.raw.ic_delete, getString(R.string.IBagramHistoryExceptionsRemoved))
                    .show()
            }
            .show()
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            ID_ADD_EXCLUDE -> presentFragment(IBagramHistoryExceptionsPickerActivity(IBagramHistoryPreferences.EXCEPTION_EXCLUDE))
            ID_ADD_INCLUDE -> presentFragment(IBagramHistoryExceptionsPickerActivity(IBagramHistoryPreferences.EXCEPTION_INCLUDE))
            ID_CLEAR_ALL -> {
                val activity = parentActivity ?: return
                val dialog = AlertDialog.Builder(activity, resourceProvider)
                    .setTitle(getString(R.string.IBagramHistoryExceptionsClearAll))
                    .setMessage(getString(R.string.IBagramHistoryExceptionsClearConfirm))
                    .setPositiveButton(getString(R.string.Clear)) { _, _ ->
                        IBagramHistoryPreferences.clearChatExceptions(currentAccount)
                        reloadEntries()
                        updateSearchVisibility()
                        listView?.adapter?.update(true)
                    }
                    .setNegativeButton(getString(R.string.Cancel), null)
                    .create()
                showDialog(dialog)
                (dialog.getButton(AlertDialog.BUTTON_POSITIVE) as? TextView)
                    ?.setTextColor(getThemedColor(Theme.key_text_RedBold))
            }
            else -> {
                val did = item.dialogId
                if (did != 0L) {
                    val mode = IBagramHistoryPreferences.getChatException(currentAccount, did)
                    showRowMenu(did, mode, view)
                }
            }
        }
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean = false

    override fun onResume() {
        super.onResume()
        reloadEntries()
        updateSearchVisibility()
        listView?.adapter?.update(true)
    }

    class ExceptionChatRow : UItem.UItemFactory<ManageChatUserCell>() {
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
            val did = item.dialogId
            val account = if (item.intValue >= 0) item.intValue else UserConfig.selectedAccount
            val mode = item.id
            val menu = item.`object` as? Utilities.Callback2<Long, View>
            cell.setDelegate { c, click ->
                if (click) menu?.run(did, c)
                true
            }
            val mc = MessagesController.getInstance(account)
            val peerObj: TLObject?
            val title: String
            if (DialogObject.isUserDialog(did)) {
                val u = mc.getUser(did)
                peerObj = u
                title = if (u != null) ContactsController.formatName(u.first_name, u.last_name).trim().ifEmpty { "ID $did" } else "ID $did"
            } else {
                val c = mc.getChat(-did)
                peerObj = c
                title = c?.title?.takeIf { !TextUtils.isEmpty(it) } ?: "Chat ${-did}"
            }
            val status = if (mode == IBagramHistoryPreferences.EXCEPTION_EXCLUDE) {
                getString(R.string.IBagramHistoryExceptionModeExcluded)
            } else {
                getString(R.string.IBagramHistoryExceptionModeIncluded)
            }
            cell.setData(peerObj, title, status, divider)
        }

        override fun isClickable(): Boolean = true
        override fun equals(a: UItem, b: UItem): Boolean = a.dialogId == b.dialogId && a.id == b.id
        override fun contentsEquals(a: UItem, b: UItem): Boolean = a.dialogId == b.dialogId && a.id == b.id

        companion object {
            init {
                setup(ExceptionChatRow())
            }

            fun of(
                dialogId: Long,
                account: Int,
                mode: Int,
                menu: Utilities.Callback2<Long, View>,
            ): UItem = UItem.ofFactory(ExceptionChatRow::class.java).apply {
                this.dialogId = dialogId
                this.intValue = account
                this.id = mode
                this.`object` = menu
            }
        }
    }

    companion object {
        private const val ID_ADD_EXCLUDE = -10
        private const val ID_ADD_INCLUDE = -11
        private const val ID_CLEAR_ALL = -12
        private const val ID_EMPTY = -13
    }
}
