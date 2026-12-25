package org.telegram.ui.Clips

import android.content.Context
import android.content.SharedPreferences
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.UserConfig
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.pow

class ClipsPreferences(private val currentAccount: Int) {

    fun interface ChangeListener {
        fun onClipsPreferencesChanged(account: Int, feedFilterChanged: Boolean)
    }

    private data class ChannelAffinity(
        var score: Float,
        var updatedAtSec: Long,
        var lastServedSec: Long,
        var consecutiveSkips: Int,
    )

    private data class ChannelCursor(
        var offsetId: Int,
        var updatedAtSec: Long,
    )

    private val prefs: SharedPreferences = ApplicationLoader.applicationContext
        .getSharedPreferences("clips_prefs_$currentAccount", Context.MODE_PRIVATE)
    private val boostedChannelIds = HashSet<Long>()
    private val hiddenChannelIds = HashSet<Long>()
    private val savedFavorites = HashMap<String, Int>()
    private val watchedClips = LinkedHashMap<String, Long>(256, 0.75f, true)
    private val channelAffinities = HashMap<Long, ChannelAffinity>()
    private val channelCursors = HashMap<Long, ChannelCursor>()

    private var watchedDirty = false
    private var affinityDirty = false
    private var cursorsDirty = false

    private val flushRunnable = Runnable { flushPendingWrites() }

    init {
        loadIds(KEY_BOOSTED, boostedChannelIds)
        loadIds(KEY_HIDDEN, hiddenChannelIds)
        loadSavedFavorites()
        loadWatchedHistory()
        loadChannelAffinities()
        loadChannelCursors()
    }

    private fun nowSec(): Long = System.currentTimeMillis() / 1000L

    private fun scheduleFlush() {
        AndroidUtilities.cancelRunOnUIThread(flushRunnable)
        AndroidUtilities.runOnUIThread(flushRunnable, FLUSH_DEBOUNCE_MS)
    }

