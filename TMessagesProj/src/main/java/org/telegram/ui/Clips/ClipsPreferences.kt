package org.telegram.ui.Clips

import android.content.Context
import android.content.SharedPreferences
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.UserConfig
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

class ClipsPreferences(private val currentAccount: Int) {

    fun interface ChangeListener {
        fun onClipsPreferencesChanged(account: Int, feedFilterChanged: Boolean)
    }

    private val prefs: SharedPreferences = ApplicationLoader.applicationContext
        .getSharedPreferences("clips_prefs_$currentAccount", Context.MODE_PRIVATE)
    private val boostedChannelIds = HashSet<Long>()
    private val hiddenChannelIds = HashSet<Long>()
    private val savedFavorites = HashMap<String, Int>()

    init {
        loadIds(KEY_BOOSTED, boostedChannelIds)
        loadIds(KEY_HIDDEN, hiddenChannelIds)
        loadSavedFavorites()
    }

    private fun loadIds(key: String, out: MutableSet<Long>) {
        out.clear()
        prefs.getStringSet(key, null)?.forEach { raw ->
            raw.toLongOrNull()?.let { out.add(it) }
        }
    }

    private fun saveIds(key: String, values: Set<Long>) {
        prefs.edit().putStringSet(key, values.mapTo(HashSet(values.size)) { it.toString() }).apply()
    }

    private fun loadSavedFavorites() {
        savedFavorites.clear()
        prefs.getStringSet(KEY_SAVED_FAVORITES, null)?.forEach { entry ->
            val sep = entry.indexOf('=')
            if (sep > 0 && sep < entry.length - 1) {
                val clipKey = entry.substring(0, sep)
                val msgId = entry.substring(sep + 1).toIntOrNull() ?: 0
                savedFavorites[clipKey] = msgId
            } else if (entry.isNotEmpty()) {
                savedFavorites[entry] = 0
            }
        }
    }

    private fun saveSavedFavorites() {
        val out = savedFavorites.entries.mapTo(HashSet(savedFavorites.size)) { "${it.key}=${it.value}" }
        prefs.edit().putStringSet(KEY_SAVED_FAVORITES, out).apply()
    }

    @Synchronized
    fun markInteresting(channelId: Long) {
        val absId = abs(channelId)
        if (absId == 0L) return
        val removedHidden = hiddenChannelIds.remove(absId)
        boostedChannelIds.add(absId)
        saveIds(KEY_HIDDEN, hiddenChannelIds)
        saveIds(KEY_BOOSTED, boostedChannelIds)
        if (removedHidden) notifyChanged(currentAccount, true)
    }

    @Synchronized
    fun markNotInterested(channelId: Long) {
        val absId = abs(channelId)
        if (absId == 0L) return
        boostedChannelIds.remove(absId)
        val added = hiddenChannelIds.add(absId)
        saveIds(KEY_BOOSTED, boostedChannelIds)
        saveIds(KEY_HIDDEN, hiddenChannelIds)
        if (added) notifyChanged(currentAccount, true)
    }

    @Synchronized
    fun isBlacklisted(channelId: Long): Boolean = hiddenChannelIds.contains(abs(channelId))

    fun addToBlacklist(channelId: Long) = markNotInterested(channelId)

    @Synchronized
    fun removeFromBlacklist(channelId: Long) {
        val absId = abs(channelId)
        if (absId == 0L) return
        if (hiddenChannelIds.remove(absId)) {
            saveIds(KEY_HIDDEN, hiddenChannelIds)
            notifyChanged(currentAccount, true)
        }
    }

    @Synchronized
    fun clearBlacklist() {
        if (hiddenChannelIds.isEmpty()) return
        hiddenChannelIds.clear()
        saveIds(KEY_HIDDEN, hiddenChannelIds)
        notifyChanged(currentAccount, true)
    }

    @Synchronized
    fun getBlacklistedChannels(): ArrayList<Long> = ArrayList(hiddenChannelIds)

    @Synchronized
    fun getBlacklistCount(): Int = hiddenChannelIds.size

    @Synchronized
    fun isBoosted(channelId: Long): Boolean = boostedChannelIds.contains(abs(channelId))

