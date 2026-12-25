package org.telegram.ui.IBagram

import android.provider.MediaStore
import android.text.TextUtils
import org.telegram.messenger.AccountInstance
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ChatObject
import org.telegram.messenger.ContactsController
import org.telegram.messenger.DialogObject
import org.telegram.messenger.DispatchQueue
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.ImageLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.R
import org.telegram.messenger.SendMessagesHelper
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLRPC
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Per-account automatic archiver that mirrors newly captured deleted messages,
 * edited messages (full revision chain with blockquotes), and view-once/TTL media
 * (with on-the-fly AES-CTR `.enc` decryption) to a user-selected Telegram destination
 * (Saved Messages, own channel, group, or private chat).
 */
class IBagramHistoryAutoForwarder private constructor(private val currentAccount: Int) {

    private enum class EventKind {
        DELETED,
        EDITED,
        VIEW_ONCE,
    }

    private enum class MediaKind {
        NONE,
        PHOTO,
        VIDEO,
        ROUND_VIDEO,
        VOICE,
        GIF,
        DOCUMENT,
    }

    private data class FormattedPayload(
        val text: String,
        val entities: ArrayList<TLRPC.MessageEntity>,
        val headerOnlyText: String,
        val headerOnlyEntities: ArrayList<TLRPC.MessageEntity>,
    )

    private data class StagedMedia(
        val kind: MediaKind,
        val stagedFile: File,
        val mimeType: String,
        val sourceDocument: TLRPC.Document?,
    )

    private data class AuthorInfo(
        val name: String,
        val id: Long,
        val isUser: Boolean,
        val chatSuffix: String,
    )

    private val workQueue = DispatchQueue("ibagramAutoFwd_$currentAccount")
    private val pendingCount = AtomicInteger(0)

