package org.telegram.ui.IBagram

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.CheckBoxCell
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.Components.UniversalFragment

/**
 * Clean, self-explanatory Telegram-native settings screen for iBagram Message History:
 * every toggle and action includes a full multiline subtitle explaining what it does, paired with
 * compact right-aligned state values and grouped dialogs for scopes/media, marks, retention, and backup.
 */
class IBagramHistorySettingsActivity : UniversalFragment() {

    private var stats: IBagramHistoryController.HistoryStats? = null

    override fun useSimpleActionBar(): Boolean = true

    override fun createView(context: Context): View {
        setHasOwnBackground(true)
        fragmentView = super.createView(context)
        listView.setSections()
        listView.setSectionsDrawBackground(true)
        reloadStats()
        return fragmentView
    }

    override fun onResume() {
        super.onResume()
        reloadStats()
        listView?.adapter?.update(true)
    }

    override fun getListViewForSimpleGlass(): RecyclerListView = listView

    @Suppress("OVERRIDE_DEPRECATION")
    override fun isSupportEdgeToEdge(): Boolean = true

    override fun getTitle(): CharSequence = getString(R.string.IBagramHistoryTitle)

    private fun reloadStats() {
        IBagramHistoryController.getInstance(currentAccount).loadStats { loaded ->
            if (!isFinishing) {
                stats = loaded
                listView?.adapter?.update(true)
            }
        }
    }

    private fun notifyVisualBadgesChanged() {
        val nc = NotificationCenter.getInstance(currentAccount)
        nc.postNotificationName(NotificationCenter.ibagramHistoryUpdated, 0L, 0)
        nc.postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_MESSAGE_TEXT)
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val dialogsCount = IBagramHistoryController.getInstance(currentAccount).getDialogsWithHistoryCount()
        val dialogsBadge = if (dialogsCount > 0) dialogsCount.toString() else ""
        val excCount = IBagramHistoryPreferences.getChatExceptionsCount(currentAccount)
        val excBadge = if (excCount > 0) excCount.toString() else getString(R.string.IBagramHistoryExceptionsNone)

        // Quick access
        items.add(
            DescribedButtonRow.of(
                id = ID_OPEN_GLOBAL,
                iconRes = R.drawable.msg_recent,
                title = getString(R.string.IBagramOpenGlobalHistory),
                subtitle = getString(R.string.IBagramOpenGlobalHistoryInfo),
                value = dialogsBadge,
            )
        )
        items.add(
            DescribedButtonRow.of(
                id = ID_AUTO_FORWARD,
                iconRes = R.drawable.msg_forward,
                title = getString(R.string.IBagramAutoForwardTitle),
                subtitle = getString(R.string.IBagramAutoForwardRowInfo),
                value = formatAutoForwardValue(),
            )
        )
        items.add(
            DescribedButtonRow.of(
                id = ID_EXCEPTIONS,
                iconRes = R.drawable.msg_info,
                title = getString(R.string.IBagramHistoryExceptionsTitle),
                subtitle = getString(R.string.IBagramHistoryExceptionsRowInfo),
                value = excBadge,
            )
        )
        items.add(UItem.asShadow(null))

