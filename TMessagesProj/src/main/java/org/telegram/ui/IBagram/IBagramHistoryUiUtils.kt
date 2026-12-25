package org.telegram.ui.IBagram

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.DialogObject
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.TextCheckCell
import org.telegram.ui.ChatActivity
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RecyclerListView
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.Components.UniversalRecyclerView
import java.io.File

internal fun dp(value: Int): Int = AndroidUtilities.dp(value.toFloat())
internal fun dp(value: Float): Int = AndroidUtilities.dp(value)

/**
 * Opens a user, group, channel, or secret chat dialog safely, optionally scrolling to [scrollToMessageId].
 * If the immediate previous fragment on the stack is already that chat, finishes this fragment and scrolls smoothly.
 */
internal fun BaseFragment.openDialogChat(dialogId: Long, scrollToMessageId: Int = 0) {
    val stack = parentLayout?.fragmentStack
    if (stack != null && stack.size >= 2) {
        val prev = stack[stack.size - 2]
        if (prev is ChatActivity && prev.dialogId == dialogId) {
            finishFragment()
            if (scrollToMessageId != 0) {
                prev.scrollToMessageId(scrollToMessageId, 0, true, 0, true, 0)
            }
            return
        }
    }
    val args = Bundle()
    when {
        DialogObject.isEncryptedDialog(dialogId) -> {
            args.putInt("enc_id", DialogObject.getEncryptedChatId(dialogId))
        }
        dialogId >= 0L -> args.putLong("user_id", dialogId)
        else -> args.putLong("chat_id", -dialogId)
    }
    if (scrollToMessageId != 0) {
        args.putInt("message_id", scrollToMessageId)
    }
    presentFragment(ChatActivity(args))
}

/**
 * Shares an exported history or database backup file via Android's share sheet with graceful error handling.
 */
internal fun BaseFragment.shareExportedHistoryFile(file: File?, mimeType: String) {
    val activity = parentActivity ?: return
    if (file == null || !file.exists()) {
        BulletinFactory.of(this)
            .createErrorBulletin(getString(R.string.IBagramHistoryExportFailed))
            .show()
        return
    }
    try {
        val uri = FileProvider.getUriForFile(activity, ApplicationLoader.getApplicationId() + ".provider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.startActivity(Intent.createChooser(intent, getString(R.string.IBagramHistoryExportTitle)))
    } catch (_: Throwable) {
        BulletinFactory.of(this)
            .createErrorBulletin(getString(R.string.IBagramHistoryExportFailed))
            .show()
    }
}

/**
 * Native Telegram-styled multiline action/value cell whose description wraps across as many lines as needed
 * without being clipped by the right-aligned state value (fixing `TextCell`'s 1-line subtitle truncation).
 */
internal class DescribedButtonCell(
    context: Context,
    private val resourcesProvider: Theme.ResourcesProvider?,
) : LinearLayout(context) {

    private val iconView: ImageView
    private val titleView: TextView
    private val valueView: TextView
    private val subtitleView: TextView
    private var hasIcon = false
    private var needDivider = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(21), dp(11), dp(21), dp(11))

        iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            visibility = View.GONE
        }
        addView(iconView, LayoutHelper.createLinear(24, 24, Gravity.TOP, 0, 2, 24, 0))

        val col = LinearLayout(context).apply {
            orientation = VERTICAL
        }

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
            visibility = View.GONE
        }
        topRow.addView(valueView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 12f, 0f, 0f, 0f))

        col.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

        subtitleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider))
            isSingleLine = false
            maxLines = Integer.MAX_VALUE
            ellipsize = null
            setLineSpacing(dp(1.5f).toFloat(), 1f)
            visibility = View.GONE
        }
        col.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 3f, 0f, 0f))

        addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
    }

    fun bind(iconRes: Int, title: CharSequence?, subtitle: CharSequence?, value: CharSequence?, divider: Boolean) {
        needDivider = divider
        setWillNotDraw(!divider)

        hasIcon = iconRes != 0
        if (hasIcon) {
            iconView.visibility = View.VISIBLE
            iconView.setImageResource(iconRes)
            iconView.colorFilter = PorterDuffColorFilter(
                Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon, resourcesProvider),
                PorterDuff.Mode.MULTIPLY,
            )
            setPadding(dp(20), dp(11), dp(21), dp(11))
        } else {
            iconView.visibility = View.GONE
            setPadding(dp(21), dp(11), dp(21), dp(11))
        }

        titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider))
        titleView.text = title ?: ""

        if (!value.isNullOrEmpty()) {
            valueView.visibility = View.VISIBLE
            valueView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteValueText, resourcesProvider))
            valueView.text = value
        } else {
            valueView.visibility = View.GONE
        }

        if (!subtitle.isNullOrEmpty()) {
            subtitleView.visibility = View.VISIBLE
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider))
            subtitleView.text = subtitle
        } else {
            subtitleView.visibility = View.GONE
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (needDivider) {
            val left = if (hasIcon) dp(68f).toFloat() else dp(21f).toFloat()
            canvas.drawLine(
                left,
                (measuredHeight - 1).toFloat(),
                measuredWidth.toFloat(),
                (measuredHeight - 1).toFloat(),
                Theme.dividerPaint,
            )
        }
    }
}