    @Synchronized
    fun getBoostedChannels(): ArrayList<Long> = ArrayList(boostedChannelIds)

    var selectedTab: Int
        get() = if (prefs.getInt(KEY_SELECTED_TAB, 0) == 1) 1 else 0
        set(value) = prefs.edit().putInt(KEY_SELECTED_TAB, if (value == 1) 1 else 0).apply()

    var isAutoScrollEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SCROLL, false)
        set(value) {
            if (prefs.getBoolean(KEY_AUTO_SCROLL, false) == value) return
            prefs.edit().putBoolean(KEY_AUTO_SCROLL, value).apply()
            notifyChanged(currentAccount, false)
        }

    var isExcludeArchivedEnabled: Boolean
        get() = prefs.getBoolean(KEY_EXCLUDE_ARCHIVED, true)
        set(value) {
            if (prefs.getBoolean(KEY_EXCLUDE_ARCHIVED, true) == value) return
            prefs.edit().putBoolean(KEY_EXCLUDE_ARCHIVED, value).apply()
            notifyChanged(currentAccount, true)
        }

    var isShowSensitiveEnabled: Boolean
        get() = prefs.getBoolean(KEY_SHOW_SENSITIVE, false)
        set(value) {
            if (prefs.getBoolean(KEY_SHOW_SENSITIVE, false) == value) return
            prefs.edit().putBoolean(KEY_SHOW_SENSITIVE, value).apply()
            notifyChanged(currentAccount, true)
        }

    var addedFolderId: Int
        get() = prefs.getInt(KEY_ADDED_FOLDER_ID, -1)
        set(value) = prefs.edit().putInt(KEY_ADDED_FOLDER_ID, value).apply()

    @Synchronized
    fun isSavedFavorite(clipKey: String): Boolean = savedFavorites.containsKey(clipKey)

    @Synchronized
    fun markSavedFavorite(clipKey: String, savedMsgId: Int) {
        savedFavorites[clipKey] = savedMsgId
        saveSavedFavorites()
    }

    @Synchronized
    fun updateSavedFavoriteMessageId(clipKey: String, savedMsgId: Int) {
        if (savedMsgId > 0 && savedFavorites.containsKey(clipKey)) {
            savedFavorites[clipKey] = savedMsgId
            saveSavedFavorites()
        }
    }

    @Synchronized
    fun removeSavedFavorite(clipKey: String): Int {
        val removed = savedFavorites.remove(clipKey) ?: return 0
        saveSavedFavorites()
        return removed
    }

    companion object {
        private const val KEY_BOOSTED = "boosted_channels"
        private const val KEY_HIDDEN = "hidden_channels"
        private const val KEY_SELECTED_TAB = "selected_tab"
        private const val KEY_AUTO_SCROLL = "auto_scroll"
        private const val KEY_ADDED_FOLDER_ID = "added_folder_id"
        private const val KEY_EXCLUDE_ARCHIVED = "exclude_archived"
        private const val KEY_SHOW_SENSITIVE = "show_sensitive"
        private const val KEY_SAVED_FAVORITES = "saved_favorites"

        private val instances = arrayOfNulls<ClipsPreferences>(UserConfig.MAX_ACCOUNT_COUNT)
        private val listeners = CopyOnWriteArrayList<ChangeListener>()

        @JvmStatic
        @Synchronized
        fun getInstance(currentAccount: Int): ClipsPreferences {
            val safe = currentAccount
                .takeIf { it in 0 until UserConfig.MAX_ACCOUNT_COUNT }
                ?: UserConfig.selectedAccount.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
            return instances[safe] ?: ClipsPreferences(safe).also { instances[safe] = it }
        }

        @JvmStatic
        fun addChangeListener(listener: ChangeListener) {
            if (!listeners.contains(listener)) listeners.add(listener)
        }

        @JvmStatic
        fun removeChangeListener(listener: ChangeListener) {
            listeners.remove(listener)
        }

        private fun notifyChanged(account: Int, feedFilterChanged: Boolean) {
            AndroidUtilities.runOnUIThread {
                for (listener in listeners) {
                    listener.onClipsPreferencesChanged(account, feedFilterChanged)
                }
            }
        }
    }
}
