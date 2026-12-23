package org.telegram.ui.Clips

import android.content.Context
import android.view.View
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.TextCheckCell
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.Components.UniversalFragment
import org.telegram.ui.Components.UniversalRecyclerView

class IBagramSettingsActivity : UniversalFragment() {

    override fun useSimpleActionBar(): Boolean = true

    override fun createView(context: Context): View {
        setHasOwnBackground(true)
        fragmentView = super.createView(context)
        listView.setSections()
        listView.setSectionsDrawBackground(true)
        return fragmentView
    }

    override fun getListViewForSimpleGlass(): RecyclerListView = listView

    override fun isSupportEdgeToEdge(): Boolean = true

    override fun getTitle(): CharSequence = getString(R.string.IBagramSettings)

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val prefs = ClipsPreferences.getInstance(currentAccount)
        val blacklisted = prefs.getBlacklistCount()
        val blacklistBadge = if (blacklisted > 0) blacklisted.toString() else getString(R.string.ClipsBlacklistNone)

        items.add(UItem.asHeader(getString(R.string.MainTabsClips)))
        items.add(
            CheckWithDescriptionRow.of(
                id = ID_EXCLUDE_ARCHIVED,
                title = getString(R.string.ClipsExcludeArchived),
                description = getString(R.string.ClipsExcludeArchivedInfo),
                checked = prefs.isExcludeArchivedEnabled,
            )
        )
        items.add(
            CheckWithDescriptionRow.of(
                id = ID_SHOW_SENSITIVE,
                title = getString(R.string.ClipsShowSensitive),
                description = getString(R.string.ClipsShowSensitiveInfo),
                checked = prefs.isShowSensitiveEnabled,
            )
        )
        items.add(
            CheckWithDescriptionRow.of(
                id = ID_AUTO_SCROLL,
                title = getString(R.string.ClipsAutoScroll),
                description = getString(R.string.ClipsAutoScrollInfo),
                checked = prefs.isAutoScrollEnabled,
            )
        )
        items.add(UItem.asButton(ID_BLACKLIST, getString(R.string.ClipsBlacklistTitle), blacklistBadge))
        items.add(UItem.asShadow(getString(R.string.IBagramSettingsFooter)))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        val prefs = ClipsPreferences.getInstance(currentAccount)
        when (item.id) {
            ID_EXCLUDE_ARCHIVED -> {
                prefs.isExcludeArchivedEnabled = !prefs.isExcludeArchivedEnabled
                listView.adapter.update(true)
            }
            ID_SHOW_SENSITIVE -> {
                prefs.isShowSensitiveEnabled = !prefs.isShowSensitiveEnabled
                listView.adapter.update(true)
            }
            ID_AUTO_SCROLL -> {
                prefs.isAutoScrollEnabled = !prefs.isAutoScrollEnabled
                listView.adapter.update(true)
            }
            ID_BLACKLIST -> presentFragment(ClipsBlacklistActivity())
        }
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean = false

    override fun onResume() {
        super.onResume()
        listView?.adapter?.update(true)
    }

    class CheckWithDescriptionRow : UItem.UItemFactory<TextCheckCell>() {
        override fun createView(
            context: Context,
            listView: RecyclerListView,
            currentAccount: Int,
            classGuid: Int,
            resourcesProvider: Theme.ResourcesProvider?,
        ): TextCheckCell = TextCheckCell(context, resourcesProvider)

        override fun bindView(
            view: View,
            item: UItem,
            divider: Boolean,
            adapter: UniversalAdapter,
            listView: UniversalRecyclerView,
        ) {
            val cell = view as TextCheckCell
            val sameRow = cell.itemId == item.id
            val previousChecked = cell.isChecked
            cell.setTextAndValueAndCheck(
                item.text?.toString().orEmpty(),
                item.subtext?.toString().orEmpty(),
                if (sameRow) previousChecked else item.checked,
                true,
                divider,
            )
            if (sameRow && previousChecked != item.checked) {
                cell.setChecked(item.checked)
            }
            cell.itemId = item.id
        }

        override fun isClickable(): Boolean = true
        override fun equals(a: UItem, b: UItem): Boolean = a.id == b.id
        override fun contentsEquals(a: UItem, b: UItem): Boolean =
            a.id == b.id && a.checked == b.checked && a.text == b.text && a.subtext == b.subtext

        companion object {
            init {
                setup(CheckWithDescriptionRow())
            }

            fun of(id: Int, title: CharSequence, description: CharSequence, checked: Boolean): UItem =
                UItem.ofFactory(CheckWithDescriptionRow::class.java).apply {
                    this.id = id
                    this.text = title
                    this.subtext = description
                    this.checked = checked
                }
        }
    }

    companion object {
        private const val ID_EXCLUDE_ARCHIVED = 1
        private const val ID_SHOW_SENSITIVE = 2
        private const val ID_AUTO_SCROLL = 3
        private const val ID_BLACKLIST = 4
    }
}
