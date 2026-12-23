package org.telegram.ui.Clips

import android.text.TextUtils
import org.telegram.messenger.ChatObject
import org.telegram.messenger.ContactsController
import org.telegram.messenger.DialogObject
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.MessagesController
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.messenger.UserObject
import org.telegram.tgnet.TLRPC
import java.util.Locale

object ClipsShareDialogsHelper {

    fun getShareableDialogs(currentAccount: Int, usersOnly: Boolean, maxCount: Int): ArrayList<Long> {
        val raw = ArrayList<Long>()
        val config = UserConfig.getInstance(currentAccount)
        val mc = MessagesController.getInstance(currentAccount)
        val selfUserId = config.clientUserId
        if (selfUserId != 0L) raw.add(selfUserId)

        if (config.suggestContacts) {
            MediaDataController.getInstance(currentAccount).hints?.forEach { peer ->
                val uid = peer?.peer?.user_id ?: 0L
                if (uid != 0L) {
                    val user = mc.getUser(uid)
                    if (user != null && !UserObject.isDeleted(user) && !UserObject.isService(user.id)) {
                        raw.add(uid)
                    }
                }
            }
        }

        val archivedDialogs = ArrayList<Long>()
        mc.allDialogs?.forEach { dialog ->
            if (dialog !is TLRPC.TL_dialog || dialog.id == selfUserId || DialogObject.isEncryptedDialog(dialog.id)) {
                return@forEach
            }
            if (DialogObject.isUserDialog(dialog.id)) {
                val user = mc.getUser(dialog.id)
                if (user != null && !UserObject.isBot(user) && !UserObject.isDeleted(user) && !UserObject.isService(user.id)) {
                    if (dialog.folder_id == 1) archivedDialogs.add(dialog.id) else raw.add(dialog.id)
                }
            } else if (!usersOnly) {
                val chat = mc.getChat(-dialog.id)
                if (canForwardToChat(chat)) {
                    if (dialog.folder_id == 1) archivedDialogs.add(dialog.id) else raw.add(dialog.id)
                }
            }
        }
        raw.addAll(archivedDialogs)

        val seen = HashSet<Long>()
        val result = ArrayList<Long>()
        for (id in raw) {
            if (seen.add(id)) {
                result.add(id)
                if (maxCount > 0 && result.size >= maxCount) break
            }
        }
        return result
    }

    private fun canForwardToChat(chat: TLRPC.Chat?): Boolean {
        if (chat == null || chat.forum || ChatObject.isNotInChat(chat)) return false
        if (chat.gigagroup && !ChatObject.hasAdminRights(chat)) return false
        if (ChatObject.isChannel(chat) && !chat.megagroup) {
            return chat.creator || (chat.admin_rights?.post_messages == true)
        }
        return ChatObject.canSendMessages(chat)
    }

    fun getDisplayName(currentAccount: Int, dialogId: Long): String {
        val selfId = UserConfig.getInstance(currentAccount).clientUserId
        if (dialogId == selfId) return LocaleController.getString(R.string.SavedMessages)
        val mc = MessagesController.getInstance(currentAccount)
        return if (DialogObject.isUserDialog(dialogId)) {
            val user = mc.getUser(dialogId) ?: return ""
            if (UserObject.isUserSelf(user)) {
                LocaleController.getString(R.string.SavedMessages)
            } else {
                ContactsController.formatName(user.first_name, user.last_name)?.trim().orEmpty()
            }
        } else {
            mc.getChat(-dialogId)?.title.orEmpty()
        }
    }

    fun matchesQuery(currentAccount: Int, dialogId: Long, queryLower: String): Boolean {
        if (queryLower.isEmpty()) return true
        if (getDisplayName(currentAccount, dialogId).lowercase(Locale.getDefault()).contains(queryLower)) {
            return true
        }
        val mc = MessagesController.getInstance(currentAccount)
        val username = if (DialogObject.isUserDialog(dialogId)) {
            mc.getUser(dialogId)?.let { UserObject.getPublicUsername(it) }
        } else {
            mc.getChat(-dialogId)?.let { ChatObject.getPublicUsername(it) }
        }
        return !TextUtils.isEmpty(username) && username!!.lowercase(Locale.US).contains(queryLower)
    }
}