        // Section 1: What to save
        items.add(UItem.asHeader(getString(R.string.IBagramHistoryCaptureSection)))
        items.add(
            DescribedCheckRow.of(
                id = ID_KEEP_DELETED,
                title = getString(R.string.IBagramKeepDeleted),
                subtitle = getString(R.string.IBagramKeepDeletedInfo),
                checked = IBagramHistoryPreferences.isKeepDeletedEnabled,
            )
        )
        items.add(
            DescribedCheckRow.of(
                id = ID_KEEP_EDITS,
                title = getString(R.string.IBagramKeepEdits),
                subtitle = getString(R.string.IBagramKeepEditsInfo),
                checked = IBagramHistoryPreferences.isKeepEditsEnabled,
            )
        )
        items.add(
            DescribedCheckRow.of(
                id = ID_KEEP_VIEW_ONCE,
                title = getString(R.string.IBagramKeepViewOnce),
                subtitle = getString(R.string.IBagramKeepViewOnceInfo),
                checked = IBagramHistoryPreferences.isKeepViewOnceEnabled,
            )
        )
        items.add(
            DescribedCheckRow.of(
                id = ID_KEEP_AUTO_DELETE,
                title = getString(R.string.IBagramKeepAutoDeleteTimer),
                subtitle = getString(R.string.IBagramKeepAutoDeleteTimerInfo),
                checked = IBagramHistoryPreferences.isKeepAutoDeleteTimerEnabled,
            )
        )
        items.add(
            DescribedCheckRow.of(
                id = ID_IGNORE_OWN,
                title = getString(R.string.IBagramIgnoreOwnMessages),
                subtitle = getString(R.string.IBagramIgnoreOwnMessagesInfo),
                checked = IBagramHistoryPreferences.isIgnoreOwnMessagesEnabled,
            )
        )
        items.add(
            DescribedButtonRow.of(
                id = ID_SCOPES_AND_MEDIA,
                iconRes = 0,
                title = getString(R.string.IBagramHistoryScopesAndMedia),
                subtitle = getString(R.string.IBagramHistoryScopesAndMediaInfo),
                value = formatScopesSummary(),
            )
        )
        items.add(
            DescribedCheckRow.of(
                id = ID_BACKGROUND_SYNC,
                title = getString(R.string.IBagramBackgroundSync),
                subtitle = getString(R.string.IBagramBackgroundSyncInfo),
                checked = IBagramHistoryPreferences.isBackgroundSyncEnabled,
            )
        )
        if (IBagramHistoryPreferences.isBackgroundSyncEnabled) {
            val exempt = IBagramBackgroundSyncService.isIgnoringBatteryOptimizations(parentActivity)
            val badge = getString(
                if (exempt) R.string.IBagramBackgroundSyncBatteryUnrestricted
                else R.string.IBagramBackgroundSyncBatteryRestricted
            )
            items.add(
                DescribedButtonRow.of(
                    id = ID_BATTERY_OPT,
                    iconRes = 0,
                    title = getString(R.string.IBagramBackgroundSyncBattery),
                    subtitle = getString(R.string.IBagramBackgroundSyncBatteryInfo),
                    value = badge,
                )
            )
        }
        items.add(UItem.asShadow(
            if (IBagramHistoryPreferences.isBackgroundSyncEnabled) {
                getString(R.string.IBagramBackgroundSyncFooter)
            } else {
                getString(R.string.IBagramHistoryCaptureFooter)
            }
        ))

        // Section 2: Appearance
        items.add(UItem.asHeader(getString(R.string.IBagramHistoryAppearanceSection)))
        items.add(
            DescribedButtonRow.of(
                id = ID_DELETED_MARK,
                iconRes = 0,
                title = getString(R.string.IBagramShowDeletedMark),
                subtitle = getString(R.string.IBagramShowDeletedMarkInfo),
                value = formatDeletedMarkValue(),
            )
        )
        if (IBagramHistoryPreferences.isShowDeletedMarkEnabled) {
            items.add(
                DescribedCheckRow.of(
                    id = ID_SHOW_DELETED_IN_DIALOGS,
                    title = getString(R.string.IBagramShowDeletedInDialogs),
                    subtitle = getString(R.string.IBagramShowDeletedInDialogsInfo),
                    checked = IBagramHistoryPreferences.isShowDeletedInDialogsEnabled,
                )
            )
        }
        items.add(
            DescribedCheckRow.of(
                id = ID_EDIT_COUNT_BADGE,
                title = getString(R.string.IBagramShowEditCountBadge),
                subtitle = getString(R.string.IBagramShowEditCountBadgeInfo),
                checked = IBagramHistoryPreferences.isShowEditCountBadgeEnabled,
            )
        )
        items.add(
            DescribedCheckRow.of(
                id = ID_GHOST_BUBBLE,
                title = getString(R.string.IBagramGhostBubble),
                subtitle = getString(R.string.IBagramGhostBubbleInfo),
                checked = IBagramHistoryPreferences.isGhostBubbleEnabled,
            )
        )
        items.add(UItem.asShadow(null))

