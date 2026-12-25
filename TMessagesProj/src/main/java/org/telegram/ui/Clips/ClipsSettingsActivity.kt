package org.telegram.ui.Clips

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.RadioColorCell
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.Components.UniversalFragment

class ClipsSettingsActivity : UniversalFragment() {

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

    override fun getTitle(): CharSequence = getString(R.string.ClipsSettingsTitle)

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val prefs = ClipsPreferences.getInstance(currentAccount)
        val blacklisted = prefs.getBlacklistCount()
        val blacklistBadge = if (blacklisted > 0) blacklisted.toString() else getString(R.string.ClipsBlacklistNone)

        items.add(UItem.asHeader(getString(R.string.ClipsSettingsPlayback)))
        items.add(
            IBagramSettingsActivity.ButtonWithDescriptionRow.of(
                id = ID_VIDEO_QUALITY,
                title = getString(R.string.ClipsVideoQuality),
                description = getString(R.string.ClipsVideoQualityInfo),
                value = ClipsMediaManager.getQualityShortLabel(prefs.videoQuality),
            )
        )
        items.add(
            IBagramSettingsActivity.ButtonWithDescriptionRow.of(
                id = ID_PRELOAD_MODE,
                title = getString(R.string.ClipsPreloadVideos),
                description = getString(R.string.ClipsPreloadVideosInfo),
                value = ClipsMediaManager.getPreloadModeLabel(prefs.preloadMode),
            )
        )
        if (prefs.preloadMode != ClipsPreferences.PRELOAD_OFF) {
            items.add(
                IBagramSettingsActivity.ButtonWithDescriptionRow.of(
                    id = ID_PRELOAD_COUNT,
                    title = getString(R.string.ClipsPreloadCount),
                    description = getString(R.string.ClipsPreloadCountInfo),
                    value = ClipsMediaManager.getPreloadCountLabel(prefs.preloadCount),
                )
            )
        }
        items.add(
            IBagramSettingsActivity.CheckWithDescriptionRow.of(
                id = ID_AUTO_SCROLL,
                title = getString(R.string.ClipsAutoScroll),
                description = getString(R.string.ClipsAutoScrollInfo),
                checked = prefs.isAutoScrollEnabled,
            )
        )
        items.add(UItem.asShadow(null))

        items.add(UItem.asHeader(getString(R.string.ClipsSettingsSources)))
        items.add(
            IBagramSettingsActivity.CheckWithDescriptionRow.of(
                id = ID_EXCLUDE_ARCHIVED,
                title = getString(R.string.ClipsExcludeArchived),
                description = getString(R.string.ClipsExcludeArchivedInfo),
                checked = prefs.isExcludeArchivedEnabled,
            )
        )
        items.add(
            IBagramSettingsActivity.CheckWithDescriptionRow.of(
                id = ID_SHOW_SENSITIVE,
                title = getString(R.string.ClipsShowSensitive),
                description = getString(R.string.ClipsShowSensitiveInfo),
                checked = prefs.isShowSensitiveEnabled,
            )
        )
        items.add(UItem.asButton(ID_BLACKLIST, getString(R.string.ClipsBlacklistTitle), blacklistBadge))
        items.add(UItem.asButton(ID_RESET_CLIPS_RECS, getString(R.string.ClipsResetRecommendations)))
        items.add(UItem.asShadow(getString(R.string.ClipsSettingsUnifiedInfo)))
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
            ID_VIDEO_QUALITY -> showRadioPicker(
                title = getString(R.string.ClipsVideoQuality),
                options = ClipsPreferences.QUALITY_OPTIONS,
                selectedValue = prefs.videoQuality,
                labelOf = { ClipsMediaManager.getQualityLabel(it) },
                onSelected = {
                    prefs.videoQuality = it
                    listView?.adapter?.update(true)
                },
            )
            ID_PRELOAD_MODE -> showRadioPicker(
                title = getString(R.string.ClipsPreloadVideos),
                options = ClipsPreferences.PRELOAD_MODE_OPTIONS,
                selectedValue = prefs.preloadMode,
                labelOf = { ClipsMediaManager.getPreloadModeLabel(it) },
                onSelected = {
                    prefs.preloadMode = it
                    listView?.adapter?.update(true)
                },
            )
            ID_PRELOAD_COUNT -> showRadioPicker(
                title = getString(R.string.ClipsPreloadCount),
                options = ClipsPreferences.PRELOAD_COUNT_OPTIONS,
                selectedValue = prefs.preloadCount,
                labelOf = { ClipsMediaManager.getPreloadCountLabel(it) },
                onSelected = {
                    prefs.preloadCount = it
                    listView?.adapter?.update(true)
                },
            )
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
        }
    }

    private fun showRadioPicker(
        title: CharSequence,
        options: IntArray,
        selectedValue: Int,
        labelOf: (Int) -> CharSequence,
        onSelected: (Int) -> Unit,
    ) {
        val activity = parentActivity ?: return
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val dialogRef = arrayOfNulls<AlertDialog>(1)
        for (option in options) {
            val cell = RadioColorCell(activity, resourceProvider).apply {
                setPadding(AndroidUtilities.dp(4f), 0, AndroidUtilities.dp(4f), 0)
                setCheckColor(
                    Theme.getColor(Theme.key_radioBackground, resourceProvider),
                    Theme.getColor(Theme.key_dialogRadioBackgroundChecked, resourceProvider),
                )
                setTextAndValue(labelOf(option), option == selectedValue)
                background = Theme.createSelectorDrawable(
                    Theme.getColor(Theme.key_listSelector, resourceProvider),
                    Theme.RIPPLE_MASK_ALL,
                )
                setOnClickListener {
                    onSelected(option)
                    dialogRef[0]?.dismiss()
                }
            }
            container.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(activity, resourceProvider)
            .setTitle(title)
            .setView(container)
            .setNegativeButton(getString(R.string.Cancel), null)
            .create()
        dialogRef[0] = dialog
        showDialog(dialog)
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean = false

    override fun onResume() {
        super.onResume()
        listView?.adapter?.update(true)
    }

    companion object {
        private const val ID_EXCLUDE_ARCHIVED = 1
        private const val ID_SHOW_SENSITIVE = 2
        private const val ID_AUTO_SCROLL = 3
        private const val ID_BLACKLIST = 4
        private const val ID_RESET_CLIPS_RECS = 5
        private const val ID_VIDEO_QUALITY = 6
        private const val ID_PRELOAD_MODE = 7
        private const val ID_PRELOAD_COUNT = 8
    }
}
