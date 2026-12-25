package org.telegram.ui.Clips

import android.content.Context
import android.view.View
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.TextCheckCell
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.Components.UniversalFragment
import org.telegram.ui.Components.UniversalRecyclerView
import org.telegram.ui.IBagram.IBagramNavBarPreferences
import org.telegram.ui.IBagram.IBagramNavBarSettingsActivity
import org.telegram.ui.IBagram.IBagramUpdaterController

class IBagramSettingsActivity : UniversalFragment(), NotificationCenter.NotificationCenterDelegate {

    override fun useSimpleActionBar(): Boolean = true

    override fun onFragmentCreate(): Boolean {
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.appUpdateAvailable)
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.appUpdateLoading)
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.appUpdateAvailable)
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.appUpdateLoading)
        super.onFragmentDestroy()
    }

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
        items.add(UItem.asButton(ID_RESET_CLIPS_RECS, getString(R.string.ClipsResetRecommendations)))
        items.add(UItem.asShadow(null))

        val activeNavCount = IBagramNavBarPreferences.getActiveTabs(currentAccount).size
        val navBadge = "$activeNavCount / ${IBagramNavBarPreferences.MAX_TABS}"
        items.add(UItem.asHeader(getString(R.string.IBagramInterfaceSection)))
        items.add(UItem.asButton(ID_NAV_BAR, getString(R.string.IBagramNavBarTitle), navBadge))
        items.add(UItem.asShadow(null))

        val historyBadge = if (org.telegram.ui.IBagram.IBagramHistoryPreferences.isAnyFeatureEnabled()) {
            getString(R.string.IBagramHistoryEnabledBadge)
        } else {
            getString(R.string.IBagramHistoryDisabledBadge)
        }
        items.add(UItem.asHeader(getString(R.string.IBagramHistorySection)))
        items.add(UItem.asButton(ID_MESSAGE_HISTORY, getString(R.string.IBagramHistoryTitle), historyBadge))
        items.add(UItem.asShadow(null))

        val updater = IBagramUpdaterController.getInstance()
        val pendingUpdate = updater.getUpdate()
        val updateBadge = when {
            updater.isChecking -> getString(R.string.IBagramUpdateChecking)
            updater.isDownloading -> LocaleController.formatString(
                R.string.AppUpdateDownloading,
                (updater.downloadingProgressValue * 100f).toInt(),
            )
            updater.getDownloadedFile() != null -> getString(R.string.IBagramUpdateReadyBadge)
            pendingUpdate != null -> LocaleController.formatString(
                R.string.IBagramUpdateAvailableBadge,
                pendingUpdate.version,
            )
            else -> "v${updater.currentInstalledVersion}"
        }

        items.add(UItem.asHeader(getString(R.string.IBagramUpdateSection)))
        items.add(
            CheckWithDescriptionRow.of(
                id = ID_AUTO_CHECK_UPDATES,
                title = getString(R.string.IBagramUpdateAutoCheck),
                description = getString(R.string.IBagramUpdateAutoCheckInfo),
                checked = updater.isAutoCheckEnabled,
            )
        )
        items.add(UItem.asButton(ID_CHECK_UPDATES, getString(R.string.IBagramUpdateCheckNow), updateBadge))
        items.add(UItem.asShadow(getString(R.string.IBagramSettingsFooter)))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        val prefs = ClipsPreferences.getInstance(currentAccount)
        val updater = IBagramUpdaterController.getInstance()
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
            ID_RESET_CLIPS_RECS -> {
                val activity = parentActivity ?: return
                val dialog = AlertDialog.Builder(activity, resourceProvider)
                    .setTitle(getString(R.string.ClipsResetRecommendationsTitle))
                    .setMessage(getString(R.string.ClipsResetRecommendationsConfirm))
                    .setPositiveButton(getString(R.string.Reset)) { _, _ ->
                        prefs.resetForYouHistory()
                        BulletinFactory.of(this)
                            .createSimpleBulletin(R.raw.news_thumb_up, getString(R.string.ClipsResetRecommendationsDone))
                            .show()
                    }
                    .setNegativeButton(getString(R.string.Cancel), null)
                    .create()
                showDialog(dialog)
                dialog.redPositive()
            }
            ID_NAV_BAR -> presentFragment(IBagramNavBarSettingsActivity())
            ID_MESSAGE_HISTORY -> presentFragment(org.telegram.ui.IBagram.IBagramHistorySettingsActivity())
            ID_AUTO_CHECK_UPDATES -> {
                updater.isAutoCheckEnabled = !updater.isAutoCheckEnabled
                listView.adapter.update(true)
            }
            ID_CHECK_UPDATES -> {
                val pending = updater.getUpdate()
                if (pending != null && !updater.isDownloading) {
                    parentActivity?.let { activity ->
                        ApplicationLoader.applicationLoaderInstance.showCustomUpdateAppPopup(activity, pending, currentAccount)
                    }
                    return
                }
                if (updater.isChecking || updater.isDownloading) return
                updater.checkForUpdateWithResult(force = true) { result ->
                    if (isFinishing) return@checkForUpdateWithResult
                    listView?.adapter?.update(true)
                    when (result) {
                        IBagramUpdaterController.CheckResult.UPDATE_AVAILABLE -> {
                            val found = updater.getUpdate()
                            val activity = parentActivity
                            if (found != null && activity != null) {
                                ApplicationLoader.applicationLoaderInstance.showCustomUpdateAppPopup(activity, found, currentAccount)
                            }
                        }
                        IBagramUpdaterController.CheckResult.UP_TO_DATE -> {
                            BulletinFactory.of(this)
                                .createSimpleBulletin(R.raw.chats_infotip, getString(R.string.YourVersionIsLatest))
                                .show()
                        }
                        IBagramUpdaterController.CheckResult.FAILED -> {
                            BulletinFactory.of(this)
                                .createErrorBulletin(getString(R.string.IBagramUpdateCheckFailed))
                                .show()
                        }
                    }
                }
                listView?.adapter?.update(true)
            }
        }
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean = false

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (id == NotificationCenter.appUpdateAvailable || id == NotificationCenter.appUpdateLoading) {
            listView?.adapter?.update(true)
        }
    }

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
        private const val ID_AUTO_CHECK_UPDATES = 5
        private const val ID_CHECK_UPDATES = 6
        private const val ID_NAV_BAR = 7
        private const val ID_RESET_CLIPS_RECS = 8
        private const val ID_MESSAGE_HISTORY = 9
    }
}
