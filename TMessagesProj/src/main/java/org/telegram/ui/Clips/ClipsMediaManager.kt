package org.telegram.ui.Clips

import android.net.Uri
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileStreamLoadOperation
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.tgnet.TLRPC
import org.telegram.ui.Components.VideoPlayer
import java.io.File

/**
 * Unified video quality selector, player preparer, and ahead-of-time video preloader for Clips.
 *
 * Ensures that both active playback (ClipsActivity / ClipsPipController) and background preloading
 * resolve the exact same target quality document and HLS manifest for every clip.
 */
object ClipsMediaManager {

    /**
     * Telegram's internal FileLoader cacheType that activates [org.telegram.messenger.FileLoadOperation.isPreloadVideoOperation]:
     * - For clips <= 2 MB: downloads the entire video into cache.
     * - For larger clips: downloads the MP4 moov atom + first 2 MB into a .preload buffer
     *   that FileStreamLoadOperation consumes immediately on playback start.
     * - Skips Downloads tab tracking (loadOperationPathsUI / DownloadController).
     */
    const val VIDEO_PRELOAD_CACHE_TYPE = 10

    data class PreloadTarget(
        val videoDocument: TLRPC.Document,
        val manifestDocuments: List<TLRPC.Document>,
        val alreadyCached: Boolean,
    )

    fun getClipQualities(currentAccount: Int, clip: ClipItem): ArrayList<VideoPlayer.Quality> {
        return try {
            val loader = FileLoader.getInstance(currentAccount)
            val media = clip.messageObject.messageOwner?.media
            val original = media?.document ?: clip.document
            val altDocs = media?.alt_documents
            val ref = loader.getFileReference(clip.messageObject)
            VideoPlayer.getQualities(currentAccount, original, altDocs, ref, false) ?: ArrayList()
        } catch (_: Throwable) {
            ArrayList()
        }
    }

    /**
     * Picks the target [VideoPlayer.Quality] matching [qualityMode].
     * Returns `null` for [ClipsPreferences.QUALITY_AUTO] so [VideoPlayer] uses adaptive HLS
     * (or cached original).
     */
    fun selectQuality(
        qualities: List<VideoPlayer.Quality>,
        qualityMode: Int,
    ): VideoPlayer.Quality? {
        if (qualities.isEmpty()) return null
        if (qualityMode == ClipsPreferences.QUALITY_AUTO) return null
        if (qualities.size == 1) return qualities[0]

        return when (qualityMode) {
            ClipsPreferences.QUALITY_HIGHEST -> {
                qualities.maxWithOrNull(
                    compareBy<VideoPlayer.Quality> { it.p() }
                        .thenBy { it.width.toLong() * it.height.toLong() }
                        .thenBy { if (it.original) 1 else 0 },
                )
            }
            ClipsPreferences.QUALITY_LOWEST -> {
                qualities.minWithOrNull(
                    compareBy<VideoPlayer.Quality> { it.p() }
                        .thenBy { it.width.toLong() * it.height.toLong() }
                        .thenBy { it.getDownloadUri()?.size ?: Long.MAX_VALUE },
                )
            }
            else -> {
                val targetP = qualityMode
                val exact = qualities.filter { it.p() == targetP }
                if (exact.isNotEmpty()) {
                    exact.sortedWith(
                        compareByDescending<VideoPlayer.Quality> { q -> q.uris.any { it.isCached() } }
                            .thenBy { if (it.original) 1 else 0 }
                            .thenBy { it.getDownloadUri()?.size ?: Long.MAX_VALUE },
                    ).first()
                } else {
                    val atOrBelow = qualities.filter { it.p() <= targetP }
                    if (atOrBelow.isNotEmpty()) {
                        atOrBelow.maxWithOrNull(
                            compareBy<VideoPlayer.Quality> { it.p() }
                                .thenBy { it.width.toLong() * it.height.toLong() },
                        )
                    } else {
                        qualities.minWithOrNull(
                            compareBy<VideoPlayer.Quality> { it.p() }
                                .thenBy { it.width.toLong() * it.height.toLong() },
                        )
                    }
                }
            }
        }
    }

