package org.telegram.ui.Clips

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.DialogObject
import org.telegram.messenger.Emoji
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.R
import org.telegram.messenger.SendMessagesHelper
import org.telegram.messenger.UserConfig
import org.telegram.messenger.UserObject
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.ui.Components.AvatarDrawable
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.Components.CubicBezierInterpolator
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.RadialProgressView
import org.telegram.ui.Components.ScaleStateListAnimator
import org.telegram.ui.Components.TypefaceSpan
import org.telegram.ui.Components.blur3.BlurredBackgroundDrawableViewFactory
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable

class ClipCommentsOverlay(
    context: Context,
    private val currentAccount: Int,
    private val delegate: Delegate,
) : FrameLayout(context) {

    interface Delegate {
        fun onDismissed()
        fun onCommentSent(item: ClipItem)
    }

    private data class CommentRow(
        val sender: TLObject?,
        val name: String,
        val text: CharSequence,
    )

    private val scrimView: View
    private val bottomSheetContainer: LinearLayout
    private val commentsList: RecyclerView
    private val adapter = CommentsAdapter()
    private val emptyView: TextView
    private val loadingView: RadialProgressView
    private val inputPill: LinearLayout
    private val editText: EditText
    private val sendButton: ImageView
    private var inputGlassDrawable: BlurredBackgroundDrawable? = null

    private val rows = ArrayList<CommentRow>()
    private var currentItem: ClipItem? = null
    private var discussionRootMsgObject: MessageObject? = null
    private var discussionDialogId = 0L
    var isShowing = false
        private set
    private var commentsDisabled = false
    private var requestGuid = 0
    private var activeRequestId = -1
    private var dragStartY = 0f
    private var draggingToDismiss = false

    init {
        visibility = GONE
        alpha = 0f

        addView(
            View(context).apply { setOnClickListener { dismiss() } },
            LayoutHelper.createFrameMatchParent(),
        )

        scrimView = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00000000, 0x5A000000, 0xC8000000.toInt(), 0xEC000000.toInt()),
            )
        }
        addView(scrimView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 400, Gravity.BOTTOM))

        bottomSheetContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(10))
        }

        val listHost = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxH = maxOf(dp(150), (AndroidUtilities.displaySize.y * 0.38f).toInt())
                val hMode = MeasureSpec.getMode(heightMeasureSpec)
                val hSize = MeasureSpec.getSize(heightMeasureSpec)
                val constrained = if (hMode == MeasureSpec.UNSPECIFIED || hSize > maxH) {
                    MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                } else {
                    heightMeasureSpec
                }
                super.onMeasure(widthMeasureSpec, constrained)
            }
        }

        commentsList = object : RecyclerView(context) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                parent?.requestDisallowInterceptTouchEvent(true)
                handleSwipeDismissTouch(ev, !canScrollVertically(-1))
                return super.dispatchTouchEvent(ev)
            }
        }.apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false).apply { stackFromEnd = true }
            itemAnimator = DefaultItemAnimator().apply { addDuration = 220L }
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(76))
            clipToPadding = false
            setPadding(0, dp(32), 0, dp(8))
            overScrollMode = OVER_SCROLL_NEVER
            adapter = this@ClipCommentsOverlay.adapter
        }
        listHost.addView(commentsList, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM))

        loadingView = RadialProgressView(context).apply {
            setSize(dp(24))
            setProgressColor(Color.WHITE)
            visibility = GONE
        }
        listHost.addView(loadingView, LayoutHelper.createFrame(32, 32f, Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM, 0f, 0f, 0f, 24f))

        emptyView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setTextColor(0xB3FFFFFF.toInt())
            gravity = Gravity.CENTER
            visibility = GONE
        }
        listHost.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM, 12f, 0f, 12f, 22f))
        bottomSheetContainer.addView(listHost, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 0f, 0f, 8f))

        val inputRow = object : LinearLayout(context) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                handleSwipeDismissTouch(ev, true)
                return draggingToDismiss && ev.actionMasked == MotionEvent.ACTION_MOVE
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean =
                handleSwipeDismissTouch(ev, true) || super.onTouchEvent(ev)
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        inputPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            setPadding(dp(16), dp(4), dp(14), dp(4))
            ClipsGlass.applyGlass(this, null, ClipsGlass.darkPill(), 22f)
        }

        editText = EditText(context).apply {
            background = null
            hint = LocaleController.getString(R.string.ClipsCommentHint)
            setHintTextColor(0x99FFFFFF.toInt())
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            maxLines = 3
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(0, dp(6), 0, dp(6))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) = updateSendButtonState()
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    sendComment()
                    true
                } else {
                    false
                }
            }
        }
        inputPill.addView(editText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL))
        inputRow.addView(inputPill, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL))

        sendButton = ImageView(context).apply {
            setImageResource(R.drawable.msg_send)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9), dp(9), dp(9), dp(9))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF3390EC.toInt())
            }
            ScaleStateListAnimator.apply(this)
            scaleX = 0.4f
            scaleY = 0.4f
            alpha = 0.45f
            isEnabled = false
            setOnClickListener { sendComment() }
        }
        inputRow.addView(sendButton, LayoutHelper.createLinear(42, 42, Gravity.CENTER_VERTICAL, 8, 0, 0, 0))
        bottomSheetContainer.addView(inputRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
        addView(bottomSheetContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM))
    }

    fun setupGlass(factory: BlurredBackgroundDrawableViewFactory?) {
        inputGlassDrawable = ClipsGlass.applyGlass(inputPill, factory, ClipsGlass.darkPill(), 22f)
    }

    private fun handleSwipeDismissTouch(ev: MotionEvent, allowStart: Boolean): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartY = ev.rawY
                draggingToDismiss = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = ev.rawY - dragStartY
                if (!draggingToDismiss && allowStart && dy > dp(14)) draggingToDismiss = true
                if (draggingToDismiss) {
                    val clamped = maxOf(0f, dy)
                    bottomSheetContainer.translationY = clamped
                    alpha = maxOf(0.25f, 1f - clamped / dp(220))
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (draggingToDismiss) {
                val dyUp = ev.rawY - dragStartY
                draggingToDismiss = false
                if (dyUp > dp(64)) {
                    dismiss()
                } else {
                    bottomSheetContainer.animate().translationY(0f).setDuration(180)
                        .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT).start()
                    animate().alpha(1f).setDuration(180).start()
                }
                return true
            }
        }
        return false
    }

    fun setInsets(navBarHeight: Int, imeHeight: Int) {
        val bottom = maxOf(navBarHeight, imeHeight)
        bottomSheetContainer.setPadding(dp(14), dp(8), dp(14), bottom + dp(10))
        val lp = scrimView.layoutParams
        val desired = bottom + dp(360)
        if (lp != null && lp.height != desired) {
            lp.height = desired
            scrimView.layoutParams = lp
        }
    }

    fun showForClip(item: ClipItem) {
        if (activeRequestId != -1) {
            ConnectionsManager.getInstance(currentAccount).cancelRequest(activeRequestId, false)
            activeRequestId = -1
        }
        requestGuid++
        currentItem = item
        discussionRootMsgObject = null
        discussionDialogId = 0L
        commentsDisabled = false
        draggingToDismiss = false
        rows.clear()
        adapter.notifyDataSetChanged()
        editText.setText("")
        updateSendButtonState()

        isShowing = true
        visibility = VISIBLE
        animate().cancel()
        bottomSheetContainer.animate().cancel()
        alpha = 0f
        bottomSheetContainer.translationY = dp(48f).toFloat()
        animate().alpha(1f).setDuration(220).setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT).start()
        bottomSheetContainer.animate().translationY(0f).setDuration(260).setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT).start()

        if (!item.hasCommentsEnabled) {
            commentsDisabled = true
            loadingView.visibility = GONE
            emptyView.text = LocaleController.getString(R.string.ClipsCommentsDisabled)
            emptyView.visibility = VISIBLE
            inputPill.alpha = 0.5f
            sendButton.alpha = 0.3f
            editText.isEnabled = false
            return
        }

        inputPill.alpha = 1f
        editText.isEnabled = true
        emptyView.visibility = GONE
        loadingView.visibility = VISIBLE
        loadDiscussionMessage(item, requestGuid)
    }

    fun dismiss() {
        if (!isShowing) return
        isShowing = false
        requestGuid++
        if (activeRequestId != -1) {
            ConnectionsManager.getInstance(currentAccount).cancelRequest(activeRequestId, false)
            activeRequestId = -1
        }
        AndroidUtilities.hideKeyboard(editText)
        animate().cancel()
        bottomSheetContainer.animate().cancel()
        animate().alpha(0f).setDuration(180).withEndAction {
            if (!isShowing) visibility = GONE
        }.start()
        bottomSheetContainer.animate().translationY(dp(48f).toFloat()).setDuration(180).start()
        delegate.onDismissed()
    }

    private fun updateSendButtonState() {
        val textPresent = editText.text.toString().trim().isNotEmpty()
        val hasText = !commentsDisabled && discussionRootMsgObject != null && textPresent
        val visualHasText = !commentsDisabled && textPresent
        sendButton.isEnabled = hasText
        sendButton.animate()
            .scaleX(if (visualHasText) 1f else 0.88f)
            .scaleY(if (visualHasText) 1f else 0.88f)
            .alpha(if (visualHasText) 1f else 0.45f)
            .setDuration(160)
            .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
            .start()
    }

    private fun loadDiscussionMessage(item: ClipItem, guid: Int) {
        val mc = MessagesController.getInstance(currentAccount)
        val peer = mc.getInputPeer(item.dialogId)
        if (peer == null) {
            showEmptyOrDisabled(true, guid)
            return
        }
        val req = TLRPC.TL_messages_getDiscussionMessage().apply {
            this.peer = peer
            msg_id = item.messageId
        }
        activeRequestId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, _ ->
            AndroidUtilities.runOnUIThread {
                if (guid != requestGuid || !isShowing) return@runOnUIThread
                activeRequestId = -1
                if (response is TLRPC.TL_messages_discussionMessage) {
                    mc.putUsers(response.users, false)
                    mc.putChats(response.chats, false)
                    val threadMsg = response.messages?.firstOrNull()
                    if (threadMsg != null) {
                        discussionRootMsgObject = MessageObject(currentAccount, threadMsg, false, true)
                        discussionDialogId = MessageObject.getDialogId(threadMsg)
                        updateSendButtonState()
                        loadReplies(discussionDialogId, threadMsg.id, guid)
                        return@runOnUIThread
                    }
                }
                showEmptyOrDisabled(true, guid)
            }
        }
    }

    private fun loadReplies(targetDialogId: Long, rootMsgId: Int, guid: Int) {
        val mc = MessagesController.getInstance(currentAccount)
        val peer = mc.getInputPeer(targetDialogId)
        if (peer == null) {
            showEmptyOrDisabled(false, guid)
            return
        }
        val req = TLRPC.TL_messages_getReplies().apply {
            this.peer = peer
            msg_id = rootMsgId
            limit = 30
        }
        activeRequestId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, _ ->
            AndroidUtilities.runOnUIThread {
                if (guid != requestGuid || !isShowing) return@runOnUIThread
                activeRequestId = -1
                loadingView.visibility = GONE
                rows.clear()
                if (response is TLRPC.messages_Messages) {
                    mc.putUsers(response.users, false)
                    mc.putChats(response.chats, false)
                    for (m in response.messages.reversed()) {
                        if (m == null || m is TLRPC.TL_messageService || TextUtils.isEmpty(m.message)) continue
                        var fromDid = MessageObject.getFromChatId(m)
                        if (fromDid == 0L && m.from_id != null) fromDid = DialogObject.getPeerDialogId(m.from_id)
                        var sender: TLObject? = null
                        var name = ""
                        if (fromDid > 0L) {
                            val u = mc.getUser(fromDid)
                            sender = u
                            name = u?.let { UserObject.getFirstName(it) }.orEmpty()
                        } else if (fromDid < 0L) {
                            val c = mc.getChat(-fromDid)
                            sender = c
                            name = c?.title.orEmpty()
                        }
                        if (name.isEmpty()) name = LocaleController.getString(R.string.HiddenName)
                        rows.add(CommentRow(sender, name, m.message))
                    }
                }
                adapter.notifyDataSetChanged()
                if (rows.isEmpty()) {
                    emptyView.text = LocaleController.getString(R.string.ClipsCommentsEmpty)
                    emptyView.visibility = VISIBLE
                } else {
                    emptyView.visibility = GONE
                    commentsList.scrollToPosition(rows.size - 1)
                }
            }
        }
    }

    private fun showEmptyOrDisabled(disabled: Boolean, guid: Int) {
        if (guid != requestGuid) return
        loadingView.visibility = GONE
        commentsDisabled = disabled
        emptyView.text = LocaleController.getString(if (disabled) R.string.ClipsCommentsDisabled else R.string.ClipsCommentsEmpty)
        emptyView.visibility = VISIBLE
        if (disabled) {
            inputPill.alpha = 0.5f
            sendButton.alpha = 0.3f
            editText.isEnabled = false
        }
        updateSendButtonState()
    }

    private fun sendComment() {
        val rootMsg = discussionRootMsgObject ?: return
        val item = currentItem ?: return
        if (commentsDisabled) return
        val text = editText.text.toString().trim()
        if (text.isEmpty()) return

        ClipsGlass.performHaptic(sendButton, false)
        val params = SendMessagesHelper.SendMessageParams.of(
            text, discussionDialogId, rootMsg, rootMsg, null, false, null, null, null, true, 0, 0, null, false,
        )
        SendMessagesHelper.getInstance(currentAccount).sendMessage(params)

        val me = UserConfig.getInstance(currentAccount).currentUser
        val myName = me?.let { UserObject.getFirstName(it) }.orEmpty()
        rows.add(CommentRow(me, myName, text))
        emptyView.visibility = GONE
        adapter.notifyItemInserted(rows.size - 1)
        commentsList.smoothScrollToPosition(rows.size - 1)
        editText.setText("")
        item.incrementLocalCommentsCount()
        delegate.onCommentSent(item)
    }

    private inner class CommentsAdapter : RecyclerView.Adapter<CommentsAdapter.Holder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                setPadding(dp(2), dp(5), dp(6), dp(5))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val avatar = BackupImageView(ctx).apply { setRoundRadius(dp(12)) }
            row.addView(avatar, LayoutHelper.createLinear(24, 24, Gravity.TOP, 0, 1, 8, 0))

            val textView = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                setTextColor(0xE6FFFFFF.toInt())
                setShadowLayer(dp(2f).toFloat(), 0f, dp(1f).toFloat(), 0x66000000)
                setLineSpacing(dp(1.5f).toFloat(), 1f)
            }
            row.addView(textView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL))
            return Holder(row, avatar, textView)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = rows[position]
            val ad = AvatarDrawable()
            when (val sender = item.sender) {
                is TLRPC.User -> {
                    ad.setInfo(currentAccount, sender)
                    holder.avatar.setForUserOrChat(sender, ad)
                }
                is TLRPC.Chat -> {
                    ad.setInfo(currentAccount, sender)
                    holder.avatar.setForUserOrChat(sender, ad)
                }
                else -> {
                    ad.setInfo(0, item.name, "")
                    holder.avatar.setImageDrawable(ad)
                }
            }
            val sb = SpannableStringBuilder()
            if (item.name.isNotEmpty()) {
                sb.append(item.name)
                sb.setSpan(TypefaceSpan(AndroidUtilities.bold(), 0, Color.WHITE), 0, item.name.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.append(" ")
            }
            sb.append(item.text)
            holder.textView.text = Emoji.replaceEmoji(sb, holder.textView.paint.fontMetricsInt, false)
        }

        override fun getItemCount(): Int = rows.size

        inner class Holder(
            itemView: View,
            val avatar: BackupImageView,
            val textView: TextView,
        ) : RecyclerView.ViewHolder(itemView)
    }
}
