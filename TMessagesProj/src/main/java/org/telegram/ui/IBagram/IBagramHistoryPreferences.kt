package org.telegram.ui.IBagram

import android.content.Context
import android.content.SharedPreferences
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.ChatObject
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.UserConfig
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Persistent preferences for iBagram's local message history:
 * - Anti-Delete (preserving remotely deleted messages per chat scope + per-chat overrides)
 * - Edit History (saving previous versions of edited messages with formatting & media diffs)
 * - Visual badge styles, chat-list deleted markers, media cache preservation, and retention policy.
 */
object IBagramHistoryPreferences {

    fun interface ChangeListener {
        fun onHistoryPreferencesChanged()
    }

    private const val PREFS_NAME = "ibagram_history_prefs"

    private const val KEY_KEEP_DELETED = "keep_deleted"
    private const val KEY_KEEP_DELETED_PRIVATE = "keep_deleted_private"
    private const val KEY_KEEP_DELETED_GROUPS = "keep_deleted_groups"
    private const val KEY_KEEP_DELETED_CHANNELS = "keep_deleted_channels"
    private const val KEY_SHOW_DELETED_MARK = "show_deleted_mark"
    private const val KEY_DELETED_MARK_STYLE = "deleted_mark_style"
    private const val KEY_SHOW_DELETED_IN_DIALOGS = "show_deleted_in_dialogs"
    private const val KEY_PRESERVE_DELETED_MEDIA = "preserve_deleted_media"
    private const val KEY_KEEP_VIEW_ONCE = "keep_view_once"
    private const val KEY_KEEP_AUTO_DELETE_TIMER = "keep_auto_delete_timer"
    private const val KEY_IGNORE_OWN_MESSAGES = "ignore_own_messages"
    private const val KEY_GHOST_BUBBLE = "ghost_bubble"

    private const val KEY_KEEP_EDITS = "keep_edits"
    private const val KEY_KEEP_EDITS_PRIVATE = "keep_edits_private"
    private const val KEY_KEEP_EDITS_GROUPS = "keep_edits_groups"
    private const val KEY_KEEP_EDITS_CHANNELS = "keep_edits_channels"
    private const val KEY_SHOW_EDIT_COUNT_BADGE = "show_edit_count_badge"

    private const val KEY_HISTORY_LOCK = "history_lock"
    private const val KEY_CLEAR_ON_LOGOUT = "clear_on_logout"
    private const val KEY_BACKGROUND_SYNC = "background_sync"

    private const val KEY_RETENTION_DAYS = "retention_days"
    private const val KEY_CHAT_EXCEPTIONS_PREFIX = "chat_exceptions_acc_"

    private const val KEY_AUTO_FORWARD_ENABLED_PREFIX = "auto_forward_enabled_acc_"
    private const val KEY_AUTO_FORWARD_DIALOG_PREFIX = "auto_forward_dialog_acc_"
    private const val KEY_AUTO_FORWARD_DIALOGS_PREFIX = "auto_forward_dialogs_acc_"
    private const val KEY_AUTO_FORWARD_DIALOGS_INIT_PREFIX = "auto_forward_dialogs_init_acc_"
    private const val KEY_AUTO_FORWARD_DELETED = "auto_forward_deleted"
    private const val KEY_AUTO_FORWARD_EDITED = "auto_forward_edited"
    private const val KEY_AUTO_FORWARD_VIEW_ONCE = "auto_forward_view_once"
    private const val KEY_AUTO_FORWARD_MEDIA = "auto_forward_media"
    private const val KEY_AUTO_FORWARD_SILENT = "auto_forward_silent"

    const val RETENTION_7_DAYS = 7
    const val RETENTION_30_DAYS = 30
    const val RETENTION_90_DAYS = 90
    const val RETENTION_FOREVER = 0

