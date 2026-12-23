package org.telegram.ui.Clips

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import org.telegram.messenger.Emoji
import org.telegram.messenger.R

/**
 * Unified full-screen overlay hosting ClipQuickSelectorDrawable for both
 * Heart long-press quick reactions and Share long-press quick contacts.
 */
class ClipQuickSelectorOverlay(context: Context) : View(context) {

    interface Listener {
        fun onReactionPicked(item: ClipItem, pageView: ClipPageView, emoji: String, impactX: Float, impactY: Float)
        fun onQuickSharePicked(item: ClipItem, pageView: ClipPageView, dialogId: Long)
    }

    private val tmpCoords = IntArray(2)
    private var activeDrawable: ClipQuickSelectorDrawable? = null
    private var closingDrawable: ClipQuickSelectorDrawable? = null
    private var listener: Listener? = null

    private var tapMode = false
    private var startRawX = 0f
    private var startRawY = 0f
    private var userMovedAwayFromAnchor = false

    val isActive: Boolean
        get() = activeDrawable?.isActive == true

    fun setListener(listener: Listener?) {
        this.listener = listener
    }

    fun openReactions(item: ClipItem, pageView: ClipPageView, heartAnchor: View, emojis: Array<String>) {
        dismissImmediate()
        val chosen = item.chosenReactionEmoji
        val isCustom = !chosen.isNullOrEmpty() && !ClipItem.isHeartEmoji(chosen)
        val anchorIcon: Drawable? = if (isCustom) {
            Emoji.getEmojiDrawable(chosen) ?: buildHeartDrawable(true)
        } else {
            buildHeartDrawable(!chosen.isNullOrEmpty())
        }
        val cells = emojis.map { emoji ->
            ClipQuickSelectorDrawable.EmojiSlotCell(emoji, ClipItem.isSameEmoji(emoji, chosen))
        }
        openInternal(
            anchorView = heartAnchor,
            anchorIcon = anchorIcon,
            setAnchorHidden = { pageView.setLikeButtonHiddenForQuickReaction(it) },
            itemRadiusDp = ClipQuickSelectorDrawable.REACTION_ITEM_RADIUS_DP,
            gapDp = 8,
            paddingHDp = 10,
            paddingVDp = 8,
            cells = cells,
            onCommit = { idx, impactX, impactY ->
                listener?.onReactionPicked(item, pageView, emojis[idx], impactX, impactY)
            },
        )
    }

    fun openQuickShare(currentAccount: Int, item: ClipItem, pageView: ClipPageView, shareAnchor: View) {
        dismissImmediate()
        val dialogs = ClipsShareDialogsHelper.getShareableDialogs(currentAccount, usersOnly = true, maxCount = 5)
        if (dialogs.isEmpty()) return

        val shareIcon = ContextCompat.getDrawable(context, R.drawable.clips_share_28)?.mutate()?.apply {
            colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
        }
        val cells = dialogs.map { dialogId ->
            ClipQuickSelectorDrawable.ContactSlotCell(this, currentAccount, dialogId)
        }
        openInternal(
            anchorView = shareAnchor,
            anchorIcon = shareIcon,
            setAnchorHidden = { pageView.setShareButtonHiddenForQuickShare(it) },
            itemRadiusDp = ClipQuickSelectorDrawable.SHARE_AVATAR_RADIUS_DP,
            gapDp = 10,
            paddingHDp = 9,
            paddingVDp = 7,
            cells = cells,
            onCommit = { idx, _, _ ->
                listener?.onQuickSharePicked(item, pageView, dialogs[idx])
            },
        )
    }