    private val dedupLock = Any()
    private val viewOnceSent = object : LinkedHashMap<String, Boolean>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_DEDUP_ENTRIES
    }
    private val deletedSent = object : LinkedHashMap<String, Boolean>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_DEDUP_ENTRIES
    }
    private val editSent = object : LinkedHashMap<String, Boolean>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_DEDUP_ENTRIES
    }

    @Volatile
    private var nextAllowedSendMs = 0L

    @Volatile
    private var lastTempCleanupMs = 0L

    /* ==================== Public capture hooks ==================== */

    fun onDeletedCaptured(
        dialogId: Long,
        message: TLRPC.Message?,
        preservedPath: String,
        deletedAtSec: Long,
        wasViewOnce: Boolean,
    ) {
        if (message == null) return
        if (!IBagramHistoryPreferences.isAutoForwardEnabled(currentAccount)) return
        if (wasViewOnce) {
            if (!IBagramHistoryPreferences.isAutoForwardViewOnceEnabled &&
                !IBagramHistoryPreferences.isAutoForwardDeletedEnabled
            ) return
        } else {
            if (!IBagramHistoryPreferences.isAutoForwardDeletedEnabled) return
        }
        val targets = resolveActiveTargets(dialogId)
        if (targets.isEmpty()) return
        if (IBagramHistoryPreferences.isIgnoreOwnMessagesEnabled && message.out) return

        val key = "$dialogId:${message.id}"
        synchronized(dedupLock) {
            if (wasViewOnce && viewOnceSent[key] == true) return
            if (deletedSent.containsKey(key)) return
            deletedSent[key] = true
        }

        val kind = if (wasViewOnce) EventKind.VIEW_ONCE else EventKind.DELETED
        val mediaSource = resolveBestMediaSource(preservedPath, message)
        val staged = if (IBagramHistoryPreferences.isAutoForwardMediaEnabled && mediaSource != null) {
            stageMediaForUpload(message, mediaSource, "del_${dialogId}_${message.id}")
        } else {
            null
        }
        val payload = buildDeletedOrViewOncePayload(
            kind = kind,
            dialogId = dialogId,
            message = message,
            hasAttachedMedia = staged != null,
        )
        enqueueDeliveryToTargets(targets, payload, staged)
    }

    fun onViewOnceCaptured(
        dialogId: Long,
        message: TLRPC.Message?,
        preservedPath: String,
        capturedAtSec: Long,
        allowTextFallback: Boolean = true,
    ) {
        if (message == null) return
        if (!IBagramHistoryPreferences.isAutoForwardEnabled(currentAccount)) return
        if (!IBagramHistoryPreferences.isAutoForwardViewOnceEnabled) return
        val targets = resolveActiveTargets(dialogId)
        if (targets.isEmpty()) return
        if (IBagramHistoryPreferences.isIgnoreOwnMessagesEnabled && message.out) return

        val mediaSource = resolveBestMediaSource(preservedPath, message)
        val wantsMedia = IBagramHistoryPreferences.isAutoForwardMediaEnabled
        val sourceForStage = if (wantsMedia) mediaSource else null
        val hasFile = sourceForStage != null
        // Wait for .enc download to finish instead of firing a premature text-only stub
        if (!hasFile && wantsMedia && !allowTextFallback) {
            return
        }

        val key = "$dialogId:${message.id}"
        synchronized(dedupLock) {
            val prevHadMedia = viewOnceSent[key]
            if (prevHadMedia == true || (prevHadMedia == false && !hasFile)) return
            viewOnceSent[key] = hasFile
        }

        val staged = if (sourceForStage != null) {
            stageMediaForUpload(message, sourceForStage, "vo_${dialogId}_${message.id}")
        } else {
            null
        }
        val payload = buildDeletedOrViewOncePayload(
            kind = EventKind.VIEW_ONCE,
            dialogId = dialogId,
            message = message,
            hasAttachedMedia = staged != null,
        )
        enqueueDeliveryToTargets(targets, payload, staged)
    }

    fun onEditCaptured(
        dialogId: Long,
        oldMessage: TLRPC.Message?,
        newMessage: TLRPC.Message?,
        allRevisionsChronological: List<IBagramHistoryController.EditRevision>,
        oldPreservedPath: String,
        mediaChanged: Boolean,
        editedAtSec: Long,
    ) {
        if (oldMessage == null || newMessage == null) return
        if (!IBagramHistoryPreferences.isAutoForwardEnabled(currentAccount)) return
        if (!IBagramHistoryPreferences.isAutoForwardEditedEnabled) return
        val targets = resolveActiveTargets(dialogId)
        if (targets.isEmpty()) return
        if (IBagramHistoryPreferences.isIgnoreOwnMessagesEnabled && (oldMessage.out || newMessage.out)) return

        val oldText = IBagramHistoryController.extractMessageText(oldMessage)
        val newText = IBagramHistoryController.extractMessageText(newMessage)
        val editKey = "${dialogId}:${oldMessage.id}:${newMessage.edit_date}:${oldText.hashCode()}:${newText.hashCode()}:$mediaChanged:${allRevisionsChronological.size}"
        synchronized(dedupLock) {
            if (editSent.containsKey(editKey)) return
            editSent[editKey] = true
        }

        val staged = if (IBagramHistoryPreferences.isAutoForwardMediaEnabled) {
            val candidateMsg = if (mediaChanged) oldMessage else newMessage
            val candidatePath = if (mediaChanged) oldPreservedPath else ""
            val source = resolveBestMediaSource(candidatePath, candidateMsg)
                ?: if (mediaChanged) resolveBestMediaSource("", newMessage) else resolveBestMediaSource(oldPreservedPath, oldMessage)
            val maxSize = if (mediaChanged) MAX_UPLOAD_FILE_BYTES else MAX_CAPTION_EDIT_MEDIA_BYTES
            if (source != null && source.file.length() in 1L..maxSize) {
                stageMediaForUpload(candidateMsg, source, "edit_${dialogId}_${oldMessage.id}_${editedAtSec}")
            } else {
                null
            }
        } else {
            null
        }

        val payload = buildEditTimelinePayload(
            dialogId = dialogId,
            oldMessage = oldMessage,
            newMessage = newMessage,
            allRevisionsChronological = allRevisionsChronological,
        )
        enqueueDeliveryToTargets(targets, payload, staged)
    }

    fun sendTestMessages(targetDialogIds: List<Long>, callback: (Int, Int) -> Unit) {
        val total = targetDialogIds.size
        if (total == 0) {
            AndroidUtilities.runOnUIThread { callback(0, 0) }
            return
        }
        val text = LocaleController.getString(R.string.IBagramAutoForwardTestMessage)
        val notify = !IBagramHistoryPreferences.isAutoForwardSilentEnabled
        AndroidUtilities.runOnUIThread {
            if (!UserConfig.getInstance(currentAccount).isClientActivated) {
                callback(0, total)
                return@runOnUIThread
            }
            var sent = 0
            for (targetId in targetDialogIds) {
                if (targetId == 0L || !canWriteToTarget(currentAccount, targetId)) continue
                try {
                    val params = SendMessagesHelper.SendMessageParams.of(
                        text,
                        targetId,
                        null,
                        null,
                        null,
                        false,
                        null,
                        null,
                        null,
                        notify,
                        0,
                        0,
                        null,
                        false,
                    )
                    SendMessagesHelper.getInstance(currentAccount).sendMessage(params)
                    sent++
                } catch (e: Throwable) {
                    FileLog.e("IBagramHistoryAutoForwarder: test send failed for $targetId", e)
                }
            }
            callback(sent, total)
        }
    }

    /* ==================== Target & permission checks ==================== */

    private fun resolveActiveTargets(sourceDialogId: Long): List<Long> {
        if (sourceDialogId == 0L) return emptyList()
        val uc = UserConfig.getInstance(currentAccount)
        if (!uc.isClientActivated) return emptyList()
        val selfId = uc.getClientUserId()
        if (selfId != 0L && sourceDialogId == selfId) return emptyList()
        val configured = IBagramHistoryPreferences.getEffectiveAutoForwardDialogIds(currentAccount)
        if (configured.isEmpty()) return emptyList()
        val valid = ArrayList<Long>(configured.size)
        for (target in configured) {
            if (target == 0L || target == sourceDialogId) continue
            if (DialogObject.isEncryptedDialog(target)) continue
            if (!canWriteToTarget(currentAccount, target)) continue
            valid.add(target)
        }
        return valid
    }

    /* ==================== Paced delivery pipeline ==================== */

    private fun enqueueDeliveryToTargets(
        targets: List<Long>,
        payload: FormattedPayload,
        staged: StagedMedia?,
    ) {
        if (targets.isEmpty()) return
        for (targetDialogId in targets) {
            if (pendingCount.get() >= MAX_PENDING_TASKS) {
                break
            }
            pendingCount.incrementAndGet()
            val nowMs = System.currentTimeMillis()
            val delayMs: Long
            synchronized(this) {
                val scheduledMs = maxOf(nowMs, nextAllowedSendMs)
                delayMs = (scheduledMs - nowMs).coerceAtLeast(0L)
                nextAllowedSendMs = scheduledMs + MIN_SEND_INTERVAL_MS
            }
            workQueue.postRunnable({
                try {
                    maybeCleanupTempDirLocked()
                    deliverOnBackgroundThread(targetDialogId, payload, staged)
                } catch (e: Throwable) {
                    FileLog.e("IBagramHistoryAutoForwarder: delivery failed", e)
                } finally {
                    pendingCount.decrementAndGet()
                }
            }, delayMs)
        }
    }

    private fun deliverOnBackgroundThread(
        targetDialogId: Long,
        payload: FormattedPayload,
        staged: StagedMedia?,
    ) {
        if (!UserConfig.getInstance(currentAccount).isClientActivated) return
        if (!canWriteToTarget(currentAccount, targetDialogId)) return
        val notify = !IBagramHistoryPreferences.isAutoForwardSilentEnabled

        if (staged == null || !staged.stagedFile.exists() || staged.stagedFile.length() <= 0L) {
            sendTextOnUi(targetDialogId, payload.text, payload.entities, notify)
            return
        }

        val maxCaptionLen = if (UserConfig.getInstance(currentAccount).isPremium) 1900 else 950
        val fitsCaption = payload.text.length <= maxCaptionLen
        val captionText = if (fitsCaption) payload.text else payload.headerOnlyText
        val captionEntities = if (fitsCaption) payload.entities else payload.headerOnlyEntities

        when (staged.kind) {
            MediaKind.PHOTO -> {
                val path = staged.stagedFile.absolutePath
                AndroidUtilities.runOnUIThread {
                    try {
                        SendMessagesHelper.prepareSendingPhoto(
                            AccountInstance.getInstance(currentAccount),
                            path,
                            null,
                            targetDialogId,
                            null,
                            null,
                            null,
                            captionText,
                            captionEntities,
                            null,
                            null,
                            0,
                            null,
                            notify,
                            0,
                            0,
                            null,
                        )
                    } catch (e: Throwable) {
                        FileLog.e("IBagramHistoryAutoForwarder: photo send failed", e)
                        sendTextDirect(targetDialogId, payload.text, payload.entities, notify)
                    }
                }
                if (!fitsCaption) {
                    sendTextOnUi(targetDialogId, payload.text, payload.entities, notify)
                }
            }

            MediaKind.VOICE -> {
                val voiceDoc = buildVoiceDocument(staged)
                val path = staged.stagedFile.absolutePath
                AndroidUtilities.runOnUIThread {
                    try {
                        val params = SendMessagesHelper.SendMessageParams.of(
                            voiceDoc,
                            null,
                            path,
                            targetDialogId,
                            null,
                            null,
                            captionText,
                            captionEntities,
                            null,
                            null,
                            notify,
                            0,
                            0,
                            0,
                            null,
                            null,
                            false,
                        )
                        SendMessagesHelper.getInstance(currentAccount).sendMessage(params)
                    } catch (e: Throwable) {
                        FileLog.e("IBagramHistoryAutoForwarder: voice send failed", e)
                        sendTextDirect(targetDialogId, payload.text, payload.entities, notify)
                    }
                }
                if (!fitsCaption) {
                    sendTextOnUi(targetDialogId, payload.text, payload.entities, notify)
                }
            }

            MediaKind.ROUND_VIDEO -> {
                sendTextOnUi(targetDialogId, payload.text, payload.entities, notify)
                val roundDoc = buildVideoDocument(staged, isRound = true, isGif = false)
                val path = staged.stagedFile.absolutePath
                AndroidUtilities.runOnUIThread {
                    try {
                        val params = SendMessagesHelper.SendMessageParams.of(
                            roundDoc,
                            null,
                            path,
                            targetDialogId,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            notify,
                            0,
                            0,
                            0,
                            null,
                            null,
                            false,
                        )
                        SendMessagesHelper.getInstance(currentAccount).sendMessage(params)
                    } catch (e: Throwable) {
                        FileLog.e("IBagramHistoryAutoForwarder: round video send failed", e)
                    }
                }
            }

            MediaKind.VIDEO, MediaKind.GIF -> {
                val isGif = staged.kind == MediaKind.GIF
                val videoDoc = buildVideoDocument(staged, isRound = false, isGif = isGif)
                val path = staged.stagedFile.absolutePath
                AndroidUtilities.runOnUIThread {
                    try {
                        val params = SendMessagesHelper.SendMessageParams.of(
                            videoDoc,
                            null,
                            path,
                            targetDialogId,
                            null,
                            null,
                            captionText,
                            captionEntities,
                            null,
                            null,
                            notify,
                            0,
                            0,
                            0,
                            null,
                            null,
                            false,
                        )
                        SendMessagesHelper.getInstance(currentAccount).sendMessage(params)
                    } catch (e: Throwable) {
                        FileLog.e("IBagramHistoryAutoForwarder: video/gif send failed", e)
                        sendTextDirect(targetDialogId, payload.text, payload.entities, notify)
                    }
                }
                if (!fitsCaption) {
                    sendTextOnUi(targetDialogId, payload.text, payload.entities, notify)
                }
            }

            MediaKind.DOCUMENT -> {
                val path = staged.stagedFile.absolutePath
                val mime = staged.mimeType.ifEmpty { "application/octet-stream" }
                AndroidUtilities.runOnUIThread {
                    try {
                        val paths = arrayListOf(path)
                        val origPaths = arrayListOf(path)
                        SendMessagesHelper.prepareSendingDocuments(
                            AccountInstance.getInstance(currentAccount),
                            paths,
                            origPaths,
                            null,
                            captionText,
                            captionEntities,
                            mime,
                            targetDialogId,
                            null,
                            null,
                            null,
                            null,
                            null,
                            notify,
                            0,
                            0,
                            null,
                            null,
                            0L,
                            false,
                            0L,
                            0L,
                            null,
                        )
                    } catch (e: Throwable) {
                        FileLog.e("IBagramHistoryAutoForwarder: document send failed", e)
                        sendTextDirect(targetDialogId, payload.text, payload.entities, notify)
                    }
                }
                if (!fitsCaption) {
                    sendTextOnUi(targetDialogId, payload.text, payload.entities, notify)
                }
            }

            MediaKind.NONE -> {
                sendTextOnUi(targetDialogId, payload.text, payload.entities, notify)
            }
        }
    }

    private fun sendTextOnUi(
        targetDialogId: Long,
        text: String,
        entities: ArrayList<TLRPC.MessageEntity>,
        notify: Boolean,
    ) {
        AndroidUtilities.runOnUIThread {
            sendTextDirect(targetDialogId, text, entities, notify)
        }
    }

    private fun sendTextDirect(
        targetDialogId: Long,
        text: String,
        entities: ArrayList<TLRPC.MessageEntity>,
        notify: Boolean,
    ) {
        if (text.isEmpty()) return
        try {
            val clippedText: String
            val clippedEntities: ArrayList<TLRPC.MessageEntity>
            if (text.length > MAX_MESSAGE_TEXT_LEN) {
                clippedText = text.substring(0, MAX_MESSAGE_TEXT_LEN - 1) + "…"
                clippedEntities = clampEntities(entities, clippedText.length)
            } else {
                clippedText = text
                clippedEntities = entities
            }
            val params = SendMessagesHelper.SendMessageParams.of(
                clippedText,
                targetDialogId,
                null,
                null,
                null,
                false,
                clippedEntities.takeIf { it.isNotEmpty() },
                null,
                null,
                notify,
                0,
                0,
                null,
                false,
            )
            SendMessagesHelper.getInstance(currentAccount).sendMessage(params)
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryAutoForwarder: text send failed", e)
        }
    }

    /* ==================== Local TL_document builders ==================== */

    private fun buildVoiceDocument(staged: StagedMedia): TLRPC.TL_document {
        val doc = newLocalUploadDocument(
            file = staged.stagedFile,
            mime = staged.mimeType.ifEmpty { "audio/ogg" },
        )
        val audioAttr = TLRPC.TL_documentAttributeAudio().apply {
            voice = true
            val origAudio = staged.sourceDocument?.attributes
                ?.filterIsInstance<TLRPC.TL_documentAttributeAudio>()
                ?.firstOrNull()
            duration = origAudio?.duration ?: 1.0
            if (duration <= 0.0) duration = 1.0
            val origWave = origAudio?.waveform
            val wave = if (origWave != null && origWave.isNotEmpty()) {
                origWave.copyOf()
            } else {
                try {
                    MediaController.getWaveform(staged.stagedFile.absolutePath)
                } catch (_: Throwable) {
                    null
                }
            }
            if (wave != null && wave.isNotEmpty()) {
                waveform = wave
                flags = flags or 4
            }
        }
        doc.attributes.add(audioAttr)
        return doc
    }

    private fun buildVideoDocument(
        staged: StagedMedia,
        isRound: Boolean,
        isGif: Boolean,
    ): TLRPC.TL_document {
        val doc = newLocalUploadDocument(
            file = staged.stagedFile,
            mime = staged.mimeType.ifEmpty { "video/mp4" },
        )
        val path = staged.stagedFile.absolutePath
        try {
            @Suppress("DEPRECATION")
            val thumbBitmap = SendMessagesHelper.createVideoThumbnail(path, MediaStore.Video.Thumbnails.MINI_KIND)
            if (thumbBitmap != null) {
                val photoSize = ImageLoader.scaleAndSaveImage(thumbBitmap, 320f, 320f, 80, false)
                if (photoSize != null) {
                    doc.thumbs.add(photoSize)
                    doc.flags = doc.flags or 1
                }
                thumbBitmap.recycle()
            }
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryAutoForwarder: video thumb generation failed", e)
        }

        val origVideo = staged.sourceDocument?.attributes
            ?.filterIsInstance<TLRPC.TL_documentAttributeVideo>()
            ?.firstOrNull()
        val videoAttr = TLRPC.TL_documentAttributeVideo().apply {
            round_message = isRound
            supports_streaming = !isGif
            if (origVideo != null && origVideo.w > 0 && origVideo.h > 0) {
                w = origVideo.w
                h = origVideo.h
                duration = origVideo.duration
            } else {
                try {
                    SendMessagesHelper.fillVideoAttribute(path, this, null)
                } catch (_: Throwable) {
                }
            }
            if (isRound && (w <= 0 || h <= 0)) {
                w = 384
                h = 384
            }
        }
        doc.attributes.add(videoAttr)
        if (isGif) {
            doc.attributes.add(TLRPC.TL_documentAttributeAnimated())
        }
        val fileNameAttr = TLRPC.TL_documentAttributeFilename().apply {
            file_name = staged.stagedFile.name.ifEmpty { if (isRound) "round.mp4" else "video.mp4" }
        }
        doc.attributes.add(fileNameAttr)
        return doc
    }

    private fun newLocalUploadDocument(file: File, mime: String): TLRPC.TL_document {
        val localId = SharedConfig.getLastLocalId().toLong()
        SharedConfig.saveConfig()
        return TLRPC.TL_document().apply {
            file_reference = ByteArray(0)
            dc_id = Integer.MIN_VALUE
            id = localId
            access_hash = 0L
            user_id = UserConfig.getInstance(currentAccount).getClientUserId()
            mime_type = mime
            date = ConnectionsManager.getInstance(currentAccount).currentTime
            size = file.length()
        }
    }

    /* ==================== Media staging (including .enc decryption) ==================== */

    private fun resolveBestMediaSource(
        preservedPath: String,
        message: TLRPC.Message,
    ): IBagramHistoryController.ResolvedMediaSource? {
        if (preservedPath.isNotEmpty()) {
            val f = File(preservedPath)
            if (f.exists() && f.isFile && f.length() > 0L && !f.name.endsWith(".enc", ignoreCase = true)) {
                return IBagramHistoryController.ResolvedMediaSource(f, null)
            }
        }
        return IBagramHistoryController.getInstance(currentAccount).resolveMediaSource(message)
    }

    private fun stageMediaForUpload(
        message: TLRPC.Message,
        source: IBagramHistoryController.ResolvedMediaSource,
        prefix: String,
    ): StagedMedia? {
        val sourceFile = source.file
        val len = sourceFile.length()
        if (len <= 0L || len > MAX_UPLOAD_FILE_BYTES) return null

        val media = message.media ?: return null
        val mediaKind: MediaKind
        val mimeType: String
        val sourceDoc: TLRPC.Document?
        val preferredName: String

        when {
            media is TLRPC.TL_messageMediaPhoto && media.photo != null && media.photo !is TLRPC.TL_photoEmpty -> {
                val cleanName = sourceFile.name.removeSuffix(".enc").lowercase(Locale.US)
                if (media.live_photo && (cleanName.endsWith(".mp4") || cleanName.endsWith(".mov"))) {
                    mediaKind = MediaKind.VIDEO
                    mimeType = "video/mp4"
                    sourceDoc = MessageObject.getDocument(message)
                    preferredName = "${prefix}.mp4"
                } else {
                    mediaKind = MediaKind.PHOTO
                    mimeType = "image/jpeg"
                    sourceDoc = null
                    preferredName = "${prefix}.jpg"
                }
            }

            media is TLRPC.TL_messageMediaDocument && media.document != null && media.document !is TLRPC.TL_documentEmpty -> {
                val doc = media.document
                sourceDoc = doc
                mimeType = doc.mime_type.orEmpty()
                when {
                    MessageObject.isAnimatedStickerDocument(doc, true) -> return null
                    MessageObject.isStickerDocument(doc) -> {
                        val cleanName = sourceFile.name.removeSuffix(".enc")
                        if (cleanName.endsWith(".webp", ignoreCase = true) || mimeType.contains("webp")) {
                            mediaKind = MediaKind.PHOTO
                            preferredName = "${prefix}.webp"
                        } else {
                            return null
                        }
                    }
                    MessageObject.isRoundVideoDocument(doc) -> {
                        mediaKind = MediaKind.ROUND_VIDEO
                        preferredName = "${prefix}_round.mp4"
                    }
                    MessageObject.isVoiceDocument(doc) -> {
                        mediaKind = MediaKind.VOICE
                        preferredName = "${prefix}_voice.ogg"
                    }
                    MessageObject.isGifDocument(doc) -> {
                        mediaKind = MediaKind.GIF
                        preferredName = "${prefix}_gif.mp4"
                    }
                    MessageObject.isVideoDocument(doc) -> {
                        mediaKind = MediaKind.VIDEO
                        preferredName = "${prefix}.mp4"
                    }
                    else -> {
                        mediaKind = MediaKind.DOCUMENT
                        val docName = sanitizeFileName(FileLoader.getDocumentFileName(doc))
                        preferredName = if (docName.isNotEmpty()) {
                            docName
                        } else {
                            val cleanName = sourceFile.name.removeSuffix(".enc")
                            val ext = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
                                .takeIf { it.isNotEmpty() && it.length <= 8 }
                            if (ext != null) "$prefix.$ext" else prefix
                        }
                    }
                }
            }

            else -> return null
        }

        return try {
            val tmpDir = getTempStageDir()
            val uniqueSubDir = File(tmpDir, "${System.currentTimeMillis()}_${prefix.hashCode().ushr(1)}").apply { mkdirs() }
            val dest = File(uniqueSubDir, preferredName)
            val ok = IBagramHistoryController.getInstance(currentAccount).copyOrDecryptMediaSource(source, dest)
            if (!ok) {
                dest.delete()
                return null
            }
            StagedMedia(
                kind = mediaKind,
                stagedFile = dest,
                mimeType = mimeType,
                sourceDocument = sourceDoc,
            )
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryAutoForwarder: staging media failed", e)
            null
        }
    }

    private fun getTempStageDir(): File {
        val cache = FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE)
        return File(cache, "ibagram_autofwd_tmp").apply { mkdirs() }
    }

    private fun maybeCleanupTempDirLocked() {
        val now = System.currentTimeMillis()
        if (now - lastTempCleanupMs < TEMP_CLEANUP_INTERVAL_MS) return
        lastTempCleanupMs = now
        try {
            val dir = getTempStageDir()
            val cutoff = now - TEMP_MAX_AGE_MS
            dir.listFiles()?.forEach { child ->
                if (child.lastModified() < cutoff) {
                    child.deleteRecursively()
                }
            }
        } catch (_: Throwable) {
        }
    }

    /* ==================== Screenshot-style message formatting ==================== */

    /**
     * Deleted / View-Once format:
     *
     * 🗑 Это сообщение было удалено
     *
     * Instinct (835663769)
     * ┃ (photo) ❞
     */
    private fun buildDeletedOrViewOncePayload(
        kind: EventKind,
        dialogId: Long,
        message: TLRPC.Message,
        hasAttachedMedia: Boolean,
    ): FormattedPayload {
        val title = when (kind) {
            EventKind.VIEW_ONCE -> LocaleController.getString(R.string.IBagramAutoForwardViewOnceHeader)
            else -> LocaleController.getString(R.string.IBagramAutoForwardDeletedHeader)
        }
        val author = resolveAuthorInfo(dialogId, message)

        // Compact header fallback (used as caption if full body exceeds Telegram's caption limit)
        val headerSb = StringBuilder()
        val headerEntities = ArrayList<TLRPC.MessageEntity>()
        headerSb.append(title)
        headerEntities.add(TLRPC.TL_messageEntityBold().apply { offset = 0; length = title.length })
        headerSb.append("\n\n")
        appendAuthorLine(headerSb, headerEntities, author)
        headerEntities.sortBy { it.offset }

        val sb = StringBuilder()
        val entities = ArrayList<TLRPC.MessageEntity>()
        sb.append(title)
        entities.add(TLRPC.TL_messageEntityBold().apply { offset = 0; length = title.length })
        sb.append("\n\n")
        appendAuthorLine(sb, entities, author)
        sb.append('\n')

        val rawText = message.message.orEmpty()
        val trimmedText = rawText.trim()
        val mediaParen = formatMediaParenTag(message)

        val quoteStart = sb.length
        if (trimmedText.isNotEmpty()) {
            val trimOffset = rawText.indexOf(trimmedText).coerceAtLeast(0)
            sb.append(trimmedText)
            appendShiftedEntities(
                dest = entities,
                source = message.entities,
                shift = quoteStart - trimOffset,
                minOffset = quoteStart,
                maxEnd = sb.length,
                insideBlockquote = true,
            )
            if (!hasAttachedMedia && mediaParen.isNotEmpty()) {
                sb.append('\n').append(mediaParen)
            }
        } else if (mediaParen.isNotEmpty()) {
            sb.append(mediaParen)
        } else {
            sb.append("—")
        }
        val quoteLen = sb.length - quoteStart
        if (quoteLen > 0) {
            entities.add(
                TLRPC.TL_messageEntityBlockquote().apply {
                    offset = quoteStart
                    length = quoteLen
                    collapsed = false
                }
            )
        }

        entities.sortBy { it.offset }
        return FormattedPayload(
            text = sb.toString(),
            entities = entities,
            headerOnlyText = headerSb.toString(),
            headerOnlyEntities = headerEntities,
        )
    }

    /**
     * Full Edit Timeline format:
     *
     * ✏️ Кирио (744066076) отредактировал сообщение (правка №2):
     *
     * [1] Оригинал:
     * ┃ с трёх раз ❞
     *
     * ↓↓↓
     * [2] Редакция от 22:48:39:
     * ┃ с трёх раст ❞
     *
     * ↓↓↓
     * [3] Итоговый текст:
     * ┃ с трёх рас(т) ❞
     */
    private fun buildEditTimelinePayload(
        dialogId: Long,
        oldMessage: TLRPC.Message,
        newMessage: TLRPC.Message,
        allRevisionsChronological: List<IBagramHistoryController.EditRevision>,
    ): FormattedPayload {
        val author = resolveAuthorInfo(dialogId, newMessage)
        val editCount = allRevisionsChronological.size.coerceAtLeast(1)

        val sb = StringBuilder()
        val entities = ArrayList<TLRPC.MessageEntity>()

        // Header line: "✏️ Name (ID) edited a message (edit #N):"
        sb.append("✏️ ")
        appendAuthorLine(sb, entities, author)
        sb.append(' ')
        sb.append(LocaleController.formatString(R.string.IBagramAutoForwardEditedAction, editCount))

        val headerOnlyText = sb.toString()
        val headerOnlyEntities = ArrayList<TLRPC.MessageEntity>(entities.size)
        for (e in entities) {
            cloneEntity(e)?.let { headerOnlyEntities.add(it) }
        }

        // Build chronological version entries (cap to latest 8 revisions if extraordinarily long)
        val revs = if (allRevisionsChronological.isNotEmpty()) {
            if (allRevisionsChronological.size > 8) {
                listOf(allRevisionsChronological.first()) + allRevisionsChronological.takeLast(7)
            } else {
                allRevisionsChronological
            }
        } else {
            listOf(
                IBagramHistoryController.EditRevision(
                    id = 0L,
                    dialogId = dialogId,
                    messageId = oldMessage.id,
                    editDateSec = if (oldMessage.edit_date > 0) oldMessage.edit_date else oldMessage.date,
                    savedAtSec = System.currentTimeMillis() / 1000L,
                    senderId = MessageObject.getFromChatId(oldMessage),
                    text = oldMessage.message.orEmpty(),
                    mediaTag = IBagramHistoryController.extractMediaTag(oldMessage),
                    mediaPath = "",
                    entities = oldMessage.entities ?: ArrayList(),
                    message = oldMessage,
                    changeFlags = 0,
                )
            )
        }

        var stepNum = 1
        for (idx in revs.indices) {
            val rev = revs[idx]
            if (idx == 0) {
                sb.append("\n\n")
            } else {
                sb.append("\n\n↓↓↓\n")
            }
            val stepLabel = if (idx == 0) {
                LocaleController.formatString(R.string.IBagramAutoForwardStepOriginal, stepNum)
            } else {
                val ts = if (rev.editDateSec > 0) rev.editDateSec.toLong() else rev.savedAtSec
                LocaleController.formatString(
                    R.string.IBagramAutoForwardStepRevision,
                    stepNum,
                    formatFullTime(ts),
                )
            }
            val labelStart = sb.length
            sb.append(stepLabel)
            entities.add(TLRPC.TL_messageEntityBold().apply { offset = labelStart; length = stepLabel.length })
            sb.append('\n')

            val fallbackParen = rev.message?.let { formatMediaParenTag(it) }
                ?.takeIf { it.isNotEmpty() }
                ?: rev.mediaTag.takeIf { it.isNotEmpty() }?.let { "(${it.lowercase(Locale.getDefault())})" }
                ?: "—"
            appendQuotedContent(
                sb = sb,
                entities = entities,
                rawText = rev.text,
                sourceEntities = rev.entities,
                emptyFallback = fallbackParen,
            )
            stepNum++
        }

        // Final (current) version
        sb.append("\n\n↓↓↓\n")
        val finalLabel = LocaleController.formatString(R.string.IBagramAutoForwardStepFinal, stepNum)
        val finalLabelStart = sb.length
        sb.append(finalLabel)
        entities.add(TLRPC.TL_messageEntityBold().apply { offset = finalLabelStart; length = finalLabel.length })
        sb.append('\n')

        val newFallbackParen = formatMediaParenTag(newMessage).ifEmpty { "—" }
        appendQuotedContent(
            sb = sb,
            entities = entities,
            rawText = newMessage.message.orEmpty(),
            sourceEntities = newMessage.entities,
            emptyFallback = newFallbackParen,
        )

        entities.sortBy { it.offset }
        headerOnlyEntities.sortBy { it.offset }
        return FormattedPayload(
            text = sb.toString(),
            entities = entities,
            headerOnlyText = headerOnlyText,
            headerOnlyEntities = headerOnlyEntities,
        )
    }

    private fun appendAuthorLine(
        sb: StringBuilder,
        entities: ArrayList<TLRPC.MessageEntity>,
        author: AuthorInfo,
    ) {
        val nameStart = sb.length
        sb.append(author.name)
        if (author.isUser && author.id > 0L) {
            entities.add(
                TLRPC.TL_messageEntityTextUrl().apply {
                    offset = nameStart
                    length = author.name.length
                    url = "tg://user?id=${author.id}"
                }
            )
        }
        if (author.id != 0L) {
            sb.append(" (")
            val idStr = author.id.toString()
            val idStart = sb.length
            sb.append(idStr)
            entities.add(
                TLRPC.TL_messageEntityCode().apply {
                    offset = idStart
                    length = idStr.length
                }
            )
            sb.append(')')
        }
        if (author.chatSuffix.isNotEmpty()) {
            sb.append(author.chatSuffix)
        }
    }

    private fun appendQuotedContent(
        sb: StringBuilder,
        entities: ArrayList<TLRPC.MessageEntity>,
        rawText: String,
        sourceEntities: ArrayList<TLRPC.MessageEntity>?,
        emptyFallback: String,
    ) {
        val trimmed = rawText.trim()
        val quoteStart = sb.length
        if (trimmed.isNotEmpty()) {
            val trimOffset = rawText.indexOf(trimmed).coerceAtLeast(0)
            sb.append(trimmed)
            appendShiftedEntities(
                dest = entities,
                source = sourceEntities,
                shift = quoteStart - trimOffset,
                minOffset = quoteStart,
                maxEnd = sb.length,
                insideBlockquote = true,
            )
        } else {
            sb.append(emptyFallback)
        }
        val quoteLen = sb.length - quoteStart
        if (quoteLen > 0) {
            entities.add(
                TLRPC.TL_messageEntityBlockquote().apply {
                    offset = quoteStart
                    length = quoteLen
                    collapsed = false
                }
            )
        }
    }

    private fun resolveAuthorInfo(dialogId: Long, message: TLRPC.Message): AuthorInfo {
        val mc = MessagesController.getInstance(currentAccount)
        val ms = MessagesStorage.getInstance(currentAccount)
        val selfId = UserConfig.getInstance(currentAccount).getClientUserId()

        val rawSenderId = if (message.out) {
            selfId
        } else {
            val from = MessageObject.getFromChatId(message)
            when {
                from != 0L -> from
                DialogObject.isEncryptedDialog(dialogId) -> {
                    val encId = DialogObject.getEncryptedChatId(dialogId)
                    val enc = mc.getEncryptedChat(encId) ?: ms.getEncryptedChat(encId.toLong())
                    enc?.user_id ?: 0L
                }
                else -> dialogId
            }
        }

        val name: String
        val displayId: Long
        val isUser: Boolean
        when {
            rawSenderId > 0L -> {
                val u = mc.getUser(rawSenderId) ?: ms.getUserSync(rawSenderId)
                val formatted = u?.let { ContactsController.formatName(it.first_name, it.last_name).trim() }.orEmpty()
                name = when {
                    formatted.isNotEmpty() -> formatted
                    message.out -> LocaleController.getString(R.string.IBagramAutoForwardYou)
                    else -> "ID $rawSenderId"
                }
                displayId = rawSenderId
                isUser = true
            }
            rawSenderId < 0L -> {
                val c = mc.getChat(-rawSenderId) ?: ms.getChatSync(-rawSenderId)
                name = c?.title?.trim()?.ifEmpty { "Chat ${-rawSenderId}" } ?: "Chat ${-rawSenderId}"
                displayId = -rawSenderId
                isUser = false
            }
            else -> {
                name = if (message.out) LocaleController.getString(R.string.IBagramAutoForwardYou) else "Unknown"
                displayId = 0L
                isUser = false
            }
        }

        val chatSuffix = when {
            DialogObject.isEncryptedDialog(dialogId) -> {
                " (${LocaleController.getString(R.string.IBagramAutoForwardSecretTag)})"
            }
            DialogObject.isChatDialog(dialogId) -> {
                val chatTitle = (mc.getChat(-dialogId) ?: ms.getChatSync(-dialogId))?.title?.trim().orEmpty()
                if (chatTitle.isNotEmpty() && !chatTitle.equals(name, ignoreCase = true)) {
                    " · $chatTitle"
                } else {
                    ""
                }
            }
            message.out && DialogObject.isUserDialog(dialogId) && dialogId != selfId -> {
                val peerName = (mc.getUser(dialogId) ?: ms.getUserSync(dialogId))
                    ?.let { ContactsController.formatName(it.first_name, it.last_name).trim() }
                    .orEmpty()
                if (peerName.isNotEmpty()) " → $peerName" else ""
            }
            else -> ""
        }

        return AuthorInfo(
            name = name,
            id = displayId,
            isUser = isUser,
            chatSuffix = chatSuffix,
        )
    }

    private fun formatFullTime(epochSec: Long): String {
        val sec = if (epochSec > 0L) epochSec else System.currentTimeMillis() / 1000L
        return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(sec * 1000L))
    }

    private fun formatMediaParenTag(message: TLRPC.Message): String {
        val base = IBagramHistoryController.extractMediaTag(message)
        if (base.isEmpty()) return ""
        val doc = MessageObject.getDocument(message)
        if (doc != null && (MessageObject.isStickerDocument(doc) || MessageObject.isAnimatedStickerDocument(doc, true))) {
            val emoji = doc.attributes
                .filterIsInstance<TLRPC.TL_documentAttributeSticker>()
                .firstOrNull()
                ?.alt
                ?.trim()
                .orEmpty()
            if (emoji.isNotEmpty()) {
                return "(${base.lowercase(Locale.getDefault())} $emoji)"
            }
        }
        return "(${base.lowercase(Locale.getDefault())})"
    }

    private fun appendShiftedEntities(
        dest: ArrayList<TLRPC.MessageEntity>,
        source: ArrayList<TLRPC.MessageEntity>?,
        shift: Int,
        minOffset: Int,
        maxEnd: Int,
        insideBlockquote: Boolean,
    ) {
        if (source.isNullOrEmpty() || maxEnd <= minOffset) return
        for (entity in source) {
            if (insideBlockquote && (entity is TLRPC.TL_messageEntityBlockquote || entity is TLRPC.TL_messageEntityPre)) {
                continue
            }
            val cloned = cloneEntity(entity) ?: continue
            val origStart = cloned.offset + shift
            val origEnd = origStart + cloned.length
            val clampedStart = origStart.coerceIn(minOffset, maxEnd)
            val clampedEnd = origEnd.coerceIn(clampedStart, maxEnd)
            val clampedLen = clampedEnd - clampedStart
            if (clampedLen > 0) {
                cloned.offset = clampedStart
                cloned.length = clampedLen
                dest.add(cloned)
            }
        }
    }

    private fun cloneEntity(entity: TLRPC.MessageEntity): TLRPC.MessageEntity? {
        return try {
            val sd = SerializedData(entity.getObjectSize())
            entity.serializeToStream(sd)
            val bytes = sd.toByteArray()
            sd.cleanup()
            val reader = SerializedData(bytes)
            val ctor = reader.readInt32(false)
            val copy = TLRPC.MessageEntity.TLdeserialize(reader, ctor, false)
            reader.cleanup()
            copy
        } catch (_: Throwable) {
            null
        }
    }

    private fun clampEntities(
        entities: ArrayList<TLRPC.MessageEntity>,
        maxLen: Int,
    ): ArrayList<TLRPC.MessageEntity> {
        val out = ArrayList<TLRPC.MessageEntity>(entities.size)
        for (e in entities) {
            if (e.offset >= maxLen) continue
            val end = (e.offset + e.length).coerceAtMost(maxLen)
            val len = end - e.offset
            if (len > 0) {
                val copy = cloneEntity(e) ?: continue
                copy.length = len
                out.add(copy)
            }
        }
        return out
    }

    private fun sanitizeFileName(raw: String?): String {
        if (TextUtils.isEmpty(raw)) return ""
        val clean = raw!!.trim().replace(Regex("[/\\\\:*?\"<>|\\r\\n]+"), "_")
        return clean.take(96)
    }

    companion object {
        private const val MAX_DEDUP_ENTRIES = 512
        private const val MAX_PENDING_TASKS = 40
        private const val MIN_SEND_INTERVAL_MS = 950L
        private const val MAX_UPLOAD_FILE_BYTES = 45L * 1024L * 1024L
        private const val MAX_CAPTION_EDIT_MEDIA_BYTES = 20L * 1024L * 1024L
        private const val MAX_MESSAGE_TEXT_LEN = 4000
        private const val TEMP_CLEANUP_INTERVAL_MS = 30L * 60L * 1000L
        private const val TEMP_MAX_AGE_MS = 2L * 3600L * 1000L

        private val instances = arrayOfNulls<IBagramHistoryAutoForwarder>(UserConfig.MAX_ACCOUNT_COUNT)

        @JvmStatic
        @Synchronized
        fun getInstance(currentAccount: Int): IBagramHistoryAutoForwarder {
            val safe = currentAccount
                .takeIf { it in 0 until UserConfig.MAX_ACCOUNT_COUNT }
                ?: UserConfig.selectedAccount.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
            return instances[safe] ?: IBagramHistoryAutoForwarder(safe).also { instances[safe] = it }
        }

        @JvmStatic
        fun canWriteToTarget(account: Int, dialogId: Long): Boolean {
            if (dialogId == 0L || DialogObject.isEncryptedDialog(dialogId)) return false
            val selfId = UserConfig.getInstance(account).getClientUserId()
            if (selfId != 0L && dialogId == selfId) return true
            val mc = MessagesController.getInstance(account)
            val ms = MessagesStorage.getInstance(account)
            if (DialogObject.isUserDialog(dialogId)) {
                val u = mc.getUser(dialogId) ?: ms.getUserSync(dialogId)
                return u != null && !u.deleted
            }
            if (DialogObject.isChatDialog(dialogId)) {
                val chat = mc.getChat(-dialogId) ?: ms.getChatSync(-dialogId) ?: return false
                if (ChatObject.isNotInChat(chat)) return false
                return if (ChatObject.isChannelAndNotMegaGroup(chat)) {
                    ChatObject.canPost(chat)
                } else {
                    ChatObject.canSendMessages(chat)
                }
            }
            return false
        }

        @JvmStatic
        fun resolveTargetTitle(account: Int, dialogId: Long): String {
            if (dialogId == 0L) return LocaleController.getString(R.string.IBagramHistoryMarkOff)
            val selfId = UserConfig.getInstance(account).getClientUserId()
            if (selfId != 0L && dialogId == selfId) {
                return LocaleController.getString(R.string.SavedMessages)
            }
            val mc = MessagesController.getInstance(account)
            if (DialogObject.isUserDialog(dialogId)) {
                val u = mc.getUser(dialogId)
                if (u != null) {
                    val name = ContactsController.formatName(u.first_name, u.last_name).trim()
                    if (name.isNotEmpty()) return name
                }
            } else if (DialogObject.isChatDialog(dialogId)) {
                val c = mc.getChat(-dialogId)
                if (c != null && !TextUtils.isEmpty(c.title)) {
                    return c.title.trim()
                }
            }
            return "ID $dialogId"
        }

        @JvmStatic
        fun resolveTargetSubtitle(account: Int, dialogId: Long): String {
            val selfId = UserConfig.getInstance(account).getClientUserId()
            if (selfId != 0L && dialogId == selfId) {
                return LocaleController.getString(R.string.IBagramAutoForwardSavedSubtitle)
            }
            val mc = MessagesController.getInstance(account)
            if (DialogObject.isChatDialog(dialogId)) {
                val c = mc.getChat(-dialogId)
                if (c != null) {
                    return if (ChatObject.isChannelAndNotMegaGroup(c)) {
                        LocaleController.getString(R.string.IBagramAutoForwardChannelSubtitle)
                    } else {
                        LocaleController.getString(R.string.IBagramAutoForwardGroupSubtitle)
                    }
                }
            } else if (DialogObject.isUserDialog(dialogId)) {
                val u = mc.getUser(dialogId)
                if (!TextUtils.isEmpty(u?.username)) {
                    return "@${u!!.username}"
                }
                return LocaleController.getString(R.string.IBagramHistoryScopePrivate)
            }
            return ""
        }
    }
}