        // Section 3: Privacy & Data
        items.add(UItem.asHeader(getString(R.string.IBagramHistoryDataSection)))
        items.add(
            DescribedCheckRow.of(
                id = ID_HISTORY_LOCK,
                title = getString(R.string.IBagramHistoryLock),
                subtitle = getString(R.string.IBagramHistoryLockInfo),
                checked = IBagramHistoryPreferences.isHistoryLockEnabled,
            )
        )
        items.add(
            DescribedCheckRow.of(
                id = ID_CLEAR_ON_LOGOUT,
                title = getString(R.string.IBagramClearOnLogout),
                subtitle = getString(R.string.IBagramClearOnLogoutInfo),
                checked = IBagramHistoryPreferences.isClearOnLogoutEnabled,
            )
        )
        items.add(
            DescribedButtonRow.of(
                id = ID_RETENTION,
                iconRes = 0,
                title = getString(R.string.IBagramHistoryRetention),
                subtitle = getString(R.string.IBagramHistoryRetentionInfo),
                value = formatRetentionLabel(IBagramHistoryPreferences.retentionDays),
            )
        )
        items.add(
            DescribedButtonRow.of(
                id = ID_EXPORT_AND_BACKUP,
                iconRes = R.drawable.msg_share,
                title = getString(R.string.IBagramHistoryExportAndBackup),
                subtitle = getString(R.string.IBagramHistoryExportAndBackupInfo),
                value = "",
            )
        )
        items.add(UItem.asButton(ID_CLEAR_ALL, R.drawable.msg_delete, getString(R.string.IBagramHistoryClearAll)).red())