    private fun openInternal(
        anchorView: View,
        anchorIcon: Drawable?,
        setAnchorHidden: (Boolean) -> Unit,
        itemRadiusDp: Int,
        gapDp: Int,
        paddingHDp: Int,
        paddingVDp: Int,
        cells: List<ClipQuickSelectorDrawable.SlotCell>,
        onCommit: (Int, Float, Float) -> Unit,
    ) {
        tapMode = false
        userMovedAwayFromAnchor = false
        anchorView.getLocationOnScreen(tmpCoords)
        startRawX = tmpCoords[0] + anchorView.width / 2f
        startRawY = tmpCoords[1] + anchorView.height / 2f

        var created: ClipQuickSelectorDrawable? = null
        val drawable = ClipQuickSelectorDrawable(
            parent = this,
            anchorView = anchorView,
            anchorIconDrawable = anchorIcon,
            setAnchorHidden = setAnchorHidden,
            itemRadiusDp = itemRadiusDp,
            gapDp = gapDp,
            paddingHDp = paddingHDp,
            paddingVDp = paddingVDp,
            cells = cells,
            onCommitSelection = onCommit,
            onFinish = {
                created?.let { finished ->
                    finished.destroy()
                    if (activeDrawable === finished) {
                        activeDrawable = null
                        tapMode = false
                    }
                    if (closingDrawable === finished) {
                        closingDrawable = null
                    }
                    invalidate()
                }
            },
        )
        created = drawable
        drawable.setBounds(0, 0, measuredWidth, measuredHeight)
        drawable.callback = this
        activeDrawable = drawable
        invalidate()
    }

    private fun buildHeartDrawable(liked: Boolean): Drawable? =
        ContextCompat.getDrawable(context, R.drawable.clips_heart_28)?.mutate()?.apply {
            colorFilter = PorterDuffColorFilter(if (liked) 0xFFFF375F.toInt() else Color.WHITE, PorterDuff.Mode.SRC_IN)
        }

    fun onDragMove(rawX: Float, rawY: Float) {
        val active = activeDrawable ?: return
        if (!active.isActive) return
        val dx = rawX - startRawX
        val dy = rawY - startRawY
        if (dx * dx + dy * dy > dp(42) * dp(42)) userMovedAwayFromAnchor = true
        getLocationOnScreen(tmpCoords)
        active.onTouchMoveLocal(rawX - tmpCoords[0], rawY - tmpCoords[1])
    }

    fun onDragEnd(rawX: Float, rawY: Float, canceled: Boolean) {
        val active = activeDrawable ?: return
        if (!active.isActive) return
        if (canceled) {
            closeActive(false)
            return
        }
        getLocationOnScreen(tmpCoords)
        active.onTouchMoveLocal(rawX - tmpCoords[0], rawY - tmpCoords[1])
        when {
            active.selectedIndex != -1 -> closeActive(true)
            !userMovedAwayFromAnchor -> {
                tapMode = true
                invalidate()
            }
            else -> closeActive(false)
        }
    }

    fun dismiss() {
        if (activeDrawable?.isActive == true) closeActive(false)
    }

    fun dismissImmediate() {
        tapMode = false
        activeDrawable?.destroy()
        activeDrawable = null
        closingDrawable?.destroy()
        closingDrawable = null
        invalidate()
    }

    private fun closeActive(commitSelection: Boolean) {
        val active = activeDrawable ?: return
        closingDrawable?.destroy()
        closingDrawable = active
        activeDrawable = null
        tapMode = false
        active.close(commitSelection)
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val active = activeDrawable
        if (!tapMode || active == null || !active.isActive) return false
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (active.isPointNearBubble(x, y)) active.onTouchMoveLocal(x, y) else closeActive(false)
            }
            MotionEvent.ACTION_MOVE -> active.onTouchMoveLocal(x, y)
            MotionEvent.ACTION_UP -> {
                val idx = active.selectedIndex.takeIf { it != -1 } ?: active.hitTestLocal(x, y)
                if (idx != -1) {
                    closingDrawable?.destroy()
                    closingDrawable = active
                    activeDrawable = null
                    tapMode = false
                    active.selectAndClose(idx)
                    invalidate()
                } else {
                    closeActive(false)
                }
            }
            MotionEvent.ACTION_CANCEL -> closeActive(false)
        }
        return true
    }

    override fun invalidateDrawable(drawable: Drawable) {
        super.invalidateDrawable(drawable)
        if (drawable === activeDrawable || drawable === closingDrawable) invalidate()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        activeDrawable?.setBounds(0, 0, measuredWidth, measuredHeight)
        closingDrawable?.setBounds(0, 0, measuredWidth, measuredHeight)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        dismissImmediate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        closingDrawable?.draw(canvas)
        activeDrawable?.draw(canvas)
    }
}