/**
 * Native Telegram `TextCheckCell` with full multiline description text underneath the switch title.
 */
internal class DescribedCheckRow : UItem.UItemFactory<TextCheckCell>() {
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
        val sameItem = cell.itemId == item.id
        cell.setTextAndValueAndCheck(
            item.text?.toString().orEmpty(),
            item.subtext?.toString().orEmpty(),
            item.checked,
            true,
            divider,
        )
        if (sameItem) {
            cell.setChecked(item.checked)
        }
        cell.itemId = item.id
    }

    override fun isClickable(): Boolean = true
    override fun equals(a: UItem, b: UItem): Boolean = a.id == b.id
    override fun contentsEquals(a: UItem, b: UItem): Boolean =
        a.checked == b.checked && a.text == b.text && a.subtext == b.subtext

    companion object {
        init {
            setup(DescribedCheckRow())
        }

        fun of(id: Int, title: String, subtitle: String, checked: Boolean): UItem =
            UItem.ofFactory(DescribedCheckRow::class.java).apply {
                this.id = id
                this.text = title
                this.subtext = subtitle
                this.checked = checked
            }
    }
}

/**
 * Multiline button/value row backed by [DescribedButtonCell].
 */
internal class DescribedButtonRow : UItem.UItemFactory<DescribedButtonCell>() {
    override fun createView(
        context: Context,
        listView: RecyclerListView,
        currentAccount: Int,
        classGuid: Int,
        resourcesProvider: Theme.ResourcesProvider?,
    ): DescribedButtonCell = DescribedButtonCell(context, resourcesProvider)

    override fun bindView(
        view: View,
        item: UItem,
        divider: Boolean,
        adapter: UniversalAdapter,
        listView: UniversalRecyclerView,
    ) {
        (view as DescribedButtonCell).bind(
            iconRes = item.iconResId,
            title = item.text,
            subtitle = item.subtext,
            value = item.textValue,
            divider = divider,
        )
    }

    override fun isClickable(): Boolean = true
    override fun equals(a: UItem, b: UItem): Boolean = a.id == b.id
    override fun contentsEquals(a: UItem, b: UItem): Boolean =
        a.text == b.text && a.subtext == b.subtext && a.textValue == b.textValue && a.iconResId == b.iconResId

    companion object {
        init {
            setup(DescribedButtonRow())
        }

        fun of(id: Int, iconRes: Int, title: String, subtitle: String, value: String = ""): UItem =
            UItem.ofFactory(DescribedButtonRow::class.java).apply {
                this.id = id
                this.iconResId = iconRes
                this.text = title
                this.subtext = subtitle
                this.textValue = value
            }
    }
}
