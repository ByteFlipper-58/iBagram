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
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.AndroidUtilities.dpf2
import org.telegram.messenger.LocaleController
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.ActionBar.ThemeBind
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
 * - Drag-and-drop reordering of active tabs (2..5) clamped strictly within the active tabs card.
 * - Adding and removing tabs from all 8 destinations (News, Chats, Clips, Contacts, Calls, Saved Messages, Settings, Profile).
 */
class IBagramNavBarSettingsActivity : UniversalFragment() {

    private var activeTabs = ArrayList<NavTab>()
    private var showLabels = true
    private var reorderSectionId = -1
    private var previewView: NavBarPreviewView? = null
    private var isDraggingActiveTab = false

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
        ThemeBind.backgroundColor(contentView, Theme.key_windowBackgroundGray)
        listView.setSections()
        listView.addItemDecoration(ActiveSectionDragBackdropDecoration())
        listView.adapter.listenReorder { id, reorderedItems ->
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
        val boundedHelper = ItemTouchHelper(BoundedNavReorderCallback())
        boundedHelper.attachToRecyclerView(listView)
        listView.itemTouchHelper = boundedHelper
        listView.allowReorder(true)
        return fragmentView
    }

    override fun getListViewForSimpleGlass(): RecyclerListView = listView

    @Suppress("OVERRIDE_DEPRECATION")
    override fun isSupportEdgeToEdge(): Boolean = true

    override fun getTitle(): CharSequence = getString(R.string.IBagramNavBarTitle)

    private fun findActiveSectionPositionRange(): IntRange? {
        val adapter = listView?.adapter ?: return null
        if (reorderSectionId < 0) return null
        var first = -1
        var last = -1
        for (i in 0 until adapter.itemCount) {
            if (adapter.getReorderSectionId(i) == reorderSectionId) {
                if (first < 0) first = i
                last = i
            }
        }
        return if (first >= 0 && last >= first) first..last else null
    }

    private fun computeActiveSectionBounds(rv: RecyclerView): Pair<Float, Float>? {
        val range = findActiveSectionPositionRange() ?: return null
        val lm = rv.layoutManager
        val firstView = lm?.findViewByPosition(range.first)
        val lastView = lm?.findViewByPosition(range.last)
        var minTop = firstView?.top?.toFloat() ?: Float.MAX_VALUE
        var maxBottom = lastView?.bottom?.toFloat() ?: Float.MIN_VALUE
        if (minTop == Float.MAX_VALUE || maxBottom == Float.MIN_VALUE) {
            for (i in 0 until rv.childCount) {
                val child = rv.getChildAt(i)
                val pos = rv.getChildAdapterPosition(child)
                if (pos in range) {
                    if (child.top < minTop) minTop = child.top.toFloat()
                    if (child.bottom > maxBottom) maxBottom = child.bottom.toFloat()
                }
            }
        }
        if (minTop >= maxBottom) return null
        return minTop to maxBottom
    }

    private fun computeActiveCardBounds(rv: RecyclerView): Pair<Float, Float>? {
        val range = findActiveSectionPositionRange() ?: return null
        val sectionBounds = computeActiveSectionBounds(rv) ?: return null
        val headerView = if (range.first > 0) rv.layoutManager?.findViewByPosition(range.first - 1) else null
        val cardTop = if (headerView != null) minOf(headerView.top.toFloat(), sectionBounds.first) else sectionBounds.first
        return cardTop to sectionBounds.second
    }