    @Synchronized
    fun flushPendingWrites() {
        AndroidUtilities.cancelRunOnUIThread(flushRunnable)
        if (!watchedDirty && !affinityDirty && !cursorsDirty) return
        val editor = prefs.edit()
        if (watchedDirty) {
            pruneWatchedLocked(nowSec())
            val sb = StringBuilder(watchedClips.size * 24)
            for ((key, ts) in watchedClips) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(key).append('=').append(ts)
            }
            editor.putString(KEY_WATCHED_HISTORY, sb.toString())
            watchedDirty = false
        }
        if (affinityDirty) {
            pruneAffinitiesLocked(nowSec())
            val sb = StringBuilder(channelAffinities.size * 36)
            for ((cid, a) in channelAffinities) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(cid).append(',')
                    .append((a.score * 10f).toInt()).append(',')
                    .append(a.updatedAtSec).append(',')
                    .append(a.lastServedSec).append(',')
                    .append(a.consecutiveSkips)
            }
            editor.putString(KEY_CHANNEL_AFFINITY, sb.toString())
            affinityDirty = false
        }
        if (cursorsDirty) {
            pruneCursorsLocked(nowSec())
            val sb = StringBuilder(channelCursors.size * 28)
            for ((cid, c) in channelCursors) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(cid).append(',').append(c.offsetId).append(',').append(c.updatedAtSec)
            }
            editor.putString(KEY_CHANNEL_CURSORS, sb.toString())
            cursorsDirty = false
        }
        editor.apply()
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

    private fun loadWatchedHistory() {
        watchedClips.clear()
        val raw = prefs.getString(KEY_WATCHED_HISTORY, null).orEmpty()
        if (raw.isEmpty()) return
        val cutoff = nowSec() - WATCHED_TTL_SEC
        for (line in raw.split('\n')) {
            val sep = line.indexOf('=')
            if (sep <= 0 || sep >= line.length - 1) continue
            val key = line.substring(0, sep)
            val ts = line.substring(sep + 1).toLongOrNull() ?: continue
            if (ts >= cutoff) {
                watchedClips[key] = ts
            }
        }
        pruneWatchedLocked(nowSec())
    }

    private fun pruneWatchedLocked(now: Long) {
        val cutoff = now - WATCHED_TTL_SEC
        val it = watchedClips.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value < cutoff || watchedClips.size > MAX_WATCHED_HISTORY) {
                it.remove()
            } else {
                break
            }
        }
    }

    private fun loadChannelAffinities() {
        channelAffinities.clear()
        val raw = prefs.getString(KEY_CHANNEL_AFFINITY, null).orEmpty()
        if (raw.isEmpty()) return
        val cutoff = nowSec() - AFFINITY_TTL_SEC
        for (line in raw.split('\n')) {
            val parts = line.split(',')
            if (parts.size < 5) continue
            val cid = parts[0].toLongOrNull() ?: continue
            val scoreTenths = parts[1].toIntOrNull() ?: continue
            val updatedAt = parts[2].toLongOrNull() ?: continue
            val lastServed = parts[3].toLongOrNull() ?: 0L
            val skips = parts[4].toIntOrNull() ?: 0
            if (updatedAt < cutoff && lastServed < cutoff) continue
            channelAffinities[cid] = ChannelAffinity(
                score = (scoreTenths / 10f).coerceIn(MIN_AFFINITY_SCORE, MAX_AFFINITY_SCORE),
                updatedAtSec = updatedAt,
                lastServedSec = lastServed,
                consecutiveSkips = skips.coerceIn(0, 10),
            )
        }
    }

    private fun pruneAffinitiesLocked(now: Long) {
        val cutoff = now - AFFINITY_TTL_SEC
        val it = channelAffinities.entries.iterator()
        while (it.hasNext()) {
            val a = it.next().value
            if (a.updatedAtSec < cutoff && a.lastServedSec < cutoff) {
                it.remove()
            }
        }
        if (channelAffinities.size > MAX_AFFINITY_CHANNELS) {
            val oldest = channelAffinities.entries
                .sortedBy { maxOf(it.value.updatedAtSec, it.value.lastServedSec) }
                .take(channelAffinities.size - MAX_AFFINITY_CHANNELS)
            for (entry in oldest) {
                channelAffinities.remove(entry.key)
            }
        }
    }

    private fun loadChannelCursors() {
        channelCursors.clear()
        val raw = prefs.getString(KEY_CHANNEL_CURSORS, null).orEmpty()
        if (raw.isEmpty()) return
        val cutoff = nowSec() - CURSOR_TTL_SEC
        for (line in raw.split('\n')) {
            val parts = line.split(',')
            if (parts.size < 3) continue
            val cid = parts[0].toLongOrNull() ?: continue
            val offsetId = parts[1].toIntOrNull() ?: continue
            val updatedAt = parts[2].toLongOrNull() ?: continue
            if (offsetId > 0 && updatedAt >= cutoff) {
                channelCursors[cid] = ChannelCursor(offsetId, updatedAt)
            }
        }
    }

    private fun pruneCursorsLocked(now: Long) {
        val cutoff = now - CURSOR_TTL_SEC
        val it = channelCursors.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.updatedAtSec < cutoff) it.remove()
        }
        if (channelCursors.size > MAX_CHANNEL_CURSORS) {
            val oldest = channelCursors.entries
                .sortedBy { it.value.updatedAtSec }
                .take(channelCursors.size - MAX_CHANNEL_CURSORS)
            for (entry in oldest) {
                channelCursors.remove(entry.key)
            }
        }
    }

    private fun decayedScoreLocked(a: ChannelAffinity, now: Long): Float {
        val ageDays = ((now - a.updatedAtSec).coerceAtLeast(0L)) / 86400.0
        if (ageDays <= 0.01) return a.score
        val factor = 0.5.pow(ageDays / AFFINITY_HALF_LIFE_DAYS).toFloat()
        return a.score * factor
    }

    private fun adjustChannelAffinityLocked(channelId: Long, delta: Float, resetSkips: Boolean, incrementSkips: Boolean) {
        val absId = abs(channelId)
        if (absId == 0L) return
        val now = nowSec()
        val current = channelAffinities[absId]
        val base = if (current != null) decayedScoreLocked(current, now) else 0f
        val nextSkips = when {
            resetSkips -> 0
            incrementSkips -> ((current?.consecutiveSkips ?: 0) + 1).coerceAtMost(10)
            else -> current?.consecutiveSkips ?: 0
        }
        val extraPenalty = if (incrementSkips && nextSkips >= 3) -8f else 0f
        val nextScore = (base + delta + extraPenalty).coerceIn(MIN_AFFINITY_SCORE, MAX_AFFINITY_SCORE)
        if (current != null) {
            current.score = nextScore
            current.updatedAtSec = now
            current.consecutiveSkips = nextSkips
        } else {
            channelAffinities[absId] = ChannelAffinity(
                score = nextScore,
                updatedAtSec = now,
                lastServedSec = now,
                consecutiveSkips = nextSkips,
            )
        }
        affinityDirty = true
        scheduleFlush()
    }

    /* Watch history API */

    @Synchronized
    fun markClipWatched(clipKey: String) {
        if (clipKey.isEmpty()) return
        val now = nowSec()
        watchedClips[clipKey] = now
        if (watchedClips.size > MAX_WATCHED_HISTORY + 64) {
            pruneWatchedLocked(now)
        }
        watchedDirty = true
        scheduleFlush()
    }

    @Synchronized
    fun isClipWatched(clipKey: String): Boolean {
        val ts = watchedClips[clipKey] ?: return false
        if (nowSec() - ts > WATCHED_TTL_SEC) {
            watchedClips.remove(clipKey)
            watchedDirty = true
            return false
        }
        return true
    }

    @Synchronized
    fun getClipWatchedTimestamp(clipKey: String): Long = watchedClips[clipKey] ?: 0L

    @Synchronized
    fun getWatchedHistoryCount(): Int = watchedClips.size

    /* Affinity & signal API */

    @Synchronized
    fun recordFastSkip(channelId: Long) {
        adjustChannelAffinityLocked(channelId, delta = -7.5f, resetSkips = false, incrementSkips = true)
    }

    @Synchronized
    fun recordPartialWatch(channelId: Long) {
        adjustChannelAffinityLocked(channelId, delta = 2.5f, resetSkips = true, incrementSkips = false)
    }

    @Synchronized
    fun recordCompletedWatch(channelId: Long, loops: Int) {
        val bonus = 9f + (loops.coerceAtLeast(1) - 1).coerceAtMost(3) * 4f
        adjustChannelAffinityLocked(channelId, delta = bonus, resetSkips = true, incrementSkips = false)
    }

    @Synchronized
    fun recordPositiveEngagement(channelId: Long, weight: Float) {
        adjustChannelAffinityLocked(channelId, delta = weight, resetSkips = true, incrementSkips = false)
    }

    @Synchronized
    fun recordChannelServed(channelId: Long) {
        val absId = abs(channelId)
        if (absId == 0L) return
        val now = nowSec()
        val existing = channelAffinities[absId]
        if (existing != null) {
            existing.lastServedSec = now
        } else {
            channelAffinities[absId] = ChannelAffinity(0f, now, now, 0)
        }
        affinityDirty = true
        scheduleFlush()
    }

    @Synchronized
    fun getChannelAffinity(channelId: Long): Float {
        val absId = abs(channelId)
        if (absId == 0L) return 0f
        val now = nowSec()
        val base = channelAffinities[absId]?.let { decayedScoreLocked(it, now) } ?: 0f
        val boost = if (boostedChannelIds.contains(absId)) 22f else 0f
        return (base + boost).coerceIn(MIN_AFFINITY_SCORE, MAX_AFFINITY_SCORE)
    }

    @Synchronized
    fun getChannelRecencyCooldownPenalty(channelId: Long): Float {
        val absId = abs(channelId)
        val a = channelAffinities[absId] ?: return 0f
        val ageSec = (nowSec() - a.lastServedSec).coerceAtLeast(0L)
        return when {
            a.consecutiveSkips >= 3 && ageSec < 12 * 3600L -> 24f
            ageSec < 1800L -> 10f
            ageSec < 6 * 3600L -> 4f
            else -> 0f
        }
    }

    @Synchronized
    fun getTopAffinityChannels(limit: Int): ArrayList<Long> {
        val now = nowSec()
        val scored = ArrayList<Pair<Long, Float>>()
        for ((cid, a) in channelAffinities) {
            if (hiddenChannelIds.contains(cid)) continue
            val s = decayedScoreLocked(a, now) + if (boostedChannelIds.contains(cid)) 22f else 0f
            if (s > 4f) scored.add(cid to s)
        }
        for (cid in boostedChannelIds) {
            if (!hiddenChannelIds.contains(cid) && !channelAffinities.containsKey(cid)) {
                scored.add(cid to 22f)
            }
        }
        scored.sortByDescending { it.second }
        val result = ArrayList<Long>(minOf(limit, scored.size))
        for (i in 0 until minOf(limit, scored.size)) {
            result.add(scored[i].first)
        }
        return result
    }

    /* Channel scan cursor memory (for For You deep pagination across sessions) */

    @Synchronized
    fun getSavedChannelCursor(channelId: Long): Int {
        val absId = abs(channelId)
        val c = channelCursors[absId] ?: return 0
        if (nowSec() - c.updatedAtSec > CURSOR_TTL_SEC) {
            channelCursors.remove(absId)
            cursorsDirty = true
            return 0
        }
        return c.offsetId
    }

    @Synchronized
    fun shouldPreferSavedCursor(channelId: Long): Boolean {
        val absId = abs(channelId)
        val c = channelCursors[absId] ?: return false
        return c.offsetId > 0 && (nowSec() - c.updatedAtSec) < CURSOR_FRESH_CHECK_INTERVAL_SEC
    }

    @Synchronized
    fun updateChannelCursor(channelId: Long, nextOffsetId: Int) {
        val absId = abs(channelId)
        if (absId == 0L) return
        if (nextOffsetId <= 0) {
            if (channelCursors.remove(absId) != null) {
                cursorsDirty = true
                scheduleFlush()
            }
            return
        }
        channelCursors[absId] = ChannelCursor(nextOffsetId, nowSec())
        cursorsDirty = true
        scheduleFlush()
    }

    @Synchronized
    fun clearChannelCursor(channelId: Long) {
        if (channelCursors.remove(abs(channelId)) != null) {
            cursorsDirty = true
            scheduleFlush()
        }
    }

    @Synchronized
    fun resetForYouHistory() {
        AndroidUtilities.cancelRunOnUIThread(flushRunnable)
        watchedClips.clear()
        channelAffinities.clear()
        channelCursors.clear()
        boostedChannelIds.clear()
        watchedDirty = false
        affinityDirty = false
        cursorsDirty = false
        prefs.edit()
            .remove(KEY_WATCHED_HISTORY)
            .remove(KEY_CHANNEL_AFFINITY)
            .remove(KEY_CHANNEL_CURSORS)
            .remove(KEY_BOOSTED)
            .apply()
        notifyChanged(currentAccount, true)
    }

    /* Existing preference APIs */

    @Synchronized
    fun markInteresting(channelId: Long) {
        val absId = abs(channelId)
        if (absId == 0L) return
        val removedHidden = hiddenChannelIds.remove(absId)
        boostedChannelIds.add(absId)
        saveIds(KEY_HIDDEN, hiddenChannelIds)
        saveIds(KEY_BOOSTED, boostedChannelIds)
        adjustChannelAffinityLocked(absId, delta = 26f, resetSkips = true, incrementSkips = false)
        if (removedHidden) notifyChanged(currentAccount, true)
    }

    @Synchronized
    fun markNotInterested(channelId: Long) {
        val absId = abs(channelId)
        if (absId == 0L) return
        boostedChannelIds.remove(absId)
        channelAffinities.remove(absId)
        channelCursors.remove(absId)
        val added = hiddenChannelIds.add(absId)
        saveIds(KEY_BOOSTED, boostedChannelIds)
        saveIds(KEY_HIDDEN, hiddenChannelIds)
        affinityDirty = true
        cursorsDirty = true
        scheduleFlush()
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

    var videoQuality: Int
        get() = sanitizeQuality(prefs.getInt(KEY_VIDEO_QUALITY, QUALITY_AUTO))
        set(value) {
            val clean = sanitizeQuality(value)
            if (prefs.getInt(KEY_VIDEO_QUALITY, QUALITY_AUTO) == clean) return
            prefs.edit().putInt(KEY_VIDEO_QUALITY, clean).apply()
            notifyChanged(currentAccount, false)
        }

    var preloadMode: Int
        get() = sanitizePreloadMode(prefs.getInt(KEY_PRELOAD_MODE, PRELOAD_ALWAYS))
        set(value) {
            val clean = sanitizePreloadMode(value)
            if (prefs.getInt(KEY_PRELOAD_MODE, PRELOAD_ALWAYS) == clean) return
            prefs.edit().putInt(KEY_PRELOAD_MODE, clean).apply()
            notifyChanged(currentAccount, false)
        }

    var preloadCount: Int
        get() = prefs.getInt(KEY_PRELOAD_COUNT, DEFAULT_PRELOAD_COUNT).coerceIn(MIN_PRELOAD_COUNT, MAX_PRELOAD_COUNT)
        set(value) {
            val clean = value.coerceIn(MIN_PRELOAD_COUNT, MAX_PRELOAD_COUNT)
            if (prefs.getInt(KEY_PRELOAD_COUNT, DEFAULT_PRELOAD_COUNT) == clean) return
            prefs.edit().putInt(KEY_PRELOAD_COUNT, clean).apply()
            notifyChanged(currentAccount, false)
        }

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
        const val QUALITY_AUTO = 0
        const val QUALITY_HIGHEST = 1
        const val QUALITY_LOWEST = 2
        const val QUALITY_1080P = 1080
        const val QUALITY_720P = 720
        const val QUALITY_480P = 480
        const val QUALITY_360P = 360

        const val PRELOAD_OFF = 0
        const val PRELOAD_WIFI_ONLY = 1
        const val PRELOAD_ALWAYS = 2

        const val MIN_PRELOAD_COUNT = 1
        const val MAX_PRELOAD_COUNT = 5
        const val DEFAULT_PRELOAD_COUNT = 3

        val QUALITY_OPTIONS = intArrayOf(
            QUALITY_AUTO,
            QUALITY_HIGHEST,
            QUALITY_1080P,
            QUALITY_720P,
            QUALITY_480P,
            QUALITY_360P,
            QUALITY_LOWEST,
        )

        val PRELOAD_MODE_OPTIONS = intArrayOf(
            PRELOAD_ALWAYS,
            PRELOAD_WIFI_ONLY,
            PRELOAD_OFF,
        )

        val PRELOAD_COUNT_OPTIONS = intArrayOf(1, 2, 3, 5)

        private fun sanitizeQuality(value: Int): Int = when (value) {
            QUALITY_AUTO,
            QUALITY_HIGHEST,
            QUALITY_LOWEST,
            QUALITY_1080P,
            QUALITY_720P,
            QUALITY_480P,
            QUALITY_360P,
            -> value
            else -> QUALITY_AUTO
        }

        private fun sanitizePreloadMode(value: Int): Int = when (value) {
            PRELOAD_OFF, PRELOAD_WIFI_ONLY, PRELOAD_ALWAYS -> value
            else -> PRELOAD_ALWAYS
        }

        private const val KEY_BOOSTED = "boosted_channels"
        private const val KEY_HIDDEN = "hidden_channels"
        private const val KEY_SELECTED_TAB = "selected_tab"
        private const val KEY_AUTO_SCROLL = "auto_scroll"
        private const val KEY_ADDED_FOLDER_ID = "added_folder_id"
        private const val KEY_EXCLUDE_ARCHIVED = "exclude_archived"
        private const val KEY_SHOW_SENSITIVE = "show_sensitive"
        private const val KEY_VIDEO_QUALITY = "video_quality"
        private const val KEY_PRELOAD_MODE = "preload_mode"
        private const val KEY_PRELOAD_COUNT = "preload_count"
        private const val KEY_SAVED_FAVORITES = "saved_favorites"
        private const val KEY_WATCHED_HISTORY = "watched_history_v1"
        private const val KEY_CHANNEL_AFFINITY = "channel_affinity_v1"
        private const val KEY_CHANNEL_CURSORS = "channel_cursors_v1"

        private const val FLUSH_DEBOUNCE_MS = 1500L
        private const val MAX_WATCHED_HISTORY = 2500
        private const val WATCHED_TTL_SEC = 21L * 24L * 3600L
        private const val MAX_AFFINITY_CHANNELS = 400
        private const val AFFINITY_TTL_SEC = 45L * 24L * 3600L
        private const val AFFINITY_HALF_LIFE_DAYS = 14.0
        private const val MIN_AFFINITY_SCORE = -60f
        private const val MAX_AFFINITY_SCORE = 100f
        private const val MAX_CHANNEL_CURSORS = 300
        private const val CURSOR_TTL_SEC = 7L * 24L * 3600L
        private const val CURSOR_FRESH_CHECK_INTERVAL_SEC = 6L * 3600L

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