    /**
     * Resolves the exact video document (and any uncached HLS manifests) to preload for [clip]
     * under [qualityMode].
     */
    fun resolvePreloadTarget(
        currentAccount: Int,
        clip: ClipItem,
        qualityMode: Int,
    ): PreloadTarget {
        val loader = FileLoader.getInstance(currentAccount)
        val qualities = getClipQualities(currentAccount, clip)
        if (qualities.isEmpty()) {
            val cached = isDocumentCached(loader, clip.document)
            return PreloadTarget(clip.document, emptyList(), cached)
        }

        if (qualityMode == ClipsPreferences.QUALITY_AUTO) {
            val originalCached = qualities.firstOrNull { q ->
                q.original && q.uris.any { it.isCached() }
            }
            if (originalCached != null) {
                return PreloadTarget(
                    videoDocument = originalCached.getDownloadDocument() ?: clip.document,
                    manifestDocuments = emptyList(),
                    alreadyCached = true,
                )
            }

            val hlsQualities = qualities.filter { q -> q.uris.any { it.manifestDocument != null } }
            if (hlsQualities.isNotEmpty()) {
                // Collect every tiny (~1-3 KB) uncached HLS .m3u8 manifest so ExoPlayer ABR never stalls on manifest fetch
                val uncachedManifests = ArrayList<TLRPC.Document>()
                val seenManifestIds = HashSet<Long>()
                for (q in hlsQualities) {
                    for (uri in q.uris) {
                        val manifest = uri.manifestDocument ?: continue
                        if (!uri.isManifestCached() && seenManifestIds.add(manifest.id)) {
                            uncachedManifests.add(manifest)
                        }
                    }
                }

                val autoCap = if (ApplicationLoader.isConnectedToWiFi() && !ApplicationLoader.isConnectionSlow()) {
                    ClipsPreferences.QUALITY_720P
                } else {
                    ClipsPreferences.QUALITY_480P
                }
                val preferredQuality = selectQuality(hlsQualities, autoCap) ?: hlsQualities[0]
                val preferredUri = preferredQuality.getDownloadUri()
                    ?: preferredQuality.uris.firstOrNull { it.manifestDocument != null }
                    ?: preferredQuality.uris.firstOrNull()
                if (preferredUri != null && preferredUri.document != null) {
                    val cached = preferredUri.isCached() && uncachedManifests.isEmpty()
                    return PreloadTarget(
                        videoDocument = preferredUri.document,
                        manifestDocuments = uncachedManifests,
                        alreadyCached = cached,
                    )
                }
            }

            val fallbackUri = VideoPlayer.getQualityForPlayer(qualities)
            if (fallbackUri != null && fallbackUri.document != null) {
                return PreloadTarget(
                    videoDocument = fallbackUri.document,
                    manifestDocuments = emptyList(),
                    alreadyCached = fallbackUri.isCached(),
                )
            }
            return PreloadTarget(clip.document, emptyList(), isDocumentCached(loader, clip.document))
        }

        val chosen = selectQuality(qualities, qualityMode)
        val chosenUri = chosen?.getDownloadUri()
        if (chosenUri != null && chosenUri.document != null) {
            return PreloadTarget(
                videoDocument = chosenUri.document,
                manifestDocuments = emptyList(),
                alreadyCached = chosenUri.isCached(),
            )
        }

        return PreloadTarget(clip.document, emptyList(), isDocumentCached(loader, clip.document))
    }

    /**
     * Kickstarts high-priority stream loading for an incoming clip (e.g. during snap deceleration)
     * so initial video chunks are already arriving by the time [VideoPlayer] attaches.
     */
    fun kickstartStream(currentAccount: Int, clip: ClipItem) {
        val prefs = ClipsPreferences.getInstance(currentAccount)
        val loader = FileLoader.getInstance(currentAccount)
        val target = resolvePreloadTarget(currentAccount, clip, prefs.videoQuality)
        for (manifest in target.manifestDocuments) {
            if (!isDocumentCached(loader, manifest)) {
                loader.loadFile(manifest, clip.messageObject, FileLoader.PRIORITY_HIGH, 0)
            }
        }
        if (!target.alreadyCached) {
            loader.startVideoStream(target.videoDocument, clip.messageObject)
        }
    }