    const val DELETED_MARK_ICON_TEXT = 0
    const val DELETED_MARK_ICON_ONLY = 1
    const val DELETED_MARK_TEXT_ONLY = 2

    const val EXCEPTION_NONE = 0
    const val EXCEPTION_EXCLUDE = -1
    const val EXCEPTION_INCLUDE = 1

    private val listeners = CopyOnWriteArrayList<ChangeListener>()
    private val exceptionsCache = ConcurrentHashMap<Int, ConcurrentHashMap<Long, Int>>()
    private val autoForwardTargetsCache = ConcurrentHashMap<Int, MutableSet<Long>>()
    private val autoForwardLock = Any()

    private fun getPrefs(): SharedPreferences =
        ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @JvmStatic
    fun addListener(listener: ChangeListener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    @JvmStatic
    fun removeListener(listener: ChangeListener) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        AndroidUtilities.runOnUIThread {
            for (listener in listeners) {
                listener.onHistoryPreferencesChanged()
            }
        }
    }

    @JvmStatic
    var isKeepDeletedEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_KEEP_DELETED, true)
        set(value) {
            if (isKeepDeletedEnabled == value) return
            getPrefs().edit().putBoolean(KEY_KEEP_DELETED, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isKeepDeletedPrivate: Boolean
        get() = getPrefs().getBoolean(KEY_KEEP_DELETED_PRIVATE, true)
        set(value) {
            if (isKeepDeletedPrivate == value) return
            getPrefs().edit().putBoolean(KEY_KEEP_DELETED_PRIVATE, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isKeepDeletedGroups: Boolean
        get() = getPrefs().getBoolean(KEY_KEEP_DELETED_GROUPS, true)
        set(value) {
            if (isKeepDeletedGroups == value) return
            getPrefs().edit().putBoolean(KEY_KEEP_DELETED_GROUPS, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isKeepDeletedChannels: Boolean
        get() = getPrefs().getBoolean(KEY_KEEP_DELETED_CHANNELS, false)
        set(value) {
            if (isKeepDeletedChannels == value) return
            getPrefs().edit().putBoolean(KEY_KEEP_DELETED_CHANNELS, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isShowDeletedMarkEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_SHOW_DELETED_MARK, true)
        set(value) {
            if (isShowDeletedMarkEnabled == value) return
            getPrefs().edit().putBoolean(KEY_SHOW_DELETED_MARK, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var deletedMarkStyle: Int
        get() = getPrefs().getInt(KEY_DELETED_MARK_STYLE, DELETED_MARK_ICON_TEXT)
        set(value) {
            val safe = when (value) {
                DELETED_MARK_ICON_ONLY, DELETED_MARK_TEXT_ONLY -> value
                else -> DELETED_MARK_ICON_TEXT
            }
            if (deletedMarkStyle == safe) return
            getPrefs().edit().putInt(KEY_DELETED_MARK_STYLE, safe).apply()
            notifyChanged()
        }

    @JvmStatic
    var isShowDeletedInDialogsEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_SHOW_DELETED_IN_DIALOGS, true)
        set(value) {
            if (isShowDeletedInDialogsEnabled == value) return
            getPrefs().edit().putBoolean(KEY_SHOW_DELETED_IN_DIALOGS, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isPreserveDeletedMediaEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_PRESERVE_DELETED_MEDIA, true)
        set(value) {
            if (isPreserveDeletedMediaEnabled == value) return
            getPrefs().edit().putBoolean(KEY_PRESERVE_DELETED_MEDIA, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isKeepViewOnceEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_KEEP_VIEW_ONCE, true)
        set(value) {
            if (isKeepViewOnceEnabled == value) return
            getPrefs().edit().putBoolean(KEY_KEEP_VIEW_ONCE, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isKeepAutoDeleteTimerEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_KEEP_AUTO_DELETE_TIMER, true)
        set(value) {
            if (isKeepAutoDeleteTimerEnabled == value) return
            getPrefs().edit().putBoolean(KEY_KEEP_AUTO_DELETE_TIMER, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isIgnoreOwnMessagesEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_IGNORE_OWN_MESSAGES, false)
        set(value) {
            if (isIgnoreOwnMessagesEnabled == value) return
            getPrefs().edit().putBoolean(KEY_IGNORE_OWN_MESSAGES, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isGhostBubbleEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_GHOST_BUBBLE, false)
        set(value) {
            if (isGhostBubbleEnabled == value) return
            getPrefs().edit().putBoolean(KEY_GHOST_BUBBLE, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isHistoryLockEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_HISTORY_LOCK, false)
        set(value) {
            if (isHistoryLockEnabled == value) return
            getPrefs().edit().putBoolean(KEY_HISTORY_LOCK, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isClearOnLogoutEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_CLEAR_ON_LOGOUT, false)
        set(value) {
            if (isClearOnLogoutEnabled == value) return
            getPrefs().edit().putBoolean(KEY_CLEAR_ON_LOGOUT, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isBackgroundSyncEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_BACKGROUND_SYNC, false)
        set(value) {
            if (isBackgroundSyncEnabled == value) return
            getPrefs().edit().putBoolean(KEY_BACKGROUND_SYNC, value).apply()
            IBagramBackgroundSyncService.syncServiceState(ApplicationLoader.applicationContext)
            notifyChanged()
        }

    @JvmStatic
    var isKeepEditsEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_KEEP_EDITS, true)
        set(value) {
            if (isKeepEditsEnabled == value) return
            getPrefs().edit().putBoolean(KEY_KEEP_EDITS, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isKeepEditsPrivate: Boolean
        get() = getPrefs().getBoolean(KEY_KEEP_EDITS_PRIVATE, true)
        set(value) {
            if (isKeepEditsPrivate == value) return
            getPrefs().edit().putBoolean(KEY_KEEP_EDITS_PRIVATE, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isKeepEditsGroups: Boolean
        get() = getPrefs().getBoolean(KEY_KEEP_EDITS_GROUPS, true)
        set(value) {
            if (isKeepEditsGroups == value) return
            getPrefs().edit().putBoolean(KEY_KEEP_EDITS_GROUPS, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isKeepEditsChannels: Boolean
        get() = getPrefs().getBoolean(KEY_KEEP_EDITS_CHANNELS, false)
        set(value) {
            if (isKeepEditsChannels == value) return
            getPrefs().edit().putBoolean(KEY_KEEP_EDITS_CHANNELS, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isShowEditCountBadgeEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_SHOW_EDIT_COUNT_BADGE, true)
        set(value) {
            if (isShowEditCountBadgeEnabled == value) return
            getPrefs().edit().putBoolean(KEY_SHOW_EDIT_COUNT_BADGE, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var retentionDays: Int
        get() = getPrefs().getInt(KEY_RETENTION_DAYS, RETENTION_30_DAYS)
        set(value) {
            if (retentionDays == value) return
            getPrefs().edit().putInt(KEY_RETENTION_DAYS, value).apply()
            notifyChanged()
        }

    @JvmStatic
    fun isAnyFeatureEnabled(): Boolean =
        isKeepDeletedEnabled || isKeepEditsEnabled || isKeepViewOnceEnabled || isKeepAutoDeleteTimerEnabled

    /* ==================== Per-chat exceptions (whitelist / blacklist) ==================== */

    private fun getExceptionsMap(account: Int): ConcurrentHashMap<Long, Int> {
        val safeAccount = account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        return exceptionsCache.computeIfAbsent(safeAccount) {
            val map = ConcurrentHashMap<Long, Int>()
            val stored = getPrefs().getStringSet("$KEY_CHAT_EXCEPTIONS_PREFIX$safeAccount", null)
            if (stored != null) {
                for (entry in stored) {
                    val idx = entry.indexOf(':')
                    if (idx <= 0 || idx >= entry.length - 1) continue
                    val did = entry.substring(0, idx).toLongOrNull() ?: continue
                    val mode = entry.substring(idx + 1).toIntOrNull() ?: continue
                    if (did != 0L && (mode == EXCEPTION_EXCLUDE || mode == EXCEPTION_INCLUDE)) {
                        map[did] = mode
                    }
                }
            }
            map
        }
    }

    private fun persistExceptions(account: Int, map: ConcurrentHashMap<Long, Int>) {
        val safeAccount = account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        val encoded = HashSet<String>(map.size)
        for ((did, mode) in map) {
            if (did != 0L && (mode == EXCEPTION_EXCLUDE || mode == EXCEPTION_INCLUDE)) {
                encoded.add("$did:$mode")
            }
        }
        getPrefs().edit().putStringSet("$KEY_CHAT_EXCEPTIONS_PREFIX$safeAccount", encoded).apply()
        notifyChanged()
    }

    @JvmStatic
    fun getChatException(account: Int, dialogId: Long): Int {
        if (dialogId == 0L) return EXCEPTION_NONE
        return getExceptionsMap(account)[dialogId] ?: EXCEPTION_NONE
    }

    @JvmStatic
    fun setChatException(account: Int, dialogId: Long, mode: Int) {
        if (dialogId == 0L) return
        val map = getExceptionsMap(account)
        if (mode == EXCEPTION_EXCLUDE || mode == EXCEPTION_INCLUDE) {
            if (map[dialogId] == mode) return
            map[dialogId] = mode
        } else {
            if (map.remove(dialogId) == null) return
        }
        persistExceptions(account, map)
    }

    @JvmStatic
    fun getAllChatExceptions(account: Int): Map<Long, Int> = HashMap(getExceptionsMap(account))

    @JvmStatic
    fun getChatExceptionsCount(account: Int): Int = getExceptionsMap(account).size

    @JvmStatic
    fun clearChatExceptions(account: Int) {
        val map = getExceptionsMap(account)
        if (map.isEmpty()) return
        map.clear()
        persistExceptions(account, map)
    }

    /* ==================== Auto-forward archive destinations (multi-target) ==================== */

    private fun getAutoForwardTargetSetLocked(account: Int): MutableSet<Long> {
        val safeAccount = account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        return autoForwardTargetsCache.getOrPut(safeAccount) {
            val prefs = getPrefs()
            val set = LinkedHashSet<Long>()
            val initKey = "$KEY_AUTO_FORWARD_DIALOGS_INIT_PREFIX$safeAccount"
            val setKey = "$KEY_AUTO_FORWARD_DIALOGS_PREFIX$safeAccount"
            if (prefs.getBoolean(initKey, false)) {
                val stored = prefs.getStringSet(setKey, null)
                if (stored != null) {
                    for (entry in stored) {
                        val did = entry.toLongOrNull() ?: continue
                        if (did != 0L) set.add(did)
                    }
                }
            } else {
                // One-time seamless migration from legacy single target
                val legacy = prefs.getLong("$KEY_AUTO_FORWARD_DIALOG_PREFIX$safeAccount", 0L)
                if (legacy != 0L) {
                    set.add(legacy)
                } else if (isAutoForwardEnabled(safeAccount)) {
                    val selfId = UserConfig.getInstance(safeAccount).getClientUserId()
                    if (selfId != 0L) set.add(selfId)
                }
                val encoded = HashSet<String>(set.size)
                for (did in set) encoded.add(did.toString())
                prefs.edit()
                    .putStringSet(setKey, encoded)
                    .putBoolean(initKey, true)
                    .apply()
            }
            set
        }
    }

    private fun persistAutoForwardTargetsLocked(account: Int, set: MutableSet<Long>) {
        val safeAccount = account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        val encoded = HashSet<String>(set.size)
        for (did in set) {
            if (did != 0L) encoded.add(did.toString())
        }
        getPrefs().edit()
            .putStringSet("$KEY_AUTO_FORWARD_DIALOGS_PREFIX$safeAccount", encoded)
            .putBoolean("$KEY_AUTO_FORWARD_DIALOGS_INIT_PREFIX$safeAccount", true)
            .putLong("$KEY_AUTO_FORWARD_DIALOG_PREFIX$safeAccount", set.firstOrNull() ?: 0L)
            .apply()
    }

    @JvmStatic
    fun isAutoForwardEnabled(account: Int): Boolean {
        val safeAccount = account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        return getPrefs().getBoolean("$KEY_AUTO_FORWARD_ENABLED_PREFIX$safeAccount", false)
    }

    @JvmStatic
    fun setAutoForwardEnabled(account: Int, enabled: Boolean) {
        val safeAccount = account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        if (isAutoForwardEnabled(safeAccount) == enabled) return
        val prefs = getPrefs()
        val initKey = "$KEY_AUTO_FORWARD_DIALOGS_INIT_PREFIX$safeAccount"
        val wasInit = prefs.getBoolean(initKey, false)
        prefs.edit().putBoolean("$KEY_AUTO_FORWARD_ENABLED_PREFIX$safeAccount", enabled).apply()
        if (enabled && !wasInit) {
            synchronized(autoForwardLock) {
                val set = getAutoForwardTargetSetLocked(safeAccount)
                if (set.isEmpty()) {
                    val selfId = UserConfig.getInstance(safeAccount).getClientUserId()
                    if (selfId != 0L) {
                        set.add(selfId)
                        persistAutoForwardTargetsLocked(safeAccount, set)
                    }
                }
            }
        }
        notifyChanged()
    }

    @JvmStatic
    fun getAutoForwardDialogIds(account: Int): List<Long> = synchronized(autoForwardLock) {
        ArrayList(getAutoForwardTargetSetLocked(account))
    }

    @JvmStatic
    fun isAutoForwardDialogSelected(account: Int, dialogId: Long): Boolean {
        if (dialogId == 0L) return false
        return synchronized(autoForwardLock) {
            getAutoForwardTargetSetLocked(account).contains(dialogId)
        }
    }

    @JvmStatic
    fun isAutoForwardSavedMessagesIncluded(account: Int): Boolean {
        val selfId = UserConfig.getInstance(account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)).getClientUserId()
        return selfId != 0L && isAutoForwardDialogSelected(account, selfId)
    }

    @JvmStatic
    fun setAutoForwardSavedMessagesIncluded(account: Int, included: Boolean) {
        val safeAccount = account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        val selfId = UserConfig.getInstance(safeAccount).getClientUserId()
        if (selfId == 0L) return
        val changed = synchronized(autoForwardLock) {
            val set = getAutoForwardTargetSetLocked(safeAccount)
            val modified = if (included) set.add(selfId) else set.remove(selfId)
            if (modified) persistAutoForwardTargetsLocked(safeAccount, set)
            modified
        }
        if (changed) notifyChanged()
    }

    @JvmStatic
    fun toggleAutoForwardDialogId(account: Int, dialogId: Long): Boolean {
        if (dialogId == 0L) return false
        val safeAccount = account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        val nowSelected = synchronized(autoForwardLock) {
            val set = getAutoForwardTargetSetLocked(safeAccount)
            val added = if (set.contains(dialogId)) {
                set.remove(dialogId)
                false
            } else {
                set.add(dialogId)
                true
            }
            persistAutoForwardTargetsLocked(safeAccount, set)
            added
        }
        notifyChanged()
        return nowSelected
    }

    @JvmStatic
    fun removeAutoForwardDialogId(account: Int, dialogId: Long) {
        if (dialogId == 0L) return
        val safeAccount = account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        val changed = synchronized(autoForwardLock) {
            val set = getAutoForwardTargetSetLocked(safeAccount)
            val removed = set.remove(dialogId)
            if (removed) persistAutoForwardTargetsLocked(safeAccount, set)
            removed
        }
        if (changed) notifyChanged()
    }

    @JvmStatic
    fun clearAutoForwardDialogIds(account: Int) {
        val safeAccount = account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        synchronized(autoForwardLock) {
            val set = getAutoForwardTargetSetLocked(safeAccount)
            set.clear()
            autoForwardTargetsCache.remove(safeAccount)
            getPrefs().edit()
                .remove("$KEY_AUTO_FORWARD_DIALOGS_PREFIX$safeAccount")
                .remove("$KEY_AUTO_FORWARD_DIALOGS_INIT_PREFIX$safeAccount")
                .remove("$KEY_AUTO_FORWARD_DIALOG_PREFIX$safeAccount")
                .apply()
        }
        notifyChanged()
    }

    @JvmStatic
    fun getEffectiveAutoForwardDialogIds(account: Int): List<Long> {
        val safeAccount = account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        if (!isAutoForwardEnabled(safeAccount)) return emptyList()
        return getAutoForwardDialogIds(safeAccount)
    }

    @JvmStatic
    fun getAutoForwardDialogId(account: Int): Long =
        getAutoForwardDialogIds(account).firstOrNull() ?: 0L

    @JvmStatic
    fun setAutoForwardDialogId(account: Int, dialogId: Long) {
        val safeAccount = account.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        synchronized(autoForwardLock) {
            val set = getAutoForwardTargetSetLocked(safeAccount)
            set.clear()
            if (dialogId != 0L) set.add(dialogId)
            persistAutoForwardTargetsLocked(safeAccount, set)
        }
        notifyChanged()
    }

    @JvmStatic
    fun getEffectiveAutoForwardDialogId(account: Int): Long =
        getEffectiveAutoForwardDialogIds(account).firstOrNull() ?: 0L

    @JvmStatic
    var isAutoForwardDeletedEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_AUTO_FORWARD_DELETED, true)
        set(value) {
            if (isAutoForwardDeletedEnabled == value) return
            getPrefs().edit().putBoolean(KEY_AUTO_FORWARD_DELETED, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isAutoForwardEditedEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_AUTO_FORWARD_EDITED, true)
        set(value) {
            if (isAutoForwardEditedEnabled == value) return
            getPrefs().edit().putBoolean(KEY_AUTO_FORWARD_EDITED, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isAutoForwardViewOnceEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_AUTO_FORWARD_VIEW_ONCE, true)
        set(value) {
            if (isAutoForwardViewOnceEnabled == value) return
            getPrefs().edit().putBoolean(KEY_AUTO_FORWARD_VIEW_ONCE, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isAutoForwardMediaEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_AUTO_FORWARD_MEDIA, true)
        set(value) {
            if (isAutoForwardMediaEnabled == value) return
            getPrefs().edit().putBoolean(KEY_AUTO_FORWARD_MEDIA, value).apply()
            notifyChanged()
        }

    @JvmStatic
    var isAutoForwardSilentEnabled: Boolean
        get() = getPrefs().getBoolean(KEY_AUTO_FORWARD_SILENT, true)
        set(value) {
            if (isAutoForwardSilentEnabled == value) return
            getPrefs().edit().putBoolean(KEY_AUTO_FORWARD_SILENT, value).apply()
            notifyChanged()
        }

    private fun isAutoForwardTargetDialog(account: Int, dialogId: Long): Boolean {
        if (dialogId == 0L || !isAutoForwardEnabled(account)) return false
        return synchronized(autoForwardLock) {
            getAutoForwardTargetSetLocked(account).contains(dialogId)
        }
    }

    /* ==================== Scope evaluation ==================== */

    private enum class DialogScope {
        PRIVATE,
        GROUP,
        CHANNEL,
        UNSUPPORTED,
    }

    private fun resolveDialogScope(account: Int, dialogId: Long): DialogScope {
        if (dialogId == 0L) return DialogScope.UNSUPPORTED
        if (DialogObject.isEncryptedDialog(dialogId)) {
            return DialogScope.PRIVATE
        }
        if (DialogObject.isUserDialog(dialogId)) {
            val selfId = UserConfig.getInstance(account).getClientUserId()
            if (selfId != 0L && dialogId == selfId) {
                return DialogScope.UNSUPPORTED
            }
            return DialogScope.PRIVATE
        }
        if (DialogObject.isChatDialog(dialogId)) {
            val chatId = -dialogId
            val mc = MessagesController.getInstance(account)
            val chat = mc.getChat(chatId) ?: org.telegram.messenger.MessagesStorage.getInstance(account).getChatSync(chatId)
            if (chat == null) {
                return DialogScope.GROUP
            }
            return if (ChatObject.isChannelAndNotMegaGroup(chat)) {
                DialogScope.CHANNEL
            } else {
                DialogScope.GROUP
            }
        }
        return DialogScope.UNSUPPORTED
    }

    @JvmStatic
    fun shouldKeepDeleted(account: Int, dialogId: Long): Boolean {
        if (!isKeepDeletedEnabled || dialogId == 0L || isAutoForwardTargetDialog(account, dialogId)) return false
        when (getChatException(account, dialogId)) {
            EXCEPTION_EXCLUDE -> return false
            EXCEPTION_INCLUDE -> return true
        }
        return when (resolveDialogScope(account, dialogId)) {
            DialogScope.PRIVATE -> isKeepDeletedPrivate
            DialogScope.GROUP -> isKeepDeletedGroups
            DialogScope.CHANNEL -> isKeepDeletedChannels
            DialogScope.UNSUPPORTED -> false
        }
    }

    @JvmStatic
    fun shouldKeepEdits(account: Int, dialogId: Long): Boolean {
        if (!isKeepEditsEnabled || dialogId == 0L || isAutoForwardTargetDialog(account, dialogId)) return false
        when (getChatException(account, dialogId)) {
            EXCEPTION_EXCLUDE -> return false
            EXCEPTION_INCLUDE -> return true
        }
        return when (resolveDialogScope(account, dialogId)) {
            DialogScope.PRIVATE -> isKeepEditsPrivate
            DialogScope.GROUP -> isKeepEditsGroups
            DialogScope.CHANNEL -> isKeepEditsChannels
            DialogScope.UNSUPPORTED -> false
        }
    }

    @JvmStatic
    fun shouldKeepViewOnce(account: Int, dialogId: Long): Boolean {
        if (!isKeepViewOnceEnabled || dialogId == 0L || isAutoForwardTargetDialog(account, dialogId)) return false
        when (getChatException(account, dialogId)) {
            EXCEPTION_EXCLUDE -> return false
            EXCEPTION_INCLUDE -> return true
        }
        return when (resolveDialogScope(account, dialogId)) {
            DialogScope.PRIVATE, DialogScope.GROUP, DialogScope.CHANNEL -> true
            DialogScope.UNSUPPORTED -> false
        }
    }

    @JvmStatic
    fun shouldKeepAutoDeleteTimer(account: Int, dialogId: Long): Boolean {
        if (!isKeepAutoDeleteTimerEnabled || dialogId == 0L || isAutoForwardTargetDialog(account, dialogId)) return false
        when (getChatException(account, dialogId)) {
            EXCEPTION_EXCLUDE -> return false
            EXCEPTION_INCLUDE -> return true
        }
        return when (resolveDialogScope(account, dialogId)) {
            DialogScope.PRIVATE, DialogScope.GROUP, DialogScope.CHANNEL -> true
            DialogScope.UNSUPPORTED -> false
        }
    }
}
