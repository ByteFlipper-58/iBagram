package org.telegram.ui.IBagram

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.AndroidUtilities.dpf2
import org.telegram.messenger.LocaleController
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Clips.IBagramSettingsActivity
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.IconBackgroundColors
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.Components.UniversalFragment
import org.telegram.ui.Components.UniversalRecyclerView
import org.telegram.ui.Components.glass.GlassTabView
import org.telegram.ui.DialogsActivity
import org.telegram.ui.IBagram.IBagramNavBarPreferences.NavTab
import org.telegram.ui.MainTabsLayout
import org.telegram.ui.SettingsActivity
import java.util.EnumMap

/**
 * Telegram-native settings screen for customizing iBagram's bottom navigation bar:
 * - Interactive live preview card of the liquid-glass dock (reflects tab order, count, and label visibility).
 * - Toggle to hide tab labels for a compact, horizontally compressed dock.
 * - Drag-and-drop reordering of active tabs (2..5) with SettingsActivity-style gradient squircle icons.
 * - Adding and removing tabs from all 8 destinations (News, Chats, Clips, Contacts, Calls, Saved Messages, Settings, Profile).
 */
class IBagramNavBarSettingsActivity : UniversalFragment() {

    private var activeTabs = ArrayList<NavTab>()
    private var showLabels = true
    private var reorderSectionId = -1
    private var previewView: NavBarPreviewView? = null

    override fun useSimpleActionBar(): Boolean = true

    override fun onFragmentCreate(): Boolean {
        activeTabs = IBagramNavBarPreferences.getActiveTabs(currentAccount)
        showLabels = IBagramNavBarPreferences.isShowLabels()
        return super.onFragmentCreate()
    }

    override fun createView(context: Context): View {
        setHasOwnBackground(true)
        previewView = NavBarPreviewView(context, currentAccount, resourceProvider).apply {
            update(activeTabs, showLabels)
        }
        fragmentView = super.createView(context)
        listView.setSections()
        listView.setSectionsDrawBackground(true)
        listView.listenReorder { id, reorderedItems ->
            if (id != reorderSectionId) return@listenReorder
            val newOrder = ArrayList<NavTab>(reorderedItems.size)
            for (uItem in reorderedItems) {
                val tab = uItem.`object` as? NavTab ?: continue
                if (tab !in newOrder) newOrder.add(tab)
            }
            if (newOrder.isNotEmpty()) {
                activeTabs = newOrder
                IBagramNavBarPreferences.setActiveTabs(currentAccount, activeTabs)
                previewView?.update(activeTabs, showLabels)
                listView?.adapter?.update(true)
            }
        }
        listView.allowReorder(true)
        return fragmentView
    }

    override fun getListViewForSimpleGlass(): RecyclerListView = listView

    @Suppress("OVERRIDE_DEPRECATION")
    override fun isSupportEdgeToEdge(): Boolean = true

    override fun getTitle(): CharSequence = getString(R.string.IBagramNavBarTitle)

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        previewView?.let { preview ->
            items.add(UItem.asCustom(ID_PREVIEW, preview))
        }
        items.add(
            IBagramSettingsActivity.CheckWithDescriptionRow.of(
                id = ID_SHOW_LABELS,
                title = getString(R.string.IBagramNavBarShowLabels),
                description = getString(R.string.IBagramNavBarShowLabelsInfo),
                checked = showLabels,
            )
        )
        items.add(UItem.asShadow(null))

        val activeHeader = LocaleController.formatString(
            R.string.IBagramNavBarActiveHeader,
            activeTabs.size,
            IBagramNavBarPreferences.MAX_TABS,
        )
        items.add(UItem.asHeader(activeHeader))

        val canRemove = activeTabs.size > IBagramNavBarPreferences.MIN_TABS
        reorderSectionId = adapter.reorderSectionStart()
        for (tab in activeTabs) {
            items.add(
                NavTabRow.of(
                    tab = tab,
                    active = true,
                    actionEnabled = canRemove && !tab.isRequired,
                    onAction = { removeTab(tab) },
                )
            )
        }
        adapter.reorderSectionEnd()

        val inactiveTabs = ArrayList<NavTab>()
        for (tab in NavTab.entries) {
            if (tab !in activeTabs) inactiveTabs.add(tab)
        }