    /**
     * Prepares [clip] on [player] honoring the user's Clips video quality setting.
     *
     * @return the primary [TLRPC.Document] selected for playback (used to protect it from preload cancellation).
     */
    fun prepareClipOnPlayer(
        currentAccount: Int,
        player: VideoPlayer,
        clip: ClipItem,
        resetPosition: Boolean = true,
        autoPlay: Boolean = true,
    ): TLRPC.Document {
        val prefs = ClipsPreferences.getInstance(currentAccount)
        val qualityMode = prefs.videoQuality
        val loader = FileLoader.getInstance(currentAccount)
        val doc = clip.document

        val attachFile = clip.messageObject.messageOwner?.attachPath
            ?.takeIf { it.isNotEmpty() }
            ?.let { File(it) }
            ?.takeIf { it.exists() }
        if (attachFile != null) {
            player.preparePlayer(Uri.fromFile(attachFile), "other")
            if (resetPosition) player.seekTo(0)
            if (autoPlay) player.play()
            return doc
        }

        val qualities = getClipQualities(currentAccount, clip)
        if (qualities.isNotEmpty()) {
            val selected = selectQuality(qualities, qualityMode)
            player.preparePlayer(qualities, selected)
            if (resetPosition) {
                // VideoPlayer.preparePlayer(qualities, ...) passes resetPosition=false to ExoPlayer,
                // so explicitly reset to 0 when reusing the same player across different clips.
                player.seekTo(0)
            }
            if (autoPlay) player.play()
            return selected?.getDownloadDocument()
                ?: player.currentDocument
                ?: resolvePreloadTarget(currentAccount, clip, qualityMode).videoDocument
        }

        return prepareDirectFallback(currentAccount, player, clip, resetPosition, autoPlay)
    }

    /**
     * Direct progressive playback fallback bypassing HLS/alt_documents.
     * Used when adaptive HLS or an alternative quality stream fails with a decode/network error.
     */
    fun prepareDirectFallback(
        currentAccount: Int,
        player: VideoPlayer,
        clip: ClipItem,
        resetPosition: Boolean = true,
        autoPlay: Boolean = true,
    ): TLRPC.Document {
        val loader = FileLoader.getInstance(currentAccount)
        val doc = clip.document
        var localFile = loader.getPathToAttach(doc, false)
        if (localFile == null || !localFile.exists()) {
            localFile = loader.getPathToAttach(doc, true)
        }
        if (localFile != null && localFile.exists()) {
            player.preparePlayer(Uri.fromFile(localFile), "other")
        } else {
            player.preparePlayer(FileStreamLoadOperation.prepareUri(currentAccount, doc, clip.messageObject), "other")
        }
        if (resetPosition) player.seekTo(0)
        if (autoPlay) player.play()
        return doc
    }

    /**
     * Re-applies the current Clips video quality setting to an already playing [clip] without
     * losing playback position or play/pause state.
     */
    fun reapplyQualityOnPlayer(
        currentAccount: Int,
        player: VideoPlayer,
        clip: ClipItem,
    ): TLRPC.Document {
        val resumePos = player.currentPosition.coerceAtLeast(0L)
        val wasPlaying = player.isPlaying
        val activeDoc = prepareClipOnPlayer(
            currentAccount = currentAccount,
            player = player,
            clip = clip,
            resetPosition = false,
            autoPlay = false,
        )
        if (resumePos > 0L) {
            player.seekTo(resumePos)
        }
        if (wasPlaying) {
            player.play()
        }
        return activeDoc
    }

