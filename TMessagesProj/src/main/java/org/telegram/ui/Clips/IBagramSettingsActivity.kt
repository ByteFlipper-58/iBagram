package org.telegram.ui.Clips

import android.content.Context
import android.graphics.Canvas
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.TextCheckCell
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.IconBackgroundColors
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.Components.UniversalFragment
import org.telegram.ui.Components.UniversalRecyclerView
import org.telegram.ui.IBagram.IBagramHistorySettingsActivity
import org.telegram.ui.IBagram.IBagramNavBarSettingsActivity
import org.telegram.ui.IBagram.IBagramUpdaterController
import org.telegram.ui.SettingsActivity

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
        items.add(
            SettingsActivity.SettingCell.Factory.of(
                ID_CLIPS,
                IconBackgroundColors.PURPLE.top,
                IconBackgroundColors.PURPLE.bottom,
                R.drawable.tabs_clips_24,
                getString(R.string.MainTabsClips),
                getString(R.string.IBagramClipsEntryInfo),
            )
        )
        items.add(
            SettingsActivity.SettingCell.Factory.of(
                ID_INTERFACE,
                IconBackgroundColors.BLUE.top,
                IconBackgroundColors.BLUE.bottom,
                R.drawable.menu_sidebar_bottom,
                getString(R.string.IBagramInterfaceSection),
                getString(R.string.IBagramInterfaceEntryInfo),
            )
        )
        items.add(
            SettingsActivity.SettingCell.Factory.of(
                ID_MESSAGE_HISTORY,
                IconBackgroundColors.ORANGE.top,
                IconBackgroundColors.ORANGE.bottom,
                R.drawable.outline_message_time_24,
                getString(R.string.IBagramHistoryTitle),
                getString(R.string.IBagramHistoryEntryInfo),
            )
        )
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
        val updater = IBagramUpdaterController.getInstance()
        when (item.id) {
            ID_CLIPS -> presentFragment(ClipsSettingsActivity())
            ID_INTERFACE -> presentFragment(IBagramNavBarSettingsActivity())
            ID_MESSAGE_HISTORY -> presentFragment(IBagramHistorySettingsActivity())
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

    class ButtonWithDescriptionCell(
        context: Context,
        private val resourcesProvider: Theme.ResourcesProvider?,
    ) : LinearLayout(context) {

        private val titleView: TextView
        private val valueView: TextView
        private val subtitleView: TextView
        private var needDivider = false

        init {
            orientation = VERTICAL
            setPadding(AndroidUtilities.dp(21f), AndroidUtilities.dp(11f), AndroidUtilities.dp(21f), AndroidUtilities.dp(11f))

            val topRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            titleView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
                setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            topRow.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f))

            valueView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteValueText, resourcesProvider))
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            topRow.addView(valueView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 12f, 0f, 0f, 0f))

            addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

            subtitleView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider))
                isSingleLine = false
                maxLines = Integer.MAX_VALUE
                setLineSpacing(AndroidUtilities.dp(1.5f).toFloat(), 1f)
            }
            addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 3f, 0f, 0f))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
        }

        fun bind(title: CharSequence?, description: CharSequence?, value: CharSequence?, divider: Boolean) {
            needDivider = divider
            setWillNotDraw(!divider)
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider))
            titleView.text = title ?: ""
            valueView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteValueText, resourcesProvider))
            valueView.text = value ?: ""
            valueView.visibility = if (value.isNullOrEmpty()) View.GONE else View.VISIBLE
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider))
            subtitleView.text = description ?: ""
            subtitleView.visibility = if (description.isNullOrEmpty()) View.GONE else View.VISIBLE
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (needDivider) {
                canvas.drawLine(
                    AndroidUtilities.dp(21f).toFloat(),
                    (measuredHeight - 1).toFloat(),
                    measuredWidth.toFloat(),
                    (measuredHeight - 1).toFloat(),
                    Theme.dividerPaint,
                )
            }
        }
    }

    class ButtonWithDescriptionRow : UItem.UItemFactory<ButtonWithDescriptionCell>() {
        override fun createView(
            context: Context,
            listView: RecyclerListView,
            currentAccount: Int,
            classGuid: Int,
            resourcesProvider: Theme.ResourcesProvider?,
        ): ButtonWithDescriptionCell = ButtonWithDescriptionCell(context, resourcesProvider)

        override fun bindView(
            view: View,
            item: UItem,
            divider: Boolean,
            adapter: UniversalAdapter,
            listView: UniversalRecyclerView,
        ) {
            (view as ButtonWithDescriptionCell).bind(
                title = item.text,
                description = item.subtext,
                value = item.textValue,
                divider = divider,
            )
        }

        override fun isClickable(): Boolean = true
        override fun equals(a: UItem, b: UItem): Boolean = a.id == b.id
        override fun contentsEquals(a: UItem, b: UItem): Boolean =
            a.id == b.id && a.text == b.text && a.subtext == b.subtext && a.textValue == b.textValue

        companion object {
            init {
                setup(ButtonWithDescriptionRow())
            }

            fun of(id: Int, title: CharSequence, description: CharSequence, value: CharSequence): UItem =
                UItem.ofFactory(ButtonWithDescriptionRow::class.java).apply {
                    this.id = id
                    this.text = title
                    this.subtext = description
                    this.textValue = value
                }
        }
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
        private const val ID_CLIPS = 1
        private const val ID_INTERFACE = 2
        private const val ID_MESSAGE_HISTORY = 3
        private const val ID_AUTO_CHECK_UPDATES = 4
        private const val ID_CHECK_UPDATES = 5
    }
}
