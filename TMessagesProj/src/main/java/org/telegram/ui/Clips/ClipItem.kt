package org.telegram.ui.Clips

import android.text.TextUtils
import org.telegram.messenger.ChatObject
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.tgnet.TLRPC
import java.util.Locale

class ClipItem(
    @JvmField val messageObject: MessageObject,
    @JvmField val dialogId: Long,
    @JvmField val channelId: Long,
    @JvmField val messageId: Int,
    @JvmField val chat: TLRPC.Chat?,
    @JvmField val document: TLRPC.Document,
    @JvmField val videoWidth: Int,
    @JvmField val videoHeight: Int,
    @JvmField val durationSec: Double,
    @JvmField val isVertical: Boolean,
    @JvmField val fromForYou: Boolean,
) {
    private var localCommentsDelta = 0
    var isSavedToFavorites: Boolean = false
    var recommendationId: Long = 0L
    var recommendationRank: Int = 0
    var isDiscoverySource: Boolean = false

    val uniqueKey: String
        get() = "${dialogId}_$messageId"

    val reactionCount: Int
        get() {
            val results = messageObject.messageOwner?.reactions?.results ?: return 0
            var total = 0
            for (i in 0 until results.size) {
                val rc = results[i]
                if (rc != null && rc.count > 0) total += rc.count
            }
            return total
        }

    val chosenReactionEmoji: String?
        get() {
            val results = messageObject.messageOwner?.reactions?.results ?: return null
            for (i in 0 until results.size) {
                val rc = results[i] ?: continue
                if (rc.chosen) {
                    val reaction = rc.reaction
                    if (reaction is TLRPC.TL_reactionEmoji && !TextUtils.isEmpty(reaction.emoticon)) {
                        return reaction.emoticon
                    }
                    return HEART
                }
            }
            return null
        }

    val isLikedByMe: Boolean
        get() = chosenReactionEmoji != null

    fun setLocalReaction(emoticon: String): String? {
        val owner = messageObject.messageOwner ?: return null
        val reactions = owner.reactions ?: TLRPC.TL_messageReactions().also {
            it.results = ArrayList()
            owner.reactions = it
        }
        val results = reactions.results ?: ArrayList<TLRPC.ReactionCount>().also {
            reactions.results = it
        }

        val previous = chosenReactionEmoji
        val removingSame = previous != null && isSameEmoji(previous, emoticon)
        for (i in results.size - 1 downTo 0) {
            val rc = results[i]
            if (rc != null && rc.chosen) {
                rc.chosen = false
                rc.count = maxOf(0, rc.count - 1)
                if (rc.count == 0) results.removeAt(i)
            }
        }
        if (removingSame) return null

        var target: TLRPC.ReactionCount? = null
        for (i in 0 until results.size) {
            val rc = results[i]
            val reaction = rc?.reaction
            if (reaction is TLRPC.TL_reactionEmoji && isSameEmoji(reaction.emoticon, emoticon)) {
                target = rc
                break
            }
        }
        if (target == null) {
            target = TLRPC.TL_reactionCount().apply {
                reaction = TLRPC.TL_reactionEmoji().apply { this.emoticon = emoticon }
                count = 0
            }
            results.add(0, target)
        }
        target.chosen = true
        target.count += 1
        return emoticon
    }

    val commentsCount: Int
        get() {
            val replies = messageObject.messageOwner?.replies
            return if (replies == null || !replies.comments) {
                maxOf(0, localCommentsDelta)
            } else {
                maxOf(0, replies.replies + localCommentsDelta)
            }
        }

    fun incrementLocalCommentsCount() {
        localCommentsDelta++
    }

    val hasCommentsEnabled: Boolean
        get() = messageObject.messageOwner?.replies?.comments == true

    val forwardsCount: Int
        get() = maxOf(0, messageObject.messageOwner?.forwards ?: 0)

    val viewsCount: Int
        get() = maxOf(0, messageObject.messageOwner?.views ?: 0)

    val date: Int
        get() = messageObject.messageOwner?.date ?: 0

    val caption: CharSequence?
        get() = when {
            !TextUtils.isEmpty(messageObject.caption) -> messageObject.caption
            !TextUtils.isEmpty(messageObject.messageText) -> messageObject.messageText
            else -> null
        }

    fun getChannelLink(currentAccount: Int): String {
        val username = ChatObject.getPublicUsername(chat)
        val prefix = "https://${MessagesController.getInstance(currentAccount).linkPrefix}/"
        return if (!TextUtils.isEmpty(username)) {
            "$prefix$username/$messageId"
        } else {
            "${prefix}c/$channelId/$messageId"
        }
    }

    fun getShareableLink(currentAccount: Int): String? {
        return if (TextUtils.isEmpty(ChatObject.getPublicUsername(chat))) null else getChannelLink(currentAccount)
    }

    fun isJoined(currentAccount: Int): Boolean {
        val target = MessagesController.getInstance(currentAccount).getChat(channelId) ?: chat
        return target != null && !ChatObject.isNotInChat(target)
    }

    fun isSensitiveContent(currentAccount: Int): Boolean {
        if (messageObject.isSensitive()) return true
        if (hasSensitiveReasons(messageObject.messageOwner?.restriction_reason)) return true
        return isChatSensitive(currentAccount, channelId, chat)
    }

    companion object {
        const val HEART = "❤"

        @JvmStatic
        fun fromMessage(
            currentAccount: Int,
            msg: TLRPC.Message?,
            chat: TLRPC.Chat?,
            fromForYou: Boolean,
        ): ClipItem? {
            if (msg == null || msg.id <= 0 || msg is TLRPC.TL_messageService) return null
            val msgObj = MessageObject(currentAccount, msg, false, true)
            if (!msgObj.isVideo || msgObj.isRoundVideo || msgObj.isGif) return null
            val doc = msgObj.document ?: return null
            val dialogId = msgObj.dialogId
            if (dialogId >= 0) return null

            val channelId = -dialogId
            val resolvedChat = chat ?: MessagesController.getInstance(currentAccount).getChat(channelId)
            if (resolvedChat == null || !ChatObject.isChannelAndNotMegaGroup(resolvedChat)) return null

            var width = 0
            var height = 0
            var duration = msgObj.duration
            val attributes = doc.attributes
            if (attributes != null) {
                for (i in 0 until attributes.size) {
                    val attr = attributes[i]
                    if (attr is TLRPC.TL_documentAttributeVideo) {
                        width = attr.w
                        height = attr.h
                        if (attr.duration > 0) duration = attr.duration
                        break
                    }
                }
            }
            val vertical = width > 0 && height > 0 && height >= width * 0.9f
            return ClipItem(msgObj, dialogId, channelId, msg.id, resolvedChat, doc, width, height, duration, vertical, fromForYou)
        }

        @JvmStatic
        fun isHeartEmoji(emoji: String?): Boolean =
            emoji == "❤" || emoji == "❤️" || emoji == "♥"

        @JvmStatic
        fun isSameEmoji(a: String?, b: String?): Boolean {
            if (a == null || b == null) return false
            return a == b || (isHeartEmoji(a) && isHeartEmoji(b))
        }

        @JvmStatic
        fun hasSensitiveReasons(reasons: ArrayList<TLRPC.RestrictionReason>?): Boolean {
            if (reasons.isNullOrEmpty()) return false
            for (i in 0 until reasons.size) {
                val reason = reasons[i]?.reason ?: continue
                if (reason.isEmpty()) continue
                when (reason.lowercase(Locale.US)) {
                    "sensitive", "porn", "adult", "nsfw", "erotic" -> return true
                }
            }
            return false
        }

        @JvmStatic
        fun isChatSensitive(currentAccount: Int, channelId: Long, fallbackChat: TLRPC.Chat?): Boolean {
            val absId = kotlin.math.abs(channelId)
            val current = if (absId != 0L) MessagesController.getInstance(currentAccount).getChat(absId) else null
            if (hasSensitiveReasons(current?.restriction_reason)) return true
            return hasSensitiveReasons(fallbackChat?.restriction_reason)
        }
    }
}