    /**
     * Keeps the Active Tabs rounded card solid and unbroken behind rows while dragging,
     * preventing RecyclerListView's dynamic section bounds from shrinking or exposing black gaps.
     */
    private inner class ActiveSectionDragBackdropDecoration : RecyclerView.ItemDecoration() {
        private val rect = RectF()

        override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            if (!isDraggingActiveTab) return
            val bounds = computeActiveCardBounds(parent) ?: return
            val inset = dp(12f).toFloat()
            rect.set(
                parent.paddingLeft + inset,
                bounds.first,
                parent.width - parent.paddingRight - inset,
                bounds.second,
            )
            if (rect.width() <= 0f || rect.height() <= 0f) return
            val radius = dp(16f).toFloat()
            RecyclerListView.drawBackgroundRect(c, rect, radius, radius, 1f, resourceProvider)
        }
    }

    private inner class BoundedNavReorderCallback : ItemTouchHelper.Callback() {

        override fun isLongPressDragEnabled(): Boolean = true

        override fun isItemViewSwipeEnabled(): Boolean = false

        override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
            val pos = viewHolder.adapterPosition
            val adapter = listView?.adapter
            return if (
                pos != RecyclerView.NO_POSITION &&
                adapter != null &&
                adapter.isReorderItem(pos) &&
                adapter.getReorderSectionId(pos) == reorderSectionId
            ) {
                makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
            } else {
                makeMovementFlags(0, 0)
            }
        }

        override fun canDropOver(
            recyclerView: RecyclerView,
            current: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder,
        ): Boolean {
            val adapter = listView?.adapter ?: return false
            val fromPos = current.adapterPosition
            val toPos = target.adapterPosition
            if (fromPos == RecyclerView.NO_POSITION || toPos == RecyclerView.NO_POSITION) return false
            return adapter.isReorderItem(fromPos) &&
                adapter.isReorderItem(toPos) &&
                adapter.getReorderSectionId(fromPos) == reorderSectionId &&
                adapter.getReorderSectionId(toPos) == reorderSectionId
        }

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder,
        ): Boolean {
            val adapter = listView?.adapter ?: return false
            val fromPos = viewHolder.adapterPosition
            val toPos = target.adapterPosition
            if (fromPos == RecyclerView.NO_POSITION || toPos == RecyclerView.NO_POSITION) return false
            if (!adapter.isReorderItem(fromPos) ||
                adapter.getReorderSectionId(fromPos) != reorderSectionId ||
                adapter.getReorderSectionId(toPos) != reorderSectionId
            ) {
                return false
            }
            adapter.swapElements(fromPos, toPos)
            viewHolder.itemView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            recyclerView.invalidate()
            return true
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

        override fun interpolateOutOfBoundsScroll(
            recyclerView: RecyclerView,
            viewSize: Int,
            viewSizeOutOfBounds: Int,
            totalSize: Int,
            msSinceStartScroll: Long,
        ): Int = 0

        override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
            if (viewHolder != null) {
                listView?.hideSelector(false)
            }
            if (actionState == ItemTouchHelper.ACTION_STATE_IDLE) {
                listView?.adapter?.reorderDone()
            } else if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                listView?.cancelClickRunnables(false)
                isDraggingActiveTab = true
                (viewHolder.itemView as? NavTabCell)?.setDragging(true)
                viewHolder.itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                listView?.invalidate()
            }
            super.onSelectedChanged(viewHolder, actionState)
        }

        override fun onChildDraw(
            c: Canvas,
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            dX: Float,
            dY: Float,
            actionState: Int,
            isCurrentlyActive: Boolean,
        ) {
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                val bounds = computeActiveSectionBounds(recyclerView)
                val clampedDy = if (bounds != null) {
                    val itemTop = viewHolder.itemView.top.toFloat()
                    val itemHeight = viewHolder.itemView.height.toFloat()
                    val minDy = bounds.first - itemTop
                    val maxDy = (bounds.second - itemHeight) - itemTop
                    dY.coerceIn(minOf(minDy, maxDy), maxOf(minDy, maxDy))
                } else {
                    0f
                }
                super.onChildDraw(c, recyclerView, viewHolder, 0f, clampedDy, actionState, isCurrentlyActive)
                recyclerView.invalidate()
                return
            }
            super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
        }

        override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
            super.clearView(recyclerView, viewHolder)
            viewHolder.itemView.translationX = 0f
            viewHolder.itemView.translationY = 0f
            (viewHolder.itemView as? NavTabCell)?.setDragging(false)
            isDraggingActiveTab = false
            recyclerView.invalidateItemDecorations()
            recyclerView.invalidate()
        }
    }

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
        private var dragging = false
        private val dragBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val dragStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpf2(0.75f)
        }
        private val dragRect = RectF()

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

        fun setDragging(isDragging: Boolean) {
            if (dragging == isDragging) return
            dragging = isDragging
            elevation = if (isDragging) dp(4f).toFloat() else 0f
            translationZ = if (isDragging) dp(2f).toFloat() else 0f
            invalidate()
        }

        override fun updateColors() {
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider))
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider))
            dragHandle.colorFilter = PorterDuffColorFilter(Theme.getColor(Theme.key_stickers_menu, resourcesProvider), PorterDuff.Mode.SRC_IN)
            val isDark = resourcesProvider?.isDark ?: Theme.isCurrentThemeDark()
            val cardBg = Theme.getColor(Theme.key_windowBackgroundWhite, resourcesProvider)
            dragBgPaint.color = if (isDark) {
                ColorUtils.blendARGB(cardBg, Color.WHITE, 0.08f)
            } else {
                ColorUtils.blendARGB(cardBg, Color.BLACK, 0.025f)
            }
            dragStrokePaint.color = if (isDark) 0x22FFFFFF else 0x16000000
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
            val hadDivider = needDivider
            needDivider = divider
            if (!active && dragging) {
                setDragging(false)
            }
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
            if (hadTwoLines != twoLines || hadDivider != needDivider) {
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
            if (dragging) {
                val insetH = dpf2(2f)
                val insetV = dpf2(1f)
                dragRect.set(insetH, insetV, measuredWidth - insetH, measuredHeight - insetV)
                val r = dp(14f).toFloat()
                canvas.drawRoundRect(dragRect, r, r, dragBgPaint)
                canvas.drawRoundRect(dragRect, r, r, dragStrokePaint)
            } else if (needDivider) {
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
