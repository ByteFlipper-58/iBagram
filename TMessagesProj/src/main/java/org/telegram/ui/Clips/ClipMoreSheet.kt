package org.telegram.ui.Clips

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.Layout
import android.text.TextUtils
import android.text.TextWatcher
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.BottomSheet
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.ShareDialogCell
import org.telegram.ui.Components.CubicBezierInterpolator
import org.telegram.ui.Components.EditTextBoldCursor
import org.telegram.ui.Components.FragmentSearchField
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.ScaleStateListAnimator
import java.util.Locale

/**
 * Native Telegram-styled bottom sheet for Clips ("..."):
 * - Uses Telegram's active theme colors (same palette as standard Telegram sheets),
 *   FragmentSearchField, ShareDialogCell, and ShareAlert-style comment composer.
 * - Anchored flush to the bottom edge with 28dp rounded top corners.
 * - Top header: Search (left), plain title text "Send" (center), Close X (right).
 * - Middle row: horizontal ShareDialogCell contacts & chats with multi-select.
 * - Comment composer: reveals smoothly when recipients are chosen so the user can add a caption and send.
 * - Bottom row: horizontal action tiles with Save Video to gallery and balanced, non-truncating labels.
 */
class ClipMoreSheet(
    context: Context,
    account: Int,
    private var autoScrollEnabled: Boolean,
    private val clearModeEnabled: Boolean,
    resourcesProvider: Theme.ResourcesProvider? = null,
    private val sheetDelegate: Delegate,
) : BottomSheet(context, true, resourcesProvider) {

    interface Delegate {
        fun onSendToDialogs(dialogIds: ArrayList<Long>, comment: String?)
        fun onSaveVideo()
        fun onCopyLink()
        fun onWatchInChats()
        fun onGoToPost()
        fun onInteresting()
        fun onNotInterested()
        fun onToggleAutoScroll(): Boolean
        fun onToggleClearMode()
        fun onReport()
    }

    private data class ActionTile(
        val iconRes: Int,
        val label: String,
        var active: Boolean = false,
        val destructive: Boolean = false,
        var onClick: (() -> Unit)? = null,
    )

    private val allDialogs = ClipsShareDialogsHelper.getShareableDialogs(account, usersOnly = false, maxCount = 80)
    private val filteredDialogs = ArrayList<Long>(allDialogs)
    private val selectedDialogIds = LinkedHashSet<Long>()

    private val cardContainer: LinearLayout
    private val normalHeader: FrameLayout
    private val searchHeader: LinearLayout
    private val searchField: FragmentSearchField
    private val headerTitleView: TextView
    private val commentRow: LinearLayout
    private val commentEdit: EditTextBoldCursor
    private val commentSendButton: ImageView
    private val emptySearchText: TextView
    private val contactsAdapter: ContactsAdapter
    private val actionsAdapter: ActionsAdapter

    private var searchActive = false

    private val dialogBgColor: Int
        get() = getThemedColor(Theme.key_dialogBackground)

    private val isLightSheet: Boolean
        get() = AndroidUtilities.computePerceivedBrightness(dialogBgColor) > 0.721f

    private val primaryTextColor: Int
        get() = getThemedColor(Theme.key_dialogTextBlack)

    private val secondaryTextColor: Int
        get() = getThemedColor(Theme.key_dialogTextGray2)

    private val accentColor: Int
        get() = getThemedColor(Theme.key_featuredStickers_addButton)

    private val accentTextColor: Int
        get() = getThemedColor(Theme.key_featuredStickers_buttonText)

    private val chipBgColor: Int
        get() = ColorUtils.setAlphaComponent(primaryTextColor, if (isLightSheet) 16 else 24)

    private val selectorColor: Int
        get() = getThemedColor(Theme.key_listSelector)

    private val destructiveColor: Int
        get() = getThemedColor(Theme.key_text_RedBold)

    init {
        this.currentAccount = account
        backgroundPaddingLeft = 0
        backgroundPaddingTop = 0
        setApplyTopPadding(false)
        setApplyBottomPadding(false)
        useBackgroundTopPadding = false
        drawNavigationBar = false
        drawDoubleNavigationBar = false
        doNotOverlayNavigationBar = true
        behindKeyboardColorKey = -1
        behindKeyboardColor = Color.TRANSPARENT
        navBarColorKey = -1
        navBarColor = Color.TRANSPARENT
        setOverlayNavBarColor(Color.TRANSPARENT)
        setBackgroundColor(Color.TRANSPARENT)
        smoothKeyboardAnimationEnabled = true

        val cornerPx = dp(SHEET_CORNER_RADIUS_DP).toFloat()
        cardContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(0, dp(8), 0, dp(10))
            background = GradientDrawable().apply {
                setColor(dialogBgColor)
                cornerRadii = floatArrayOf(cornerPx, cornerPx, cornerPx, cornerPx, 0f, 0f, 0f, 0f)
            }
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height + cornerPx.toInt(), cornerPx)
                }
            }
        }

        // Native Telegram sheet grabber pill
        val grabber = View(context).apply {
            background = GradientDrawable().apply {
                setColor(getThemedColor(Theme.key_sheet_scrollUp))
                cornerRadius = dp(2f).toFloat()
            }
        }
        cardContainer.addView(grabber, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 8))

        // Header container: normal header (Search | plain title "Send" | Close) or inline Telegram FragmentSearchField
        val headerContainer = FrameLayout(context).apply {
            setPadding(dp(14), 0, dp(14), 0)
        }

        normalHeader = FrameLayout(context)

        val searchButton = createHeaderCircleButton(context, R.drawable.msg_search, 20).apply {
            setOnClickListener {
                ClipsGlass.performHaptic(it, false)
                setSearchActive(true)
            }
        }
        normalHeader.addView(searchButton, LayoutHelper.createFrame(36, 36, Gravity.LEFT or Gravity.CENTER_VERTICAL))

        headerTitleView = TextView(context).apply {
            text = LocaleController.getString(R.string.Send)
            setTextColor(primaryTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            typeface = AndroidUtilities.bold()
            gravity = Gravity.CENTER
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        normalHeader.addView(
            headerTitleView,
            LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.CENTER, 48f, 0f, 48f, 0f),
        )

        val closeButton = createHeaderCircleButton(context, R.drawable.clips_close_24, 18).apply {
            setOnClickListener {
                ClipsGlass.performHaptic(it, false)
                dismiss()
            }
        }
        normalHeader.addView(closeButton, LayoutHelper.createFrame(36, 36, Gravity.RIGHT or Gravity.CENTER_VERTICAL))
        headerContainer.addView(normalHeader, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 40, Gravity.CENTER_VERTICAL))

        searchHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }

        searchField = FragmentSearchField(context, this.resourcesProvider).apply {
            editText.hint = LocaleController.getString(R.string.ShareSendTo)
            editText.imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            editText.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    filterDialogs(s?.toString().orEmpty())
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            editText.setOnEditorActionListener { _, _, _ ->
                AndroidUtilities.hideKeyboard(editText)
                false
            }
            setCloseButtonOnClickListener {
                if (editText.length() > 0) {
                    editText.setText("")
                } else {
                    setSearchActive(false)
                }
            }
        }
        searchHeader.addView(searchField, LayoutHelper.createLinear(0, 40, 1f, Gravity.CENTER_VERTICAL))

        val exitSearchButton = createHeaderCircleButton(context, R.drawable.clips_close_24, 17).apply {
            setOnClickListener {
                ClipsGlass.performHaptic(it, false)
                setSearchActive(false)
            }
        }
        searchHeader.addView(exitSearchButton, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 8, 0, 0, 0))
        headerContainer.addView(searchHeader, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 42, Gravity.CENTER_VERTICAL))

        cardContainer.addView(headerContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46))

        // Middle row: horizontal native Telegram ShareDialogCell contacts & chats
        val contactsContainer = FrameLayout(context)
        contactsAdapter = ContactsAdapter()

        val contactsList = RecyclerListView(context, this.resourcesProvider).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setSelectorDrawableColor(0)
            setInstantClick(true)
            adapter = contactsAdapter
            setOnItemClickListener { view, position ->
                if (position !in filteredDialogs.indices) return@setOnItemClickListener
                val dialogId = filteredDialogs[position]
                val nowSelected = if (selectedDialogIds.contains(dialogId)) {
                    selectedDialogIds.remove(dialogId)
                    false
                } else {
                    selectedDialogIds.add(dialogId)
                    true
                }
                ClipsGlass.performHaptic(view, false)
                (view as? ShareDialogCell)?.setChecked(nowSelected, true)
                updateSelectionUi(animated = true)
            }
        }
        contactsContainer.addView(contactsList, LayoutHelper.createFrameMatchParent())

        emptySearchText = TextView(context).apply {
            text = LocaleController.getString(R.string.ClipsSheetNoResults)
            setTextColor(secondaryTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        contactsContainer.addView(emptySearchText, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER))
        cardContainer.addView(contactsContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 108, 0f, 4f, 0f, 2f))

        // Native-styled comment / caption composer (reveals smoothly when >= 1 contact is selected)
        commentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(6))
            visibility = View.GONE
        }

        val commentPill = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(getThemedColor(Theme.key_dialogSearchBackground))
                cornerRadius = dp(20f).toFloat()
            }
            setPadding(dp(14), 0, dp(14), 0)
        }

        commentEdit = EditTextBoldCursor(context).apply {
            background = null
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(primaryTextColor)
            setCursorColor(primaryTextColor)
            setCursorSize(dp(18))
            setCursorWidth(1.5f)
            setHintTextColor(getThemedColor(Theme.key_dialogSearchHint))
            hint = LocaleController.getString(R.string.ShareComment)
            maxLines = 3
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            gravity = Gravity.CENTER_VERTICAL or (if (LocaleController.isRTL) Gravity.RIGHT else Gravity.LEFT)
            setPadding(0, dp(8), 0, dp(8))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND && selectedDialogIds.isNotEmpty()) {
                    handleSendClick()
                    true
                } else {
                    false
                }
            }
        }
        commentPill.addView(commentEdit, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL))
        commentRow.addView(commentPill, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL))

        commentSendButton = ImageView(context).apply {
            setImageResource(R.drawable.send_plane_24)
            colorFilter = PorterDuffColorFilter(accentTextColor, PorterDuff.Mode.SRC_IN)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9), dp(9), dp(8), dp(9))
            background = Theme.createSimpleSelectorCircleDrawable(dp(40), accentColor, ColorUtils.setAlphaComponent(Color.WHITE, 45))
            ScaleStateListAnimator.apply(this, 0.08f, 1.25f)
            setOnClickListener { handleSendClick() }
        }
        commentRow.addView(commentSendButton, LayoutHelper.createLinear(40, 40, Gravity.CENTER_VERTICAL, 8, 0, 0, 0))
        cardContainer.addView(commentRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

        // Native Telegram hairline divider
        val divider = View(context).apply {
            setBackgroundColor(getThemedColor(Theme.key_dialogShadowLine))
        }
        cardContainer.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, maxOf(1, AndroidUtilities.getShadowHeight()), 16f, 4f, 16f, 10f))

        // Bottom row: horizontal actions carousel with generous tile width so every label fits cleanly
        val actionTiles = buildActions()
        actionsAdapter = ActionsAdapter(actionTiles)
        val actionsList = RecyclerListView(context, this.resourcesProvider).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(dp(8), 0, dp(8), dp(4))
            setSelectorDrawableColor(0)
            setInstantClick(true)
            adapter = actionsAdapter
            setOnItemClickListener { view, position ->
                if (position !in actionTiles.indices) return@setOnItemClickListener
                ClipsGlass.performHaptic(view, false)
                actionTiles[position].onClick?.invoke()
            }
        }
        cardContainer.addView(actionsList, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 94))

        // Floating wrapper that keeps the 4-corner rounded sheet cleanly above the navigation bar or keyboard
        val floatingWrapper = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val desiredBottomPad = dp(10) + if (keyboardHeight > 0) 0 else getBottomInset()
                if (cardContainer.paddingBottom != desiredBottomPad) {
                    cardContainer.setPadding(0, dp(8), 0, desiredBottomPad)
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            clipChildren = false
            clipToPadding = false
            addView(
                cardContainer,
                LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.BOTTOM, 0f, 0f, 0f, 0f),
            )
        }

        updateSelectionUi(animated = false)
        setCustomView(floatingWrapper)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Strip BottomSheet's default flat-bottom 9-patch shadow so the 4-corner rounded card floats cleanly
        backgroundPaddingLeft = 0
        backgroundPaddingTop = 0
        containerView?.apply {
            background = null
            setPadding(0, 0, 0, 0)
            clipChildren = false
            clipToPadding = false
        }
        container?.clipChildren = false
    }

    private fun createHeaderCircleButton(context: Context, iconRes: Int, iconSizeDp: Int): FrameLayout =
        FrameLayout(context).apply {
            background = Theme.createSimpleSelectorCircleDrawable(dp(36), chipBgColor, selectorColor)
            ScaleStateListAnimator.apply(this, 0.08f, 1.25f)
            addView(
                ImageView(context).apply {
                    setImageResource(iconRes)
                    colorFilter = PorterDuffColorFilter(primaryTextColor, PorterDuff.Mode.SRC_IN)
                },
                LayoutHelper.createFrame(iconSizeDp, iconSizeDp, Gravity.CENTER),
            )
        }

    private fun setSearchActive(active: Boolean) {
        if (searchActive == active) return
        searchActive = active
        if (active) {
            normalHeader.visibility = View.GONE
            searchHeader.visibility = View.VISIBLE
            searchHeader.alpha = 0f
            searchHeader.animate().alpha(1f).setDuration(160).start()
            searchField.editText.requestFocus()
            AndroidUtilities.showKeyboard(searchField.editText)
        } else {
            AndroidUtilities.hideKeyboard(searchField.editText)
            searchField.editText.setText("")
            searchHeader.visibility = View.GONE
            normalHeader.visibility = View.VISIBLE
            normalHeader.alpha = 0f
            normalHeader.animate().alpha(1f).setDuration(160).start()
        }
    }

    private fun filterDialogs(rawQuery: String) {
        val q = rawQuery.trim().lowercase(Locale.getDefault())
        filteredDialogs.clear()
        if (q.isEmpty()) {
            filteredDialogs.addAll(allDialogs)
        } else {
            for (did in allDialogs) {
                if (ClipsShareDialogsHelper.matchesQuery(currentAccount, did, q)) {
                    filteredDialogs.add(did)
                }
            }
        }
        contactsAdapter.notifyDataSetChanged()
        emptySearchText.visibility = if (filteredDialogs.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun updateSelectionUi(animated: Boolean) {
        val count = selectedDialogIds.size
        val baseSend = LocaleController.getString(R.string.Send)
        headerTitleView.text = if (count > 1) "$baseSend · $count" else baseSend

        val shouldShowComment = count > 0
        val desiredVis = if (shouldShowComment) View.VISIBLE else View.GONE
        if (commentRow.visibility != desiredVis) {
            if (animated) {
                TransitionManager.beginDelayedTransition(
                    cardContainer,
                    AutoTransition().setDuration(200).setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT),
                )
            }
            commentRow.visibility = desiredVis
            if (!shouldShowComment) {
                AndroidUtilities.hideKeyboard(commentEdit)
            }
        }
    }

    private fun handleSendClick() {
        if (selectedDialogIds.isEmpty()) return
        AndroidUtilities.hideKeyboard(searchField.editText)
        AndroidUtilities.hideKeyboard(commentEdit)
        ClipsGlass.performHaptic(commentSendButton, true)
        val targets = ArrayList(selectedDialogIds)
        val comment = commentEdit.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        dismiss()
        sheetDelegate.onSendToDialogs(targets, comment)
    }

    private fun buildActions(): ArrayList<ActionTile> {
        val list = ArrayList<ActionTile>()
        list.add(ActionTile(R.drawable.msg_download, LocaleController.getString(R.string.ClipsSheetSaveVideo)) {
            dismiss()
            sheetDelegate.onSaveVideo()
        })
        list.add(ActionTile(R.drawable.msg_link2, LocaleController.getString(R.string.ClipsSheetCopyLink)) {
            dismiss()
            sheetDelegate.onCopyLink()
        })
        list.add(ActionTile(R.drawable.menu_video_pip, LocaleController.getString(R.string.ClipsSheetPip)) {
            dismiss()
            sheetDelegate.onWatchInChats()
        })
        list.add(ActionTile(R.drawable.msg_message, LocaleController.getString(R.string.ClipsSheetGoToPost)) {
            dismiss()
            sheetDelegate.onGoToPost()
        })
        list.add(ActionTile(R.drawable.msg_rate_up, LocaleController.getString(R.string.ClipsInteresting)) {
            dismiss()
            sheetDelegate.onInteresting()
        })
        list.add(ActionTile(R.drawable.msg_rate_down, LocaleController.getString(R.string.ClipsNotInterested)) {
            dismiss()
            sheetDelegate.onNotInterested()
        })
        val autoScrollTile = ActionTile(
            iconRes = R.drawable.clips_autoscroll_24,
            label = LocaleController.getString(R.string.ClipsSheetAutoScroll),
            active = autoScrollEnabled,
        )
        autoScrollTile.onClick = {
            autoScrollEnabled = sheetDelegate.onToggleAutoScroll()
            autoScrollTile.active = autoScrollEnabled
            actionsAdapter.notifyDataSetChanged()
        }
        list.add(autoScrollTile)
        list.add(ActionTile(R.drawable.msg_views, LocaleController.getString(R.string.ClipsClearMode), active = clearModeEnabled) {
            dismiss()
            sheetDelegate.onToggleClearMode()
        })
        list.add(ActionTile(R.drawable.msg_report, LocaleController.getString(R.string.ReportChat), destructive = true) {
            dismiss()
            sheetDelegate.onReport()
        })
        return list
    }

    override fun dismiss() {
        AndroidUtilities.hideKeyboard(searchField.editText)
        AndroidUtilities.hideKeyboard(commentEdit)
        super.dismiss()
    }

    private inner class ContactsAdapter : RecyclerListView.SelectionAdapter() {

        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean = true

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val cell = ShareDialogCell(parent.context, ShareDialogCell.TYPE_SHARE, resourcesProvider).apply {
                layoutParams = RecyclerView.LayoutParams(dp(82), dp(103))
            }
            return RecyclerListView.Holder(cell)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val dialogId = filteredDialogs[position]
            val cell = holder.itemView as ShareDialogCell
            cell.setDialog(dialogId, selectedDialogIds.contains(dialogId), null)
        }

        override fun getItemCount(): Int = filteredDialogs.size
    }

    private inner class ActionsAdapter(private val actions: List<ActionTile>) :
        RecyclerListView.SelectionAdapter() {

        override fun isEnabled(holder: RecyclerView.ViewHolder): Boolean = true

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            val item = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = RecyclerView.LayoutParams(dp(88), ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(dp(2), 0, dp(2), 0)
                ScaleStateListAnimator.apply(this, 0.06f, 1.25f)
            }

            val iconCircle = FrameLayout(ctx).apply {
                isDuplicateParentStateEnabled = true
            }
            val icon = ImageView(ctx)
            iconCircle.addView(icon, LayoutHelper.createFrame(24, 24, Gravity.CENTER))
            item.addView(iconCircle, LayoutHelper.createLinear(50, 50, Gravity.CENTER_HORIZONTAL))

            val label = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                gravity = Gravity.CENTER_HORIZONTAL
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(dp(1f).toFloat(), 1f)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    breakStrategy = Layout.BREAK_STRATEGY_BALANCED
                    hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
                }
            }
            item.addView(label, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 6, 0, 0))
            return ActionHolder(item, iconCircle, icon, label)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val actionHolder = holder as ActionHolder
            val tile = actions[position]
            actionHolder.icon.setImageResource(tile.iconRes)
            actionHolder.label.text = tile.label

            val bgColor: Int
            val iconTint: Int
            val textTint: Int
            when {
                tile.destructive -> {
                    bgColor = ColorUtils.setAlphaComponent(destructiveColor, if (isLightSheet) 26 else 38)
                    iconTint = destructiveColor
                    textTint = destructiveColor
                }
                tile.active -> {
                    bgColor = accentColor
                    iconTint = accentTextColor
                    textTint = primaryTextColor
                }
                else -> {
                    bgColor = chipBgColor
                    iconTint = primaryTextColor
                    textTint = secondaryTextColor
                }
            }
            actionHolder.iconCircle.background = Theme.createSimpleSelectorCircleDrawable(dp(50), bgColor, selectorColor)
            actionHolder.icon.colorFilter = PorterDuffColorFilter(iconTint, PorterDuff.Mode.SRC_IN)
            actionHolder.label.setTextColor(textTint)
        }

        override fun getItemCount(): Int = actions.size

        inner class ActionHolder(
            itemView: View,
            val iconCircle: FrameLayout,
            val icon: ImageView,
            val label: TextView,
        ) : RecyclerView.ViewHolder(itemView)
    }

    companion object {
        private const val SHEET_CORNER_RADIUS_DP = 28
    }
}