    fun isDocumentCached(loader: FileLoader, doc: TLRPC.Document): Boolean {
        val normal = loader.getPathToAttach(doc, false)
        if (normal != null && normal.exists() && (doc.size <= 0L || normal.length() >= doc.size)) {
            return true
        }
        val cache = loader.getPathToAttach(doc, true)
        return cache != null && cache.exists() && (doc.size <= 0L || cache.length() >= doc.size)
    }

    fun getQualityLabel(qualityMode: Int): String = when (qualityMode) {
        ClipsPreferences.QUALITY_HIGHEST -> LocaleController.getString(R.string.ClipsQualityHighest)
        ClipsPreferences.QUALITY_1080P -> "1080p"
        ClipsPreferences.QUALITY_720P -> "720p"
        ClipsPreferences.QUALITY_480P -> "480p"
        ClipsPreferences.QUALITY_360P -> "360p"
        ClipsPreferences.QUALITY_LOWEST -> LocaleController.getString(R.string.ClipsQualityLowest)
        else -> LocaleController.getString(R.string.ClipsQualityAuto)
    }

    fun getQualityShortLabel(qualityMode: Int): String = when (qualityMode) {
        ClipsPreferences.QUALITY_HIGHEST -> LocaleController.getString(R.string.ClipsQualityHighestShort)
        ClipsPreferences.QUALITY_1080P -> "1080p"
        ClipsPreferences.QUALITY_720P -> "720p"
        ClipsPreferences.QUALITY_480P -> "480p"
        ClipsPreferences.QUALITY_360P -> "360p"
        ClipsPreferences.QUALITY_LOWEST -> LocaleController.getString(R.string.ClipsQualityLowestShort)
        else -> LocaleController.getString(R.string.ClipsQualityAuto)
    }

    fun getPreloadModeLabel(preloadMode: Int): String = when (preloadMode) {
        ClipsPreferences.PRELOAD_OFF -> LocaleController.getString(R.string.ClipsPreloadOff)
        ClipsPreferences.PRELOAD_WIFI_ONLY -> LocaleController.getString(R.string.ClipsPreloadWifiOnly)
        else -> LocaleController.getString(R.string.ClipsPreloadAlways)
    }

    fun getPreloadCountLabel(count: Int): String = if (count == 1) {
        LocaleController.getString(R.string.ClipsPreloadCountOne)
    } else {
        LocaleController.formatString(R.string.ClipsPreloadCountValue, count)
    }
}

/**
 * Manages ahead-of-time video, HLS manifest, and thumbnail preloading for Clips feeds.
 *
 * Uses [FileLoader.PRIORITY_NORMAL_UP] for the immediately next clip and [FileLoader.PRIORITY_NORMAL]
 * for deeper upcoming clips so Telegram's [org.telegram.messenger.FileLoaderPriorityQueue] runs
 * preloads concurrently behind the active [FileLoader.PRIORITY_HIGH] video stream instead of pausing
 * them (which happens for [FileLoader.PRIORITY_LOW]).
 */
class ClipsPreloader(private val currentAccount: Int) {

    private val activeVideoPreloads = LinkedHashMap<Long, TLRPC.Document>()
    private val activeManifestPreloads = LinkedHashMap<Long, TLRPC.Document>()

    private var pendingItems: List<ClipItem>? = null
    private var pendingPosition: Int = -1
    private var pendingActiveDocId: Long = 0L
    private var pendingProtectedDocId: Long = 0L
    private var preloadPending: Boolean = false

    private val delayedPreloadRunnable = Runnable {
        if (!preloadPending) return@Runnable
        preloadPending = false
        val items = pendingItems ?: return@Runnable
        executeVideoPreloads(items, pendingPosition, pendingActiveDocId, pendingProtectedDocId)
    }

    fun shouldPreloadVideos(preferences: ClipsPreferences): Boolean = when (preferences.preloadMode) {
        ClipsPreferences.PRELOAD_OFF -> false
        ClipsPreferences.PRELOAD_WIFI_ONLY -> ApplicationLoader.isConnectedToWiFi()
        else -> true
    }

