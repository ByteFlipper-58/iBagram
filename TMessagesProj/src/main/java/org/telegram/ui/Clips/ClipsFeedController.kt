package org.telegram.ui.Clips

import org.telegram.messenger.AccountInstance
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ChatObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_feed
import org.telegram.ui.NewsSettings
import kotlin.math.abs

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
        val channelQueue = ArrayList<Long>()
        val queuedChannelIds = HashSet<Long>()
        val channelOffsets = HashMap<Long, Int>()
        val exhaustedChannels = HashSet<Long>()
        val requestedRecSeeds = HashSet<Long>()
        var feedOffset: TL_feed.FeedPosition? = null
        var loading = false
        var loaded = false
        var endReached = false
        var waitingForRecommendations = false
        var waitingForDialogs = false
        var triedGlobalSearch = false
        var triedFeedApi = false
        var channelCursor = 0
    }

    private val classGuid = ConnectionsManager.generateClassGuid()
    private val tabs = arrayOf(TabState(), TabState())
    private val listeners = ArrayList<Listener>()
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

    fun loadTab(tab: Int, refresh: Boolean) {
        val safe = safeTab(tab)
        if (destroyed) return
        val state = tabs[safe]
        if (state.loading && !refresh) return

        if (refresh) {
            state.items.clear()
            state.seenKeys.clear()
            state.channelQueue.clear()
            state.queuedChannelIds.clear()
            state.channelOffsets.clear()
            state.exhaustedChannels.clear()
            state.requestedRecSeeds.clear()
            state.feedOffset = null
            state.loaded = false
            state.endReached = false
            state.waitingForRecommendations = false
            state.waitingForDialogs = false
            state.triedGlobalSearch = false
            state.triedFeedApi = false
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
        if (currentIndex >= state.items.size - 4) {
            loadTab(safe, false)
        }
    }

    private fun loadForYou(state: TabState, refresh: Boolean) {
        setLoading(TAB_FOR_YOU, true)
        val mc = MessagesController.getInstance(currentAccount)
        if (mc.newsFeedAllowed() && !state.triedFeedApi) {
            state.triedFeedApi = true
            val req = TL_feed.TL_feed_getForYou().apply {
                limit = FOR_YOU_FEED_LIMIT
                this.refresh = refresh
            }
            val reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, _ ->
                AndroidUtilities.runOnUIThread {
                    if (destroyed) return@runOnUIThread
                    var added = 0
                    if (response is TL_feed.ForYouFeed) {
                        mc.putUsers(response.users, false)
                        mc.putChats(response.chats, false)
                        val batch = ArrayList<ClipItem>()
                        for (fi in response.items) {
                            when (fi) {
                                is TL_feed.TL_feedItemMessage -> addClipCandidate(batch, state, fi.message, null, true)
                                is TL_feed.TL_feedItemMessageGroup -> fi.messages?.forEach {
                                    addClipCandidate(batch, state, it, null, true)
                                }
                            }
                        }
                        orderAndInterleaveForYou(batch)
                        added = appendUnique(state, batch)
                    }
                    if (added >= 5) {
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
        val batchChannels = nextChannelsBatch(state, FOR_YOU_CHANNELS_BATCH)
        if (batchChannels.isNotEmpty()) {
            fetchVideosFromChannels(TAB_FOR_YOU, state, batchChannels, FOR_YOU_PER_CHANNEL_LIMIT)
            return
        }
        if (state.waitingForRecommendations) return
        if (!state.triedGlobalSearch) {
            state.triedGlobalSearch = true
            fetchGlobalVideos(state)
            return
        }
        var appendedAnyQueue = false
        for (cid in getSubscribedChannelIds()) {
            if (!isChannelExcluded(cid) && state.queuedChannelIds.add(cid)) {
                state.channelQueue.add(cid)
                appendedAnyQueue = true
            }
        }
        if (appendedAnyQueue) {
            val fallbackBatch = nextChannelsBatch(state, FOR_YOU_CHANNELS_BATCH)
            if (fallbackBatch.isNotEmpty()) {
                fetchVideosFromChannels(TAB_FOR_YOU, state, fallbackBatch, FOR_YOU_PER_CHANNEL_LIMIT)
                return
            }
        }
        state.loaded = true
        state.endReached = true
        setLoading(TAB_FOR_YOU, false)
        notifyUpdated(TAB_FOR_YOU, false)
    }

    private fun seedDiscoveryChannels(state: TabState) {
        val mc = MessagesController.getInstance(currentAccount)

        for (cid in preferences.getBoostedChannels()) {
            if (!isChannelExcluded(cid)) {
                enqueueChannel(state, cid, false)
                enqueueRecommendationsFor(state, -cid, false)
            }
        }

        enqueueRecommendationsFor(state, 0L, false)

        val subs = getSubscribedChannelIds()
        for (i in 0 until minOf(4, subs.size)) {
            enqueueRecommendationsFor(state, -subs[i], false)
        }

        if (subs.isEmpty() && !mc.isLoadingDialogs(0) && !state.waitingForDialogs) {
            state.waitingForDialogs = true
            mc.loadDialogs(0, 0, 50, true)
        }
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
        for (obj in chats) {
            if (obj is TLRPC.Chat && ChatObject.isChannelAndNotMegaGroup(obj) && !isChannelExcluded(obj.id) &&
                (preferences.isShowSensitiveEnabled || !ClipItem.isChatSensitive(currentAccount, obj.id, obj))
            ) {
                enqueueChannel(state, obj.id, prepend)
            }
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

    private fun nextChannelsBatch(state: TabState, maxBatch: Int): ArrayList<Long> {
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
        val mc = MessagesController.getInstance(currentAccount)
        val req = TLRPC.TL_messages_searchGlobal().apply {
            q = ""
            filter = TLRPC.TL_inputMessagesFilterVideo()
            broadcasts_only = true
            limit = 20
            offset_peer = TLRPC.TL_inputPeerEmpty()
        }
        val reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, _ ->
            AndroidUtilities.runOnUIThread {
                if (destroyed) return@runOnUIThread
                var added = 0
                if (response is TLRPC.messages_Messages) {
                    mc.putUsers(response.users, false)
                    mc.putChats(response.chats, false)
                    val batch = ArrayList<ClipItem>()
                    for (m in response.messages) {
                        addClipCandidate(batch, state, m, null, true)
                    }
                    orderAndInterleaveForYou(batch)
                    added = appendUnique(state, batch)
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

    private fun loadAdded(state: TabState, refresh: Boolean) {
        setLoading(TAB_ADDED, true)
        val mc = MessagesController.getInstance(currentAccount)
        if (addedFolderId < 0 && mc.newsFeedAllowed() && !state.triedFeedApi) {
            state.triedFeedApi = true
            val req = TL_feed.TL_feed_getFeed().apply {
                limit = ADDED_FEED_LIMIT
                offset_position = if (refresh) null else state.feedOffset
            }
            val reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, _ ->
                AndroidUtilities.runOnUIThread {
                    if (destroyed) return@runOnUIThread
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
                        added = appendUnique(state, batch)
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
        val batchChannels = nextChannelsBatch(state, ADDED_CHANNELS_BATCH)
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

    private fun fetchVideosFromChannels(tab: Int, state: TabState, channelIds: ArrayList<Long>, limit: Int) {
        val mc = MessagesController.getInstance(currentAccount)
        val total = channelIds.size
        var completed = 0
        val batch = ArrayList<ClipItem>()
        val fromForYou = tab == TAB_FOR_YOU

        for (cid in channelIds) {
            val chat = mc.getChat(cid)
            val peer = chat?.let { MessagesController.getInputPeer(it) }
            if (peer == null) {
                state.exhaustedChannels.add(cid)
                completed++
                if (completed == total) finishChannelBatch(tab, state, batch)
                continue
            }
            val req = TLRPC.TL_messages_search().apply {
                this.peer = peer
                q = ""
                filter = TLRPC.TL_inputMessagesFilterVideo()
                this.limit = limit
                offset_id = state.channelOffsets[cid] ?: 0
            }
            val reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, _ ->
                AndroidUtilities.runOnUIThread {
                    if (destroyed) return@runOnUIThread
                    if (response is TLRPC.messages_Messages) {
                        mc.putUsers(response.users, false)
                        mc.putChats(response.chats, false)
                        var minId = Int.MAX_VALUE
                        for (msg in response.messages) {
                            if (msg != null && msg.id > 0 && msg.id < minId) minId = msg.id
                            addClipCandidate(batch, state, msg, chat, fromForYou)
                        }
                        if (response.messages.size < limit || minId == Int.MAX_VALUE) {
                            state.exhaustedChannels.add(cid)
                        } else {
                            state.channelOffsets[cid] = minId
                        }
                    } else {
                        state.exhaustedChannels.add(cid)
                    }
                    completed++
                    if (completed == total) finishChannelBatch(tab, state, batch)
                }
            }
            ConnectionsManager.getInstance(currentAccount).bindRequestToGuid(reqId, classGuid)
        }
    }

    private fun finishChannelBatch(tab: Int, state: TabState, batch: ArrayList<ClipItem>) {
        if (tab == TAB_FOR_YOU) orderAndInterleaveForYou(batch) else sortAddedBatch(batch)
        val added = appendUnique(state, batch)
        state.loaded = true
        if (added == 0) {
            val more = nextChannelsBatch(state, if (tab == TAB_FOR_YOU) FOR_YOU_CHANNELS_BATCH else ADDED_CHANNELS_BATCH)
            if (more.isNotEmpty()) {
                fetchVideosFromChannels(
                    tab,
                    state,
                    more,
                    if (tab == TAB_FOR_YOU) FOR_YOU_PER_CHANNEL_LIMIT else ADDED_PER_CHANNEL_LIMIT,
                )
                return
            }
            if (tab == TAB_FOR_YOU && !state.triedGlobalSearch) {
                state.triedGlobalSearch = true
                fetchGlobalVideos(state)
                return
            }
            state.endReached = true
        }
        setLoading(tab, false)
        notifyUpdated(tab, false)
    }

    private fun addClipCandidate(
        out: ArrayList<ClipItem>,
        state: TabState,
        msg: TLRPC.Message?,
        chat: TLRPC.Chat?,
        fromForYou: Boolean,
    ) {
        val item = ClipItem.fromMessage(currentAccount, msg, chat, fromForYou) ?: return
        if (isClipExcluded(item) || state.seenKeys.contains(item.uniqueKey)) return
        out.add(item)
    }

    private fun appendUnique(state: TabState, batch: ArrayList<ClipItem>): Int {
        var added = 0
        for (item in batch) {
            if (state.seenKeys.add(item.uniqueKey)) {
                state.items.add(item)
                added++
            }
        }
        return added
    }

    private fun orderAndInterleaveForYou(batch: ArrayList<ClipItem>) {
        if (batch.size <= 1) return
        batch.sortWith { a, b ->
            val cmp = scoreForYou(b).compareTo(scoreForYou(a))
            if (cmp != 0) cmp else b.date.compareTo(a.date)
        }
        val buckets = LinkedHashMap<Long, ArrayList<ClipItem>>()
        for (item in batch) {
            buckets.getOrPut(item.channelId) { ArrayList() }.add(item)
        }
        batch.clear()
        var round = 0
        var remaining = true
        while (remaining) {
            remaining = false
            for (list in buckets.values) {
                if (round < list.size) {
                    batch.add(list[round])
                    remaining = true
                }
            }
            round++
        }
    }

    private fun scoreForYou(item: ClipItem): Int {
        var score = 0
        if (item.isVertical) score += 40
        when {
            item.durationSec in 0.01..60.0 -> score += 25
            item.durationSec in 60.01..180.0 -> score += 18
            item.durationSec in 180.01..300.0 -> score += 8
        }
        if (preferences.isBoosted(item.channelId)) score += 35
        return score
    }

    private fun sortAddedBatch(batch: ArrayList<ClipItem>) {
        batch.sortByDescending { it.date }
    }

    fun markInteresting(item: ClipItem) {
        preferences.markInteresting(item.channelId)
        val mc = MessagesController.getInstance(currentAccount)
        val peer = mc.getInputPeer(item.dialogId)
        if (peer != null && mc.newsFeedAllowed()) {
            val req = TL_feed.TL_feed_likePost().apply {
                this.peer = peer
                msg_id = item.messageId
            }
            ConnectionsManager.getInstance(currentAccount).sendRequest(req) { _, _ -> }
        }
        enqueueRecommendationsFor(tabs[TAB_FOR_YOU], -item.channelId, true)
    }

    fun markNotInterested(item: ClipItem) {
        preferences.markNotInterested(item.channelId)
        val mc = MessagesController.getInstance(currentAccount)
        val peer = mc.getInputPeer(item.dialogId)
        if (peer != null && mc.newsFeedAllowed()) {
            val req = TL_feed.TL_feed_dislikePost().apply {
                this.peer = peer
                msg_id = item.messageId
            }
            ConnectionsManager.getInstance(currentAccount).sendRequest(req) { _, _ -> }
            NewsSettings.setChannelHidden(currentAccount, item.channelId, true) {}
        }
        purgeChannelFromTab(TAB_FOR_YOU, item.channelId)
        purgeChannelFromTab(TAB_ADDED, item.channelId)
    }

    private fun purgeChannelFromTab(tab: Int, channelId: Long) {
        val state = tabs[tab]
        val changed = state.items.removeAll { it.channelId == channelId }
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
                    enqueueRecChats(forYou, rec, preferences.isBoosted(-dialogId))
                    if (forYou.waitingForRecommendations) {
                        forYou.waitingForRecommendations = false
                        if (forYou.loading) fetchForYouFromDiscovery(forYou)
                    }
                }
            }
            NotificationCenter.dialogsNeedReload -> {
                val added = tabs[TAB_ADDED]
                if (added.waitingForDialogs) {
                    added.waitingForDialogs = false
                    if (added.loading) fetchAddedFromChannels(added)
                }
                val forYou = tabs[TAB_FOR_YOU]
                if (forYou.waitingForDialogs) {
                    forYou.waitingForDialogs = false
                    if (forYou.loading) fetchForYouFromDiscovery(forYou)
                }
            }
        }
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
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
        private const val FOR_YOU_CHANNELS_BATCH = 4
        private const val ADDED_CHANNELS_BATCH = 5
        private const val FOR_YOU_PER_CHANNEL_LIMIT = 12
        private const val ADDED_PER_CHANNEL_LIMIT = 10
    }
}