        val footer = stats?.let { s ->
            if (s.mediaFilesCount > 0) {
                LocaleController.formatString(
                    R.string.IBagramHistoryStorageFooterWithMedia,
                    s.deletedCount,
                    s.editRevisionsCount,
                    AndroidUtilities.formatFileSize(s.dbSizeBytes),
                    s.mediaFilesCount,
                    AndroidUtilities.formatFileSize(s.mediaSizeBytes),
                )
            } else {
                LocaleController.formatString(
                    R.string.IBagramHistoryStorageFooter,
                    s.deletedCount,
                    s.editRevisionsCount,
                    AndroidUtilities.formatFileSize(s.dbSizeBytes),
                )
            }
        } ?: getString(R.string.IBagramHistoryStorageFooterLoading)
        items.add(UItem.asShadow(footer))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            ID_OPEN_GLOBAL -> presentFragment(IBagramGlobalHistoryActivity())
            ID_AUTO_FORWARD -> presentFragment(IBagramHistoryAutoForwardActivity())
            ID_EXCEPTIONS -> presentFragment(IBagramHistoryExceptionsActivity())
            ID_KEEP_DELETED -> {
                IBagramHistoryPreferences.isKeepDeletedEnabled = !IBagramHistoryPreferences.isKeepDeletedEnabled
                IBagramBackgroundSyncService.syncServiceState(parentActivity)
                listView.adapter.update(true)
            }
            ID_KEEP_EDITS -> {
                IBagramHistoryPreferences.isKeepEditsEnabled = !IBagramHistoryPreferences.isKeepEditsEnabled
                IBagramBackgroundSyncService.syncServiceState(parentActivity)
                listView.adapter.update(true)
            }
            ID_KEEP_VIEW_ONCE -> {
                IBagramHistoryPreferences.isKeepViewOnceEnabled = !IBagramHistoryPreferences.isKeepViewOnceEnabled
                IBagramBackgroundSyncService.syncServiceState(parentActivity)
                listView.adapter.update(true)
            }
            ID_KEEP_AUTO_DELETE -> {
                IBagramHistoryPreferences.isKeepAutoDeleteTimerEnabled = !IBagramHistoryPreferences.isKeepAutoDeleteTimerEnabled
                IBagramBackgroundSyncService.syncServiceState(parentActivity)
                listView.adapter.update(true)
            }
            ID_IGNORE_OWN -> {
                IBagramHistoryPreferences.isIgnoreOwnMessagesEnabled = !IBagramHistoryPreferences.isIgnoreOwnMessagesEnabled
                listView.adapter.update(true)
            }
            ID_SCOPES_AND_MEDIA -> showScopesAndMediaDialog()
            ID_BACKGROUND_SYNC -> {
                IBagramHistoryPreferences.isBackgroundSyncEnabled = !IBagramHistoryPreferences.isBackgroundSyncEnabled
                listView.adapter.update(true)
            }
            ID_BATTERY_OPT -> {
                IBagramBackgroundSyncService.openBatteryOptimizationSettings(parentActivity)
            }
            ID_DELETED_MARK -> showDeletedMarkPicker()
            ID_SHOW_DELETED_IN_DIALOGS -> {
                IBagramHistoryPreferences.isShowDeletedInDialogsEnabled = !IBagramHistoryPreferences.isShowDeletedInDialogsEnabled
                notifyVisualBadgesChanged()
                listView.adapter.update(true)
            }
            ID_EDIT_COUNT_BADGE -> {
                IBagramHistoryPreferences.isShowEditCountBadgeEnabled = !IBagramHistoryPreferences.isShowEditCountBadgeEnabled
                notifyVisualBadgesChanged()
                listView.adapter.update(true)
            }
            ID_GHOST_BUBBLE -> {
                IBagramHistoryPreferences.isGhostBubbleEnabled = !IBagramHistoryPreferences.isGhostBubbleEnabled
                notifyVisualBadgesChanged()
                listView.adapter.update(true)
            }
            ID_HISTORY_LOCK -> toggleHistoryLock()
            ID_CLEAR_ON_LOGOUT -> {
                IBagramHistoryPreferences.isClearOnLogoutEnabled = !IBagramHistoryPreferences.isClearOnLogoutEnabled
                listView.adapter.update(true)
            }
            ID_RETENTION -> showRetentionPicker()
            ID_EXPORT_AND_BACKUP -> showExportAndBackupPicker()
            ID_CLEAR_ALL -> confirmClearAll()
        }
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean = false

    private fun formatAutoForwardValue(): String {
        val targets = IBagramHistoryPreferences.getEffectiveAutoForwardDialogIds(currentAccount)
        if (targets.isEmpty()) {
            return getString(R.string.IBagramHistoryMarkOff)
        }
        if (targets.size == 1) {
            val title = IBagramHistoryAutoForwarder.resolveTargetTitle(currentAccount, targets[0])
            return if (title.length > 18) title.substring(0, 17) + "…" else title
        }
        return LocaleController.formatString(R.string.IBagramAutoForwardSelectedCount, targets.size)
    }

    private fun formatScopesSummary(): String {
        val parts = ArrayList<String>()
        if (IBagramHistoryPreferences.isKeepDeletedPrivate || IBagramHistoryPreferences.isKeepEditsPrivate) {
            parts.add(getString(R.string.IBagramHistoryScopePrivate))
        }
        if (IBagramHistoryPreferences.isKeepDeletedGroups || IBagramHistoryPreferences.isKeepEditsGroups) {
            parts.add(getString(R.string.IBagramHistoryScopeGroups))
        }
        if (IBagramHistoryPreferences.isKeepDeletedChannels || IBagramHistoryPreferences.isKeepEditsChannels) {
            parts.add(getString(R.string.IBagramHistoryScopeChannels))
        }
        return if (parts.isEmpty()) getString(R.string.IBagramHistoryMarkOff) else parts.joinToString(", ")
    }

    private fun formatDeletedMarkValue(): String {
        if (!IBagramHistoryPreferences.isShowDeletedMarkEnabled) {
            return getString(R.string.IBagramHistoryMarkOff)
        }
        return when (IBagramHistoryPreferences.deletedMarkStyle) {
            IBagramHistoryPreferences.DELETED_MARK_ICON_ONLY -> getString(R.string.IBagramDeletedMarkStyleIconOnly)
            IBagramHistoryPreferences.DELETED_MARK_TEXT_ONLY -> getString(R.string.IBagramDeletedMarkStyleTextOnly)
            else -> getString(R.string.IBagramDeletedMarkStyleIconText)
        }
    }

    private fun showScopesAndMediaDialog() {
        val activity = parentActivity ?: return
        val checked = booleanArrayOf(
            IBagramHistoryPreferences.isKeepDeletedPrivate || IBagramHistoryPreferences.isKeepEditsPrivate,
            IBagramHistoryPreferences.isKeepDeletedGroups || IBagramHistoryPreferences.isKeepEditsGroups,
            IBagramHistoryPreferences.isKeepDeletedChannels || IBagramHistoryPreferences.isKeepEditsChannels,
            IBagramHistoryPreferences.isPreserveDeletedMediaEnabled,
        )
        val labels = arrayOf(
            getString(R.string.IBagramHistoryScopePrivate),
            getString(R.string.IBagramHistoryScopeGroups),
            getString(R.string.IBagramHistoryScopeChannels),
            getString(R.string.IBagramPreserveDeletedMedia),
        )
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        for (i in labels.indices) {
            val cell = CheckBoxCell(activity, 1, 21, resourceProvider).apply {
                background = Theme.getSelectorDrawable(false)
                setText(labels[i], "", checked[i], i < labels.lastIndex)
                setOnClickListener {
                    checked[i] = !checked[i]
                    setChecked(checked[i], true)
                }
            }
            list.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48))
        }
        val dialog = AlertDialog.Builder(activity, resourceProvider)
            .setTitle(getString(R.string.IBagramHistoryScopesDialogTitle))
            .setView(list)
            .setPositiveButton(getString(R.string.Save)) { _, _ ->
                IBagramHistoryPreferences.isKeepDeletedPrivate = checked[0]
                IBagramHistoryPreferences.isKeepEditsPrivate = checked[0]
                IBagramHistoryPreferences.isKeepDeletedGroups = checked[1]
                IBagramHistoryPreferences.isKeepEditsGroups = checked[1]
                IBagramHistoryPreferences.isKeepDeletedChannels = checked[2]
                IBagramHistoryPreferences.isKeepEditsChannels = checked[2]
                IBagramHistoryPreferences.isPreserveDeletedMediaEnabled = checked[3]
                listView?.adapter?.update(true)
            }
            .setNegativeButton(getString(R.string.Cancel), null)
            .create()
        showDialog(dialog)
    }

    private fun showDeletedMarkPicker() {
        val activity = parentActivity ?: return
        val labels = arrayOf<CharSequence>(
            getString(R.string.IBagramDeletedMarkStyleIconText),
            getString(R.string.IBagramDeletedMarkStyleIconOnly),
            getString(R.string.IBagramDeletedMarkStyleTextOnly),
            getString(R.string.IBagramHistoryMarkOff),
        )
        val dialog = AlertDialog.Builder(activity, resourceProvider)
            .setTitle(getString(R.string.IBagramShowDeletedMark))
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> {
                        IBagramHistoryPreferences.isShowDeletedMarkEnabled = true
                        IBagramHistoryPreferences.deletedMarkStyle = IBagramHistoryPreferences.DELETED_MARK_ICON_TEXT
                    }
                    1 -> {
                        IBagramHistoryPreferences.isShowDeletedMarkEnabled = true
                        IBagramHistoryPreferences.deletedMarkStyle = IBagramHistoryPreferences.DELETED_MARK_ICON_ONLY
                    }
                    2 -> {
                        IBagramHistoryPreferences.isShowDeletedMarkEnabled = true
                        IBagramHistoryPreferences.deletedMarkStyle = IBagramHistoryPreferences.DELETED_MARK_TEXT_ONLY
                    }
                    3 -> {
                        IBagramHistoryPreferences.isShowDeletedMarkEnabled = false
                    }
                }
                notifyVisualBadgesChanged()
                listView?.adapter?.update(true)
            }
            .create()
        showDialog(dialog)
    }

    private fun toggleHistoryLock() {
        val activity = parentActivity ?: return
        val nextEnabled = !IBagramHistoryPreferences.isHistoryLockEnabled
        if (nextEnabled && !IBagramHistoryLockHelper.canAuthenticate(activity)) {
            BulletinFactory.of(this)
                .createErrorBulletin(getString(R.string.IBagramHistoryLockUnavailable))
                .show()
            return
        }
        val subtitle = getString(
            if (nextEnabled) R.string.IBagramHistoryLockEnablePrompt else R.string.IBagramHistoryLockDisablePrompt
        )
        IBagramHistoryLockHelper.authenticate(
            activity = activity,
            title = getString(R.string.IBagramHistoryLock),
            subtitle = subtitle,
            onSuccess = {
                if (!isFinishing) {
                    IBagramHistoryPreferences.isHistoryLockEnabled = nextEnabled
                    listView?.adapter?.update(true)
                }
            },
            onFailure = { err ->
                if (!isFinishing && !err.isNullOrEmpty()) {
                    BulletinFactory.of(this).createErrorBulletin(err).show()
                }
            },
        )
    }

    private fun showRetentionPicker() {
        val activity = parentActivity ?: return
        val options = intArrayOf(
            IBagramHistoryPreferences.RETENTION_7_DAYS,
            IBagramHistoryPreferences.RETENTION_30_DAYS,
            IBagramHistoryPreferences.RETENTION_90_DAYS,
            IBagramHistoryPreferences.RETENTION_FOREVER,
        )
        val labels = Array<CharSequence>(options.size) { idx -> formatRetentionLabel(options[idx]) }
        val dialog = AlertDialog.Builder(activity, resourceProvider)
            .setTitle(getString(R.string.IBagramHistoryRetention))
            .setItems(labels) { _, which ->
                IBagramHistoryPreferences.retentionDays = options[which]
                IBagramHistoryController.getInstance(currentAccount).pruneExpiredAsync()
                listView?.adapter?.update(true)
                reloadStats()
            }
            .create()
        showDialog(dialog)
    }

    private fun showExportAndBackupPicker() {
        val activity = parentActivity ?: return
        val labels = arrayOf<CharSequence>(
            getString(R.string.IBagramHistoryExportTxt),
            getString(R.string.IBagramHistoryExportJson),
            getString(R.string.IBagramHistoryBackupDb),
        )
        val dialog = AlertDialog.Builder(activity, resourceProvider)
            .setTitle(getString(R.string.IBagramHistoryExportAndBackup))
            .setItems(labels) { _, which ->
                when (which) {
                    0, 1 -> {
                        val asJson = which == 1
                        IBagramHistoryController.getInstance(currentAccount).exportHistoryToFile(activity, 0L, asJson) { file ->
                            if (!isFinishing) {
                                shareExportedHistoryFile(file, if (asJson) "application/json" else "text/plain")
                            }
                        }
                    }
                    2 -> {
                        IBagramHistoryController.getInstance(currentAccount).backupDatabaseToFile(activity) { file ->
                            if (!isFinishing) {
                                shareExportedHistoryFile(file, "application/octet-stream")
                            }
                        }
                    }
                }
            }
            .create()
        showDialog(dialog)
    }

    private fun confirmClearAll() {
        val activity = parentActivity ?: return
        val dialog = AlertDialog.Builder(activity, resourceProvider)
            .setTitle(getString(R.string.IBagramHistoryClearAllTitle))
            .setMessage(getString(R.string.IBagramHistoryClearAllConfirm))
            .setPositiveButton(getString(R.string.Clear)) { _, _ ->
                IBagramHistoryController.getInstance(currentAccount).clearAllHistory {
                    if (!isFinishing) {
                        reloadStats()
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

    private fun formatRetentionLabel(days: Int): String = when (days) {
        IBagramHistoryPreferences.RETENTION_7_DAYS -> getString(R.string.IBagramHistoryRetention7d)
        IBagramHistoryPreferences.RETENTION_30_DAYS -> getString(R.string.IBagramHistoryRetention30d)
        IBagramHistoryPreferences.RETENTION_90_DAYS -> getString(R.string.IBagramHistoryRetention90d)
        else -> getString(R.string.IBagramHistoryRetentionForever)
    }

    companion object {
        private const val ID_OPEN_GLOBAL = 1
        private const val ID_EXCEPTIONS = 2
        private const val ID_AUTO_FORWARD = 18
        private const val ID_KEEP_DELETED = 3
        private const val ID_KEEP_EDITS = 4
        private const val ID_KEEP_VIEW_ONCE = 5
        private const val ID_KEEP_AUTO_DELETE = 6
        private const val ID_IGNORE_OWN = 7
        private const val ID_SCOPES_AND_MEDIA = 8
        private const val ID_DELETED_MARK = 9
        private const val ID_SHOW_DELETED_IN_DIALOGS = 10
        private const val ID_EDIT_COUNT_BADGE = 11
        private const val ID_GHOST_BUBBLE = 12
        private const val ID_HISTORY_LOCK = 13
        private const val ID_CLEAR_ON_LOGOUT = 14
        private const val ID_RETENTION = 15
        private const val ID_EXPORT_AND_BACKUP = 16
        private const val ID_CLEAR_ALL = 17
        private const val ID_BACKGROUND_SYNC = 19
        private const val ID_BATTERY_OPT = 20
    }
}