    /**
     * Schedules preloading for clips ahead of [currentPosition].
     *
     * @param immediate pass `true` when the active clip is already playing (e.g. after feed load-more
     * or preference change) to start downloading immediately without waiting for the first-frame grace window.
     */
    fun schedulePreload(
        items: List<ClipItem>,
        currentPosition: Int,
        activePlayingDocId: Long,
        protectedDocId: Long = 0L,
        immediate: Boolean = false,
    ) {
        AndroidUtilities.cancelRunOnUIThread(delayedPreloadRunnable)
        preloadPending = false

        if (currentPosition < 0 || currentPosition >= items.size) {
            cancelAll(exceptDocId = activePlayingDocId, protectedDocId = protectedDocId)
            return
        }

        val prefs = ClipsPreferences.getInstance(currentAccount)
        val count = prefs.preloadCount
        val loader = FileLoader.getInstance(currentAccount)

        // Preload lightweight thumbnails immediately so fast swipes never flash blank frames.
        val thumbLimit = minOf(items.size - 1, currentPosition + maxOf(count, 2))
        for (idx in (currentPosition + 1)..thumbLimit) {
            val item = items[idx]
            val thumb = FileLoader.getClosestPhotoSizeWithSize(item.document.thumbs, 320) ?: continue
            val thumbLoc = ImageLocation.getForDocument(thumb, item.document) ?: continue
            loader.loadFile(thumbLoc, item.messageObject, "jpg", FileLoader.PRIORITY_NORMAL, 1)
        }

        if (!shouldPreloadVideos(prefs)) {
            cancelAll(exceptDocId = activePlayingDocId, protectedDocId = protectedDocId)
            return
        }

        // Keep window [currentPosition - 1 .. currentPosition + count] protected from cancellation
        // so swiping back to the immediately previous clip stays warm.
        val qualityMode = prefs.videoQuality
        val desiredVideoDocIds = HashSet<Long>((count + 2) * 2)
        val desiredManifestDocIds = HashSet<Long>((count + 2) * 4)
        val keepStart = maxOf(0, currentPosition - 1)
        val endIdx = minOf(items.size - 1, currentPosition + count)
        for (idx in keepStart..endIdx) {
            if (idx == currentPosition) continue
            val target = ClipsMediaManager.resolvePreloadTarget(currentAccount, items[idx], qualityMode)
            desiredVideoDocIds.add(target.videoDocument.id)
            for (manifest in target.manifestDocuments) {
                desiredManifestDocIds.add(manifest.id)
            }
        }
        cancelOutsideWindow(desiredVideoDocIds, desiredManifestDocIds, activePlayingDocId, protectedDocId)

        if (immediate) {
            executeVideoPreloads(items, currentPosition, activePlayingDocId, protectedDocId)
        } else {
            pendingItems = items
            pendingPosition = currentPosition
            pendingActiveDocId = activePlayingDocId
            pendingProtectedDocId = protectedDocId
            preloadPending = true
            // Give the newly snapped active clip a brief head start for instant first-frame bandwidth;
            // onActiveFirstFrameRendered() will trigger preloads even sooner once playback starts.
            AndroidUtilities.runOnUIThread(delayedPreloadRunnable, FIRST_FRAME_GRACE_MS)
        }
    }

    /**
     * Called as soon as the currently visible clip renders its first video frame, so upcoming clips
     * begin preloading right away without waiting for the fallback timer.
     */
    fun onActiveFirstFrameRendered() {
        if (!preloadPending) return
        AndroidUtilities.cancelRunOnUIThread(delayedPreloadRunnable)
        delayedPreloadRunnable.run()
    }