        if (inactiveTabs.isNotEmpty()) {
            items.add(UItem.asShadow(null))
            items.add(UItem.asHeader(getString(R.string.IBagramNavBarAvailableHeader)))
            val canAdd = activeTabs.size < IBagramNavBarPreferences.MAX_TABS
            for (tab in inactiveTabs) {
                items.add(
                    NavTabRow.of(
                        tab = tab,
                        active = false,
                        actionEnabled = canAdd,
                        onAction = { addTab(tab) },
                    )
                )
            }
        }

        if (IBagramNavBarPreferences.hasAnyCustomization()) {
            items.add(UItem.asShadow(null))
            items.add(UItem.asButton(ID_RESET, R.drawable.msg_reset, getString(R.string.IBagramNavBarReset)).red())
        }

        items.add(UItem.asShadow(getString(R.string.IBagramNavBarInfo)))
    }

    private fun toggleShowLabels() {
        showLabels = !showLabels
        IBagramNavBarPreferences.setShowLabels(showLabels)
        previewView?.update(activeTabs, showLabels)
        listView?.adapter?.update(true)
    }

    private fun addTab(tab: NavTab) {
        if (tab in activeTabs) return
        if (activeTabs.size >= IBagramNavBarPreferences.MAX_TABS) {
            BulletinFactory.of(this)
                .createSimpleBulletin(
                    R.raw.chats_infotip,
                    LocaleController.formatString(R.string.IBagramNavBarMaxReached, IBagramNavBarPreferences.MAX_TABS),
                )
                .show()
            return
        }
        activeTabs.add(tab)
        IBagramNavBarPreferences.setActiveTabs(currentAccount, activeTabs)
        previewView?.update(activeTabs, showLabels)
        previewView?.selectTab(tab, animated = true)
        listView?.adapter?.update(true)
    }

    private fun removeTab(tab: NavTab) {
        if (tab.isRequired) {
            BulletinFactory.of(this)
                .createSimpleBulletin(R.raw.chats_infotip, getString(R.string.IBagramNavBarChatsRequired))
                .show()
            return
        }
        if (activeTabs.size <= IBagramNavBarPreferences.MIN_TABS) {
            BulletinFactory.of(this)
                .createSimpleBulletin(
                    R.raw.chats_infotip,
                    LocaleController.formatString(R.string.IBagramNavBarMinReached, IBagramNavBarPreferences.MIN_TABS),
                )
                .show()
            return
        }
        if (activeTabs.remove(tab)) {
            IBagramNavBarPreferences.setActiveTabs(currentAccount, activeTabs)
            previewView?.update(activeTabs, showLabels)
            listView?.adapter?.update(true)
        }
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            ID_SHOW_LABELS -> {
                toggleShowLabels()
                return
            }
            ID_RESET -> {
                IBagramNavBarPreferences.resetToDefault()
                activeTabs = IBagramNavBarPreferences.getActiveTabs(currentAccount)
                showLabels = IBagramNavBarPreferences.isShowLabels()
                previewView?.update(activeTabs, showLabels)
                listView?.adapter?.update(true)
                BulletinFactory.of(this)
                    .createSimpleBulletin(R.raw.news_thumb_up, getString(R.string.IBagramNavBarResetDone))
                    .show()
                return
            }
        }
        val tab = item.`object` as? NavTab ?: return
        if (tab in activeTabs) {
            previewView?.selectTab(tab, animated = true)
        } else {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            addTab(tab)
        }
    }

    override fun onLongClick(item: UItem, view: View, position: Int, x: Float, y: Float): Boolean = false

    /**
     * Live interactive preview of the floating bottom navigation bar inside the top settings card.
     */
    private class NavBarPreviewView(
        context: Context,
        private val currentAccount: Int,
        private val resourcesProvider: Theme.ResourcesProvider?,
    ) : FrameLayout(context), Theme.Colorable {

        private val stageFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stageStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpf2(0.66f)
        }
        private val skeletonPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stageRect = RectF()
        private val lineRect = RectF()

        private val pillDrawable = GlassPillDrawable(resourcesProvider)
        private val previewTabsView: MainTabsLayout
        private val tabViews = EnumMap<NavTab, GlassTabView>(NavTab::class.java)

        private var selectedTab: NavTab = NavTab.CHATS
        private var currentTabs: List<NavTab> = emptyList()

        init {
            setWillNotDraw(false)
            clipChildren = false
            clipToPadding = false

            previewTabsView = MainTabsLayout(context, resourcesProvider).apply {
                clipChildren = false
                clipToPadding = false
                setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
                setMaxWidth(dp(368f))
                background = pillDrawable
                elevation = dp(4f).toFloat()
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        val h = view.height
                        if (view.width > 0 && h > 0) {
                            outline.setRoundRect(0, 0, view.width, h, h / 2f)
                        }
                    }
                }
            }

            for (tab in NavTab.entries) {
                tabViews[tab] = createPreviewTabView(context, tab)
            }

            addView(
                previewTabsView,
                LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT,
                    DialogsActivity.MAIN_TABS_HEIGHT.toFloat(),
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                    16f,
                    0f,
                    16f,
                    22f,
                ),
            )
            updateColors()
        }

        private fun createPreviewTabView(context: Context, tab: NavTab): GlassTabView {
            val view = when (tab) {
                NavTab.CHATS -> GlassTabView.createMainTab(context, resourcesProvider, GlassTabView.TabAnimation.CHATS, R.string.MainTabsChats).apply {
                    setCounter("3", false, false)
                }
                NavTab.NEWS -> GlassTabView.createMainTab(context, resourcesProvider, GlassTabView.TabAnimation.NEWS, R.string.NewsTitle)
                NavTab.CLIPS -> GlassTabView.createMainTab(context, resourcesProvider, GlassTabView.TabAnimation.CLIPS, R.string.MainTabsClips)
                NavTab.CONTACTS -> GlassTabView.createMainTab(context, resourcesProvider, GlassTabView.TabAnimation.CONTACTS, R.string.MainTabsContacts)
                NavTab.CALLS -> GlassTabView.createMainTab(context, resourcesProvider, GlassTabView.TabAnimation.CALLS, R.string.MainTabsCalls)
                NavTab.SAVED -> GlassTabView.createMainTab(context, resourcesProvider, GlassTabView.TabAnimation.SAVED, R.string.SavedMessages)
                NavTab.SETTINGS -> GlassTabView.createMainTab(context, resourcesProvider, GlassTabView.TabAnimation.SETTINGS, R.string.Settings)
                NavTab.PROFILE -> GlassTabView.createAvatar(context, resourcesProvider, currentAccount, R.string.MainTabsProfile)
            }
            view.setOnClickListener {
                selectTab(tab, animated = true)
            }
            return view
        }

        fun update(tabs: List<NavTab>, showLabels: Boolean) {
            val tabsChanged = tabs != currentTabs
            currentTabs = ArrayList(tabs)
            if (selectedTab !in currentTabs) {
                selectedTab = if (NavTab.CHATS in currentTabs) NavTab.CHATS else currentTabs.firstOrNull() ?: NavTab.CHATS
            }
            previewTabsView.setShowLabels(showLabels)
            if (tabsChanged) {
                previewTabsView.removeAllViews()
                for (tab in currentTabs) {
                    val v = tabViews[tab] ?: continue
                    AndroidUtilities.removeFromParent(v)
                    v.setLabelsVisible(showLabels)
                    previewTabsView.addView(v)
                    previewTabsView.setViewVisible(v, true, false)
                }
                previewTabsView.skipNextAnimation()
            }
            selectTab(selectedTab, animated = false)
            previewTabsView.requestLayout()
            invalidate()
        }

        fun selectTab(tab: NavTab, animated: Boolean) {
            if (tab !in currentTabs) return
            selectedTab = tab
            for (t in currentTabs) {
                tabViews[t]?.setSelected(t == tab, animated)
            }
        }

        override fun updateColors() {
            val isDark = resourcesProvider?.isDark ?: Theme.isCurrentThemeDark()
            val grayBg = Theme.getColor(Theme.key_windowBackgroundGray, resourcesProvider)
            val accent = Theme.getColor(Theme.key_featuredStickers_addButton, resourcesProvider)
            val text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider)
            stageFillPaint.color = if (isDark) {
                ColorUtils.blendARGB(grayBg, Color.WHITE, 0.045f)
            } else {
                ColorUtils.blendARGB(grayBg, accent, 0.06f)
            }
            stageStrokePaint.color = Theme.multAlpha(text, if (isDark) 0.08f else 0.06f)
            skeletonPaint.color = Theme.multAlpha(text, if (isDark) 0.07f else 0.065f)
            pillDrawable.updateColors()
            for (v in tabViews.values) {
                v.updateColors()
            }
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(dp(146f), MeasureSpec.EXACTLY),
            )
        }

        override fun onDraw(canvas: Canvas) {
            val padH = dp(12f).toFloat()
            val padV = dp(12f).toFloat()
            stageRect.set(padH, padV, measuredWidth - padH, measuredHeight - padV)
            val radius = dp(16f).toFloat()
            canvas.drawRoundRect(stageRect, radius, radius, stageFillPaint)
            canvas.drawRoundRect(stageRect, radius, radius, stageStrokePaint)

            // Subtle mock chat rows behind the floating glass bar for authentic context
            val rowLeft = stageRect.left + dp(16f)
            val avatarR = dp(15f).toFloat()
            val firstRowY = stageRect.top + dp(26f)
            canvas.drawCircle(rowLeft + avatarR, firstRowY, avatarR, skeletonPaint)

            val textLeft = rowLeft + avatarR * 2f + dp(12f)
            val maxLineRight = stageRect.right - dp(24f)
            val line1Width = (maxLineRight - textLeft) * 0.48f
            val line2Width = (maxLineRight - textLeft) * 0.78f
            lineRect.set(textLeft, firstRowY - dp(8.5f), textLeft + line1Width, firstRowY - dp(1.5f))
            canvas.drawRoundRect(lineRect, dp(3.5f).toFloat(), dp(3.5f).toFloat(), skeletonPaint)
            lineRect.set(textLeft, firstRowY + dp(2.5f), textLeft + line2Width, firstRowY + dp(8.5f))
            canvas.drawRoundRect(lineRect, dp(3f).toFloat(), dp(3f).toFloat(), skeletonPaint)

            val secondRowY = firstRowY + dp(40f)
            canvas.drawCircle(rowLeft + avatarR, secondRowY, avatarR, skeletonPaint)
            lineRect.set(textLeft, secondRowY - dp(8.5f), textLeft + line1Width * 0.72f, secondRowY - dp(1.5f))
            canvas.drawRoundRect(lineRect, dp(3.5f).toFloat(), dp(3.5f).toFloat(), skeletonPaint)

            // Bottom card divider separating preview from the Show Tab Labels switch
            canvas.drawLine(dp(20f).toFloat(), measuredHeight - 1f, measuredWidth.toFloat(), measuredHeight - 1f, Theme.dividerPaint)
        }
    }

    private class GlassPillDrawable(
        private val resourcesProvider: Theme.ResourcesProvider?,
    ) : Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpf2(0.75f)
        }
        private val rect = RectF()

        init {
            updateColors()
        }

        fun updateColors() {
            val isDark = resourcesProvider?.isDark ?: Theme.isCurrentThemeDark()
            val cardBg = Theme.getColor(Theme.key_windowBackgroundWhite, resourcesProvider)
            fillPaint.color = if (isDark) {
                ColorUtils.setAlphaComponent(ColorUtils.blendARGB(cardBg, Color.WHITE, 0.08f), 242)
            } else {
                ColorUtils.setAlphaComponent(cardBg, 246)
            }
            strokePaint.color = if (isDark) 0x1CFFFFFF else 0x16000000
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            rect.set(bounds)
            val r = rect.height() / 2f
            canvas.drawRoundRect(rect, r, r, fillPaint)
            val inset = strokePaint.strokeWidth / 2f
            rect.inset(inset, inset)
            canvas.drawRoundRect(rect, r, r, strokePaint)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /**
     * Native circular add / remove / locked indicator matching iOS & Telegram list customization controls.
     */
    private class ActionBadgeView(
        context: Context,
        private val resourcesProvider: Theme.ResourcesProvider?,
    ) : View(context) {

        enum class Mode { REMOVE, ADD, LOCKED }

        private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = dpf2(2f)
            strokeCap = Paint.Cap.ROUND
        }
        private var lockDrawable: Drawable? = null
        private var mode: Mode = Mode.ADD

        init {
            background = Theme.createSelectorDrawable(
                Theme.getColor(Theme.key_listSelector, resourcesProvider),
                Theme.RIPPLE_MASK_CIRCLE_20DP,
            )
        }

        fun setMode(mode: Mode, enabled: Boolean) {
            this.mode = mode
            alpha = when (mode) {
                Mode.LOCKED -> 1f
                Mode.REMOVE, Mode.ADD -> if (enabled) 1f else 0.32f
            }
            updateColors()
            invalidate()
        }

        fun updateColors() {
            when (mode) {
                Mode.REMOVE -> {
                    circlePaint.color = Theme.getColor(Theme.key_fill_RedNormal, resourcesProvider)
                }
                Mode.ADD -> {
                    circlePaint.color = IconBackgroundColors.GREEN.bottom
                }
                Mode.LOCKED -> {
                    val gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider)
                    circlePaint.color = Theme.multAlpha(gray, 0.14f)
                    if (lockDrawable == null) {
                        lockDrawable = ContextCompat.getDrawable(context, R.drawable.msg_mini_lock2)?.mutate()
                    }
                    lockDrawable?.colorFilter = PorterDuffColorFilter(Theme.multAlpha(gray, 0.72f), PorterDuff.Mode.SRC_IN)
                }
            }
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = dpf2(10.5f)
            canvas.drawCircle(cx, cy, r, circlePaint)
            when (mode) {
                Mode.REMOVE -> {
                    val half = dpf2(4.5f)
                    canvas.drawLine(cx - half, cy, cx + half, cy, glyphPaint)
                }
                Mode.ADD -> {
                    val half = dpf2(4.5f)
                    canvas.drawLine(cx - half, cy, cx + half, cy, glyphPaint)
                    canvas.drawLine(cx, cy - half, cx, cy + half, glyphPaint)
                }
                Mode.LOCKED -> {
                    val dr = lockDrawable ?: return
                    val size = dp(13f)
                    val l = (cx - size / 2f).toInt()
                    val t = (cy - size / 2f).toInt()
                    dr.setBounds(l, t, l + size, t + size)
                    dr.draw(canvas)
                }
            }
        }
    }

    /**
     * Telegram 13.4 styled navigation tab item with SettingsActivity gradient squircle icon,
     * left circular add/remove/lock badge, and right drag-to-reorder handle.
     */
    class NavTabCell(
        context: Context,
        private val resourcesProvider: Theme.ResourcesProvider?,
    ) : FrameLayout(context), Theme.Colorable {

        private val row: LinearLayout
        private val actionBadge: ActionBadgeView
        private val iconBackground = SettingsActivity.SettingCell.Background()
        private val iconBadgeLayout: FrameLayout
        private val iconView: ImageView
        private val textColumn: LinearLayout
        private val titleView: TextView
        private val subtitleView: TextView
        private val dragHandle: ImageView

        private var needDivider = false
        private var twoLines = false

        init {
            setWillNotDraw(false)

            row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8f), 0, dp(4f), 0)
            }

            actionBadge = ActionBadgeView(context, resourcesProvider)
            row.addView(actionBadge, LayoutHelper.createLinear(40, 40, Gravity.CENTER_VERTICAL, 0, 0, 4, 0))

            iconBadgeLayout = FrameLayout(context).apply {
                background = iconBackground
            }
            iconView = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            }
            iconBadgeLayout.addView(iconView, LayoutHelper.createFrame(20, 20, Gravity.CENTER))
            row.addView(iconBadgeLayout, LayoutHelper.createLinear(28, 28, Gravity.CENTER_VERTICAL, 2, 0, 14, 0))

            textColumn = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }

            titleView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            textColumn.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

            subtitleView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                visibility = View.GONE
            }
            textColumn.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 2f, 0f, 0f))

            row.addView(textColumn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0))

            dragHandle = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageResource(R.drawable.list_reorder)
            }
            row.addView(dragHandle, LayoutHelper.createLinear(44, 48, Gravity.CENTER_VERTICAL, 0, 0, 2, 0))

            addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat()))
            updateColors()
        }

        override fun updateColors() {
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider))
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider))
            dragHandle.colorFilter = PorterDuffColorFilter(Theme.getColor(Theme.key_stickers_menu, resourcesProvider), PorterDuff.Mode.SRC_IN)
            val isDark = resourcesProvider?.isDark ?: Theme.isCurrentThemeDark()
            iconBackground.setDrawBorder(isDark)
            actionBadge.updateColors()
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val h = dp(if (twoLines) 60f else 52f) + if (needDivider) 1 else 0
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
            )
        }

        @SuppressLint("ClickableViewAccessibility")
        fun bind(
            tab: NavTab,
            active: Boolean,
            actionEnabled: Boolean,
            divider: Boolean,
            listView: UniversalRecyclerView,
            onAction: (() -> Unit)?,
        ) {
            needDivider = divider
            iconBackground.setColor(tab.iconColorTop, tab.iconColorBottom)
            iconView.setImageResource(tab.iconRes)
            titleView.text = getString(tab.titleRes)

            val subtitleText: String? = when {
                active && tab.isRequired -> getString(R.string.IBagramNavBarRequiredTag)
                tab == NavTab.SAVED -> getString(R.string.IBagramNavBarSavedTag)
                else -> null
            }
            val hadTwoLines = twoLines
            twoLines = !subtitleText.isNullOrEmpty()
            subtitleView.text = subtitleText.orEmpty()
            subtitleView.visibility = if (twoLines) View.VISIBLE else View.GONE
            if (hadTwoLines != twoLines) {
                requestLayout()
            }

            if (active) {
                dragHandle.visibility = View.VISIBLE
                dragHandle.setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        val holder = listView.getChildViewHolder(this)
                        if (holder != null) {
                            listView.itemTouchHelper?.startDrag(holder)
                        }
                    }
                    false
                }
                if (tab.isRequired) {
                    actionBadge.setMode(ActionBadgeView.Mode.LOCKED, enabled = false)
                } else {
                    actionBadge.setMode(ActionBadgeView.Mode.REMOVE, enabled = actionEnabled)
                }
                actionBadge.setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onAction?.invoke()
                }
            } else {
                dragHandle.visibility = View.GONE
                dragHandle.setOnTouchListener(null)
                actionBadge.setMode(ActionBadgeView.Mode.ADD, enabled = actionEnabled)
                actionBadge.setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onAction?.invoke()
                }
            }
            updateColors()
        }

        override fun onDraw(canvas: Canvas) {
            if (needDivider) {
                val left = (row.left + textColumn.left).toFloat().coerceAtLeast(dp(64f).toFloat())
                canvas.drawLine(left, measuredHeight - 1f, measuredWidth.toFloat(), measuredHeight - 1f, Theme.dividerPaint)
            }
        }
    }

    class NavTabRow : UItem.UItemFactory<NavTabCell>() {
        override fun createView(
            context: Context,
            listView: RecyclerListView,
            currentAccount: Int,
            classGuid: Int,
            resourcesProvider: Theme.ResourcesProvider?,
        ): NavTabCell = NavTabCell(context, resourcesProvider)

        @Suppress("UNCHECKED_CAST")
        override fun bindView(
            view: View,
            item: UItem,
            divider: Boolean,
            adapter: UniversalAdapter,
            listView: UniversalRecyclerView,
        ) {
            val cell = view as NavTabCell
            val tab = item.`object` as? NavTab ?: return
            val onAction = item.object2 as? (() -> Unit)
            cell.bind(
                tab = tab,
                active = item.checked,
                actionEnabled = item.intValue != 0,
                divider = divider,
                listView = listView,
                onAction = onAction,
            )
        }

        override fun isClickable(): Boolean = true
        override fun equals(a: UItem, b: UItem): Boolean = a.id == b.id && a.checked == b.checked
        override fun contentsEquals(a: UItem, b: UItem): Boolean =
            a.id == b.id && a.checked == b.checked && a.intValue == b.intValue

        companion object {
            init {
                setup(NavTabRow())
            }

            fun of(
                tab: NavTab,
                active: Boolean,
                actionEnabled: Boolean,
                onAction: () -> Unit,
            ): UItem = UItem.ofFactory(NavTabRow::class.java).apply {
                id = tab.ordinal + 100
                `object` = tab
                object2 = onAction
                checked = active
                enabled = true
                intValue = if (actionEnabled) 1 else 0
                reordering = active
            }
        }
    }

    companion object {
        private const val ID_PREVIEW = 1
        private const val ID_SHOW_LABELS = 2
        private const val ID_RESET = 3
    }
}
