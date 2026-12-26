package org.telegram.ui.Clips

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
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
        val id: Int,
        val sender: TLObject?,
        val name: String,
        val text: CharSequence,
        val isMediaPlaceholder: Boolean = false,
    )

    private data class CachedThread(
        val discussionRootMsgObject: MessageObject?,
        val discussionDialogId: Long,
        val discussionInputPeer: TLRPC.InputPeer?,
        val discussionRootMsgId: Int,
        val disabled: Boolean,
        val rows: List<CommentRow>,
        val oldestMsgId: Int,
        val hasMoreOlder: Boolean,
        val cachedAtMs: Long,
    )

    private val scrimView: View
    private val bottomSheetContainer: LinearLayout
    private val commentsList: RecyclerView
    private val layoutManager: LinearLayoutManager
    private val adapter = CommentsAdapter()
    private val emptyView: TextView
    private val loadingView: RadialProgressView
    private val inputPill: LinearLayout
    private val editText: EditText
    private val sendButton: ImageView
    private var inputGlassDrawable: BlurredBackgroundDrawable? = null

    private val rows = ArrayList<CommentRow>()
    private val seenRowIds = HashSet<Int>()
    private val threadCache = object : LinkedHashMap<String, CachedThread>(MAX_CACHE_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedThread>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    private var currentItem: ClipItem? = null
    private var discussionRootMsgObject: MessageObject? = null
    private var discussionDialogId = 0L
    private var discussionInputPeer: TLRPC.InputPeer? = null
    private var discussionRootMsgId = 0
    private var oldestMsgId = 0
    private var hasMoreOlder = false
    private var loadingOlder = false
    var isShowing = false
        private set
    private var commentsDisabled = false
    private var canRetryLoad = false
    private var requestGuid = 0
    private var activeRequestId = -1
    private var olderRequestId = -1
    private var pendingRetryRunnable: Runnable? = null
    private var pendingTimeoutRunnable: Runnable? = null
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

        layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false).apply {
            stackFromEnd = true
        }
        commentsList = object : RecyclerView(context) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                parent?.requestDisallowInterceptTouchEvent(true)
                handleSwipeDismissTouch(ev, !canScrollVertically(-1))
                return super.dispatchTouchEvent(ev)
            }
        }.apply {
            this.layoutManager = this@ClipCommentsOverlay.layoutManager
            itemAnimator = DefaultItemAnimator().apply { addDuration = 220L }
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(76))
            clipToPadding = false
            setPadding(0, dp(32), 0, dp(8))
            overScrollMode = OVER_SCROLL_NEVER
            adapter = this@ClipCommentsOverlay.adapter
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy < 0 && hasMoreOlder && !loadingOlder && rows.isNotEmpty()) {
                        val firstVisible = this@ClipCommentsOverlay.layoutManager.findFirstVisibleItemPosition()
                        if (firstVisible in 0..4) {
                            loadOlderReplies(requestGuid)
                        }
                    }
                }
            })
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
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener {
                val item = currentItem ?: return@setOnClickListener
                if (!canRetryLoad) return@setOnClickListener
                canRetryLoad = false
                emptyView.visibility = GONE
                loadingView.visibility = VISIBLE
                loadDiscussionMessage(item, requestGuid, attempt = 0)
            }
        }
        listHost.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT.toFloat(), Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM, 12f, 0f, 12f, 18f))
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

    private fun cancelPendingRequests() {
        val cm = ConnectionsManager.getInstance(currentAccount)
        if (activeRequestId != -1) {
            cm.cancelRequest(activeRequestId, false)
            activeRequestId = -1
        }
        if (olderRequestId != -1) {
            cm.cancelRequest(olderRequestId, false)
            olderRequestId = -1
        }
        pendingRetryRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        pendingRetryRunnable = null
        pendingTimeoutRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        pendingTimeoutRunnable = null
    }

    fun showForClip(item: ClipItem) {
        cancelPendingRequests()
        requestGuid++
        currentItem = item
        discussionRootMsgObject = null
        discussionDialogId = 0L
        discussionInputPeer = null
        discussionRootMsgId = 0
        oldestMsgId = 0
        hasMoreOlder = false
        loadingOlder = false
        commentsDisabled = false
        canRetryLoad = false
        draggingToDismiss = false
        rows.clear()
        seenRowIds.clear()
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

        // Check in-memory cache first for instant reopening
        val cached = threadCache[item.uniqueKey]
        val now = SystemClock.elapsedRealtime()
        if (cached != null) {
            val ttl = if (cached.disabled) CACHE_DISABLED_TTL_MS else CACHE_TTL_MS
            if (now - cached.cachedAtMs <= ttl) {
                if (cached.disabled) {
                    showDisabled(requestGuid)
                } else {
                    applyLoadedThread(cached)
                }
                return
            } else {
                threadCache.remove(item.uniqueKey)
            }
        }

        // Only short-circuit to "disabled" when both message replies and cached ChatFull confirm no linked discussion group.
        // Discovery/ForYou messages often omit `replies` even when comments ARE enabled on the channel.
        val mc = MessagesController.getInstance(currentAccount)
        val replies = item.messageObject.messageOwner?.replies
        val chatFull = mc.getChatFull(item.channelId)
        if (replies != null && !replies.comments && chatFull != null && chatFull.linked_chat_id == 0L) {
            cacheDisabled(item)
            showDisabled(requestGuid)
            return
        }

        inputPill.alpha = 1f
        editText.isEnabled = true
        emptyView.visibility = GONE
        loadingView.visibility = VISIBLE
        loadDiscussionMessage(item, requestGuid, attempt = 0)
    }

    fun dismiss() {
        if (!isShowing) return
        isShowing = false
        requestGuid++
        cancelPendingRequests()
        AndroidUtilities.hideKeyboard(editText)
        animate().cancel()
        bottomSheetContainer.animate().cancel()
        animate().alpha(0f).setDuration(180).withEndAction {
            if (!isShowing) visibility = GONE
        }.start()
        bottomSheetContainer.animate().translationY(dp(48f).toFloat()).setDuration(180).start()
        delegate.onDismissed()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        requestGuid++
        cancelPendingRequests()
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

    private fun resolveChannelInputPeer(item: ClipItem): TLRPC.InputPeer? {
        val mc = MessagesController.getInstance(currentAccount)
        val cachedChat = mc.getChat(item.channelId)
        val itemChat = item.chat
        val bestChat = when {
            cachedChat != null && !cachedChat.min && cachedChat.access_hash != 0L -> cachedChat
            itemChat != null && !itemChat.min && itemChat.access_hash != 0L -> itemChat
            cachedChat != null && cachedChat.access_hash != 0L -> cachedChat
            itemChat != null && itemChat.access_hash != 0L -> itemChat
            else -> cachedChat ?: itemChat
        }
        if (bestChat != null) {
            mc.putChat(bestChat, false)
            val peer = MessagesController.getInputPeer(bestChat)
            if (peer != null && peer !is TLRPC.TL_inputPeerEmpty) return peer
        }
        val fallback = mc.getInputPeer(item.dialogId)
        return if (fallback != null && fallback !is TLRPC.TL_inputPeerEmpty) fallback else null
    }

    private fun resolveDiscussionInputPeer(
        targetDialogId: Long,
        threadMsg: TLRPC.Message,
        responseChats: ArrayList<TLRPC.Chat>?,
    ): TLRPC.InputPeer? {
        val mc = MessagesController.getInstance(currentAccount)
        val chatId = if (targetDialogId < 0L) -targetDialogId else 0L
        if (chatId != 0L && responseChats != null) {
            val fromResp = responseChats.firstOrNull { it != null && it.id == chatId && it.access_hash != 0L }
                ?: responseChats.firstOrNull { it != null && it.id == chatId }
            if (fromResp != null) {
                val peer = MessagesController.getInputPeer(fromResp)
                if (peer != null && peer !is TLRPC.TL_inputPeerEmpty) return peer
            }
        }
        if (chatId != 0L) {
            val cached = mc.getChat(chatId)
            if (cached != null) {
                val peer = MessagesController.getInputPeer(cached)
                if (peer != null && peer !is TLRPC.TL_inputPeerEmpty) return peer
            }
        }
        val fromPeerId = threadMsg.peer_id?.let { mc.getInputPeer(it) }
        if (fromPeerId != null && fromPeerId !is TLRPC.TL_inputPeerEmpty) return fromPeerId
        val fallback = mc.getInputPeer(targetDialogId)
        return if (fallback != null && fallback !is TLRPC.TL_inputPeerEmpty) fallback else null
    }

    private fun isPermanentCommentsDisabledError(error: TLRPC.TL_error?): Boolean {
        val text = error?.text ?: return false
        return text.contains("MSG_ID_INVALID", ignoreCase = true) ||
            text.contains("CHANNEL_INVALID", ignoreCase = true) ||
            text.contains("PEER_ID_INVALID", ignoreCase = true) ||
            text.contains("CHAT_INVALID", ignoreCase = true) ||
            text.contains("CHANNEL_PRIVATE", ignoreCase = true) ||
            text.contains("BROADCAST_REQUIRED", ignoreCase = true)
    }

    private fun scheduleRequestTimeout(guid: Int, onTimeout: () -> Unit) {
        pendingTimeoutRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        val r = Runnable {
            pendingTimeoutRunnable = null
            if (guid != requestGuid || !isShowing) return@Runnable
            if (activeRequestId != -1) {
                ConnectionsManager.getInstance(currentAccount).cancelRequest(activeRequestId, false)
                activeRequestId = -1
            }
            onTimeout()
        }
        pendingTimeoutRunnable = r
        AndroidUtilities.runOnUIThread(r, REQUEST_TIMEOUT_MS)
    }

    private fun clearRequestTimeout() {
        pendingTimeoutRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        pendingTimeoutRunnable = null
    }

    private fun loadDiscussionMessage(item: ClipItem, guid: Int, attempt: Int) {
        val mc = MessagesController.getInstance(currentAccount)
        val peer = resolveChannelInputPeer(item)
        if (peer == null) {
            showDisabled(guid)
            return
        }
        val req = TLRPC.TL_messages_getDiscussionMessage().apply {
            this.peer = peer
            msg_id = item.messageId
        }
        scheduleRequestTimeout(guid) {
            handleDiscussionError(item, null, guid, attempt)
        }
        activeRequestId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, error ->
            AndroidUtilities.runOnUIThread {
                if (guid != requestGuid || !isShowing) return@runOnUIThread
                clearRequestTimeout()
                activeRequestId = -1
                if (response is TLRPC.TL_messages_discussionMessage) {
                    mc.putUsers(response.users, false)
                    mc.putChats(response.chats, false)
                    val threadMsg = response.messages?.firstOrNull { it != null && it !is TLRPC.TL_messageEmpty }
                    if (threadMsg != null) {
                        val rootObj = MessageObject(currentAccount, threadMsg, false, true)
                        val targetDialogId = MessageObject.getDialogId(threadMsg)
                        val targetPeer = resolveDiscussionInputPeer(targetDialogId, threadMsg, response.chats)
                        discussionRootMsgObject = rootObj
                        discussionDialogId = targetDialogId
                        discussionInputPeer = targetPeer
                        discussionRootMsgId = threadMsg.id
                        updateSendButtonState()
                        if (targetPeer != null) {
                            loadReplies(item, targetPeer, threadMsg.id, guid, attempt = 0)
                        } else {
                            showLoadError(guid)
                        }
                        return@runOnUIThread
                    }
                    cacheDisabled(item)
                    showDisabled(guid)
                    return@runOnUIThread
                }
                handleDiscussionError(item, error, guid, attempt)
            }
        }
    }

    private fun handleDiscussionError(item: ClipItem, error: TLRPC.TL_error?, guid: Int, attempt: Int) {
        if (guid != requestGuid || !isShowing) return
        if (isPermanentCommentsDisabledError(error)) {
            cacheDisabled(item)
            showDisabled(guid)
            return
        }
        if (attempt < MAX_RETRY_ATTEMPTS) {
            val retry = Runnable {
                pendingRetryRunnable = null
                if (guid != requestGuid || !isShowing) return@Runnable
                loadDiscussionMessage(item, guid, attempt + 1)
            }
            pendingRetryRunnable = retry
            AndroidUtilities.runOnUIThread(retry, RETRY_DELAY_MS)
        } else {
            showLoadError(guid)
        }
    }

    private fun loadReplies(
        item: ClipItem,
        targetPeer: TLRPC.InputPeer,
        rootMsgId: Int,
        guid: Int,
        attempt: Int,
    ) {
        val mc = MessagesController.getInstance(currentAccount)
        val req = TLRPC.TL_messages_getReplies().apply {
            this.peer = targetPeer
            msg_id = rootMsgId
            limit = REPLIES_PAGE_LIMIT
        }
        scheduleRequestTimeout(guid) {
            handleRepliesError(item, targetPeer, rootMsgId, null, guid, attempt)
        }
        activeRequestId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, error ->
            AndroidUtilities.runOnUIThread {
                if (guid != requestGuid || !isShowing) return@runOnUIThread
                clearRequestTimeout()
                activeRequestId = -1
                if (response is TLRPC.messages_Messages) {
                    mc.putUsers(response.users, false)
                    mc.putChats(response.chats, false)
                    loadingView.visibility = GONE
                    rows.clear()
                    seenRowIds.clear()

                    val parsed = parseReplyMessages(response)
                    for (row in parsed) {
                        if (seenRowIds.add(row.id)) {
                            rows.add(row)
                        }
                    }
                    oldestMsgId = response.messages
                        ?.filterNotNull()
                        ?.filter { it.id > 0 }
                        ?.minOfOrNull { it.id } ?: 0
                    hasMoreOlder = (response.messages?.size ?: 0) >= REPLIES_PAGE_LIMIT && oldestMsgId > 0
                    saveCurrentThreadToCache(item)

                    adapter.notifyDataSetChanged()
                    if (rows.isEmpty()) {
                        canRetryLoad = false
                        emptyView.text = LocaleController.getString(R.string.ClipsCommentsEmpty)
                        emptyView.visibility = VISIBLE
                    } else {
                        canRetryLoad = false
                        emptyView.visibility = GONE
                        commentsList.scrollToPosition(rows.size - 1)
                    }
                    return@runOnUIThread
                }
                handleRepliesError(item, targetPeer, rootMsgId, error, guid, attempt)
            }
        }
    }

    private fun handleRepliesError(
        item: ClipItem,
        targetPeer: TLRPC.InputPeer,
        rootMsgId: Int,
        error: TLRPC.TL_error?,
        guid: Int,
        attempt: Int,
    ) {
        if (guid != requestGuid || !isShowing) return
        if (isPermanentCommentsDisabledError(error)) {
            cacheDisabled(item)
            showDisabled(guid)
            return
        }
        if (attempt < MAX_RETRY_ATTEMPTS) {
            val retry = Runnable {
                pendingRetryRunnable = null
                if (guid != requestGuid || !isShowing) return@Runnable
                loadReplies(item, targetPeer, rootMsgId, guid, attempt + 1)
            }
            pendingRetryRunnable = retry
            AndroidUtilities.runOnUIThread(retry, RETRY_DELAY_MS)
        } else {
            showLoadError(guid)
        }
    }

    private fun loadOlderReplies(guid: Int) {
        val peer = discussionInputPeer ?: return
        val item = currentItem ?: return
        if (loadingOlder || !hasMoreOlder || oldestMsgId <= 0 || discussionRootMsgId <= 0) return
        loadingOlder = true
        val mc = MessagesController.getInstance(currentAccount)
        val req = TLRPC.TL_messages_getReplies().apply {
            this.peer = peer
            msg_id = discussionRootMsgId
            offset_id = oldestMsgId
            limit = REPLIES_PAGE_LIMIT
        }
        olderRequestId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, _ ->
            AndroidUtilities.runOnUIThread {
                if (guid != requestGuid || !isShowing) return@runOnUIThread
                olderRequestId = -1
                loadingOlder = false
                if (response !is TLRPC.messages_Messages) return@runOnUIThread
                mc.putUsers(response.users, false)
                mc.putChats(response.chats, false)

                val minReturnedId = response.messages
                    ?.filterNotNull()
                    ?.filter { it.id > 0 }
                    ?.minOfOrNull { it.id } ?: 0
                if (minReturnedId <= 0 || minReturnedId >= oldestMsgId) {
                    hasMoreOlder = false
                } else {
                    oldestMsgId = minReturnedId
                    hasMoreOlder = (response.messages?.size ?: 0) >= REPLIES_PAGE_LIMIT
                }

                val olderRows = parseReplyMessages(response).filter { seenRowIds.add(it.id) }
                if (olderRows.isNotEmpty()) {
                    rows.addAll(0, olderRows)
                    adapter.notifyItemRangeInserted(0, olderRows.size)
                    saveCurrentThreadToCache(item)
                }
            }
        }
    }

    private fun parseReplyMessages(response: TLRPC.messages_Messages): ArrayList<CommentRow> {
        val mc = MessagesController.getInstance(currentAccount)
        val usersById = HashMap<Long, TLRPC.User>(response.users?.size ?: 0)
        response.users?.forEach { u -> if (u != null) usersById[u.id] = u }
        val chatsById = HashMap<Long, TLRPC.Chat>(response.chats?.size ?: 0)
        response.chats?.forEach { c -> if (c != null) chatsById[c.id] = c }

        val result = ArrayList<CommentRow>()
        val messages = response.messages ?: return result
        for (i in messages.size - 1 downTo 0) {
            val m = messages[i] ?: continue
            if (m is TLRPC.TL_messageEmpty || m is TLRPC.TL_messageService) continue
            val formatted = formatCommentBody(m) ?: continue

            var fromDid = MessageObject.getFromChatId(m)
            if (fromDid == 0L && m.from_id != null) fromDid = DialogObject.getPeerDialogId(m.from_id)
            var sender: TLObject? = null
            var name = ""
            if (fromDid > 0L) {
                val u = usersById[fromDid] ?: mc.getUser(fromDid)
                sender = u
                name = u?.let { UserObject.getFirstName(it) }.orEmpty()
            } else if (fromDid < 0L) {
                val c = chatsById[-fromDid] ?: mc.getChat(-fromDid)
                sender = c
                name = c?.title.orEmpty()
            }
            if (name.isEmpty() && !TextUtils.isEmpty(m.post_author)) {
                name = m.post_author
            }
            if (name.isEmpty()) {
                name = LocaleController.getString(R.string.HiddenName)
            }
            result.add(CommentRow(m.id, sender, name, formatted.first, formatted.second))
        }
        return result
    }

    private fun formatCommentBody(m: TLRPC.Message): Pair<CharSequence, Boolean>? {
        val caption = m.message?.trim().orEmpty()
        if (caption.isNotEmpty()) {
            return caption to false
        }
        val media = m.media ?: return null
        val label: String? = when (media) {
            is TLRPC.TL_messageMediaPhoto -> LocaleController.getString(R.string.AttachPhoto)
            is TLRPC.TL_messageMediaDocument -> {
                val doc = media.document
                when {
                    doc == null -> LocaleController.getString(R.string.AttachDocument)
                    MessageObject.isStickerDocument(doc) || MessageObject.isAnimatedStickerDocument(doc, true) -> {
                        val altEmoji = doc.attributes
                            ?.filterIsInstance<TLRPC.TL_documentAttributeSticker>()
                            ?.firstOrNull()
                            ?.alt
                            ?.trim()
                            .orEmpty()
                        val stickerLabel = LocaleController.getString(R.string.AttachSticker)
                        if (altEmoji.isNotEmpty()) "$altEmoji $stickerLabel" else stickerLabel
                    }
                    MessageObject.isGifDocument(doc) -> LocaleController.getString(R.string.AttachGif)
                    MessageObject.isRoundVideoDocument(doc) -> LocaleController.getString(R.string.AttachRound)
                    MessageObject.isVoiceDocument(doc) -> LocaleController.getString(R.string.AttachAudio)
                    MessageObject.isVideoDocument(doc) -> LocaleController.getString(R.string.AttachVideo)
                    else -> LocaleController.getString(R.string.AttachDocument)
                }
            }
            is TLRPC.TL_messageMediaPoll -> {
                val q = media.poll?.question?.text?.trim().orEmpty()
                if (q.isNotEmpty()) "${LocaleController.getString(R.string.Poll)}: $q"
                else LocaleController.getString(R.string.Poll)
            }
            is TLRPC.TL_messageMediaGeo,
            is TLRPC.TL_messageMediaVenue,
            is TLRPC.TL_messageMediaGeoLive -> LocaleController.getString(R.string.AttachLocation)
            is TLRPC.TL_messageMediaContact -> LocaleController.getString(R.string.AttachContact)
            else -> null
        }
        return if (!label.isNullOrEmpty()) label to true else null
    }

    private fun applyLoadedThread(cached: CachedThread) {
        commentsDisabled = false
        canRetryLoad = false
        discussionRootMsgObject = cached.discussionRootMsgObject
        discussionDialogId = cached.discussionDialogId
        discussionInputPeer = cached.discussionInputPeer
        discussionRootMsgId = cached.discussionRootMsgId
        oldestMsgId = cached.oldestMsgId
        hasMoreOlder = cached.hasMoreOlder
        inputPill.alpha = 1f
        editText.isEnabled = true
        loadingView.visibility = GONE
        rows.clear()
        seenRowIds.clear()
        for (row in cached.rows) {
            if (seenRowIds.add(row.id)) rows.add(row)
        }
        adapter.notifyDataSetChanged()
        if (rows.isEmpty()) {
            emptyView.text = LocaleController.getString(R.string.ClipsCommentsEmpty)
            emptyView.visibility = VISIBLE
        } else {
            emptyView.visibility = GONE
            commentsList.scrollToPosition(rows.size - 1)
        }
        updateSendButtonState()
    }

    private fun saveCurrentThreadToCache(item: ClipItem) {
        threadCache[item.uniqueKey] = CachedThread(
            discussionRootMsgObject = discussionRootMsgObject,
            discussionDialogId = discussionDialogId,
            discussionInputPeer = discussionInputPeer,
            discussionRootMsgId = discussionRootMsgId,
            disabled = false,
            rows = ArrayList(rows),
            oldestMsgId = oldestMsgId,
            hasMoreOlder = hasMoreOlder,
            cachedAtMs = SystemClock.elapsedRealtime(),
        )
    }

    private fun cacheDisabled(item: ClipItem) {
        threadCache[item.uniqueKey] = CachedThread(
            discussionRootMsgObject = null,
            discussionDialogId = 0L,
            discussionInputPeer = null,
            discussionRootMsgId = 0,
            disabled = true,
            rows = emptyList(),
            oldestMsgId = 0,
            hasMoreOlder = false,
            cachedAtMs = SystemClock.elapsedRealtime(),
        )
    }

    private fun showDisabled(guid: Int) {
        if (guid != requestGuid) return
        loadingView.visibility = GONE
        commentsDisabled = true
        canRetryLoad = false
        emptyView.text = LocaleController.getString(R.string.ClipsCommentsDisabled)
        emptyView.visibility = VISIBLE
        inputPill.alpha = 0.5f
        sendButton.alpha = 0.3f
        editText.isEnabled = false
        updateSendButtonState()
    }

    private fun showLoadError(guid: Int) {
        if (guid != requestGuid) return
        loadingView.visibility = GONE
        commentsDisabled = false
        canRetryLoad = true
        emptyView.text = LocaleController.getString(R.string.ClipsCommentsLoadError)
        emptyView.visibility = VISIBLE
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
        val localId = -(rows.size + 1)
        val row = CommentRow(localId, me, myName, text, isMediaPlaceholder = false)
        seenRowIds.add(localId)
        rows.add(row)
        emptyView.visibility = GONE
        adapter.notifyItemInserted(rows.size - 1)
        commentsList.smoothScrollToPosition(rows.size - 1)
        editText.setText("")
        saveCurrentThreadToCache(item)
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
            val bodyStart = sb.length
            sb.append(item.text)
            if (item.isMediaPlaceholder) {
                sb.setSpan(ForegroundColorSpan(0xB3FFFFFF.toInt()), bodyStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(Typeface.ITALIC), bodyStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            holder.textView.text = Emoji.replaceEmoji(sb, holder.textView.paint.fontMetricsInt, false)
        }

        override fun getItemCount(): Int = rows.size

        inner class Holder(
            itemView: View,
            val avatar: BackupImageView,
            val textView: TextView,
        ) : RecyclerView.ViewHolder(itemView)
    }

    companion object {
        private const val REPLIES_PAGE_LIMIT = 40
        private const val MAX_CACHE_ENTRIES = 24
        private const val CACHE_TTL_MS = 60_000L
        private const val CACHE_DISABLED_TTL_MS = 15_000L
        private const val RETRY_DELAY_MS = 900L
        private const val REQUEST_TIMEOUT_MS = 10_000L
        private const val MAX_RETRY_ATTEMPTS = 1
    }
}