    private fun executeVideoPreloads(
        items: List<ClipItem>,
        currentPosition: Int,
        activePlayingDocId: Long,
        protectedDocId: Long,
    ) {
        val prefs = ClipsPreferences.getInstance(currentAccount)
        if (!shouldPreloadVideos(prefs)) {
            cancelAll(exceptDocId = activePlayingDocId, protectedDocId = protectedDocId)
            return
        }
        val count = prefs.preloadCount
        val qualityMode = prefs.videoQuality
        val loader = FileLoader.getInstance(currentAccount)

        val endIdx = minOf(items.size - 1, currentPosition + count)
        val desiredVideoDocIds = HashSet<Long>((count + 2) * 2)
        val desiredManifestDocIds = HashSet<Long>((count + 2) * 4)

        // Protect immediately previous clip's active preload (if any) without re-starting new downloads for it
        if (currentPosition - 1 in items.indices) {
            val prevTarget = ClipsMediaManager.resolvePreloadTarget(currentAccount, items[currentPosition - 1], qualityMode)
            desiredVideoDocIds.add(prevTarget.videoDocument.id)
            for (manifest in prevTarget.manifestDocuments) {
                desiredManifestDocIds.add(manifest.id)
            }
        }

        for (idx in (currentPosition + 1)..endIdx) {
            val item = items[idx]
            val offset = idx - currentPosition
            val priority = if (offset == 1) FileLoader.PRIORITY_NORMAL_UP else FileLoader.PRIORITY_NORMAL
            val target = ClipsMediaManager.resolvePreloadTarget(currentAccount, item, qualityMode)

            for (manifestDoc in target.manifestDocuments) {
                desiredManifestDocIds.add(manifestDoc.id)
                if (!ClipsMediaManager.isDocumentCached(loader, manifestDoc)) {
                    activeManifestPreloads[manifestDoc.id] = manifestDoc
                    loader.loadFile(manifestDoc, item.messageObject, priority, 0)
                }
            }

            val videoDoc = target.videoDocument
            desiredVideoDocIds.add(videoDoc.id)
            if (!target.alreadyCached && videoDoc.id != activePlayingDocId) {
                activeVideoPreloads[videoDoc.id] = videoDoc
                loader.loadFile(
                    videoDoc,
                    item.messageObject,
                    priority,
                    ClipsMediaManager.VIDEO_PRELOAD_CACHE_TYPE,
                )
            }
        }

        cancelOutsideWindow(desiredVideoDocIds, desiredManifestDocIds, activePlayingDocId, protectedDocId)
    }

    private fun cancelOutsideWindow(
        desiredVideoIds: Set<Long>,
        desiredManifestIds: Set<Long>,
        activePlayingDocId: Long,
        protectedDocId: Long,
    ) {
        val loader = FileLoader.getInstance(currentAccount)

        val videoIt = activeVideoPreloads.entries.iterator()
        while (videoIt.hasNext()) {
            val (docId, doc) = videoIt.next()
            if (!desiredVideoIds.contains(docId)) {
                if (docId != activePlayingDocId && docId != protectedDocId) {
                    loader.cancelLoadFile(doc)
                }
                videoIt.remove()
            }
        }

        val manifestIt = activeManifestPreloads.entries.iterator()
        while (manifestIt.hasNext()) {
            val (docId, doc) = manifestIt.next()
            if (!desiredManifestIds.contains(docId)) {
                if (docId != activePlayingDocId && docId != protectedDocId) {
                    loader.cancelLoadFile(doc)
                }
                manifestIt.remove()
            }
        }
    }

    fun cancelAll(exceptDocId: Long = 0L, protectedDocId: Long = 0L) {
        AndroidUtilities.cancelRunOnUIThread(delayedPreloadRunnable)
        preloadPending = false
        pendingItems = null
        pendingPosition = -1

        val loader = FileLoader.getInstance(currentAccount)
        for ((docId, doc) in activeVideoPreloads) {
            if (docId != exceptDocId && docId != protectedDocId) {
                loader.cancelLoadFile(doc)
            }
        }
        activeVideoPreloads.clear()

        for ((docId, doc) in activeManifestPreloads) {
            if (docId != exceptDocId && docId != protectedDocId) {
                loader.cancelLoadFile(doc)
            }
        }
        activeManifestPreloads.clear()
    }

    companion object {
        private const val FIRST_FRAME_GRACE_MS = 300L
    }
}
