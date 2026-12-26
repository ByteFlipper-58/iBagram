package org.telegram.ui.Clips

import org.telegram.messenger.AccountInstance
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ChatObject
import org.telegram.messenger.FeedReports
import org.telegram.messenger.FeedTelemetry
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.Utilities
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_feed
import org.telegram.ui.NewsSettings
import kotlin.math.abs
import kotlin.math.ln
import kotlin.random.Random

class ClipsFeedController(
    private val currentAccount: Int,
    val preferences: ClipsPreferences,
) : NotificationCenter.NotificationCenterDelegate, ClipsPreferences.ChangeListener {

    interface Listener {
        fun onFeedUpdated(tab: Int, reset: Boolean)
        fun onFeedLoadingChanged(tab: Int, loading: Boolean)
    }

    private class TabState {
        val items = ArrayList<ClipItem>()
        val seenKeys = HashSet<String>()
        val fallbackPool = ArrayList<ClipItem>()
        val fallbackSeenKeys = HashSet<String>()
        val channelQueue = ArrayList<Long>()
        val queuedChannelIds = HashSet<Long>()
        val channelOffsets = HashMap<Long, Int>()
        val exhaustedChannels = HashSet<Long>()
        val requestedRecSeeds = HashSet<Long>()
        val subscribedSnapshot = HashSet<Long>()
        val sessionChannelCounts = HashMap<Long, Int>()
        var feedOffset: TL_feed.FeedPosition? = null
        var loading = false
        var loaded = false
        var endReached = false
        var waitingForRecommendations = false
        var waitingForDialogs = false
        var triedGlobalSearch = false
        var triedFeedApi = false
        var forYouFeedCalls = 0
        var forYouFeedEmptyStreak = 0
        var emptyDiscoveryRetries = 0
        var seedsInitialized = false
        var channelCursor = 0
        var loadGeneration = 0
        var waitTimeoutRunnable: Runnable? = null
        var batchTimeoutRunnable: Runnable? = null
    }

    private val classGuid = ConnectionsManager.generateClassGuid()
    private val tabs = arrayOf(TabState(), TabState())
    private val listeners = ArrayList<Listener>()
    private var rng = Random(System.nanoTime())
    var addedFolderId: Int = preferences.addedFolderId
        private set
    private var destroyed = false

    init {
        val nc = NotificationCenter.getInstance(currentAccount)
        nc.addObserver(this, NotificationCenter.channelRecommendationsLoaded)
        nc.addObserver(this, NotificationCenter.dialogsNeedReload)
        ClipsPreferences.addChangeListener(this)
    }

    fun isChannelExcluded(channelId: Long): Boolean {
        val absId = abs(channelId)
        if (absId == 0L) return false
        if (preferences.isBlacklisted(absId)) return true
        if (preferences.isExcludeArchivedEnabled) {
            val dialog = MessagesController.getInstance(currentAccount).dialogs_dict.get(-absId)
            if (dialog != null && dialog.folder_id == 1) return true
        }
        if (!preferences.isShowSensitiveEnabled && ClipItem.isChatSensitive(currentAccount, absId, null)) {
            return true
        }
        return false
    }

    fun isClipExcluded(item: ClipItem): Boolean {
        if (isChannelExcluded(item.channelId)) return true
        return !preferences.isShowSensitiveEnabled && item.isSensitiveContent(currentAccount)
    }

    fun setAddedFolderId(folderId: Int) {
        if (addedFolderId == folderId) return
        addedFolderId = folderId
        preferences.addedFolderId = folderId
        loadTab(TAB_ADDED, true)
    }

    fun getAvailableChannelFolders(): ArrayList<MessagesController.DialogFilter> {
        val result = ArrayList<MessagesController.DialogFilter>()
        val mc = MessagesController.getInstance(currentAccount)
        val filters = mc.dialogFilters ?: return result
        val dialogs = mc.allDialogs
        val ai = AccountInstance.getInstance(currentAccount)

        for (filter in filters) {
            if (filter == null || filter.id == 0 || filter.isDefault) continue
            val hasChannel = dialogs?.any { d ->
                d != null && d.id < 0 &&
                    mc.getChat(-d.id)?.let { ChatObject.isChannelAndNotMegaGroup(it) && !ChatObject.isNotInChat(it) } == true &&
                    filter.includesDialog(ai, d.id, d)
            } == true
            if (hasChannel) result.add(filter)
        }
        return result
    }

    fun getActiveAddedFolder(): MessagesController.DialogFilter? {
        if (addedFolderId < 0) return null
        return MessagesController.getInstance(currentAccount).dialogFilters
            ?.firstOrNull { it != null && it.id == addedFolderId && !it.isDefault }
    }

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun getItems(tab: Int): ArrayList<ClipItem> = tabs[safeTab(tab)].items

    fun isLoading(tab: Int): Boolean = tabs[safeTab(tab)].loading

    fun isLoaded(tab: Int): Boolean = tabs[safeTab(tab)].loaded

    private fun safeTab(tab: Int): Int = if (tab == TAB_ADDED) TAB_ADDED else TAB_FOR_YOU

    private fun setLoading(tab: Int, loading: Boolean) {
        val state = tabs[tab]
        if (state.loading == loading) return
        state.loading = loading
        for (i in 0 until listeners.size) {
            listeners[i].onFeedLoadingChanged(tab, loading)
        }
    }

    private fun notifyUpdated(tab: Int, reset: Boolean) {
        for (i in 0 until listeners.size) {
            listeners[i].onFeedUpdated(tab, reset)
        }
    }

    private fun cancelTabTimers(state: TabState) {
        state.waitTimeoutRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        state.waitTimeoutRunnable = null
        state.batchTimeoutRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        state.batchTimeoutRunnable = null
    }

    private fun scheduleWaitTimeout(tab: Int, state: TabState, generation: Int) {
        state.waitTimeoutRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        val r = Runnable {
            state.waitTimeoutRunnable = null
            if (destroyed || state.loadGeneration != generation) return@Runnable
            if (tab == TAB_FOR_YOU) {
                val wasWaiting = state.waitingForRecommendations || state.waitingForDialogs
                state.waitingForRecommendations = false
                state.waitingForDialogs = false
                if (wasWaiting && state.loading) {
                    fetchForYouFromDiscovery(state)
                }
            } else {
                val wasWaiting = state.waitingForDialogs
                state.waitingForDialogs = false
                if (wasWaiting && state.loading) {
                    fetchAddedFromChannels(state)
                }
            }
        }
        state.waitTimeoutRunnable = r
        AndroidUtilities.runOnUIThread(r, WAIT_FALLBACK_TIMEOUT_MS)
    }

    fun loadTab(tab: Int, refresh: Boolean) {
        val safe = safeTab(tab)
        if (destroyed) return
        val state = tabs[safe]
        if (state.loading && !refresh) return

        if (refresh) {
            cancelTabTimers(state)
            state.loadGeneration++
            rng = Random(System.nanoTime())
            state.items.clear()
            state.seenKeys.clear()
            state.fallbackPool.clear()
            state.fallbackSeenKeys.clear()
            state.channelQueue.clear()
            state.queuedChannelIds.clear()
            state.channelOffsets.clear()
            state.exhaustedChannels.clear()
            state.requestedRecSeeds.clear()
            state.subscribedSnapshot.clear()
            state.sessionChannelCounts.clear()
            state.feedOffset = null
            state.loaded = false
            state.endReached = false
            state.waitingForRecommendations = false
            state.waitingForDialogs = false
            state.triedGlobalSearch = false
            state.triedFeedApi = false
            state.forYouFeedCalls = 0
            state.forYouFeedEmptyStreak = 0
            state.emptyDiscoveryRetries = 0
            state.seedsInitialized = false
            state.channelCursor = 0
            notifyUpdated(safe, true)
        }
        if (state.endReached) return
        if (safe == TAB_FOR_YOU) loadForYou(state, refresh) else loadAdded(state, refresh)
    }

    fun maybeLoadMore(tab: Int, currentIndex: Int) {
        val safe = safeTab(tab)
        val state = tabs[safe]
        if (destroyed || state.loading || state.endReached) return
        val threshold = maxOf(6, preferences.preloadCount + 3)
        if (currentIndex >= state.items.size - threshold) {
            loadTab(safe, false)
        }
    }

    /* For You feed loading: multi-batch server ForYouFeed + weighted 2-hop discovery graph */

    private fun loadForYou(state: TabState, refresh: Boolean) {
        setLoading(TAB_FOR_YOU, true)
        state.emptyDiscoveryRetries = 0
        seedDiscoveryChannels(state)

        val mc = MessagesController.getInstance(currentAccount)
        val canQueryFeedApi = mc.newsFeedAllowed() &&
            state.forYouFeedCalls < MAX_FOR_YOU_FEED_CALLS &&
            state.forYouFeedEmptyStreak < 2

        if (canQueryFeedApi) {
            val generation = state.loadGeneration
            val isFirstCall = state.forYouFeedCalls == 0
            state.forYouFeedCalls++
            val req = TL_feed.TL_feed_getForYou().apply {
                limit = FOR_YOU_FEED_LIMIT
                this.refresh = refresh && isFirstCall
            }
            val reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, _ ->
                AndroidUtilities.runOnUIThread {
                    if (destroyed || state.loadGeneration != generation) return@runOnUIThread
                    var added = 0
                    if (response is TL_feed.ForYouFeed) {
                        mc.putUsers(response.users, false)
                        mc.putChats(response.chats, false)
                        val recId = if ((response.flags and 1) != 0) response.recommendation_id else 0L
                        val batch = ArrayList<ClipItem>()
                        val discoveredSeeds = LinkedHashSet<Long>()
                        var rank = 0
                        for (fi in response.items) {
                            when (fi) {
                                is TL_feed.TL_feedItemMessage -> {
                                    rank++
                                    val candidate = addClipCandidate(batch, state, fi.message, null, true, recId, rank)
                                    if (candidate != null && !state.subscribedSnapshot.contains(candidate.channelId)) {
                                        discoveredSeeds.add(candidate.channelId)
                                    }
                                }
                                is TL_feed.TL_feedItemMessageGroup -> {
                                    rank++
                                    fi.messages?.forEach { msg ->
                                        val candidate = addClipCandidate(batch, state, msg, null, true, recId, rank)
                                        if (candidate != null && !state.subscribedSnapshot.contains(candidate.channelId)) {
                                            discoveredSeeds.add(candidate.channelId)
                                        }
                                    }
                                }
                            }
                        }
                        // Expand 2-hop graph from fresh channels recommended by Telegram's ForYouFeed
                        var expanded = 0
                        for (cid in discoveredSeeds) {
                            enqueueChannel(state, cid, false)
                            if (expanded < 3) {
                                enqueueRecommendationsFor(state, -cid, false)
                                expanded++
                            }
                        }
                        if (batch.isNotEmpty()) {
                            rankAndDiversifyForYou(state, batch)
                            added = appendUnique(TAB_FOR_YOU, state, batch)
                        }
                    }
                    if (added == 0) {
                        state.forYouFeedEmptyStreak++
                    } else {
                        state.forYouFeedEmptyStreak = 0
                    }
                    if (added >= MIN_FOR_YOU_API_BATCH) {
                        state.loaded = true
                        setLoading(TAB_FOR_YOU, false)
                        notifyUpdated(TAB_FOR_YOU, refresh)
                    } else {
                        if (added > 0) {
                            state.loaded = true
                            notifyUpdated(TAB_FOR_YOU, refresh)
                        }
                        fetchForYouFromDiscovery(state)
                    }
                }
            }
            ConnectionsManager.getInstance(currentAccount).bindRequestToGuid(reqId, classGuid)
            return
        }
        fetchForYouFromDiscovery(state)
    }

    private fun fetchForYouFromDiscovery(state: TabState) {
        seedDiscoveryChannels(state)
        val batchChannels = nextForYouChannelsBatch(state, FOR_YOU_CHANNELS_BATCH)
        if (batchChannels.isNotEmpty()) {
            fetchVideosFromChannels(TAB_FOR_YOU, state, batchChannels, FOR_YOU_PER_CHANNEL_LIMIT)
            return
        }
        if (state.waitingForRecommendations || state.waitingForDialogs) {
            scheduleWaitTimeout(TAB_FOR_YOU, state, state.loadGeneration)
            return
        }
        if (!state.triedGlobalSearch) {
            state.triedGlobalSearch = true
            fetchGlobalVideos(state)
            return
        }
        // Enqueue remaining subscribed channels in randomized order as an additional source pool
        val remainingSubs = getSubscribedChannelIds().filter { !isChannelExcluded(it) && !state.queuedChannelIds.contains(it) }
        if (remainingSubs.isNotEmpty()) {
            val shuffled = ArrayList(remainingSubs)
            shuffled.shuffle(rng)
            for (cid in shuffled) {
                enqueueChannel(state, cid, false)
            }
            val fallbackBatch = nextForYouChannelsBatch(state, FOR_YOU_CHANNELS_BATCH)
            if (fallbackBatch.isNotEmpty()) {
                fetchVideosFromChannels(TAB_FOR_YOU, state, fallbackBatch, FOR_YOU_PER_CHANNEL_LIMIT)
                return
            }
        }
        // Last-resort graceful fallback: serve oldest-watched clips if all unwatched sources are exhausted
        val recycled = drainOldestWatchedFallback(state, FALLBACK_RECYCLE_BATCH)
        state.loaded = true
        if (recycled == 0) {
            state.endReached = true
        }
        setLoading(TAB_FOR_YOU, false)
        notifyUpdated(TAB_FOR_YOU, false)
    }

    private fun seedDiscoveryChannels(state: TabState) {
        if (state.seedsInitialized) return
        state.seedsInitialized = true

        val mc = MessagesController.getInstance(currentAccount)
        val subs = getSubscribedChannelIds()
        state.subscribedSnapshot.clear()
        state.subscribedSnapshot.addAll(subs)

        // Pool 1: Top personal affinity & explicitly boosted channels (rotated randomly from top 10)
        val affinityTop = preferences.getTopAffinityChannels(10)
        affinityTop.shuffle(rng)
        var affinitySeeded = 0
        for (cid in affinityTop) {
            if (isChannelExcluded(cid)) continue
            enqueueChannel(state, cid, false)
            if (affinitySeeded < 4) {
                enqueueRecommendationsFor(state, -cid, false)
                affinitySeeded++
            }
        }

        // Pool 2: Global channel recommendations
        enqueueRecommendationsFor(state, 0L, false)

        // Pool 3: Randomized rotation across ALL subscribed channels (not just the top 4!)
        if (subs.isNotEmpty()) {
            val rotatedSubs = ArrayList(subs)
            rotatedSubs.shuffle(rng)
            val seedCount = minOf(6, rotatedSubs.size)
            for (i in 0 until seedCount) {
                enqueueRecommendationsFor(state, -rotatedSubs[i], false)
            }
            // Seed a few rotated subscribed channels directly so fresh accounts always have content immediately
            val directCount = minOf(4, rotatedSubs.size)
            for (i in 0 until directCount) {
                enqueueChannel(state, rotatedSubs[i], false)
            }
        } else if (!mc.isLoadingDialogs(0) && !state.waitingForDialogs) {
            state.waitingForDialogs = true
            scheduleWaitTimeout(TAB_FOR_YOU, state, state.loadGeneration)
            mc.loadDialogs(0, 0, 50, true)
        }
    }

    private fun expandSimilarChannels(channelId: Long, priority: Boolean) {
        val absId = abs(channelId)
        if (absId == 0L || isChannelExcluded(absId)) return
        enqueueRecommendationsFor(tabs[TAB_FOR_YOU], -absId, priority)
    }

    private fun enqueueRecommendationsFor(state: TabState, dialogId: Long, prepend: Boolean) {
        val mc = MessagesController.getInstance(currentAccount)
        if (!state.requestedRecSeeds.add(dialogId)) {
            mc.getCachedChannelRecommendations(dialogId)?.let { enqueueRecChats(state, it, prepend) }
            return
        }
        val rec = mc.getChannelRecommendations(dialogId)
        if (rec != null) {
            enqueueRecChats(state, rec, prepend)
        } else {
            state.waitingForRecommendations = true
        }
    }

    private fun enqueueRecChats(state: TabState, rec: MessagesController.ChannelRecommendations?, prepend: Boolean) {
        val chats = rec?.chats ?: return
        val candidates = ArrayList<Long>()
        for (obj in chats) {
            if (obj is TLRPC.Chat && ChatObject.isChannelAndNotMegaGroup(obj) && !isChannelExcluded(obj.id) &&
                (preferences.isShowSensitiveEnabled || !ClipItem.isChatSensitive(currentAccount, obj.id, obj))
            ) {
                candidates.add(obj.id)
            }
        }
        if (candidates.isEmpty()) return
        candidates.shuffle(rng)
        for (cid in candidates) {
            enqueueChannel(state, cid, prepend)
        }
    }

    private fun enqueueChannel(state: TabState, channelId: Long, prepend: Boolean) {
        val absId = abs(channelId)
        if (absId == 0L || isChannelExcluded(absId) || state.exhaustedChannels.contains(absId)) return
        if (state.queuedChannelIds.contains(absId)) {
            if (prepend) {
                state.channelQueue.remove(absId)
                state.channelQueue.add(0, absId)
            }
            return
        }
        state.queuedChannelIds.add(absId)
        if (prepend) state.channelQueue.add(0, absId) else state.channelQueue.add(absId)
    }

    /**
     * Weighted stochastic channel selection for "For You":
     * Balances user affinity, fresh unsubscribed discovery channels, recency cooldown, and random exploration.
     */
    private fun nextForYouChannelsBatch(state: TabState, maxBatch: Int): ArrayList<Long> {
        val result = ArrayList<Long>(maxBatch)
        val mc = MessagesController.getInstance(currentAccount)
        val eligible = ArrayList<Pair<Long, Float>>()

        for (i in 0 until state.channelQueue.size) {
            val cid = state.channelQueue[i]
            if (state.exhaustedChannels.contains(cid) || isChannelExcluded(cid)) continue
            if (mc.getChat(cid) == null) {
                state.exhaustedChannels.add(cid)
                continue
            }
            val affinity = preferences.getChannelAffinity(cid)
            val isDiscovery = !state.subscribedSnapshot.contains(cid)
            val sessionCount = state.sessionChannelCounts[cid] ?: 0
            val cooldownPenalty = preferences.getChannelRecencyCooldownPenalty(cid)
            val score = 30f +
                (affinity * 0.7f).coerceIn(-30f, 50f) +
                (if (isDiscovery && affinity >= 0f) 16f else 0f) -
                (sessionCount * 14f) -
                cooldownPenalty +
                rng.nextFloat() * 28f
            eligible.add(cid to score)
        }
        if (eligible.isEmpty()) return result

        eligible.sortByDescending { it.second }
        for (entry in eligible) {
            if (result.size >= maxBatch) break
            if (!result.contains(entry.first)) result.add(entry.first)
        }
        return result
    }

    private fun nextAddedChannelsBatch(state: TabState, maxBatch: Int): ArrayList<Long> {
        val result = ArrayList<Long>()
        val queueSize = state.channelQueue.size
        if (queueSize == 0) return result

        var checked = 0
        val mc = MessagesController.getInstance(currentAccount)
        while (result.size < maxBatch && checked < queueSize) {
            val idx = state.channelCursor % queueSize
            state.channelCursor = (state.channelCursor + 1) % queueSize
            checked++
            val cid = state.channelQueue[idx]
            if (state.exhaustedChannels.contains(cid) || isChannelExcluded(cid)) continue
            if (mc.getChat(cid) == null) {
                state.exhaustedChannels.add(cid)
                continue
            }
            if (!result.contains(cid)) result.add(cid)
        }
        return result
    }

    private fun fetchGlobalVideos(state: TabState) {
        val generation = state.loadGeneration
        val mc = MessagesController.getInstance(currentAccount)
        val req = TLRPC.TL_messages_searchGlobal().apply {
            q = ""
            filter = TLRPC.TL_inputMessagesFilterVideo()
            broadcasts_only = true
            limit = 24
            offset_peer = TLRPC.TL_inputPeerEmpty()
        }
        val reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, _ ->
            AndroidUtilities.runOnUIThread {
                if (destroyed || state.loadGeneration != generation) return@runOnUIThread
                var added = 0
                if (response is TLRPC.messages_Messages) {
                    mc.putUsers(response.users, false)
                    mc.putChats(response.chats, false)
                    val batch = ArrayList<ClipItem>()
                    for (m in response.messages) {
                        addClipCandidate(batch, state, m, null, true)
                    }
                    if (batch.isNotEmpty()) {
                        rankAndDiversifyForYou(state, batch)
                        added = appendUnique(TAB_FOR_YOU, state, batch)
                    }
                }
                state.loaded = true
                if (added == 0) {
                    fetchForYouFromDiscovery(state)
                } else {
                    setLoading(TAB_FOR_YOU, false)
                    notifyUpdated(TAB_FOR_YOU, false)
                }
            }
        }
        ConnectionsManager.getInstance(currentAccount).bindRequestToGuid(reqId, classGuid)
    }

    /* Added (Subscriptions) chronological feed */

    private fun loadAdded(state: TabState, refresh: Boolean) {
        setLoading(TAB_ADDED, true)
        val mc = MessagesController.getInstance(currentAccount)
        if (addedFolderId < 0 && mc.newsFeedAllowed() && !state.triedFeedApi) {
            val generation = state.loadGeneration
            state.triedFeedApi = true
            val req = TL_feed.TL_feed_getFeed().apply {
                limit = ADDED_FEED_LIMIT
                offset_position = if (refresh) null else state.feedOffset
            }
            val reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, _ ->
                AndroidUtilities.runOnUIThread {
                    if (destroyed || state.loadGeneration != generation) return@runOnUIThread
                    var added = 0
                    if (response is TL_feed.TL_feedMessages) {
                        mc.putUsers(response.users, false)
                        mc.putChats(response.chats, false)
                        response.min_position?.let { state.feedOffset = it }
                        val batch = ArrayList<ClipItem>()
                        for (m in response.messages) {
                            addClipCandidate(batch, state, m, null, false)
                        }
                        sortAddedBatch(batch)
                        added = appendUnique(TAB_ADDED, state, batch)
                    }
                    if (added >= 4) {
                        state.loaded = true
                        setLoading(TAB_ADDED, false)
                        notifyUpdated(TAB_ADDED, refresh)
                    } else {
                        if (added > 0) {
                            state.loaded = true
                            notifyUpdated(TAB_ADDED, refresh)
                        }
                        fetchAddedFromChannels(state)
                    }
                }
            }
            ConnectionsManager.getInstance(currentAccount).bindRequestToGuid(reqId, classGuid)
            return
        }
        fetchAddedFromChannels(state)
    }

    private fun fetchAddedFromChannels(state: TabState) {
        val subs = getSubscribedChannelIds(addedFolderId)
        if (subs.isEmpty()) {
            val mc = MessagesController.getInstance(currentAccount)
            if (!state.waitingForDialogs) {
                state.waitingForDialogs = true
                scheduleWaitTimeout(TAB_ADDED, state, state.loadGeneration)
                mc.loadDialogs(0, 0, 50, true)
                return
            }
            state.loaded = true
            state.endReached = true
            setLoading(TAB_ADDED, false)
            notifyUpdated(TAB_ADDED, false)
            return
        }
        for (cid in subs) {
            if (state.queuedChannelIds.add(cid)) state.channelQueue.add(cid)
        }
        val batchChannels = nextAddedChannelsBatch(state, ADDED_CHANNELS_BATCH)
        if (batchChannels.isEmpty()) {
            state.loaded = true
            state.endReached = true
            setLoading(TAB_ADDED, false)
            notifyUpdated(TAB_ADDED, false)
            return
        }
        fetchVideosFromChannels(TAB_ADDED, state, batchChannels, ADDED_PER_CHANNEL_LIMIT)
    }

    private fun getSubscribedChannelIds(folderFilterId: Int = -1): ArrayList<Long> {
        val mc = MessagesController.getInstance(currentAccount)
        val activeFilter = if (folderFilterId >= 0) {
            mc.dialogFilters?.firstOrNull { it != null && it.id == folderFilterId && !it.isDefault }
        } else {
            null
        }
        val ai = if (activeFilter != null) AccountInstance.getInstance(currentAccount) else null
        val channelDialogs = ArrayList<TLRPC.Dialog>()
        mc.allDialogs?.forEach { d ->
            if (d == null || d.id >= 0) return@forEach
            if (preferences.isExcludeArchivedEnabled && d.folder_id == 1) return@forEach
            if (preferences.isBlacklisted(-d.id)) return@forEach
            if (activeFilter != null && !activeFilter.includesDialog(ai, d.id, d)) return@forEach
            val chat = mc.getChat(-d.id)
            if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat) && !ChatObject.isNotInChat(chat)) {
                if (!preferences.isShowSensitiveEnabled && ClipItem.isChatSensitive(currentAccount, chat.id, chat)) {
                    return@forEach
                }
                channelDialogs.add(d)
            }
        }
        channelDialogs.sortByDescending { it.last_message_date }
        val seen = LinkedHashSet<Long>()
        val ids = ArrayList<Long>(channelDialogs.size)
        for (d in channelDialogs) {
            val cid = -d.id
            if (seen.add(cid)) ids.add(cid)
        }
        return ids
    }

    private fun isPermanentChannelError(error: TLRPC.TL_error?): Boolean {
        val text = error?.text ?: return false
        return text.contains("CHANNEL_INVALID", ignoreCase = true) ||
            text.contains("CHANNEL_PRIVATE", ignoreCase = true) ||
            text.contains("PEER_ID_INVALID", ignoreCase = true) ||
            text.contains("CHAT_INVALID", ignoreCase = true) ||
            text.contains("CHANNEL_PUBLIC_GROUP_NA", ignoreCase = true)
    }

    private fun fetchVideosFromChannels(tab: Int, state: TabState, channelIds: ArrayList<Long>, limit: Int) {
        val mc = MessagesController.getInstance(currentAccount)
        val generation = state.loadGeneration
        val total = channelIds.size
        var completed = 0
        var batchFinished = false
        var earlyEmitted = false
        var alreadyAddedInBatch = 0
        val batch = ArrayList<ClipItem>()
        val fromForYou = tab == TAB_FOR_YOU

        state.batchTimeoutRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        val timeoutRunnable = Runnable {
            state.batchTimeoutRunnable = null
            if (destroyed || state.loadGeneration != generation || batchFinished) return@Runnable
            batchFinished = true
            finishChannelBatch(tab, state, batch, alreadyAddedInBatch)
        }
        state.batchTimeoutRunnable = timeoutRunnable
        AndroidUtilities.runOnUIThread(timeoutRunnable, CHANNEL_BATCH_TIMEOUT_MS)

        fun completeBatchIfReady() {
            if (completed >= total && !batchFinished) {
                batchFinished = true
                state.batchTimeoutRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
                state.batchTimeoutRunnable = null
                finishChannelBatch(tab, state, batch, alreadyAddedInBatch)
            }
        }

        for (cid in channelIds) {
            val chat = mc.getChat(cid)
            val peer = chat?.let { MessagesController.getInputPeer(it) }
            if (peer == null || peer is TLRPC.TL_inputPeerEmpty) {
                state.exhaustedChannels.add(cid)
                completed++
                completeBatchIfReady()
                continue
            }
            val requestOffsetId = if (fromForYou) {
                state.channelOffsets[cid] ?: if (preferences.shouldPreferSavedCursor(cid)) {
                    preferences.getSavedChannelCursor(cid)
                } else {
                    0
                }
            } else {
                state.channelOffsets[cid] ?: 0
            }

            val req = TLRPC.TL_messages_search().apply {
                this.peer = peer
                q = ""
                filter = TLRPC.TL_inputMessagesFilterVideo()
                this.limit = limit
                offset_id = requestOffsetId
            }
            val reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, error ->
                AndroidUtilities.runOnUIThread {
                    if (destroyed || state.loadGeneration != generation || batchFinished) return@runOnUIThread
                    if (response is TLRPC.messages_Messages) {
                        mc.putUsers(response.users, false)
                        mc.putChats(response.chats, false)
                        var minId = Int.MAX_VALUE
                        var freshForChannel = 0
                        for (msg in response.messages) {
                            if (msg != null && msg.id > 0 && msg.id < minId) minId = msg.id
                            if (addClipCandidate(batch, state, msg, chat, fromForYou) != null) {
                                freshForChannel++
                            }
                        }
                        if (response.messages.size < limit || minId == Int.MAX_VALUE) {
                            state.exhaustedChannels.add(cid)
                            if (fromForYou) preferences.clearChannelCursor(cid)
                        } else if (fromForYou && requestOffsetId == 0 && freshForChannel == 0) {
                            // Newest uploads were already watched: jump straight past our saved deep cursor
                            val savedCursor = preferences.getSavedChannelCursor(cid)
                            val nextOffset = if (savedCursor in 1 until minId) savedCursor else minId
                            state.channelOffsets[cid] = nextOffset
                            preferences.updateChannelCursor(cid, nextOffset)
                        } else {
                            state.channelOffsets[cid] = minId
                            if (fromForYou) preferences.updateChannelCursor(cid, minId)
                        }
                    } else if (isPermanentChannelError(error)) {
                        state.exhaustedChannels.add(cid)
                    }
                    completed++

                    // Progressive early emit on initial empty load so playback starts as soon as the fastest channels reply
                    if (!earlyEmitted && state.items.isEmpty() && batch.size >= EARLY_EMIT_MIN_CLIPS && completed < total) {
                        earlyEmitted = true
                        val earlySlice = ArrayList(batch)
                        batch.clear()
                        if (fromForYou) rankAndDiversifyForYou(state, earlySlice) else sortAddedBatch(earlySlice)
                        val addedEarly = appendUnique(tab, state, earlySlice)
                        if (addedEarly > 0) {
                            alreadyAddedInBatch += addedEarly
                            state.loaded = true
                            notifyUpdated(tab, false)
                        }
                    }
                    completeBatchIfReady()
                }
            }
            ConnectionsManager.getInstance(currentAccount).bindRequestToGuid(reqId, classGuid)
        }
    }

    private fun finishChannelBatch(
        tab: Int,
        state: TabState,
        batch: ArrayList<ClipItem>,
        alreadyAddedInBatch: Int = 0,
    ) {
        if (tab == TAB_FOR_YOU) rankAndDiversifyForYou(state, batch) else sortAddedBatch(batch)
        val added = appendUnique(tab, state, batch)
        val totalAdded = alreadyAddedInBatch + added
        state.loaded = true
        if (totalAdded == 0) {
            if (tab == TAB_FOR_YOU) {
                if (state.emptyDiscoveryRetries < MAX_EMPTY_DISCOVERY_RETRIES) {
                    state.emptyDiscoveryRetries++
                    fetchForYouFromDiscovery(state)
                    return
                }
                val recycled = drainOldestWatchedFallback(state, FALLBACK_RECYCLE_BATCH)
                if (recycled == 0) state.endReached = true
            } else {
                val more = nextAddedChannelsBatch(state, ADDED_CHANNELS_BATCH)
                if (more.isNotEmpty()) {
                    fetchVideosFromChannels(TAB_ADDED, state, more, ADDED_PER_CHANNEL_LIMIT)
                    return
                }
                state.endReached = true
            }
        } else {
            state.emptyDiscoveryRetries = 0
        }
        setLoading(tab, false)
        if (added > 0 || alreadyAddedInBatch == 0) {
            notifyUpdated(tab, false)
        }
    }

    private fun addClipCandidate(
        out: ArrayList<ClipItem>,
        state: TabState,
        msg: TLRPC.Message?,
        chat: TLRPC.Chat?,
        fromForYou: Boolean,
        recommendationId: Long = 0L,
        recommendationRank: Int = 0,
    ): ClipItem? {
        val item = ClipItem.fromMessage(currentAccount, msg, chat, fromForYou) ?: return null
        if (isClipExcluded(item) || state.seenKeys.contains(item.uniqueKey)) return null
        item.recommendationId = recommendationId
        item.recommendationRank = recommendationRank
        if (fromForYou) {
            item.isDiscoverySource = !state.subscribedSnapshot.contains(item.channelId)
            if (preferences.isClipWatched(item.uniqueKey)) {
                if (state.fallbackSeenKeys.add(item.uniqueKey)) {
                    state.fallbackPool.add(item)
                }
                return null
            }
        }
        out.add(item)
        return item
    }

    private fun drainOldestWatchedFallback(state: TabState, limit: Int): Int {
        if (state.fallbackPool.isEmpty()) return 0
        state.fallbackPool.removeAll { state.seenKeys.contains(it.uniqueKey) || isClipExcluded(it) }
        if (state.fallbackPool.isEmpty()) return 0
        state.fallbackPool.sortBy { preferences.getClipWatchedTimestamp(it.uniqueKey) }
        val sliceSize = minOf(limit, state.fallbackPool.size)
        val batch = ArrayList<ClipItem>(sliceSize)
        for (i in 0 until sliceSize) {
            batch.add(state.fallbackPool.removeAt(0))
        }
        rankAndDiversifyForYou(state, batch)
        return appendUnique(TAB_FOR_YOU, state, batch)
    }

    private fun appendUnique(tab: Int, state: TabState, batch: ArrayList<ClipItem>): Int {
        var added = 0
        for (item in batch) {
            if (state.seenKeys.add(item.uniqueKey)) {
                state.items.add(item)
                if (tab == TAB_FOR_YOU) {
                    state.sessionChannelCounts[item.channelId] = (state.sessionChannelCounts[item.channelId] ?: 0) + 1
                    preferences.recordChannelServed(item.channelId)
                }
                added++
            }
        }
        return added
    }

    /**
     * Multi-signal ranking + window diversity + exploration interleaving for "For You":
     * - Scores format, personal channel affinity, freshness, engagement density, and exploration jitter.
     * - Enforces a minimum spacing window so the same channel never repeats back-to-back.
     * - Weaves ~25% discovery (non-subscribed) clips when available to keep the feed fresh.
     */
    private fun rankAndDiversifyForYou(state: TabState, batch: ArrayList<ClipItem>) {
        if (batch.size <= 1) return

        val nowSec = System.currentTimeMillis() / 1000L
        val scored = ArrayList<Pair<ClipItem, Float>>(batch.size)
        for (item in batch) {
            scored.add(item to scoreForYou(state, item, nowSec))
        }
        scored.sortByDescending { it.second }

        val recentChannels = ArrayDeque<Long>(MIN_CHANNEL_SPACING + 1)
        val tailStart = maxOf(0, state.items.size - MIN_CHANNEL_SPACING)
        for (i in tailStart until state.items.size) {
            recentChannels.addLast(state.items[i].channelId)
        }

        val ordered = ArrayList<ClipItem>(scored.size)
        val remaining = ArrayList(scored)
        var slotIndex = state.items.size

        while (remaining.isNotEmpty()) {
            val preferDiscovery = (slotIndex % 4 == 2)
            var chosenIdx = -1

            if (preferDiscovery) {
                for (i in remaining.indices) {
                    val c = remaining[i].first
                    if (c.isDiscoverySource && c.channelId !in recentChannels) {
                        chosenIdx = i
                        break
                    }
                }
            }
            if (chosenIdx < 0) {
                for (i in remaining.indices) {
                    if (remaining[i].first.channelId !in recentChannels) {
                        chosenIdx = i
                        break
                    }
                }
            }
            if (chosenIdx < 0) {
                // Every remaining clip belongs to a recent channel: pick the one seen least recently
                var bestRecency = Int.MAX_VALUE
                for (i in remaining.indices) {
                    val idxInRecent = recentChannels.indexOfLast { it == remaining[i].first.channelId }
                    if (idxInRecent < bestRecency) {
                        bestRecency = idxInRecent
                        chosenIdx = i
                    }
                }
                if (chosenIdx < 0) chosenIdx = 0
            }

            val picked = remaining.removeAt(chosenIdx).first
            ordered.add(picked)
            recentChannels.addLast(picked.channelId)
            while (recentChannels.size > MIN_CHANNEL_SPACING) {
                recentChannels.removeFirst()
            }
            slotIndex++
        }

        batch.clear()
        batch.addAll(ordered)
    }

    private fun scoreForYou(state: TabState, item: ClipItem, nowSec: Long): Float {
        var score = 0f

        // 1. Short-form vertical video fit
        if (item.isVertical) score += 30f
        score += when {
            item.durationSec in 5.0..60.0 -> 24f
            item.durationSec in 60.01..150.0 -> 14f
            item.durationSec in 150.01..300.0 -> 5f
            item.durationSec in 0.01..3.0 -> -10f
            item.durationSec > 600.0 -> -18f
            else -> 4f
        }

        // 2. Personal affinity (watch completion, likes, saves, shares, skips)
        val affinity = preferences.getChannelAffinity(item.channelId)
        score += (affinity * 0.65f).coerceIn(-40f, 65f)

        // 3. Freshness decay curve
        val ageSec = (nowSec - item.date.toLong()).coerceAtLeast(0L)
        score += when {
            ageSec < 24L * 3600L -> 18f
            ageSec < 3L * 24L * 3600L -> 12f
            ageSec < 14L * 24L * 3600L -> 6f
            ageSec < 60L * 24L * 3600L -> 0f
            else -> -7f
        }

        // 4. Gentle social engagement signal (capped so huge channels don't dominate)
        val views = item.viewsCount
        if (views > 0) {
            val logViews = ln((views + 1).toDouble()).toFloat()
            val reactionBoost = ((item.reactionCount.toFloat() / views.coerceAtLeast(50)) * 80f).coerceAtMost(6f)
            score += (logViews * 0.6f + reactionBoost).coerceAtMost(12f)
        }

        // 5. Exploration bonus for new unsubscribed channels + session saturation / recency cooldown
        if (item.isDiscoverySource && affinity >= 0f) {
            score += 10f
        }
        val sessionCount = state.sessionChannelCounts[item.channelId] ?: 0
        score -= sessionCount * 16f
        score -= preferences.getChannelRecencyCooldownPenalty(item.channelId)

        // 6. Controlled stochastic jitter so every refresh feels genuinely fresh
        score += rng.nextFloat() * 18f
        return score
    }

    private fun sortAddedBatch(batch: ArrayList<ClipItem>) {
        batch.sortByDescending { it.date }
    }

    /* Watch-time & engagement signal handlers */

    fun onClipMarkedWatched(item: ClipItem) {
        preferences.markClipWatched(item.uniqueKey)
    }

    fun onClipWatchFinished(tab: Int, item: ClipItem, watchMs: Long, completionRatio: Float, loops: Int) {
        if (destroyed || watchMs < 350L) return
        val safeTab = safeTab(tab)
        if (watchMs >= 1200L || completionRatio >= 0.20f) {
            preferences.markClipWatched(item.uniqueKey)
        }

        val completed = completionRatio >= 0.72f || loops >= 1 || (item.durationSec >= 25.0 && watchMs >= 18_000L)
        val fastSkip = safeTab == TAB_FOR_YOU && watchMs < 2100L && completionRatio < 0.22f && loops == 0
        val partial = watchMs >= 4500L || completionRatio >= 0.35f

        when {
            completed -> {
                preferences.recordCompletedWatch(item.channelId, maxOf(1, loops))
                if (safeTab == TAB_FOR_YOU) {
                    expandSimilarChannels(item.channelId, priority = true)
                }
            }
            fastSkip -> {
                preferences.recordFastSkip(item.channelId)
            }
            partial -> {
                preferences.recordPartialWatch(item.channelId)
            }
        }

        if (watchMs >= 500L) {
            reportReadMetricToServer(safeTab, item, watchMs)
        }
    }

    fun onClipLiked(item: ClipItem) {
        preferences.recordPositiveEngagement(item.channelId, 14f)
        expandSimilarChannels(item.channelId, priority = true)
        reportFeedEvent(item, "reaction", null)
    }

    fun onClipSaved(item: ClipItem) {
        preferences.recordPositiveEngagement(item.channelId, 16f)
        expandSimilarChannels(item.channelId, priority = true)
    }

    fun onClipShared(item: ClipItem) {
        preferences.recordPositiveEngagement(item.channelId, 18f)
        expandSimilarChannels(item.channelId, priority = true)
        reportFeedEvent(item, "share", null)
    }

    fun onClipCommentsOpened(item: ClipItem) {
        preferences.recordPositiveEngagement(item.channelId, 10f)
        reportFeedEvent(item, "open_comments", null)
    }

    fun onChannelSubscribed(item: ClipItem) {
        preferences.recordPositiveEngagement(item.channelId, 24f)
        tabs[TAB_FOR_YOU].subscribedSnapshot.add(item.channelId)
        expandSimilarChannels(item.channelId, priority = true)
    }

    private fun reportReadMetricToServer(tab: Int, item: ClipItem, watchMs: Long) {
        val mc = MessagesController.getInstance(currentAccount)
        if (!mc.newsFeedAllowed()) return
        val peer = mc.getInputPeer(item.dialogId) ?: return
        val clampedMs = watchMs.coerceIn(500L, 600_000L).toInt()
        val metric = TLRPC.TL_inputMessageReadMetric().apply {
            msg_id = item.messageId
            view_id = Utilities.random.nextLong()
            time_in_view_ms = clampedMs
            active_time_in_view_ms = clampedMs
            height_to_viewport_ratio_permille = 1000
            seen_range_ratio_permille = 1000
            flags = 8 or 16
            surface = if (tab == TAB_ADDED) "added" else "feed"
            event_time = FeedReports.now(currentAccount)
            if (item.recommendationId != 0L) {
                flags = flags or 1 or 2 or 4
                recommendation_id = item.recommendationId
                recommendation_rank = item.recommendationRank
                recommendation_role = "preview"
            }
        }
        val req = TLRPC.TL_messages_reportReadMetrics().apply {
            this.peer = peer
            metrics = arrayListOf(metric)
        }
        ConnectionsManager.getInstance(currentAccount).sendRequest(
            req,
            { _, _ -> },
            ConnectionsManager.RequestFlagFailOnServerErrors,
        )
    }

    private fun reportFeedEvent(item: ClipItem, action: String, kind: String?) {
        val mc = MessagesController.getInstance(currentAccount)
        if (!mc.newsFeedAllowed()) return
        val chat = mc.getChat(item.channelId) ?: item.chat
        val accessHash = if (chat != null && !chat.min) chat.access_hash else 0L
        val attr = if (item.recommendationId != 0L) {
            FeedTelemetry.Attribution(item.recommendationId, item.recommendationRank, "preview")
        } else {
            null
        }
        val event = FeedTelemetry.Event(
            item.dialogId,
            accessHash,
            item.messageId,
            action,
            kind,
            if (item.fromForYou) "feed" else "added",
            attr,
            FeedReports.now(currentAccount),
            Utilities.random.nextLong(),
        )
        FeedReports.event(currentAccount, event)
    }

    fun markInteresting(item: ClipItem) {
        preferences.markInteresting(item.channelId)
        reportFeedEvent(item, FeedTelemetry.Event.LIKE, null)
        expandSimilarChannels(item.channelId, priority = true)
    }

    fun markNotInterested(item: ClipItem) {
        preferences.markNotInterested(item.channelId)
        val mc = MessagesController.getInstance(currentAccount)
        if (mc.newsFeedAllowed()) {
            NewsSettings.setChannelHidden(currentAccount, item.channelId, true) {}
        }
        reportFeedEvent(item, FeedTelemetry.Event.DISLIKE, null)
        purgeChannelFromTab(TAB_FOR_YOU, item.channelId)
        purgeChannelFromTab(TAB_ADDED, item.channelId)
    }

    private fun purgeChannelFromTab(tab: Int, channelId: Long) {
        val state = tabs[tab]
        val changed = state.items.removeAll { it.channelId == channelId }
        state.fallbackPool.removeAll { it.channelId == channelId }
        state.channelQueue.remove(channelId)
        state.queuedChannelIds.remove(channelId)
        if (changed) notifyUpdated(tab, false)
    }

    override fun onClipsPreferencesChanged(account: Int, feedFilterChanged: Boolean) {
        if (destroyed || account != currentAccount || !feedFilterChanged) return
        for (tab in tabs.indices) {
            val state = tabs[tab]
            val purged = state.items.removeAll { isClipExcluded(it) }
            if (purged) notifyUpdated(tab, false)
            if (state.loaded) loadTab(tab, true)
        }
    }

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (destroyed || account != currentAccount) return
        when (id) {
            NotificationCenter.channelRecommendationsLoaded -> {
                val dialogId = args.firstOrNull() as? Long ?: return
                val forYou = tabs[TAB_FOR_YOU]
                if (forYou.requestedRecSeeds.contains(dialogId)) {
                    val rec = MessagesController.getInstance(currentAccount).getCachedChannelRecommendations(dialogId)
                    enqueueRecChats(forYou, rec, preferences.getChannelAffinity(-dialogId) > 10f)
                    if (forYou.waitingForRecommendations) {
                        forYou.waitingForRecommendations = false
                        forYou.waitTimeoutRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
                        forYou.waitTimeoutRunnable = null
                        if (forYou.loading) fetchForYouFromDiscovery(forYou)
                    }
                }
            }
            NotificationCenter.dialogsNeedReload -> {
                val added = tabs[TAB_ADDED]
                if (added.waitingForDialogs) {
                    added.waitingForDialogs = false
                    added.waitTimeoutRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
                    added.waitTimeoutRunnable = null
                    if (added.loading) fetchAddedFromChannels(added)
                }
                val forYou = tabs[TAB_FOR_YOU]
                if (forYou.waitingForDialogs) {
                    forYou.waitingForDialogs = false
                    forYou.waitTimeoutRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
                    forYou.waitTimeoutRunnable = null
                    forYou.seedsInitialized = false
                    if (forYou.loading) fetchForYouFromDiscovery(forYou)
                }
            }
        }
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        for (state in tabs) {
            cancelTabTimers(state)
        }
        preferences.flushPendingWrites()
        listeners.clear()
        ClipsPreferences.removeChangeListener(this)
        val nc = NotificationCenter.getInstance(currentAccount)
        nc.removeObserver(this, NotificationCenter.channelRecommendationsLoaded)
        nc.removeObserver(this, NotificationCenter.dialogsNeedReload)
        ConnectionsManager.getInstance(currentAccount).cancelRequestsForGuid(classGuid)
    }

    companion object {
        const val TAB_FOR_YOU = 0
        const val TAB_ADDED = 1

        private const val FOR_YOU_FEED_LIMIT = 30
        private const val ADDED_FEED_LIMIT = 30
        private const val MIN_FOR_YOU_API_BATCH = 4
        private const val MAX_FOR_YOU_FEED_CALLS = 4
        private const val MAX_EMPTY_DISCOVERY_RETRIES = 5
        private const val FALLBACK_RECYCLE_BATCH = 12
        private const val FOR_YOU_CHANNELS_BATCH = 5
        private const val ADDED_CHANNELS_BATCH = 5
        private const val FOR_YOU_PER_CHANNEL_LIMIT = 14
        private const val ADDED_PER_CHANNEL_LIMIT = 10
        private const val MIN_CHANNEL_SPACING = 3
        private const val WAIT_FALLBACK_TIMEOUT_MS = 2_500L
        private const val CHANNEL_BATCH_TIMEOUT_MS = 7_500L
        private const val EARLY_EMIT_MIN_CLIPS = 3
    }
}
