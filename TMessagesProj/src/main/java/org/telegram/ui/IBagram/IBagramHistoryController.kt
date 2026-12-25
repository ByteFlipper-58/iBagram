package org.telegram.ui.IBagram

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.text.TextUtils
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.ContactsController
import org.telegram.messenger.DialogObject
import org.telegram.messenger.DispatchQueue
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.messenger.Utilities
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLRPC
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-account controller managing local SQLite persistence (v3), preserved media cache,
 * and fast in-memory indexes for:
 * - Remotely deleted messages (Anti-Delete)
 * - View-once & self-destructing TTL media (photos, videos, voice notes, round videos)
 * - Full revision chains of edited messages (text, formatting entities, hidden links & media files)
 *
 * Uses a dedicated WAL-mode Android SQLite database (`ibagram_msg_history_<account>.db`)
 * completely decoupled from Telegram's `cache4.db` schema for merge safety and crash resilience.
 */
class IBagramHistoryController private constructor(private val currentAccount: Int) {

    data class DeletedRecord(
        val dialogId: Long,
        val messageId: Int,
        val deletedAtSec: Long,
        val msgDateSec: Int,
        val senderId: Long,
        val previewText: String,
        val mediaTag: String,
        val mediaPath: String,
        val isViewOnce: Boolean,
        val message: TLRPC.Message?,
    )

    data class EditRevision(
        val id: Long,
        val dialogId: Long,
        val messageId: Int,
        val editDateSec: Int,
        val savedAtSec: Long,
        val senderId: Long,
        val text: String,
        val mediaTag: String,
        val mediaPath: String,
        val entities: ArrayList<TLRPC.MessageEntity>,
        val message: TLRPC.Message?,
        val changeFlags: Int,
    )

    data class EditedMessageSummary(
        val dialogId: Long,
        val messageId: Int,
        val senderId: Long,
        val revisionsCount: Int,
        val lastSavedAtSec: Long,
        val latestPreview: String,
        val mediaTag: String,
        val mediaPath: String,
        val isDeleted: Boolean,
    )

    data class FullTimelineData(
        val dialogId: Long,
        val messageId: Int,
        val senderId: Long,
        val currentMessage: TLRPC.Message?,
        val deletedRecord: DeletedRecord?,
        val revisions: List<EditRevision>,
    )

    data class HistoryStats(
        val deletedCount: Int,
        val viewOnceCount: Int,
        val editRevisionsCount: Int,
        val editedMessagesCount: Int,
        val dbSizeBytes: Long,
        val mediaFilesCount: Int,
        val mediaSizeBytes: Long,
    )

    data class DialogHistorySummary(
        val dialogId: Long,
        val title: String,
        val isSecret: Boolean,
        val isSavedMessages: Boolean,
        val deletedCount: Int,
        val viewOnceCount: Int,
        val editedCount: Int,
        val uniqueTotalCount: Int,
        val lastEventAtSec: Long,
        val lastEventType: Int,
        val lastSenderId: Long,
        val lastPreviewText: String,
        val lastMediaTag: String,
    )

    data class ChatHistoryMessageItem(
        val dialogId: Long,
        val messageId: Int,
        val msgDateSec: Int,
        val eventAtSec: Long,
        val senderId: Long,
        val isDeleted: Boolean,
        val isViewOnce: Boolean,
        val editRevisionsCount: Int,
        val mediaPath: String,
        val previewText: String,
        val mediaTag: String,
        val message: TLRPC.Message,
    )

    data class DialogChatTimeline(
        val dialogId: Long,
        val items: List<ChatHistoryMessageItem>,
        val totalDeleted: Int,
        val totalViewOnce: Int,
        val totalEdited: Int,
        val totalUnique: Int,
    )

    data class LinkEntry(
        val anchor: String,
        val url: String,
    )

    data class EntityDiffSummary(
        val addedLinks: List<LinkEntry>,
        val removedLinks: List<LinkEntry>,
        val changedLinks: List<Pair<LinkEntry, LinkEntry>>,
        val addedStyleNames: List<String>,
        val removedStyleNames: List<String>,
    ) {
        val hasChanges: Boolean
            get() = addedLinks.isNotEmpty() ||
                removedLinks.isNotEmpty() ||
                changedLinks.isNotEmpty() ||
                addedStyleNames.isNotEmpty() ||
                removedStyleNames.isNotEmpty()
    }

    private val dbName = "ibagram_msg_history_$currentAccount.db"
    private val dbHelper = HistoryDbHelper(ApplicationLoader.applicationContext, dbName)
    private val ioQueue = DispatchQueue("ibagramHistoryQueue_$currentAccount")

    // O(1) lock-free UI-safe indexes: dialogId -> (msgId -> timestamp / count)
    private val deletedIndex = ConcurrentHashMap<Long, ConcurrentHashMap<Int, Long>>()
    private val viewOnceIndex = ConcurrentHashMap<Long, ConcurrentHashMap<Int, Long>>()
    private val editCountIndex = ConcurrentHashMap<Long, ConcurrentHashMap<Int, Int>>()
    private val mediaFileLock = Any()

    @Volatile
    private var indexesLoaded = false

    @Volatile
    private var lastPruneMs = 0L

    init {
        ioQueue.postRunnable {
            ensureIndexesLoadedLocked()
            pruneExpiredInternal()
        }
    }

    private fun getMediaDir(): File {
        val dir = File(ApplicationLoader.applicationContext.filesDir, "ibagram_history_media/acc_$currentAccount")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    private fun ensureIndexesLoadedLocked() {
        if (indexesLoaded) return
        synchronized(this) {
            if (indexesLoaded) return
            try {
                val db = dbHelper.readableDatabase
                db.rawQuery("SELECT dialog_id, msg_id, deleted_at, is_view_once FROM deleted_messages", null).use { c ->
                    while (c.moveToNext()) {
                        val did = c.getLong(0)
                        val mid = c.getInt(1)
                        val ts = c.getLong(2)
                        val isVo = c.getInt(3) != 0
                        if (isVo) {
                            viewOnceIndex.computeIfAbsent(did) { ConcurrentHashMap() }[mid] = ts
                        } else {
                            deletedIndex.computeIfAbsent(did) { ConcurrentHashMap() }[mid] = ts
                        }
                    }
                }
                db.rawQuery(
                    "SELECT dialog_id, msg_id, COUNT(*) FROM edit_history GROUP BY dialog_id, msg_id",
                    null,
                ).use { c ->
                    while (c.moveToNext()) {
                        val did = c.getLong(0)
                        val mid = c.getInt(1)
                        val cnt = c.getInt(2)
                        if (cnt > 0) {
                            editCountIndex.computeIfAbsent(did) { ConcurrentHashMap() }[mid] = cnt
                        }
                    }
                }
                indexesLoaded = true
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed loading indexes", e)
            }
        }
    }

    /* ==================== Fast UI-thread queries ==================== */

    fun isMessageDeleted(dialogId: Long, messageId: Int): Boolean {
        if (!isValidMessageId(dialogId, messageId)) return false
        return deletedIndex[dialogId]?.containsKey(messageId) == true
    }

    fun isViewOncePreserved(dialogId: Long, messageId: Int): Boolean {
        if (!isValidMessageId(dialogId, messageId)) return false
        return viewOnceIndex[dialogId]?.containsKey(messageId) == true
    }

    fun getMessageDeletedAt(dialogId: Long, messageId: Int): Long {
        if (!isValidMessageId(dialogId, messageId)) return 0L
        return deletedIndex[dialogId]?.get(messageId) ?: 0L
    }

    fun getEditHistoryCount(dialogId: Long, messageId: Int): Int {
        if (!isValidMessageId(dialogId, messageId)) return 0
        return editCountIndex[dialogId]?.get(messageId) ?: 0
    }

    fun hasEditHistory(dialogId: Long, messageId: Int): Boolean =
        getEditHistoryCount(dialogId, messageId) > 0

    fun getDialogDeletedCount(dialogId: Long): Int =
        deletedIndex[dialogId]?.size ?: 0

    fun getDialogViewOnceCount(dialogId: Long): Int =
        viewOnceIndex[dialogId]?.size ?: 0

    fun getDialogEditedCount(dialogId: Long): Int =
        editCountIndex[dialogId]?.size ?: 0

    fun hasAnyHistoryForDialog(dialogId: Long): Boolean =
        getDialogDeletedCount(dialogId) > 0 ||
            getDialogViewOnceCount(dialogId) > 0 ||
            getDialogEditedCount(dialogId) > 0

    fun getTotalHistoryCount(): Int {
        var total = 0
        for (map in deletedIndex.values) total += map.size
        for (map in viewOnceIndex.values) total += map.size
        for (map in editCountIndex.values) total += map.size
        return total
    }

    fun getDialogsWithHistoryCount(): Int {
        val dialogs = HashSet<Long>()
        for ((did, map) in deletedIndex) if (map.isNotEmpty()) dialogs.add(did)
        for ((did, map) in viewOnceIndex) if (map.isNotEmpty()) dialogs.add(did)
        for ((did, map) in editCountIndex) if (map.isNotEmpty()) dialogs.add(did)
        return dialogs.size
    }

    /* ==================== Recording deleted messages ==================== */

    fun recordDeletedMessage(
        dialogId: Long,
        message: TLRPC.Message,
        deletedAtSec: Long = System.currentTimeMillis() / 1000L,
    ) {
        if (!isValidMessageId(dialogId, message.id)) return
        if (message is TLRPC.TL_messageEmpty || message is TLRPC.TL_messageService) return
        if (IBagramHistoryPreferences.isIgnoreOwnMessagesEnabled && message.out) return

        val wasViewOnce = isViewOncePreserved(dialogId, message.id) || isSecretOrViewOnceMedia(message)
        deletedIndex.computeIfAbsent(dialogId) { ConcurrentHashMap() }[message.id] = deletedAtSec
        if (wasViewOnce) {
            viewOnceIndex.computeIfAbsent(dialogId) { ConcurrentHashMap() }[message.id] = deletedAtSec
        }

        val preview = extractMessageText(message)
        val mediaTag = extractMediaTag(message)
        val senderId = MessageObject.getFromChatId(message)
        val msgDate = message.date
        val msgId = message.id
        val initialBlob = serializeMessage(message)

        ioQueue.postRunnable {
            ensureIndexesLoadedLocked()
            try {
                var preservedPath = ""
                var finalBlob = initialBlob
                var clonedForFwd: TLRPC.Message? = null
                if ((IBagramHistoryPreferences.isPreserveDeletedMediaEnabled || wasViewOnce) && mediaTag.isNotEmpty()) {
                    val copied = preserveMediaFileLocked("del_${dialogId}_${msgId}", message)
                    if (copied.isNotEmpty()) {
                        preservedPath = copied
                        val cloned = initialBlob?.let { deserializeMessage(it) }
                        if (cloned != null) {
                            cloned.attachPath = copied
                            if (wasViewOnce) {
                                clearSecretTtl(cloned)
                            }
                            clonedForFwd = cloned
                            serializeMessage(cloned)?.let { finalBlob = it }
                        }
                    }
                }
                val db = dbHelper.writableDatabase
                // Preserve existing media_path if we already saved a view-once copy earlier
                if (preservedPath.isEmpty()) {
                    db.rawQuery(
                        "SELECT media_path FROM deleted_messages WHERE dialog_id = ? AND msg_id = ? LIMIT 1",
                        arrayOf(dialogId.toString(), msgId.toString()),
                    ).use { c ->
                        if (c.moveToFirst()) {
                            val existing = c.getString(0).orEmpty()
                            if (existing.isNotEmpty() && File(existing).exists()) {
                                preservedPath = existing
                            }
                        }
                    }
                }
                val values = ContentValues().apply {
                    put("dialog_id", dialogId)
                    put("msg_id", msgId)
                    put("deleted_at", deletedAtSec)
                    put("msg_date", msgDate)
                    put("sender_id", senderId)
                    put("preview_text", preview)
                    put("media_tag", mediaTag)
                    put("media_path", preservedPath)
                    put("is_view_once", if (wasViewOnce) 1 else 0)
                    if (finalBlob != null) put("msg_blob", finalBlob) else putNull("msg_blob")
                }
                db.insertWithOnConflict("deleted_messages", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                maybePruneExpiredLocked()

                if (IBagramHistoryPreferences.isAutoForwardEnabled(currentAccount)) {
                    val fwdMsg = clonedForFwd ?: finalBlob?.let { deserializeMessage(it) }
                    if (fwdMsg != null) {
                        fwdMsg.dialog_id = dialogId
                        if (preservedPath.isNotEmpty()) {
                            fwdMsg.attachPath = preservedPath
                        }
                        IBagramHistoryAutoForwarder.getInstance(currentAccount)
                            .onDeletedCaptured(dialogId, fwdMsg, preservedPath, deletedAtSec, wasViewOnce)
                    }
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed saving deleted message", e)
            }
        }
    }

    /* ==================== Recording & preserving View-Once / TTL media ==================== */

    /**
     * Quietly pre-decrypts a secret/view-once media file the instant `FileLoader` finishes
     * downloading its `.enc` file, BEFORE the user even taps to open it or Telegram deletes it.
     * Does not mark the message viewed or trigger auto-forward until the message is actually opened/expired.
     */
    fun cacheSecretMediaFileAsync(dialogId: Long, message: TLRPC.Message?, downloadedFile: File?) {
        if (message == null || downloadedFile == null || !isValidMessageId(dialogId, message.id)) return
        if (IBagramHistoryPreferences.isIgnoreOwnMessagesEnabled && message.out) return
        if (!isSecretOrViewOnceMedia(message)) return
        if (!IBagramHistoryPreferences.shouldKeepViewOnce(currentAccount, dialogId) &&
            !(DialogObject.isEncryptedDialog(dialogId) && IBagramHistoryPreferences.shouldKeepAutoDeleteTimer(currentAccount, dialogId))
        ) return
        val media = message.media ?: return
        if (media.photo is TLRPC.TL_photoEmpty || media.document is TLRPC.TL_documentEmpty) return
        if (media.photo == null && media.document == null) return
        val cleanLower = downloadedFile.name.removeSuffix(".enc").lowercase(Locale.US)
        if (media is TLRPC.TL_messageMediaDocument && media.document != null) {
            val doc = media.document
            val isThumbExt = cleanLower.endsWith(".jpg") || cleanLower.endsWith(".jpeg") || cleanLower.endsWith(".png") || cleanLower.endsWith(".webp")
            if (isThumbExt && (MessageObject.isVideoDocument(doc) || MessageObject.isRoundVideoDocument(doc) || MessageObject.isVoiceDocument(doc) || MessageObject.isMusicDocument(doc))) {
                return
            }
        }
        val snapshotBytes = serializeMessage(message) ?: return
        val downloadedPath = downloadedFile.absolutePath
        ioQueue.postRunnable {
            try {
                val snapshot = deserializeMessage(snapshotBytes) ?: return@postRunnable
                snapshot.dialog_id = dialogId
                val prefix = "vo_${dialogId}_${snapshot.id}"
                val copied = preserveMediaFileLocked(prefix, snapshot, File(downloadedPath))
                if (copied.isNotEmpty() && isViewOncePreserved(dialogId, snapshot.id)) {
                    // Upgrade already-preserved record if it previously had no file or lower-res fallback
                    val updated = preserveViewOnceMessageSync(
                        dialogId = dialogId,
                        message = snapshot,
                        allowTextOnlyAutoForward = false,
                        directSourceFile = File(copied),
                    )
                    if (updated != null) {
                        AndroidUtilities.runOnUIThread {
                            NotificationCenter.getInstance(currentAccount)
                                .postNotificationName(NotificationCenter.updateMessageMedia, updated)
                        }
                    }
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: cacheSecretMediaFileAsync failed", e)
            }
        }
    }

    /**
     * Synchronously preserves a view-once or self-destructing TTL photo, video, voice note,
     * or round video BEFORE Telegram empties its media or deletes its local file.
     * Safe to invoke on `storageQueue` or `ioQueue` (off the UI thread).
     *
     * @return a permanently playable clone (`ttl = 0`, `media.ttl_seconds = 0`, `attachPath` set to preserved file),
     * or `null` if the message had no valid media to preserve.
     */
    @JvmOverloads
    fun preserveViewOnceMessageSync(
        dialogId: Long,
        message: TLRPC.Message?,
        allowTextOnlyAutoForward: Boolean = true,
        directSourceFile: File? = null,
        fallbackBitmap: Bitmap? = null,
    ): TLRPC.Message? {
        if (message == null || !isValidMessageId(dialogId, message.id)) return null
        if (IBagramHistoryPreferences.isIgnoreOwnMessagesEnabled && message.out) return null
        if (!IBagramHistoryPreferences.shouldKeepViewOnce(currentAccount, dialogId) &&
            !(DialogObject.isEncryptedDialog(dialogId) && IBagramHistoryPreferences.shouldKeepAutoDeleteTimer(currentAccount, dialogId))
        ) return null
        val media = message.media ?: return null
        if (media.photo is TLRPC.TL_photoEmpty || media.document is TLRPC.TL_documentEmpty) return null
        if (media.photo == null && media.document == null) return null

        val nowSec = System.currentTimeMillis() / 1000L
        val msgId = message.id
        val mediaTag = extractMediaTag(message).ifEmpty { LocaleController.getString(R.string.AttachPhoto) }
        val preview = extractMessageText(message)
        val senderId = MessageObject.getFromChatId(message)
        val msgDate = message.date
        val prefix = "vo_${dialogId}_${msgId}"

        var copiedPath = preserveMediaFileLocked(prefix, message, directSourceFile)

        // Reuse pre-decrypted file from FileLoader hook if Telegram already deleted its .enc cache
        if (copiedPath.isEmpty()) {
            copiedPath = findPreCachedViewOnceFile(dialogId, msgId)
        }

        // Never overwrite a previously decrypted local copy stored in SQLite
        if (copiedPath.isEmpty()) {
            try {
                val db = dbHelper.readableDatabase
                db.rawQuery(
                    "SELECT media_path FROM deleted_messages WHERE dialog_id = ? AND msg_id = ? LIMIT 1",
                    arrayOf(dialogId.toString(), msgId.toString()),
                ).use { c ->
                    if (c.moveToFirst()) {
                        val existing = c.getString(0).orEmpty()
                        if (existing.isNotEmpty() && File(existing).exists() && File(existing).length() > 0L) {
                            copiedPath = existing
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        // Last-resort fallback for view-once photos already decoded inside SecretMediaViewer
        if (copiedPath.isEmpty() && fallbackBitmap != null && !fallbackBitmap.isRecycled && media is TLRPC.TL_messageMediaPhoto) {
            copiedPath = saveBitmapFallbackLocked(prefix, fallbackBitmap)
        }

        val rawBytes = serializeMessage(message) ?: return null
        val cloned = deserializeMessage(rawBytes) ?: return null
        cloned.dialog_id = dialogId
        clearSecretTtl(cloned)
        if (copiedPath.isNotEmpty()) {
            cloned.attachPath = copiedPath
            // Mirror decrypted file into Telegram's standard non-secret cache so ChatMessageCell
            // and PhotoViewer render view-once photos and videos immediately without re-downloading.
            mirrorDecryptedFileToTelegramCache(cloned, File(copiedPath))
        }
        val finalBlob = serializeMessage(cloned) ?: rawBytes

        viewOnceIndex.computeIfAbsent(dialogId) { ConcurrentHashMap() }[msgId] = nowSec

        try {
            val db = dbHelper.writableDatabase
            val values = ContentValues().apply {
                put("dialog_id", dialogId)
                put("msg_id", msgId)
                put("deleted_at", nowSec)
                put("msg_date", msgDate)
                put("sender_id", senderId)
                put("preview_text", preview)
                put("media_tag", mediaTag)
                put("media_path", copiedPath)
                put("is_view_once", 1)
                put("msg_blob", finalBlob)
            }
            db.insertWithOnConflict("deleted_messages", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: failed preserving view-once message", e)
        }

        if (IBagramHistoryPreferences.isAutoForwardEnabled(currentAccount)) {
            IBagramHistoryAutoForwarder.getInstance(currentAccount)
                .onViewOnceCaptured(dialogId, cloned, copiedPath, nowSec, allowTextOnlyAutoForward)
        }

        AndroidUtilities.runOnUIThread {
            NotificationCenter.getInstance(currentAccount)
                .postNotificationName(NotificationCenter.ibagramHistoryUpdated, dialogId, msgId)
            NotificationCenter.getInstance(currentAccount)
                .postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_MESSAGE_TEXT)
        }
        return cloned
    }

    /**
     * Async entrypoint called right when the user opens a view-once/TTL media in chat or inside
     * SecretMediaViewer. Accepts an optional [directSourceFile] (e.g. from `preparePlayer`)
     * and an optional [fallbackBitmap] (e.g. decoded photo from `SecretMediaViewer.centerImage`),
     * and retries briefly if Telegram is still finishing the `.enc` download.
     */
    @JvmOverloads
    fun recordViewOnceMessageAsync(
        dialogId: Long,
        message: TLRPC.Message?,
        directSourceFile: File? = null,
        fallbackBitmap: Bitmap? = null,
    ) {
        if (message == null || !isValidMessageId(dialogId, message.id)) return
        if (IBagramHistoryPreferences.isIgnoreOwnMessagesEnabled && message.out) return
        if (!IBagramHistoryPreferences.shouldKeepViewOnce(currentAccount, dialogId) &&
            !(DialogObject.isEncryptedDialog(dialogId) && IBagramHistoryPreferences.shouldKeepAutoDeleteTimer(currentAccount, dialogId))
        ) return
        val snapshotBytes = serializeMessage(message) ?: return
        val safeBitmapCopy: Bitmap? = if (fallbackBitmap != null && !fallbackBitmap.isRecycled) {
            try {
                fallbackBitmap.copy(fallbackBitmap.config ?: Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        runViewOncePreserveAttempt(
            dialogId = dialogId,
            snapshotBytes = snapshotBytes,
            directSourceFile = directSourceFile,
            fallbackBitmap = safeBitmapCopy,
            attempt = 0,
        )
    }

    private fun runViewOncePreserveAttempt(
        dialogId: Long,
        snapshotBytes: ByteArray,
        directSourceFile: File?,
        fallbackBitmap: Bitmap?,
        attempt: Int,
    ) {
        val delayMs = when (attempt) {
            0 -> 0L
            1 -> 900L
            2 -> 2000L
            else -> 3500L
        }
        ioQueue.postRunnable({
            ensureIndexesLoadedLocked()
            val snapshot = deserializeMessage(snapshotBytes)
            if (snapshot == null) {
                if (fallbackBitmap != null && !fallbackBitmap.isRecycled) {
                    try { fallbackBitmap.recycle() } catch (_: Throwable) {}
                }
                return@postRunnable
            }
            snapshot.dialog_id = dialogId
            val isFinalAttempt = attempt >= 3
            val preserved = preserveViewOnceMessageSync(
                dialogId = dialogId,
                message = snapshot,
                allowTextOnlyAutoForward = isFinalAttempt,
                directSourceFile = directSourceFile,
                fallbackBitmap = if (isFinalAttempt || attempt == 0) fallbackBitmap else null,
            )
            val hasFile = preserved != null &&
                !TextUtils.isEmpty(preserved.attachPath) &&
                File(preserved.attachPath).exists() &&
                File(preserved.attachPath).length() > 0L
            if (hasFile || isFinalAttempt) {
                if (fallbackBitmap != null && !fallbackBitmap.isRecycled) {
                    try { fallbackBitmap.recycle() } catch (_: Throwable) {}
                }
                if (hasFile) {
                    val savedMsg = preserved
                    AndroidUtilities.runOnUIThread {
                        NotificationCenter.getInstance(currentAccount)
                            .postNotificationName(NotificationCenter.updateMessageMedia, savedMsg)
                    }
                }
            } else {
                runViewOncePreserveAttempt(
                    dialogId = dialogId,
                    snapshotBytes = snapshotBytes,
                    directSourceFile = directSourceFile,
                    fallbackBitmap = fallbackBitmap,
                    attempt = attempt + 1,
                )
            }
        }, delayMs)
    }

    /**
     * Synchronously retrieves a locally preserved view-once message so server reloads
     * returning `TL_photoEmpty` / `TL_documentEmpty` never wipe our local playable copy.
     */
    fun getPreservedViewOnceMessageSync(dialogId: Long, messageId: Int): TLRPC.Message? {
        if (!isValidMessageId(dialogId, messageId)) return null
        if (!IBagramHistoryPreferences.isKeepViewOnceEnabled && !IBagramHistoryPreferences.isKeepAutoDeleteTimerEnabled) return null
        val dialogMap = viewOnceIndex[dialogId]
        if (indexesLoaded && (dialogMap == null || !dialogMap.containsKey(messageId))) {
            return null
        }
        try {
            val db = dbHelper.readableDatabase
            db.rawQuery(
                "SELECT msg_blob, media_path FROM deleted_messages WHERE dialog_id = ? AND msg_id = ? AND is_view_once = 1 AND msg_blob IS NOT NULL LIMIT 1",
                arrayOf(dialogId.toString(), messageId.toString()),
            ).use { c ->
                if (c.moveToFirst()) {
                    val blob = c.getBlob(0) ?: return null
                    val msg = deserializeMessage(blob) ?: return null
                    msg.dialog_id = dialogId
                    clearSecretTtl(msg)
                    val mediaPath = c.getString(1).orEmpty().ifEmpty { findPreCachedViewOnceFile(dialogId, messageId) }
                    if (mediaPath.isNotEmpty()) {
                        val f = File(mediaPath)
                        if (f.exists() && f.length() > 0L) {
                            msg.attachPath = mediaPath
                            mirrorDecryptedFileToTelegramCache(msg, f)
                        }
                    }
                    return msg
                }
            }
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: failed loading preserved view-once message", e)
        }
        return null
    }

    /**
     * Synchronously fetches locally preserved deleted messages for a dialog whose IDs fall
     * inside a server-fetched page so deleted messages survive full server reloads.
     */
    fun getDeletedMessagesInRangeSync(
        dialogId: Long,
        minId: Int,
        maxId: Int,
        limit: Int = 50,
    ): ArrayList<TLRPC.Message> {
        val result = ArrayList<TLRPC.Message>()
        if (!IBagramHistoryPreferences.isKeepDeletedEnabled && !IBagramHistoryPreferences.isKeepAutoDeleteTimerEnabled) return result
        if (dialogId == 0L || maxId < minId) return result
        if (!DialogObject.isEncryptedDialog(dialogId) && minId <= 0) return result
        val dialogMap = deletedIndex[dialogId]
        if (indexesLoaded && (dialogMap == null || dialogMap.isEmpty())) {
            return result
        }
        try {
            val db = dbHelper.readableDatabase
            db.rawQuery(
                "SELECT msg_blob, media_path, is_view_once FROM deleted_messages WHERE dialog_id = ? AND msg_id >= ? AND msg_id <= ? AND msg_blob IS NOT NULL ORDER BY msg_id DESC LIMIT ?",
                arrayOf(dialogId.toString(), minId.toString(), maxId.toString(), limit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    val blob = c.getBlob(0) ?: continue
                    val msg = deserializeMessage(blob) ?: continue
                    msg.dialog_id = dialogId
                    val isViewOnce = c.getInt(2) != 0
                    if (isViewOnce) {
                        clearSecretTtl(msg)
                    }
                    val mediaPath = c.getString(1).orEmpty().let { raw ->
                        if (raw.isEmpty() && isViewOnce) findPreCachedViewOnceFile(dialogId, msg.id) else raw
                    }
                    if (mediaPath.isNotEmpty()) {
                        val f = File(mediaPath)
                        if (f.exists() && f.length() > 0L) {
                            msg.attachPath = mediaPath
                            if (isViewOnce) {
                                mirrorDecryptedFileToTelegramCache(msg, f)
                            }
                        }
                    }
                    result.add(msg)
                }
            }
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: failed loading deleted messages in range", e)
        }
        return result
    }

    /* ==================== Recording edit revisions (with media!) ==================== */

    fun recordEditRevision(dialogId: Long, oldMessage: TLRPC.Message?, newMessage: TLRPC.Message?) {
        if (dialogId == 0L || oldMessage == null || newMessage == null) return
        if (!isValidMessageId(dialogId, oldMessage.id) || oldMessage.id != newMessage.id) return
        if (oldMessage is TLRPC.TL_messageEmpty || oldMessage is TLRPC.TL_messageService) return
        if (IBagramHistoryPreferences.isIgnoreOwnMessagesEnabled && (oldMessage.out || newMessage.out)) return
        if (!IBagramHistoryPreferences.shouldKeepEdits(currentAccount, dialogId)) return

        val oldText = extractMessageText(oldMessage)
        val newText = extractMessageText(newMessage)
        val oldMediaTag = extractMediaTag(oldMessage)
        val newMediaTag = extractMediaTag(newMessage)
        val textChanged = oldText != newText
        val mediaChanged = isMediaActuallyChanged(oldMessage, newMessage) || oldMediaTag != newMediaTag
        val entitiesChanged = !areEntitiesEqual(oldMessage.entities, newMessage.entities)
        val linksChanged = extractUrls(oldMessage.entities, oldText) != extractUrls(newMessage.entities, newText)

        var changeFlags = 0
        if (textChanged) changeFlags = changeFlags or CHANGE_TEXT
        if (mediaChanged) changeFlags = changeFlags or CHANGE_MEDIA
        if (entitiesChanged) changeFlags = changeFlags or CHANGE_ENTITIES
        if (linksChanged) changeFlags = changeFlags or CHANGE_LINKS

        if (changeFlags == 0) {
            return
        }
        if (oldText.isEmpty() && oldMediaTag.isEmpty()) {
            return
        }

        val oldEditDate = if (oldMessage.edit_date > 0) oldMessage.edit_date else oldMessage.date
        val savedAtSec = System.currentTimeMillis() / 1000L
        val msgId = oldMessage.id
        val senderId = MessageObject.getFromChatId(oldMessage)
        val entitiesBlob = serializeEntities(oldMessage.entities)
        val initialMsgBlob = serializeMessage(oldMessage)
        val newMsgBlob = if (IBagramHistoryPreferences.isAutoForwardEnabled(currentAccount)) {
            serializeMessage(newMessage)
        } else {
            null
        }

        ioQueue.postRunnable {
            ensureIndexesLoadedLocked()
            try {
                val db = dbHelper.writableDatabase
                var duplicate = false
                db.rawQuery(
                    "SELECT text, media_tag, edit_date, entities_blob FROM edit_history WHERE dialog_id = ? AND msg_id = ? ORDER BY id DESC LIMIT 1",
                    arrayOf(dialogId.toString(), msgId.toString()),
                ).use { c ->
                    if (c.moveToFirst()) {
                        val lastText = c.getString(0).orEmpty()
                        val lastMedia = c.getString(1).orEmpty()
                        val lastEditDate = c.getInt(2)
                        val lastEntities = c.getBlob(3)
                        if (lastText == oldText &&
                            lastMedia == oldMediaTag &&
                            lastEditDate == oldEditDate &&
                            bytesEqual(lastEntities, entitiesBlob) &&
                            !mediaChanged
                        ) {
                            duplicate = true
                        }
                    }
                }
                if (duplicate) return@postRunnable

                var revMediaPath = ""
                var finalMsgBlob = initialMsgBlob
                var oldSnapshotForFwd: TLRPC.Message? = null
                if (IBagramHistoryPreferences.isPreserveDeletedMediaEnabled && oldMediaTag.isNotEmpty()) {
                    val snapshot = initialMsgBlob?.let { deserializeMessage(it) }
                    if (snapshot != null) {
                        val copied = preserveMediaFileLocked("edit_${dialogId}_${msgId}_${savedAtSec}", snapshot)
                        if (copied.isNotEmpty()) {
                            revMediaPath = copied
                            snapshot.attachPath = copied
                            serializeMessage(snapshot)?.let { finalMsgBlob = it }
                        }
                        oldSnapshotForFwd = snapshot
                    }
                }

                val values = ContentValues().apply {
                    put("dialog_id", dialogId)
                    put("msg_id", msgId)
                    put("edit_date", oldEditDate)
                    put("saved_at", savedAtSec)
                    put("sender_id", senderId)
                    put("text", oldText)
                    put("media_tag", oldMediaTag)
                    put("media_path", revMediaPath)
                    if (entitiesBlob != null) put("entities_blob", entitiesBlob) else putNull("entities_blob")
                    if (finalMsgBlob != null) put("msg_blob", finalMsgBlob) else putNull("msg_blob")
                    put("change_flags", changeFlags)
                }
                db.insert("edit_history", null, values)

                val dialogCounts = editCountIndex.computeIfAbsent(dialogId) { ConcurrentHashMap() }
                val newCount = (dialogCounts[msgId] ?: 0) + 1
                dialogCounts[msgId] = newCount

                maybePruneExpiredLocked()

                if (IBagramHistoryPreferences.isAutoForwardEnabled(currentAccount) && newMsgBlob != null) {
                    val oldSnap = oldSnapshotForFwd ?: finalMsgBlob?.let { deserializeMessage(it) }
                    val newSnap = deserializeMessage(newMsgBlob)
                    if (oldSnap != null && newSnap != null) {
                        oldSnap.dialog_id = dialogId
                        newSnap.dialog_id = dialogId
                        if (revMediaPath.isNotEmpty()) {
                            oldSnap.attachPath = revMediaPath
                        }
                        val allRevisionsChronological = loadEditRevisionsSync(dialogId, msgId).reversed()
                        IBagramHistoryAutoForwarder.getInstance(currentAccount)
                            .onEditCaptured(
                                dialogId = dialogId,
                                oldMessage = oldSnap,
                                newMessage = newSnap,
                                allRevisionsChronological = allRevisionsChronological,
                                oldPreservedPath = revMediaPath,
                                mediaChanged = mediaChanged,
                                editedAtSec = savedAtSec,
                            )
                    }
                }

                AndroidUtilities.runOnUIThread {
                    NotificationCenter.getInstance(currentAccount)
                        .postNotificationName(NotificationCenter.ibagramHistoryUpdated, dialogId, msgId)
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed saving edit revision", e)
            }
        }
    }

    /* ==================== Media file resolution & copy (including .enc decryption) ==================== */

    data class ResolvedMediaSource(
        val file: File,
        val keyFile: File?,
    )

    private fun findPreCachedViewOnceFile(dialogId: Long, messageId: Int): String {
        val expectedPrefix = "vo_${dialogId}_${messageId}."
        return synchronized(mediaFileLock) {
            try {
                val dir = getMediaDir()
                val files = dir.listFiles() ?: return@synchronized ""
                var bestFile: File? = null
                for (f in files) {
                    val name = f.name
                    if (!f.isFile || !name.startsWith(expectedPrefix)) continue
                    if (name.endsWith(".tmp", ignoreCase = true) || name.endsWith(".enc", ignoreCase = true)) continue
                    val len = f.length()
                    if (len <= 0L) continue
                    if (bestFile == null || len > bestFile.length()) {
                        bestFile = f
                    }
                }
                bestFile?.absolutePath.orEmpty()
            } catch (_: Throwable) {
                ""
            }
        }
    }

    private fun saveBitmapFallbackLocked(prefix: String, bitmap: Bitmap): String {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return ""
        return synchronized(mediaFileLock) {
            try {
                val dir = getMediaDir()
                val dest = File(dir, "$prefix.jpg")
                if (dest.exists() && dest.length() > 0L) {
                    return@synchronized dest.absolutePath
                }
                if (computeDirectorySize(dir) >= MAX_PRESERVED_DIR_BYTES) return@synchronized ""
                val tmp = File(dir, "$prefix.jpg.tmp")
                val ok = FileOutputStream(tmp).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
                if (ok && tmp.exists() && tmp.length() > 0L) {
                    if (dest.exists()) dest.delete()
                    if (tmp.renameTo(dest) && dest.exists() && dest.length() > 0L) {
                        return@synchronized dest.absolutePath
                    }
                    // Fallback copy if rename fails across filesystem boundaries
                    FileInputStream(tmp).use { input ->
                        FileOutputStream(dest).use { output ->
                            input.copyTo(output, bufferSize = 32 * 1024)
                        }
                    }
                    tmp.delete()
                    if (dest.exists() && dest.length() > 0L) dest.absolutePath else ""
                } else {
                    tmp.delete()
                    ""
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: saveBitmapFallbackLocked failed", e)
                ""
            }
        }
    }

    /**
     * Mirrors a decrypted view-once photo or video into Telegram's standard non-secret cache
     * paths (`MEDIA_DIR_IMAGE` / `MEDIA_DIR_VIDEO`) so `ChatMessageCell`, `PhotoViewer`, and
     * `MessageObject.checkMediaExistance()` render it immediately without attempting to re-download
     * a server-burned view-once file.
     */
    private fun mirrorDecryptedFileToTelegramCache(message: TLRPC.Message, decryptedFile: File) {
        if (!decryptedFile.exists() || !decryptedFile.isFile) return
        val srcLen = decryptedFile.length()
        if (srcLen <= 0L || srcLen > MAX_PRESERVED_FILE_BYTES) return
        try {
            val fl = FileLoader.getInstance(currentAccount)
            val targets = LinkedHashSet<String>()
            fun addTarget(f: File?) {
                if (f == null) return
                val p = f.absolutePath
                if (p.isEmpty() || p.endsWith(".enc", ignoreCase = true) || p == decryptedFile.absolutePath) return
                if (f.parentFile == null || f.name.isEmpty()) return
                targets.add(p)
            }

            val lowerName = decryptedFile.name.lowercase(Locale.US)
            val isVideoFile = lowerName.endsWith(".mp4") || lowerName.endsWith(".mov") || lowerName.endsWith(".mkv") || lowerName.endsWith(".webm")
            val media = message.media

            val photo = MessageObject.getPhoto(message)
            if (photo != null && !photo.sizes.isNullOrEmpty() && !isVideoFile) {
                if (media is TLRPC.TL_messageMediaPhoto) {
                    addTarget(fl.getPathToMessage(message, false, false))
                }
                val bestSmall = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize(false))
                val bestLarge = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize(true), false, null, true)
                if (bestSmall != null) {
                    addTarget(fl.getPathToAttach(bestSmall, null, false, false))
                    val attachName = FileLoader.getAttachFileName(bestSmall)
                    val imgDir = FileLoader.getDirectory(FileLoader.MEDIA_DIR_IMAGE)
                    if (!attachName.isNullOrEmpty() && imgDir != null) {
                        addTarget(File(imgDir, attachName))
                    }
                }
                if (bestLarge != null) {
                    addTarget(fl.getPathToAttach(bestLarge, null, false, false))
                    val attachName = FileLoader.getAttachFileName(bestLarge)
                    val imgDir = FileLoader.getDirectory(FileLoader.MEDIA_DIR_IMAGE)
                    if (!attachName.isNullOrEmpty() && imgDir != null) {
                        addTarget(File(imgDir, attachName))
                    }
                }
            }

            val doc = MessageObject.getDocument(message)
            if (doc != null && (media !is TLRPC.TL_messageMediaPhoto || isVideoFile)) {
                if (media is TLRPC.TL_messageMediaDocument) {
                    addTarget(fl.getPathToMessage(message, false, false))
                }
                addTarget(fl.getPathToAttach(doc, null, false, false))
            }

            if (targets.isEmpty()) return
            synchronized(mediaFileLock) {
                for (path in targets) {
                    val target = File(path)
                    if (target.exists() && target.length() == srcLen) continue
                    try {
                        target.parentFile?.mkdirs()
                        val tmp = File(target.parentFile, target.name + ".ibtmp")
                        FileInputStream(decryptedFile).use { input ->
                            FileOutputStream(tmp).use { output ->
                                input.copyTo(output, bufferSize = 32 * 1024)
                            }
                        }
                        if (tmp.exists() && tmp.length() == srcLen) {
                            if (target.exists()) target.delete()
                            if (!tmp.renameTo(target)) {
                                FileInputStream(tmp).use { input ->
                                    FileOutputStream(target).use { output ->
                                        input.copyTo(output, bufferSize = 32 * 1024)
                                    }
                                }
                                tmp.delete()
                            }
                        } else {
                            tmp.delete()
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: mirrorDecryptedFileToTelegramCache failed", e)
        }
    }

    private fun preserveMediaFileLocked(
        prefix: String,
        message: TLRPC.Message,
        directSourceFile: File? = null,
    ): String {
        return synchronized(mediaFileLock) {
            try {
                val resolved = resolveMediaSource(message, directSourceFile) ?: return@synchronized ""
                val source = resolved.file
                val size = source.length()
                if (size <= 0L || size > MAX_PRESERVED_FILE_BYTES) return@synchronized ""
                val dir = getMediaDir()
                val ext = resolveExtension(source, message)
                val dest = File(dir, "$prefix$ext")
                if (dest.absolutePath == source.absolutePath && dest.exists() && dest.length() > 0L) {
                    return@synchronized dest.absolutePath
                }
                if (dest.exists() && dest.length() > 0L) {
                    // Already preserved with equal or larger payload (avoid overwriting full-res with smaller copy)
                    if (dest.length() >= size) {
                        return@synchronized dest.absolutePath
                    }
                }
                val dirSize = computeDirectorySize(dir)
                val existingLen = if (dest.exists()) dest.length() else 0L
                if (dirSize - existingLen + size > MAX_PRESERVED_DIR_BYTES) return@synchronized ""

                val tmp = File(dir, "$prefix$ext.tmp")
                val keyFile = resolved.keyFile
                if (keyFile != null && keyFile.exists() && keyFile.length() >= 48L) {
                    decryptEncryptedFileTo(source, keyFile, tmp)
                } else {
                    FileInputStream(source).use { input ->
                        FileOutputStream(tmp).use { output ->
                            input.copyTo(output, bufferSize = 32 * 1024)
                        }
                    }
                }
                if (tmp.exists() && tmp.length() > 0L) {
                    if (dest.exists()) dest.delete()
                    if (tmp.renameTo(dest) && dest.exists() && dest.length() > 0L) {
                        dest.absolutePath
                    } else {
                        FileInputStream(tmp).use { input ->
                            FileOutputStream(dest).use { output ->
                                input.copyTo(output, bufferSize = 32 * 1024)
                            }
                        }
                        tmp.delete()
                        if (dest.exists() && dest.length() > 0L) dest.absolutePath else ""
                    }
                } else {
                    tmp.delete()
                    ""
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed preserving media file", e)
                ""
            }
        }
    }

    fun copyOrDecryptMediaSource(resolved: ResolvedMediaSource, dest: File): Boolean {
        return try {
            val keyFile = resolved.keyFile
            if (keyFile != null && keyFile.exists() && keyFile.length() >= 48L) {
                decryptEncryptedFileTo(resolved.file, keyFile, dest)
            } else {
                FileInputStream(resolved.file).use { input ->
                    FileOutputStream(dest).use { output ->
                        input.copyTo(output, bufferSize = 32 * 1024)
                    }
                }
            }
            dest.exists() && dest.length() > 0L
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: copyOrDecryptMediaSource failed", e)
            false
        }
    }

    private fun decryptEncryptedFileTo(encFile: File, keyFile: File, dest: File) {
        val key = ByteArray(32)
        val iv = ByteArray(16)
        RandomAccessFile(keyFile, "r").use { raf ->
            raf.readFully(key)
            raf.readFully(iv)
        }
        val buf = ByteArray(32 * 1024)
        var fileOffset = 0
        FileInputStream(encFile).use { input ->
            FileOutputStream(dest).use { output ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    Utilities.aesCtrDecryptionByteArray(buf, key, iv, 0, read.toLong(), fileOffset)
                    output.write(buf, 0, read)
                    fileOffset += read
                }
            }
        }
    }

    private fun resolveExtension(source: File, message: TLRPC.Message): String {
        val rawName = source.name
        val cleanName = if (rawName.endsWith(".enc", ignoreCase = true)) {
            rawName.substring(0, rawName.length - 4)
        } else {
            rawName
        }
        val dotIdx = cleanName.lastIndexOf('.')
        if (dotIdx > 0 && dotIdx < cleanName.length - 1) {
            val srcExt = cleanName.substring(dotIdx + 1).lowercase(Locale.US)
            if (srcExt.isNotEmpty() && srcExt.length <= 8 && srcExt != "tmp" && srcExt != "enc") {
                return ".$srcExt"
            }
        }
        val media = message.media
        if (media is TLRPC.TL_messageMediaPhoto) return ".jpg"
        if (media is TLRPC.TL_messageMediaDocument && media.document != null) {
            val doc = media.document
            val fileName = FileLoader.getDocumentFileName(doc)
            val idx = fileName.lastIndexOf('.')
            if (idx > 0 && idx < fileName.length - 1) {
                val e = fileName.substring(idx).lowercase(Locale.US)
                if (e.length <= 9) return e
            }
            val mime = doc.mime_type.orEmpty().lowercase(Locale.US)
            return when {
                mime.contains("mp4") -> ".mp4"
                mime.contains("ogg") || mime.contains("opus") -> ".ogg"
                mime.contains("mpeg") || mime.contains("mp3") -> ".mp3"
                mime.contains("webp") -> ".webp"
                mime.contains("png") -> ".png"
                mime.contains("jpeg") || mime.contains("jpg") -> ".jpg"
                mime.contains("gif") -> ".gif"
                else -> ""
            }
        }
        return ""
    }

    private fun checkCandidateFile(candidate: File?): ResolvedMediaSource? {
        if (candidate == null || candidate.path.isEmpty()) return null
        if (candidate.name.endsWith(".enc", ignoreCase = true)) {
            if (candidate.exists() && candidate.isFile && candidate.length() > 0L) {
                val key = File(FileLoader.getInternalCacheDir(), candidate.name + ".key")
                if (key.exists() && key.length() >= 48L) {
                    return ResolvedMediaSource(candidate, key)
                }
            }
            return null
        }
        if (candidate.exists() && candidate.isFile && candidate.length() > 0L) {
            return ResolvedMediaSource(candidate, null)
        }
        val enc = File(candidate.absolutePath + ".enc")
        if (enc.exists() && enc.isFile && enc.length() > 0L) {
            val key = File(FileLoader.getInternalCacheDir(), candidate.name + ".enc.key")
            if (key.exists() && key.length() >= 48L) {
                return ResolvedMediaSource(enc, key)
            }
        }
        return null
    }

    @JvmOverloads
    fun resolveMediaSource(
        message: TLRPC.Message?,
        directSourceFile: File? = null,
    ): ResolvedMediaSource? {
        if (message == null) return null
        if (directSourceFile != null) {
            checkCandidateFile(directSourceFile)?.let { return it }
        }
        if (!TextUtils.isEmpty(message.attachPath)) {
            checkCandidateFile(File(message.attachPath))?.let { return it }
        }
        return try {
            val fl = FileLoader.getInstance(currentAccount)
            checkCandidateFile(fl.getPathToMessage(message, true, false))?.let { return it }
            checkCandidateFile(fl.getPathToMessage(message, false, false))?.let { return it }

            val cacheDir = FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE)
            val imageDir = FileLoader.getDirectory(FileLoader.MEDIA_DIR_IMAGE)

            val photo = MessageObject.getPhoto(message)
            if (photo != null && !photo.sizes.isNullOrEmpty()) {
                val bestLarge = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize(true), false, null, true)
                val bestSmall = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize(false))
                val checked = HashSet<TLRPC.PhotoSize>()
                fun checkPhotoSize(sz: TLRPC.PhotoSize?): ResolvedMediaSource? {
                    if (sz == null || !checked.add(sz)) return null
                    checkCandidateFile(fl.getPathToAttach(sz, null, true, false))?.let { return it }
                    checkCandidateFile(fl.getPathToAttach(sz, null, false, false))?.let { return it }
                    val attachName = FileLoader.getAttachFileName(sz)
                    if (!attachName.isNullOrEmpty()) {
                        if (cacheDir != null) checkCandidateFile(File(cacheDir, attachName))?.let { return it }
                        if (imageDir != null) checkCandidateFile(File(imageDir, attachName))?.let { return it }
                    }
                    return null
                }
                checkPhotoSize(bestLarge)?.let { return it }
                checkPhotoSize(bestSmall)?.let { return it }

                // Fallback: scan all PhotoSize entries largest-first (handles SecretMediaViewer cache variants)
                val sortedSizes = photo.sizes
                    .filter { it !is TLRPC.TL_photoStrippedSize && it !is TLRPC.TL_photoPathSize && it !is TLRPC.TL_photoSizeEmpty }
                    .sortedByDescending { maxOf(it.w, it.h) }
                for (sz in sortedSizes) {
                    checkPhotoSize(sz)?.let { return it }
                }
            }

            val docs = ArrayList<TLRPC.Document>()
            MessageObject.getDocument(message)?.let { docs.add(it) }
            val media = message.media
            if (media != null && !media.alt_documents.isNullOrEmpty()) {
                for (alt in media.alt_documents) {
                    if (alt != null && !docs.contains(alt)) {
                        docs.add(alt)
                    }
                }
            }
            if (docs.isNotEmpty()) {
                val docDirs = arrayOf(
                    cacheDir,
                    FileLoader.getDirectory(FileLoader.MEDIA_DIR_VIDEO),
                    FileLoader.getDirectory(FileLoader.MEDIA_DIR_DOCUMENT),
                    FileLoader.getDirectory(FileLoader.MEDIA_DIR_AUDIO),
                )
                for (doc in docs) {
                    checkCandidateFile(fl.getPathToAttach(doc, null, true, false))?.let { return it }
                    checkCandidateFile(fl.getPathToAttach(doc, null, false, false))?.let { return it }
                    val attachName = FileLoader.getAttachFileName(doc)
                    if (!attachName.isNullOrEmpty()) {
                        for (d in docDirs) {
                            if (d != null) {
                                checkCandidateFile(File(d, attachName))?.let { return it }
                            }
                        }
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    fun resolveExistingMediaFile(message: TLRPC.Message?): File? {
        val resolved = resolveMediaSource(message) ?: return null
        if (resolved.keyFile == null) {
            return resolved.file
        }
        // Only return unencrypted files directly to callers expecting plain File
        return null
    }

    /* ==================== Async UI queries for sheets & screens ==================== */

    private fun loadEditRevisionsSync(dialogId: Long, messageId: Int): ArrayList<EditRevision> {
        val list = ArrayList<EditRevision>()
        try {
            val db = dbHelper.readableDatabase
            db.rawQuery(
                "SELECT id, edit_date, saved_at, sender_id, text, media_tag, media_path, entities_blob, msg_blob, change_flags FROM edit_history WHERE dialog_id = ? AND msg_id = ? ORDER BY id DESC",
                arrayOf(dialogId.toString(), messageId.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    val mediaPath = c.getString(6).orEmpty()
                    val entitiesBlob = c.getBlob(7)
                    val msgBlob = c.getBlob(8)
                    val msg = if (msgBlob != null) deserializeMessage(msgBlob) else null
                    if (msg != null) {
                        msg.dialog_id = dialogId
                        if (mediaPath.isNotEmpty() && File(mediaPath).exists()) {
                            msg.attachPath = mediaPath
                        }
                    }
                    val entities = deserializeEntities(entitiesBlob)
                    if (entities.isEmpty() && msg?.entities != null && msg.entities.isNotEmpty()) {
                        entities.addAll(msg.entities)
                    }
                    list.add(
                        EditRevision(
                            id = c.getLong(0),
                            dialogId = dialogId,
                            messageId = messageId,
                            editDateSec = c.getInt(1),
                            savedAtSec = c.getLong(2),
                            senderId = c.getLong(3),
                            text = c.getString(4).orEmpty(),
                            mediaTag = c.getString(5).orEmpty(),
                            mediaPath = mediaPath,
                            entities = entities,
                            message = msg,
                            changeFlags = c.getInt(9),
                        )
                    )
                }
            }
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: failed loading edit revisions", e)
        }
        return list
    }

    private fun loadDeletedRecordSync(dialogId: Long, messageId: Int): DeletedRecord? {
        try {
            val db = dbHelper.readableDatabase
            db.rawQuery(
                "SELECT deleted_at, msg_date, sender_id, preview_text, media_tag, media_path, is_view_once, msg_blob FROM deleted_messages WHERE dialog_id = ? AND msg_id = ? LIMIT 1",
                arrayOf(dialogId.toString(), messageId.toString()),
            ).use { c ->
                if (c.moveToFirst()) {
                    val mediaPath = c.getString(5).orEmpty()
                    val isVo = c.getInt(6) != 0
                    val blob = c.getBlob(7)
                    val msg = if (blob != null) deserializeMessage(blob) else null
                    if (msg != null) {
                        msg.dialog_id = dialogId
                        if (mediaPath.isNotEmpty() && File(mediaPath).exists()) {
                            msg.attachPath = mediaPath
                        }
                        if (isVo) {
                            clearSecretTtl(msg)
                        }
                    }
                    return DeletedRecord(
                        dialogId = dialogId,
                        messageId = messageId,
                        deletedAtSec = c.getLong(0),
                        msgDateSec = c.getInt(1),
                        senderId = c.getLong(2),
                        previewText = c.getString(3).orEmpty(),
                        mediaTag = c.getString(4).orEmpty(),
                        mediaPath = mediaPath,
                        isViewOnce = isVo,
                        message = msg,
                    )
                }
            }
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: failed loading deleted record", e)
        }
        return null
    }

    fun loadFullMessageTimeline(
        dialogId: Long,
        messageId: Int,
        liveMessage: TLRPC.Message?,
        callback: (FullTimelineData) -> Unit,
    ) {
        ioQueue.postRunnable {
            ensureIndexesLoadedLocked()
            val revisions = loadEditRevisionsSync(dialogId, messageId)
            val deletedRecord = loadDeletedRecordSync(dialogId, messageId)

            var resolvedCurrent: TLRPC.Message? = liveMessage
            if (resolvedCurrent == null && isValidMessageId(dialogId, messageId)) {
                try {
                    resolvedCurrent = MessagesStorage.getInstance(currentAccount).getMessage(dialogId, messageId.toLong())
                } catch (e: Throwable) {
                    FileLog.e("IBagramHistoryController: getMessage fallback failed", e)
                }
            }
            if (resolvedCurrent == null || isExpiredSecretMedia(resolvedCurrent)) {
                deletedRecord?.message?.let { resolvedCurrent = it }
            }
            if (resolvedCurrent != null) {
                resolvedCurrent!!.dialog_id = dialogId
                if (TextUtils.isEmpty(resolvedCurrent!!.attachPath) && deletedRecord != null && deletedRecord.mediaPath.isNotEmpty() && File(deletedRecord.mediaPath).exists()) {
                    resolvedCurrent!!.attachPath = deletedRecord.mediaPath
                }
            }

            val senderId = when {
                resolvedCurrent != null && MessageObject.getFromChatId(resolvedCurrent) != 0L ->
                    MessageObject.getFromChatId(resolvedCurrent)
                deletedRecord != null && deletedRecord.senderId != 0L ->
                    deletedRecord.senderId
                else ->
                    revisions.firstOrNull { it.senderId != 0L }?.senderId ?: 0L
            }

            val data = FullTimelineData(
                dialogId = dialogId,
                messageId = messageId,
                senderId = senderId,
                currentMessage = resolvedCurrent,
                deletedRecord = deletedRecord,
                revisions = revisions,
            )
            AndroidUtilities.runOnUIThread { callback(data) }
        }
    }

    /**
     * Paginated & searchable query for deleted messages or preserved view-once media.
     * Pass [dialogId] = 0L to browse across ALL chats (Global History).
     * [viewOnceFilter]: 0 = regular deleted only, 1 = view-once only, -1 = both.
     */
    fun loadDeletedMessages(
        dialogId: Long,
        query: String = "",
        mediaOnly: Boolean = false,
        viewOnceFilter: Int = 0,
        limit: Int = 100,
        offset: Int = 0,
        callback: (List<DeletedRecord>, Boolean) -> Unit,
    ) {
        ioQueue.postRunnable {
            ensureIndexesLoadedLocked()
            val list = ArrayList<DeletedRecord>()
            var hasMore = false
            try {
                val db = dbHelper.readableDatabase
                val where = ArrayList<String>()
                val args = ArrayList<String>()
                if (dialogId != 0L) {
                    where.add("dialog_id = ?")
                    args.add(dialogId.toString())
                }
                if (viewOnceFilter == 0) {
                    where.add("is_view_once = 0")
                } else if (viewOnceFilter == 1) {
                    where.add("is_view_once = 1")
                }
                if (mediaOnly) {
                    where.add("media_tag IS NOT NULL AND media_tag != ''")
                }
                val trimmed = query.trim()
                if (trimmed.isNotEmpty()) {
                    where.add("(LOWER(preview_text) LIKE ? OR LOWER(media_tag) LIKE ?)")
                    val pattern = "%${trimmed.lowercase(Locale.ROOT)}%"
                    args.add(pattern)
                    args.add(pattern)
                }
                val whereClause = if (where.isEmpty()) "" else "WHERE ${where.joinToString(" AND ")}"
                args.add((limit + 1).toString())
                args.add(offset.toString())

                db.rawQuery(
                    """
                    SELECT dialog_id, msg_id, deleted_at, msg_date, sender_id, preview_text, media_tag, media_path, is_view_once, msg_blob
                    FROM deleted_messages
                    $whereClause
                    ORDER BY deleted_at DESC, msg_id DESC
                    LIMIT ? OFFSET ?
                    """.trimIndent(),
                    args.toTypedArray(),
                ).use { c ->
                    while (c.moveToNext()) {
                        if (list.size >= limit) {
                            hasMore = true
                            break
                        }
                        val did = c.getLong(0)
                        val mediaPath = c.getString(7).orEmpty()
                        val isVo = c.getInt(8) != 0
                        val blob = c.getBlob(9)
                        val msg = if (blob != null) deserializeMessage(blob) else null
                        if (msg != null) {
                            msg.dialog_id = did
                            if (mediaPath.isNotEmpty() && File(mediaPath).exists()) {
                                msg.attachPath = mediaPath
                            }
                            if (isVo) clearSecretTtl(msg)
                        }
                        list.add(
                            DeletedRecord(
                                dialogId = did,
                                messageId = c.getInt(1),
                                deletedAtSec = c.getLong(2),
                                msgDateSec = c.getInt(3),
                                senderId = c.getLong(4),
                                previewText = c.getString(5).orEmpty(),
                                mediaTag = c.getString(6).orEmpty(),
                                mediaPath = mediaPath,
                                isViewOnce = isVo,
                                message = msg,
                            )
                        )
                    }
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed loading deleted messages", e)
            }
            AndroidUtilities.runOnUIThread { callback(list, hasMore) }
        }
    }

    fun loadEditedSummaries(
        dialogId: Long,
        query: String = "",
        mediaOnly: Boolean = false,
        limit: Int = 100,
        offset: Int = 0,
        callback: (List<EditedMessageSummary>, Boolean) -> Unit,
    ) {
        ioQueue.postRunnable {
            ensureIndexesLoadedLocked()
            val list = ArrayList<EditedMessageSummary>()
            var hasMore = false
            try {
                val db = dbHelper.readableDatabase
                val where = ArrayList<String>()
                val args = ArrayList<String>()
                if (dialogId != 0L) {
                    where.add("e.dialog_id = ?")
                    args.add(dialogId.toString())
                }
                if (mediaOnly) {
                    where.add("e.media_tag IS NOT NULL AND e.media_tag != ''")
                }
                val trimmed = query.trim()
                if (trimmed.isNotEmpty()) {
                    where.add("(LOWER(e.text) LIKE ? OR LOWER(e.media_tag) LIKE ?)")
                    val pattern = "%${trimmed.lowercase(Locale.ROOT)}%"
                    args.add(pattern)
                    args.add(pattern)
                }
                val whereClause = if (where.isEmpty()) "" else "WHERE ${where.joinToString(" AND ")}"
                args.add((limit + 1).toString())
                args.add(offset.toString())

                db.rawQuery(
                    """
                    SELECT e.dialog_id,
                           e.msg_id,
                           MAX(e.sender_id) AS sender_id,
                           (SELECT COUNT(*) FROM edit_history ec WHERE ec.dialog_id = e.dialog_id AND ec.msg_id = e.msg_id) AS cnt,
                           MAX(e.saved_at) AS last_saved,
                           (SELECT e2.text FROM edit_history e2 WHERE e2.dialog_id = e.dialog_id AND e2.msg_id = e.msg_id ORDER BY e2.id DESC LIMIT 1) AS last_text,
                           (SELECT e3.media_tag FROM edit_history e3 WHERE e3.dialog_id = e.dialog_id AND e3.msg_id = e.msg_id ORDER BY e3.id DESC LIMIT 1) AS last_media,
                           (SELECT e4.media_path FROM edit_history e4 WHERE e4.dialog_id = e.dialog_id AND e4.msg_id = e.msg_id AND e4.media_path IS NOT NULL AND e4.media_path != '' ORDER BY e4.id DESC LIMIT 1) AS last_media_path
                    FROM edit_history e
                    $whereClause
                    GROUP BY e.dialog_id, e.msg_id
                    ORDER BY last_saved DESC, e.msg_id DESC
                    LIMIT ? OFFSET ?
                    """.trimIndent(),
                    args.toTypedArray(),
                ).use { c ->
                    while (c.moveToNext()) {
                        if (list.size >= limit) {
                            hasMore = true
                            break
                        }
                        val did = c.getLong(0)
                        val mid = c.getInt(1)
                        list.add(
                            EditedMessageSummary(
                                dialogId = did,
                                messageId = mid,
                                senderId = c.getLong(2),
                                revisionsCount = c.getInt(3),
                                lastSavedAtSec = c.getLong(4),
                                latestPreview = c.getString(5).orEmpty(),
                                mediaTag = c.getString(6).orEmpty(),
                                mediaPath = c.getString(7).orEmpty(),
                                isDeleted = isMessageDeleted(did, mid),
                            )
                        )
                    }
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed loading edited summaries", e)
            }
            AndroidUtilities.runOnUIThread { callback(list, hasMore) }
        }
    }

    /**
     * Loads ONLY contacts and chats that have at least one saved deleted, view-once, or edited message,
     * sorted by most recent saved event descending. Hydrates missing peer objects from `MessagesStorage`
     * so avatars and titles always render accurately in the global chat-list screen.
     */
    fun loadDialogsWithHistory(
        query: String = "",
        callback: (List<DialogHistorySummary>) -> Unit,
    ) {
        ioQueue.postRunnable {
            ensureIndexesLoadedLocked()
            val result = ArrayList<DialogHistorySummary>()
            try {
                val db = dbHelper.readableDatabase
                val selfId = UserConfig.getInstance(currentAccount).getClientUserId()

                class Acc {
                    var deletedCount = 0
                    var viewOnceCount = 0
                    var editedCount = 0
                    val uniqueMsgIds = HashSet<Int>()
                    var lastEventAtSec = 0L
                    var lastEventType = EVENT_DELETED
                    var lastSenderId = 0L
                    var lastPreview = ""
                    var lastMediaTag = ""
                }

                val map = LinkedHashMap<Long, Acc>()

                db.rawQuery(
                    """
                    SELECT dialog_id, msg_id, deleted_at, sender_id, preview_text, media_tag, is_view_once
                    FROM deleted_messages
                    ORDER BY deleted_at DESC, msg_id DESC
                    """.trimIndent(),
                    null,
                ).use { c ->
                    while (c.moveToNext()) {
                        val did = c.getLong(0)
                        if (did == 0L) continue
                        val mid = c.getInt(1)
                        val ts = c.getLong(2)
                        val senderId = c.getLong(3)
                        val text = c.getString(4).orEmpty()
                        val mediaTag = c.getString(5).orEmpty()
                        val isVo = c.getInt(6) != 0
                        val acc = map.getOrPut(did) { Acc() }
                        acc.uniqueMsgIds.add(mid)
                        if (isVo) acc.viewOnceCount++ else acc.deletedCount++
                        if (ts >= acc.lastEventAtSec && (ts > acc.lastEventAtSec || acc.lastPreview.isEmpty())) {
                            acc.lastEventAtSec = ts
                            acc.lastEventType = if (isVo) EVENT_VIEW_ONCE else EVENT_DELETED
                            acc.lastSenderId = senderId
                            acc.lastPreview = text
                            acc.lastMediaTag = mediaTag
                        }
                    }
                }

                db.rawQuery(
                    """
                    SELECT e.dialog_id,
                           e.msg_id,
                           MAX(e.saved_at) AS last_saved,
                           MAX(e.sender_id) AS sender_id,
                           (SELECT e2.text FROM edit_history e2 WHERE e2.dialog_id = e.dialog_id AND e2.msg_id = e.msg_id ORDER BY e2.id DESC LIMIT 1) AS last_text,
                           (SELECT e3.media_tag FROM edit_history e3 WHERE e3.dialog_id = e.dialog_id AND e3.msg_id = e.msg_id ORDER BY e3.id DESC LIMIT 1) AS last_media
                    FROM edit_history e
                    GROUP BY e.dialog_id, e.msg_id
                    ORDER BY last_saved DESC, e.msg_id DESC
                    """.trimIndent(),
                    null,
                ).use { c ->
                    while (c.moveToNext()) {
                        val did = c.getLong(0)
                        if (did == 0L) continue
                        val mid = c.getInt(1)
                        val ts = c.getLong(2)
                        val senderId = c.getLong(3)
                        val text = c.getString(4).orEmpty()
                        val mediaTag = c.getString(5).orEmpty()
                        val acc = map.getOrPut(did) { Acc() }
                        acc.uniqueMsgIds.add(mid)
                        acc.editedCount++
                        if (ts > acc.lastEventAtSec) {
                            acc.lastEventAtSec = ts
                            acc.lastEventType = EVENT_EDITED
                            acc.lastSenderId = senderId
                            acc.lastPreview = text
                            acc.lastMediaTag = mediaTag
                        }
                    }
                }

                val trimmedQuery = query.trim().lowercase(Locale.ROOT)
                val matchingDialogsByContent: HashSet<Long>? = if (trimmedQuery.isNotEmpty()) {
                    HashSet<Long>().also { matched ->
                        val pattern = "%$trimmedQuery%"
                        db.rawQuery(
                            "SELECT DISTINCT dialog_id FROM deleted_messages WHERE LOWER(preview_text) LIKE ? OR LOWER(media_tag) LIKE ?",
                            arrayOf(pattern, pattern),
                        ).use { c -> while (c.moveToNext()) matched.add(c.getLong(0)) }
                        db.rawQuery(
                            "SELECT DISTINCT dialog_id FROM edit_history WHERE LOWER(text) LIKE ? OR LOWER(media_tag) LIKE ?",
                            arrayOf(pattern, pattern),
                        ).use { c -> while (c.moveToNext()) matched.add(c.getLong(0)) }
                    }
                } else null

                for ((did, acc) in map) {
                    if (acc.uniqueMsgIds.isEmpty()) continue
                    hydratePeerLocked(did)
                    if (acc.lastSenderId != 0L && acc.lastSenderId != did) {
                        hydratePeerLocked(acc.lastSenderId)
                    }
                    val title = resolveDialogTitle(did)
                    if (trimmedQuery.isNotEmpty()) {
                        val titleMatch = title.lowercase(Locale.ROOT).contains(trimmedQuery)
                        val contentMatch = matchingDialogsByContent?.contains(did) == true
                        if (!titleMatch && !contentMatch) continue
                    }
                    result.add(
                        DialogHistorySummary(
                            dialogId = did,
                            title = title,
                            isSecret = DialogObject.isEncryptedDialog(did),
                            isSavedMessages = did == selfId,
                            deletedCount = acc.deletedCount,
                            viewOnceCount = acc.viewOnceCount,
                            editedCount = acc.editedCount,
                            uniqueTotalCount = acc.uniqueMsgIds.size,
                            lastEventAtSec = acc.lastEventAtSec,
                            lastEventType = acc.lastEventType,
                            lastSenderId = acc.lastSenderId,
                            lastPreviewText = acc.lastPreview,
                            lastMediaTag = acc.lastMediaTag,
                        )
                    )
                }
                result.sortByDescending { it.lastEventAtSec }
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: loadDialogsWithHistory failed", e)
            }
            AndroidUtilities.runOnUIThread { callback(result) }
        }
    }

    /**
     * Loads a unified chronological chat-style timeline of all locally preserved deleted, view-once,
     * and edited messages for a single [dialogId], deduplicated by message ID and sorted oldest -> newest
     * so it renders identically to a real Telegram chat.
     */
    fun loadDialogChatTimeline(
        dialogId: Long,
        filter: Int = FILTER_ALL,
        query: String = "",
        callback: (DialogChatTimeline) -> Unit,
    ) {
        ioQueue.postRunnable {
            ensureIndexesLoadedLocked()
            val items = ArrayList<ChatHistoryMessageItem>()
            var totalDeleted = 0
            var totalViewOnce = 0
            var totalEdited = 0
            var totalUnique = 0
            try {
                hydratePeerLocked(dialogId)
                val db = dbHelper.readableDatabase
                val mc = MessagesController.getInstance(currentAccount)
                val ms = MessagesStorage.getInstance(currentAccount)
                val selfId = UserConfig.getInstance(currentAccount).getClientUserId()

                class Merged {
                    var msgId = 0
                    var msgDateSec = 0
                    var eventAtSec = 0L
                    var senderId = 0L
                    var isDeleted = false
                    var isViewOnce = false
                    var editRevisionsCount = 0
                    var previewText = ""
                    var mediaTag = ""
                    var mediaPath = ""
                    var deletedBlob: ByteArray? = null
                    var editBlob: ByteArray? = null
                    var editEntitiesBlob: ByteArray? = null
                }

                val mergedMap = LinkedHashMap<Int, Merged>()

                db.rawQuery(
                    """
                    SELECT msg_id, deleted_at, msg_date, sender_id, preview_text, media_tag, media_path, is_view_once, msg_blob
                    FROM deleted_messages
                    WHERE dialog_id = ?
                    ORDER BY msg_date ASC, msg_id ASC
                    LIMIT 500
                    """.trimIndent(),
                    arrayOf(dialogId.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        val mid = c.getInt(0)
                        val m = mergedMap.getOrPut(mid) { Merged().apply { msgId = mid } }
                        val delAt = c.getLong(1)
                        val mDate = c.getInt(2)
                        val sId = c.getLong(3)
                        val pText = c.getString(4).orEmpty()
                        val mTag = c.getString(5).orEmpty()
                        val mPath = c.getString(6).orEmpty()
                        val isVo = c.getInt(7) != 0
                        m.eventAtSec = maxOf(m.eventAtSec, delAt)
                        if (mDate > 0) m.msgDateSec = mDate
                        if (sId != 0L) m.senderId = sId
                        m.isViewOnce = isVo
                        m.isDeleted = !isVo
                        m.previewText = pText
                        m.mediaTag = mTag
                        m.mediaPath = mPath
                        m.deletedBlob = c.getBlob(8)
                    }
                }

                db.rawQuery(
                    """
                    SELECT e.msg_id,
                           COUNT(*) AS cnt,
                           MAX(e.saved_at) AS last_saved,
                           MAX(e.edit_date) AS last_edit_date,
                           MAX(e.sender_id) AS sender_id,
                           (SELECT e2.text FROM edit_history e2 WHERE e2.dialog_id = e.dialog_id AND e2.msg_id = e.msg_id ORDER BY e2.id DESC LIMIT 1) AS last_text,
                           (SELECT e3.media_tag FROM edit_history e3 WHERE e3.dialog_id = e.dialog_id AND e3.msg_id = e.msg_id ORDER BY e3.id DESC LIMIT 1) AS last_media,
                           (SELECT e4.media_path FROM edit_history e4 WHERE e4.dialog_id = e.dialog_id AND e4.msg_id = e.msg_id AND e4.media_path IS NOT NULL AND e4.media_path != '' ORDER BY e4.id DESC LIMIT 1) AS last_path,
                           (SELECT e5.msg_blob FROM edit_history e5 WHERE e5.dialog_id = e.dialog_id AND e5.msg_id = e.msg_id AND e5.msg_blob IS NOT NULL ORDER BY e5.id DESC LIMIT 1) AS last_blob,
                           (SELECT e6.entities_blob FROM edit_history e6 WHERE e6.dialog_id = e.dialog_id AND e6.msg_id = e.msg_id AND e6.entities_blob IS NOT NULL ORDER BY e6.id DESC LIMIT 1) AS last_entities
                    FROM edit_history e
                    WHERE e.dialog_id = ?
                    GROUP BY e.msg_id
                    ORDER BY last_saved ASC, e.msg_id ASC
                    LIMIT 500
                    """.trimIndent(),
                    arrayOf(dialogId.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        val mid = c.getInt(0)
                        val m = mergedMap.getOrPut(mid) { Merged().apply { msgId = mid } }
                        val cnt = c.getInt(1)
                        val lastSaved = c.getLong(2)
                        val lastEditDate = c.getInt(3)
                        val sId = c.getLong(4)
                        m.editRevisionsCount = cnt
                        m.eventAtSec = maxOf(m.eventAtSec, lastSaved)
                        if (m.msgDateSec <= 0) m.msgDateSec = if (lastEditDate > 0) lastEditDate else lastSaved.toInt()
                        if (m.senderId == 0L && sId != 0L) m.senderId = sId
                        if (m.previewText.isEmpty()) m.previewText = c.getString(5).orEmpty()
                        if (m.mediaTag.isEmpty()) m.mediaTag = c.getString(6).orEmpty()
                        if (m.mediaPath.isEmpty()) m.mediaPath = c.getString(7).orEmpty()
                        m.editBlob = c.getBlob(8)
                        m.editEntitiesBlob = c.getBlob(9)
                    }
                }

                totalUnique = mergedMap.size
                val q = query.trim().lowercase(Locale.ROOT)

                for (m in mergedMap.values) {
                    if (m.isDeleted) totalDeleted++
                    if (m.isViewOnce) totalViewOnce++
                    if (m.editRevisionsCount > 0) totalEdited++

                    val passesFilter = when (filter) {
                        FILTER_DELETED -> m.isDeleted
                        FILTER_VIEW_ONCE -> m.isViewOnce
                        FILTER_EDITED -> m.editRevisionsCount > 0
                        else -> true
                    }
                    if (!passesFilter) continue

                    if (m.senderId != 0L && m.senderId != dialogId) {
                        hydratePeerLocked(m.senderId)
                    }

                    // Build a real TLRPC.Message suitable for Telegram's native ChatMessageCell
                    var tlMsg: TLRPC.Message? = null
                    if (m.deletedBlob != null) {
                        tlMsg = deserializeMessage(m.deletedBlob!!)
                    }
                    if (tlMsg == null && !m.isDeleted && !m.isViewOnce && isValidMessageId(dialogId, m.msgId)) {
                        try {
                            tlMsg = ms.getMessage(dialogId, m.msgId.toLong())
                        } catch (_: Throwable) {
                        }
                    }
                    if (tlMsg == null && m.editBlob != null) {
                        tlMsg = deserializeMessage(m.editBlob!!)
                    }

                    var mediaPath = m.mediaPath
                    if (mediaPath.isEmpty() && m.isViewOnce) {
                        mediaPath = findPreCachedViewOnceFile(dialogId, m.msgId)
                    }

                    if (tlMsg == null) {
                        tlMsg = TLRPC.TL_message().apply {
                            id = m.msgId
                            dialog_id = dialogId
                            date = if (m.msgDateSec > 0) m.msgDateSec else m.eventAtSec.toInt()
                            message = m.previewText.ifEmpty {
                                if (m.mediaTag.isNotEmpty()) "[${m.mediaTag}]" else LocaleController.getString(R.string.IBagramHistoryNoText)
                            }
                            entities = deserializeEntities(m.editEntitiesBlob)
                            out = m.senderId == selfId
                            peer_id = mc.getPeer(dialogId)
                            if (m.senderId != 0L) {
                                from_id = mc.getPeer(m.senderId)
                                flags = flags or 256
                            }
                            media = TLRPC.TL_messageMediaEmpty()
                        }
                    } else {
                        tlMsg.dialog_id = dialogId
                        if (tlMsg.peer_id == null) {
                            tlMsg.peer_id = mc.getPeer(dialogId)
                        }
                        if (tlMsg.from_id == null && m.senderId != 0L) {
                            tlMsg.from_id = mc.getPeer(m.senderId)
                            tlMsg.flags = tlMsg.flags or 256
                        }
                        if (m.isViewOnce) {
                            clearSecretTtl(tlMsg)
                        }
                        if (mediaPath.isNotEmpty()) {
                            val f = File(mediaPath)
                            if (f.exists() && f.length() > 0L) {
                                tlMsg.attachPath = mediaPath
                                if (m.isViewOnce) {
                                    mirrorDecryptedFileToTelegramCache(tlMsg, f)
                                }
                            }
                        }
                    }

                    if (m.editRevisionsCount > 0 && tlMsg.edit_date == 0) {
                        tlMsg.edit_date = m.eventAtSec.toInt().coerceAtLeast(tlMsg.date)
                        tlMsg.flags = tlMsg.flags or 32768
                    }
                    if (tlMsg.date <= 0) {
                        tlMsg.date = if (m.msgDateSec > 0) m.msgDateSec else m.eventAtSec.toInt()
                    }

                    val effectiveText = extractMessageText(tlMsg).ifEmpty { m.previewText }
                    val effectiveMediaTag = extractMediaTag(tlMsg).ifEmpty { m.mediaTag }

                    if (q.isNotEmpty()) {
                        val senderName = resolveSenderName(dialogId, m.senderId).lowercase(Locale.ROOT)
                        val match = effectiveText.lowercase(Locale.ROOT).contains(q) ||
                            effectiveMediaTag.lowercase(Locale.ROOT).contains(q) ||
                            senderName.contains(q)
                        if (!match) continue
                    }

                    items.add(
                        ChatHistoryMessageItem(
                            dialogId = dialogId,
                            messageId = m.msgId,
                            msgDateSec = tlMsg.date,
                            eventAtSec = m.eventAtSec,
                            senderId = m.senderId,
                            isDeleted = m.isDeleted,
                            isViewOnce = m.isViewOnce,
                            editRevisionsCount = m.editRevisionsCount,
                            mediaPath = mediaPath,
                            previewText = effectiveText,
                            mediaTag = effectiveMediaTag,
                            message = tlMsg,
                        )
                    )
                }

                items.sortWith(compareBy<ChatHistoryMessageItem>({ it.msgDateSec }, { it.messageId }))
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: loadDialogChatTimeline failed", e)
            }
            val timeline = DialogChatTimeline(
                dialogId = dialogId,
                items = items,
                totalDeleted = totalDeleted,
                totalViewOnce = totalViewOnce,
                totalEdited = totalEdited,
                totalUnique = totalUnique,
            )
            AndroidUtilities.runOnUIThread { callback(timeline) }
        }
    }

    private fun hydratePeerLocked(peerId: Long) {
        if (peerId == 0L) return
        try {
            val mc = MessagesController.getInstance(currentAccount)
            val ms = MessagesStorage.getInstance(currentAccount)
            when {
                DialogObject.isEncryptedDialog(peerId) -> {
                    val encId = DialogObject.getEncryptedChatId(peerId)
                    var enc = mc.getEncryptedChat(encId)
                    if (enc == null) {
                        enc = ms.getEncryptedChat(encId.toLong())
                        if (enc != null) {
                            mc.putEncryptedChat(enc, true)
                        }
                    }
                    if (enc != null && mc.getUser(enc.user_id) == null) {
                        ms.getUserSync(enc.user_id)?.let { mc.putUser(it, true) }
                    }
                }
                DialogObject.isUserDialog(peerId) -> {
                    if (mc.getUser(peerId) == null) {
                        ms.getUserSync(peerId)?.let { mc.putUser(it, true) }
                    }
                }
                DialogObject.isChatDialog(peerId) -> {
                    val chatId = -peerId
                    if (mc.getChat(chatId) == null) {
                        ms.getChatSync(chatId)?.let { mc.putChat(it, true) }
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun loadStats(callback: (HistoryStats) -> Unit) {
        ioQueue.postRunnable {
            ensureIndexesLoadedLocked()
            var deletedCount = 0
            var viewOnceCount = 0
            var editRevisionsCount = 0
            var editedMessagesCount = 0
            var dbSize = 0L
            var mediaCount = 0
            var mediaSize = 0L
            try {
                val db = dbHelper.readableDatabase
                db.rawQuery("SELECT COUNT(*) FROM deleted_messages WHERE is_view_once = 0", null).use { c ->
                    if (c.moveToFirst()) deletedCount = c.getInt(0)
                }
                db.rawQuery("SELECT COUNT(*) FROM deleted_messages WHERE is_view_once = 1", null).use { c ->
                    if (c.moveToFirst()) viewOnceCount = c.getInt(0)
                }
                db.rawQuery("SELECT COUNT(*) FROM edit_history", null).use { c ->
                    if (c.moveToFirst()) editRevisionsCount = c.getInt(0)
                }
                db.rawQuery("SELECT COUNT(*) FROM (SELECT 1 FROM edit_history GROUP BY dialog_id, msg_id)", null).use { c ->
                    if (c.moveToFirst()) editedMessagesCount = c.getInt(0)
                }
                val dbFile = ApplicationLoader.applicationContext.getDatabasePath(dbName)
                dbSize = fileSizeSafe(dbFile) +
                    fileSizeSafe(File(dbFile.path + "-wal")) +
                    fileSizeSafe(File(dbFile.path + "-shm"))

                val mediaDir = File(ApplicationLoader.applicationContext.filesDir, "ibagram_history_media/acc_$currentAccount")
                if (mediaDir.exists() && mediaDir.isDirectory) {
                    mediaDir.listFiles()?.forEach { f ->
                        if (f.isFile) {
                            mediaCount++
                            mediaSize += f.length()
                        }
                    }
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed loading stats", e)
            }
            val stats = HistoryStats(deletedCount, viewOnceCount, editRevisionsCount, editedMessagesCount, dbSize, mediaCount, mediaSize)
            AndroidUtilities.runOnUIThread { callback(stats) }
        }
    }

    /* ==================== Export & Backup ==================== */

    fun exportHistoryToFile(context: Context, dialogId: Long, asJson: Boolean, callback: (File?) -> Unit) {
        ioQueue.postRunnable {
            ensureIndexesLoadedLocked()
            val resultFile = try {
                val db = dbHelper.readableDatabase
                val exportDir = File(context.cacheDir, "ibagram_exports").apply { mkdirs() }
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val scopeTag = if (dialogId == 0L) "all" else "chat_$dialogId"
                val ext = if (asJson) "json" else "txt"
                val outFile = File(exportDir, "iBagram_history_${scopeTag}_$stamp.$ext")

                val deletedWhere = if (dialogId != 0L) "WHERE dialog_id = $dialogId" else ""
                val editedWhere = if (dialogId != 0L) "WHERE dialog_id = $dialogId" else ""

                if (asJson) {
                    val root = JSONObject()
                    root.put("app", "iBagram")
                    root.put("exported_at", System.currentTimeMillis() / 1000L)
                    root.put("dialog_id", dialogId)

                    val delArr = JSONArray()
                    db.rawQuery(
                        "SELECT dialog_id, msg_id, deleted_at, msg_date, sender_id, preview_text, media_tag, is_view_once FROM deleted_messages $deletedWhere ORDER BY deleted_at DESC, msg_id DESC",
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            val did = c.getLong(0)
                            val senderId = c.getLong(4)
                            delArr.put(
                                JSONObject().apply {
                                    put("dialog_id", did)
                                    put("chat_title", resolveDialogTitle(did))
                                    put("msg_id", c.getInt(1))
                                    put("deleted_at", c.getLong(2))
                                    put("msg_date", c.getInt(3))
                                    put("sender_id", senderId)
                                    put("sender_name", resolveSenderName(did, senderId))
                                    put("text", c.getString(5).orEmpty())
                                    put("media_tag", c.getString(6).orEmpty())
                                    put("is_view_once", c.getInt(7) != 0)
                                }
                            )
                        }
                    }
                    root.put("deleted_and_view_once_messages", delArr)

                    val editArr = JSONArray()
                    db.rawQuery(
                        "SELECT id, dialog_id, msg_id, edit_date, saved_at, sender_id, text, media_tag, change_flags FROM edit_history $editedWhere ORDER BY dialog_id, msg_id, id ASC",
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            val did = c.getLong(1)
                            val senderId = c.getLong(5)
                            editArr.put(
                                JSONObject().apply {
                                    put("id", c.getLong(0))
                                    put("dialog_id", did)
                                    put("chat_title", resolveDialogTitle(did))
                                    put("msg_id", c.getInt(2))
                                    put("edit_date", c.getInt(3))
                                    put("saved_at", c.getLong(4))
                                    put("sender_id", senderId)
                                    put("sender_name", resolveSenderName(did, senderId))
                                    put("text", c.getString(6).orEmpty())
                                    put("media_tag", c.getString(7).orEmpty())
                                    put("change_flags", c.getInt(8))
                                }
                            )
                        }
                    }
                    root.put("edit_revisions", editArr)
                    outFile.writeText(root.toString(2), Charsets.UTF_8)
                } else {
                    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    val sb = StringBuilder()
                    sb.append("=== iBagram Message History Export ===\n")
                    sb.append("Exported: ").append(fmt.format(Date())).append('\n')
                    if (dialogId != 0L) {
                        sb.append("Chat: ").append(resolveDialogTitle(dialogId)).append(" (").append(dialogId).append(")\n")
                    }
                    sb.append('\n')

                    sb.append("--- DELETED & VIEW-ONCE MESSAGES ---\n")
                    var delCount = 0
                    db.rawQuery(
                        "SELECT dialog_id, msg_id, deleted_at, msg_date, sender_id, preview_text, media_tag, is_view_once FROM deleted_messages $deletedWhere ORDER BY deleted_at DESC, msg_id DESC",
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            delCount++
                            val did = c.getLong(0)
                            val mid = c.getInt(1)
                            val delAt = fmt.format(Date(c.getLong(2) * 1000L))
                            val sender = resolveSenderName(did, c.getLong(4))
                            val chat = resolveDialogTitle(did)
                            val text = c.getString(5).orEmpty()
                            val media = c.getString(6).orEmpty()
                            val isVo = c.getInt(7) != 0
                            sb.append("[").append(delAt).append("] ")
                            if (isVo) sb.append("[VIEW-ONCE] ")
                            if (dialogId == 0L) sb.append(chat).append(" | ")
                            sb.append(sender).append(" (#").append(mid).append("): ")
                            if (media.isNotEmpty()) sb.append("[").append(media).append("] ")
                            sb.append(text.ifEmpty { "(no text)" }).append('\n')
                        }
                    }
                    if (delCount == 0) sb.append("(none)\n")

                    sb.append("\n--- EDIT REVISIONS ---\n")
                    var editCount = 0
                    db.rawQuery(
                        "SELECT dialog_id, msg_id, edit_date, saved_at, sender_id, text, media_tag FROM edit_history $editedWhere ORDER BY dialog_id, msg_id, id ASC",
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            editCount++
                            val did = c.getLong(0)
                            val mid = c.getInt(1)
                            val ts = fmt.format(Date((c.getInt(2).takeIf { it > 0 }?.toLong() ?: c.getLong(3)) * 1000L))
                            val sender = resolveSenderName(did, c.getLong(4))
                            val chat = resolveDialogTitle(did)
                            val text = c.getString(5).orEmpty()
                            val media = c.getString(6).orEmpty()
                            sb.append("[").append(ts).append("] ")
                            if (dialogId == 0L) sb.append(chat).append(" | ")
                            sb.append(sender).append(" (#").append(mid).append("): ")
                            if (media.isNotEmpty()) sb.append("[").append(media).append("] ")
                            sb.append(text.ifEmpty { "(no text)" }).append('\n')
                        }
                    }
                    if (editCount == 0) sb.append("(none)\n")
                    outFile.writeText(sb.toString(), Charsets.UTF_8)
                }
                outFile
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: export failed", e)
                null
            }
            AndroidUtilities.runOnUIThread { callback(resultFile) }
        }
    }

    fun backupDatabaseToFile(context: Context, callback: (File?) -> Unit) {
        ioQueue.postRunnable {
            val backupFile = try {
                val db = dbHelper.writableDatabase
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                val src = ApplicationLoader.applicationContext.getDatabasePath(dbName)
                if (!src.exists()) {
                    null
                } else {
                    val exportDir = File(context.cacheDir, "ibagram_exports").apply { mkdirs() }
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val dst = File(exportDir, "iBagram_history_backup_$stamp.db")
                    FileInputStream(src).use { input ->
                        FileOutputStream(dst).use { output ->
                            input.copyTo(output, bufferSize = 32 * 1024)
                        }
                    }
                    dst
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: DB backup failed", e)
                null
            }
            AndroidUtilities.runOnUIThread { callback(backupFile) }
        }
    }

    /* ==================== Removal & cleanup ==================== */

    fun removeDeletedMessagesLocally(dialogId: Long, messageIds: List<Int>, onDone: (() -> Unit)? = null) {
        if (dialogId == 0L || messageIds.isEmpty()) {
            onDone?.let { AndroidUtilities.runOnUIThread(it) }
            return
        }
        deletedIndex[dialogId]?.let { map ->
            for (mid in messageIds) map.remove(mid)
            if (map.isEmpty()) deletedIndex.remove(dialogId)
        }
        viewOnceIndex[dialogId]?.let { map ->
            for (mid in messageIds) map.remove(mid)
            if (map.isEmpty()) viewOnceIndex.remove(dialogId)
        }
        editCountIndex[dialogId]?.let { editMap ->
            for (mid in messageIds) editMap.remove(mid)
            if (editMap.isEmpty()) editCountIndex.remove(dialogId)
        }

        val copy = ArrayList(messageIds)
        ioQueue.postRunnable {
            try {
                val db = dbHelper.writableDatabase
                val idsCsv = copy.joinToString(",")
                deleteMediaFilesForQueryLocked(
                    db,
                    "SELECT media_path FROM deleted_messages WHERE dialog_id = $dialogId AND msg_id IN ($idsCsv) AND media_path IS NOT NULL AND media_path != ''",
                )
                deleteMediaFilesForQueryLocked(
                    db,
                    "SELECT media_path FROM edit_history WHERE dialog_id = $dialogId AND msg_id IN ($idsCsv) AND media_path IS NOT NULL AND media_path != ''",
                )
                db.execSQL("DELETE FROM deleted_messages WHERE dialog_id = $dialogId AND msg_id IN ($idsCsv)")
                db.execSQL("DELETE FROM edit_history WHERE dialog_id = $dialogId AND msg_id IN ($idsCsv)")
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed removing local deleted messages", e)
            }
            AndroidUtilities.runOnUIThread {
                NotificationCenter.getInstance(currentAccount)
                    .postNotificationName(NotificationCenter.ibagramHistoryUpdated, dialogId, 0)
                NotificationCenter.getInstance(currentAccount)
                    .postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_MESSAGE_TEXT)
                onDone?.invoke()
            }
        }
    }

    fun removeEditHistoryForMessage(dialogId: Long, messageId: Int, onDone: (() -> Unit)? = null) {
        if (!isValidMessageId(dialogId, messageId)) {
            onDone?.let { AndroidUtilities.runOnUIThread(it) }
            return
        }
        editCountIndex[dialogId]?.let { editMap ->
            editMap.remove(messageId)
            if (editMap.isEmpty()) editCountIndex.remove(dialogId)
        }
        ioQueue.postRunnable {
            try {
                val db = dbHelper.writableDatabase
                deleteMediaFilesForQueryLocked(
                    db,
                    "SELECT media_path FROM edit_history WHERE dialog_id = $dialogId AND msg_id = $messageId AND media_path IS NOT NULL AND media_path != ''",
                )
                db.delete("edit_history", "dialog_id = ? AND msg_id = ?", arrayOf(dialogId.toString(), messageId.toString()))
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed removing message edit history", e)
            }
            AndroidUtilities.runOnUIThread {
                NotificationCenter.getInstance(currentAccount)
                    .postNotificationName(NotificationCenter.ibagramHistoryUpdated, dialogId, messageId)
                onDone?.invoke()
            }
        }
    }

    /**
     * Loads all non-view-once locally preserved deleted message IDs for a specific dialog,
     * used for one-tap cleanup of ghost deleted messages from a chat feed without touching normal messages.
     */
    fun getDialogDeletedMessageIds(dialogId: Long, callback: (ArrayList<Int>) -> Unit) {
        if (dialogId == 0L) {
            AndroidUtilities.runOnUIThread { callback(ArrayList()) }
            return
        }
        ioQueue.postRunnable {
            ensureIndexesLoadedLocked()
            val ids = ArrayList<Int>()
            try {
                val db = dbHelper.readableDatabase
                db.rawQuery(
                    "SELECT msg_id FROM deleted_messages WHERE dialog_id = ? AND is_view_once = 0",
                    arrayOf(dialogId.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        ids.add(c.getInt(0))
                    }
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed querying dialog deleted IDs", e)
            }
            AndroidUtilities.runOnUIThread { callback(ids) }
        }
    }

    /**
     * Purges ONLY deleted message records (`is_view_once = 0`) for a dialog from the history DB
     * and deletes their preserved media files, keeping view-once captures and edit history intact.
     */
    fun purgeDeletedMessagesForDialog(dialogId: Long, callback: (() -> Unit)? = null) {
        if (dialogId == 0L) {
            callback?.let { AndroidUtilities.runOnUIThread(it) }
            return
        }
        deletedIndex.remove(dialogId)
        ioQueue.postRunnable {
            try {
                val db = dbHelper.writableDatabase
                deleteMediaFilesForQueryLocked(
                    db,
                    "SELECT media_path FROM deleted_messages WHERE dialog_id = $dialogId AND is_view_once = 0 AND media_path IS NOT NULL AND media_path != ''",
                )
                db.delete("deleted_messages", "dialog_id = ? AND is_view_once = 0", arrayOf(dialogId.toString()))
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed purging deleted messages for dialog", e)
            }
            AndroidUtilities.runOnUIThread {
                NotificationCenter.getInstance(currentAccount)
                    .postNotificationName(NotificationCenter.ibagramHistoryUpdated, dialogId, 0)
                NotificationCenter.getInstance(currentAccount)
                    .postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_MESSAGE_TEXT)
                callback?.invoke()
            }
        }
    }

    fun clearDialogHistory(dialogId: Long, callback: (() -> Unit)? = null) {
        if (dialogId == 0L) {
            callback?.let { AndroidUtilities.runOnUIThread(it) }
            return
        }
        deletedIndex.remove(dialogId)
        viewOnceIndex.remove(dialogId)
        editCountIndex.remove(dialogId)
        ioQueue.postRunnable {
            try {
                val db = dbHelper.writableDatabase
                deleteMediaFilesForQueryLocked(
                    db,
                    "SELECT media_path FROM deleted_messages WHERE dialog_id = $dialogId AND media_path IS NOT NULL AND media_path != ''",
                )
                deleteMediaFilesForQueryLocked(
                    db,
                    "SELECT media_path FROM edit_history WHERE dialog_id = $dialogId AND media_path IS NOT NULL AND media_path != ''",
                )
                db.delete("deleted_messages", "dialog_id = ?", arrayOf(dialogId.toString()))
                db.delete("edit_history", "dialog_id = ?", arrayOf(dialogId.toString()))
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed clearing dialog history", e)
            }
            AndroidUtilities.runOnUIThread {
                NotificationCenter.getInstance(currentAccount)
                    .postNotificationName(NotificationCenter.ibagramHistoryUpdated, dialogId, 0)
                NotificationCenter.getInstance(currentAccount)
                    .postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_MESSAGE_TEXT)
                callback?.invoke()
            }
        }
    }

    fun clearAllHistory(callback: (() -> Unit)? = null) {
        deletedIndex.clear()
        viewOnceIndex.clear()
        editCountIndex.clear()
        ioQueue.postRunnable {
            try {
                val db = dbHelper.writableDatabase
                db.delete("deleted_messages", null, null)
                db.delete("edit_history", null, null)
                db.execSQL("VACUUM")
                val mediaDir = File(ApplicationLoader.applicationContext.filesDir, "ibagram_history_media/acc_$currentAccount")
                if (mediaDir.exists()) {
                    mediaDir.listFiles()?.forEach { runCatching { it.delete() } }
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramHistoryController: failed clearing all history", e)
            }
            AndroidUtilities.runOnUIThread {
                NotificationCenter.getInstance(currentAccount)
                    .postNotificationName(NotificationCenter.ibagramHistoryUpdated, 0L, 0)
                NotificationCenter.getInstance(currentAccount)
                    .postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_MESSAGE_TEXT)
                callback?.invoke()
            }
        }
    }

    /**
     * Immediately wipes the entire history SQLite database (including WAL/SHM), preserved media cache,
     * in-memory indexes, and per-chat exceptions for this account on logout.
     */
    fun wipeAccountHistorySync() {
        deletedIndex.clear()
        viewOnceIndex.clear()
        editCountIndex.clear()
        indexesLoaded = false
        IBagramHistoryPreferences.clearChatExceptions(currentAccount)
        IBagramHistoryPreferences.setAutoForwardEnabled(currentAccount, false)
        IBagramHistoryPreferences.clearAutoForwardDialogIds(currentAccount)
        ioQueue.postRunnable {
            synchronized(this) {
                try {
                    dbHelper.close()
                } catch (_: Throwable) {
                }
                try {
                    val ctx = ApplicationLoader.applicationContext
                    val dbFile = ctx.getDatabasePath(dbName)
                    runCatching { ctx.deleteDatabase(dbName) }
                    runCatching { dbFile.delete() }
                    runCatching { File(dbFile.path + "-wal").delete() }
                    runCatching { File(dbFile.path + "-shm").delete() }
                    val mediaDir = File(ctx.filesDir, "ibagram_history_media/acc_$currentAccount")
                    if (mediaDir.exists()) {
                        mediaDir.listFiles()?.forEach { runCatching { it.delete() } }
                        runCatching { mediaDir.delete() }
                    }
                } catch (e: Throwable) {
                    FileLog.e("IBagramHistoryController: failed wiping account history on logout", e)
                }
                deletedIndex.clear()
                viewOnceIndex.clear()
                editCountIndex.clear()
                indexesLoaded = false
            }
        }
    }

    fun pruneExpiredAsync() {
        ioQueue.postRunnable {
            ensureIndexesLoadedLocked()
            pruneExpiredInternal()
        }
    }

    private fun maybePruneExpiredLocked() {
        val now = System.currentTimeMillis()
        if (now - lastPruneMs >= PRUNE_INTERVAL_MS) {
            pruneExpiredInternal()
        }
    }

    private fun pruneExpiredInternal() {
        lastPruneMs = System.currentTimeMillis()
        val retentionDays = IBagramHistoryPreferences.retentionDays
        if (retentionDays <= 0) return
        val cutoffSec = (System.currentTimeMillis() / 1000L) - retentionDays.toLong() * 86400L
        try {
            val db = dbHelper.writableDatabase
            deleteMediaFilesForQueryLocked(
                db,
                "SELECT media_path FROM deleted_messages WHERE deleted_at < $cutoffSec AND media_path IS NOT NULL AND media_path != ''",
            )
            deleteMediaFilesForQueryLocked(
                db,
                "SELECT media_path FROM edit_history WHERE saved_at < $cutoffSec AND media_path IS NOT NULL AND media_path != ''",
            )
            val deletedRemoved = db.delete("deleted_messages", "deleted_at < ?", arrayOf(cutoffSec.toString()))
            val editsRemoved = db.delete("edit_history", "saved_at < ?", arrayOf(cutoffSec.toString()))
            if (deletedRemoved > 0 || editsRemoved > 0) {
                deletedIndex.clear()
                viewOnceIndex.clear()
                editCountIndex.clear()
                indexesLoaded = false
                ensureIndexesLoadedLocked()
            }
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: failed pruning expired history", e)
        }
    }

    private fun deleteMediaFilesForQueryLocked(db: SQLiteDatabase, sql: String) {
        try {
            db.rawQuery(sql, null).use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(0)
                    if (!TextUtils.isEmpty(path)) {
                        runCatching { File(path).delete() }
                    }
                }
            }
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: failed cleaning media files", e)
        }
    }

    /* ==================== Display helpers ==================== */

    fun resolveDialogPeerObject(dialogId: Long): org.telegram.tgnet.TLObject? {
        if (dialogId == 0L) return null
        val mc = MessagesController.getInstance(currentAccount)
        return when {
            DialogObject.isEncryptedDialog(dialogId) -> {
                val enc = mc.getEncryptedChat(DialogObject.getEncryptedChatId(dialogId))
                if (enc != null) mc.getUser(enc.user_id) else null
            }
            DialogObject.isUserDialog(dialogId) -> mc.getUser(dialogId)
            DialogObject.isChatDialog(dialogId) -> mc.getChat(-dialogId)
            else -> null
        }
    }

    fun resolveDialogTitle(dialogId: Long): String {
        if (dialogId == 0L) return ""
        val selfId = UserConfig.getInstance(currentAccount).getClientUserId()
        if (dialogId == selfId) {
            return LocaleController.getString(R.string.SavedMessages)
        }
        val mc = MessagesController.getInstance(currentAccount)
        return when {
            DialogObject.isEncryptedDialog(dialogId) -> {
                val enc = mc.getEncryptedChat(DialogObject.getEncryptedChatId(dialogId))
                val u = if (enc != null) mc.getUser(enc.user_id) else null
                if (u != null) ContactsController.formatName(u.first_name, u.last_name).trim().ifEmpty { "Secret #${enc.id}" }
                else LocaleController.getString(R.string.IBagramAutoForwardSecretTag)
            }
            DialogObject.isUserDialog(dialogId) -> {
                val u = mc.getUser(dialogId)
                if (u != null) ContactsController.formatName(u.first_name, u.last_name).trim().ifEmpty { "ID $dialogId" }
                else "ID $dialogId"
            }
            DialogObject.isChatDialog(dialogId) -> {
                mc.getChat(-dialogId)?.title?.takeIf { it.isNotBlank() } ?: "Chat ${-dialogId}"
            }
            else -> "Dialog $dialogId"
        }
    }

    fun resolveSenderName(dialogId: Long, senderId: Long): String {
        val mc = MessagesController.getInstance(currentAccount)
        if (senderId > 0L) {
            val u = mc.getUser(senderId)
            if (u != null) {
                val name = ContactsController.formatName(u.first_name, u.last_name).trim()
                if (name.isNotEmpty()) return name
            }
        } else if (senderId < 0L) {
            val c = mc.getChat(-senderId)
            if (c != null && !TextUtils.isEmpty(c.title)) return c.title
        }
        return resolveDialogTitle(dialogId)
    }

    /* ==================== Serialization helpers ==================== */

    private fun serializeMessage(message: TLRPC.Message): ByteArray? {
        return try {
            val sd = SerializedData(message.getObjectSize())
            message.serializeToStream(sd)
            val bytes = sd.toByteArray()
            sd.cleanup()
            bytes
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: serializeMessage failed", e)
            null
        }
    }

    private fun deserializeMessage(bytes: ByteArray): TLRPC.Message? {
        return try {
            val sd = SerializedData(bytes)
            val constructor = sd.readInt32(false)
            val msg = TLRPC.Message.TLdeserialize(sd, constructor, false)
            if (msg != null) {
                msg.readAttachPath(sd, UserConfig.getInstance(currentAccount).getClientUserId())
            }
            sd.cleanup()
            msg
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: deserializeMessage failed", e)
            null
        }
    }

    private fun serializeEntities(entities: ArrayList<TLRPC.MessageEntity>?): ByteArray? {
        if (entities == null || entities.isEmpty()) return null
        return try {
            var totalSize = 4
            for (e in entities) {
                totalSize += e.getObjectSize()
            }
            val sd = SerializedData(totalSize)
            sd.writeInt32(entities.size)
            for (e in entities) {
                e.serializeToStream(sd)
            }
            val bytes = sd.toByteArray()
            sd.cleanup()
            bytes
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: serializeEntities failed", e)
            null
        }
    }

    private fun deserializeEntities(bytes: ByteArray?): ArrayList<TLRPC.MessageEntity> {
        val result = ArrayList<TLRPC.MessageEntity>()
        if (bytes == null || bytes.size < 4) return result
        try {
            val sd = SerializedData(bytes)
            val count = sd.readInt32(false)
            if (count in 1..2048) {
                for (i in 0 until count) {
                    val constructor = sd.readInt32(false)
                    val entity = TLRPC.MessageEntity.TLdeserialize(sd, constructor, false)
                    if (entity != null) {
                        result.add(entity)
                    }
                }
            }
            sd.cleanup()
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryController: deserializeEntities failed", e)
        }
        return result
    }

    private fun bytesEqual(a: ByteArray?, b: ByteArray?): Boolean {
        if (a == null && b == null) return true
        if (a == null || b == null) return false
        return a.contentEquals(b)
    }

    private fun fileSizeSafe(file: File): Long = if (file.exists()) file.length() else 0L

    private fun computeDirectorySize(dir: File): Long {
        if (!dir.exists() || !dir.isDirectory) return 0L
        var sum = 0L
        dir.listFiles()?.forEach { if (it.isFile) sum += it.length() }
        return sum
    }

    private class HistoryDbHelper(context: Context, dbName: String) :
        SQLiteOpenHelper(context, dbName, null, DB_VERSION) {

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS deleted_messages (
                    dialog_id INTEGER NOT NULL,
                    msg_id INTEGER NOT NULL,
                    deleted_at INTEGER NOT NULL,
                    msg_date INTEGER NOT NULL,
                    sender_id INTEGER NOT NULL,
                    preview_text TEXT,
                    media_tag TEXT,
                    media_path TEXT,
                    is_view_once INTEGER NOT NULL DEFAULT 0,
                    msg_blob BLOB,
                    PRIMARY KEY (dialog_id, msg_id)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_deleted_dialog_msg ON deleted_messages(dialog_id, msg_id DESC)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_deleted_at ON deleted_messages(deleted_at DESC)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS edit_history (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    dialog_id INTEGER NOT NULL,
                    msg_id INTEGER NOT NULL,
                    edit_date INTEGER NOT NULL,
                    saved_at INTEGER NOT NULL,
                    sender_id INTEGER NOT NULL DEFAULT 0,
                    text TEXT NOT NULL,
                    media_tag TEXT,
                    media_path TEXT,
                    entities_blob BLOB,
                    msg_blob BLOB,
                    change_flags INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_edit_dialog_msg ON edit_history(dialog_id, msg_id, id DESC)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_edit_saved_at ON edit_history(saved_at DESC)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            onCreate(db)
            if (oldVersion < 2) {
                ensureColumnExists(db, "deleted_messages", "media_path", "TEXT")
                ensureColumnExists(db, "edit_history", "sender_id", "INTEGER NOT NULL DEFAULT 0")
                ensureColumnExists(db, "edit_history", "entities_blob", "BLOB")
                ensureColumnExists(db, "edit_history", "msg_blob", "BLOB")
                ensureColumnExists(db, "edit_history", "change_flags", "INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion < 3) {
                ensureColumnExists(db, "deleted_messages", "is_view_once", "INTEGER NOT NULL DEFAULT 0")
                ensureColumnExists(db, "edit_history", "media_path", "TEXT")
            }
        }

        private fun ensureColumnExists(db: SQLiteDatabase, table: String, column: String, definition: String) {
            var exists = false
            db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                val nameIdx = c.getColumnIndex("name")
                while (c.moveToNext()) {
                    if (nameIdx >= 0 && c.getString(nameIdx) == column) {
                        exists = true
                        break
                    }
                }
            }
            if (!exists) {
                db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
            }
        }
    }

    companion object {
        private const val DB_VERSION = 3
        private const val PRUNE_INTERVAL_MS = 6L * 3600L * 1000L
        private const val MAX_PRESERVED_FILE_BYTES = 50L * 1024L * 1024L
        private const val MAX_PRESERVED_DIR_BYTES = 500L * 1024L * 1024L

        const val CHANGE_TEXT = 1
        const val CHANGE_MEDIA = 2
        const val CHANGE_ENTITIES = 4
        const val CHANGE_LINKS = 8

        const val EVENT_DELETED = 0
        const val EVENT_VIEW_ONCE = 1
        const val EVENT_EDITED = 2

        const val FILTER_ALL = 0
        const val FILTER_DELETED = 1
        const val FILTER_VIEW_ONCE = 2
        const val FILTER_EDITED = 3

        private val instances = arrayOfNulls<IBagramHistoryController>(UserConfig.MAX_ACCOUNT_COUNT)

        @JvmStatic
        @Synchronized
        fun getInstance(currentAccount: Int): IBagramHistoryController {
            val safe = currentAccount
                .takeIf { it in 0 until UserConfig.MAX_ACCOUNT_COUNT }
                ?: UserConfig.selectedAccount.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
            return instances[safe] ?: IBagramHistoryController(safe).also { instances[safe] = it }
        }

        @JvmStatic
        fun isSecretOrViewOnceMedia(message: TLRPC.Message?): Boolean {
            if (message == null) return false
            if (message.ttl == 0x7FFFFFFF || (message.ttl > 0 && message.ttl <= 60)) return true
            val media = message.media ?: return false
            return media.ttl_seconds == 0x7FFFFFFF || (media.ttl_seconds > 0 && media.ttl_seconds <= 60)
        }

        @JvmStatic
        fun isExpiredSecretMedia(message: TLRPC.Message?): Boolean {
            val media = message?.media ?: return false
            if (media.ttl_seconds == 0) return false
            return media.photo is TLRPC.TL_photoEmpty || media.document is TLRPC.TL_documentEmpty
        }

        private fun clearSecretTtl(message: TLRPC.Message) {
            message.ttl = 0
            message.destroyTime = 0
            message.destroyTimeMillis = 0L
            message.media?.let { m ->
                m.ttl_seconds = 0
                m.flags = m.flags and 4.inv()
            }
        }

        @JvmStatic
        fun extractMessageText(message: TLRPC.Message?): String {
            if (message == null) return ""
            return message.message.orEmpty()
        }

        @JvmStatic
        fun extractMediaTag(message: TLRPC.Message?): String {
            val media = message?.media ?: return ""
            if (media is TLRPC.TL_messageMediaEmpty || media is TLRPC.TL_messageMediaWebPage) {
                return ""
            }
            return when {
                media is TLRPC.TL_messageMediaPhoto -> LocaleController.getString(R.string.AttachPhoto)
                media is TLRPC.TL_messageMediaGeo || media is TLRPC.TL_messageMediaGeoLive || media is TLRPC.TL_messageMediaVenue ->
                    LocaleController.getString(R.string.AttachLocation)
                media is TLRPC.TL_messageMediaContact -> LocaleController.getString(R.string.AttachContact)
                media is TLRPC.TL_messageMediaPoll -> LocaleController.getString(R.string.Poll)
                media is TLRPC.TL_messageMediaDice -> media.emoticon.orEmpty()
                media is TLRPC.TL_messageMediaDocument -> {
                    val doc = media.document
                    when {
                        MessageObject.isStickerDocument(doc) || MessageObject.isAnimatedStickerDocument(doc, true) ->
                            LocaleController.getString(R.string.AttachSticker)
                        MessageObject.isGifDocument(doc) -> LocaleController.getString(R.string.AttachGif)
                        MessageObject.isRoundVideoDocument(doc) -> LocaleController.getString(R.string.AttachRound)
                        MessageObject.isVoiceDocument(doc) -> LocaleController.getString(R.string.AttachAudio)
                        MessageObject.isVideoDocument(doc) -> LocaleController.getString(R.string.AttachVideo)
                        MessageObject.isMusicDocument(doc) -> LocaleController.getString(R.string.AttachMusic)
                        else -> {
                            val fileName = FileLoader.getDocumentFileName(doc)
                            if (!TextUtils.isEmpty(fileName)) fileName else LocaleController.getString(R.string.AttachDocument)
                        }
                    }
                }
                else -> ""
            }
        }

        private fun isMediaActuallyChanged(oldMsg: TLRPC.Message, newMsg: TLRPC.Message): Boolean {
            val oldPhoto = MessageObject.getPhoto(oldMsg)
            val newPhoto = MessageObject.getPhoto(newMsg)
            if ((oldPhoto == null) != (newPhoto == null)) return true
            if (oldPhoto != null && newPhoto != null && oldPhoto.id != newPhoto.id) return true

            val oldDoc = MessageObject.getDocument(oldMsg)
            val newDoc = MessageObject.getDocument(newMsg)
            if ((oldDoc == null) != (newDoc == null)) return true
            if (oldDoc != null && newDoc != null && oldDoc.id != newDoc.id) return true

            return false
        }

        private fun areEntitiesEqual(
            oldList: ArrayList<TLRPC.MessageEntity>?,
            newList: ArrayList<TLRPC.MessageEntity>?,
        ): Boolean {
            val a = oldList ?: emptyList()
            val b = newList ?: emptyList()
            if (a.size != b.size) return false
            for (i in a.indices) {
                val e1 = a[i]
                val e2 = b[i]
                if (e1.javaClass != e2.javaClass) return false
                if (e1.offset != e2.offset || e1.length != e2.length) return false
                if (e1.url.orEmpty() != e2.url.orEmpty()) return false
                if (e1.language.orEmpty() != e2.language.orEmpty()) return false
                if (e1 is TLRPC.TL_messageEntityCustomEmoji && e2 is TLRPC.TL_messageEntityCustomEmoji) {
                    if (e1.document_id != e2.document_id) return false
                }
            }
            return true
        }

        fun extractUrls(entities: List<TLRPC.MessageEntity>?, text: String): List<LinkEntry> {
            if (entities.isNullOrEmpty()) return emptyList()
            val list = ArrayList<LinkEntry>()
            for (e in entities) {
                if (e is TLRPC.TL_messageEntityTextUrl && !TextUtils.isEmpty(e.url)) {
                    val start = e.offset.coerceIn(0, text.length)
                    val end = (e.offset + e.length).coerceIn(start, text.length)
                    val anchor = text.substring(start, end).trim()
                    list.add(LinkEntry(anchor = anchor, url = e.url.trim()))
                }
            }
            return list
        }

        fun describeEntityDiff(
            oldEntities: List<TLRPC.MessageEntity>?,
            oldText: String,
            newEntities: List<TLRPC.MessageEntity>?,
            newText: String,
        ): EntityDiffSummary {
            val oldLinks = extractUrls(oldEntities, oldText)
            val newLinks = extractUrls(newEntities, newText)
            val changedLinks = ArrayList<Pair<LinkEntry, LinkEntry>>()
            val remainingOld = ArrayList(oldLinks)
            val remainingNew = ArrayList(newLinks)

            val exactOldIter = remainingOld.iterator()
            while (exactOldIter.hasNext()) {
                val o = exactOldIter.next()
                val idx = remainingNew.indexOf(o)
                if (idx >= 0) {
                    exactOldIter.remove()
                    remainingNew.removeAt(idx)
                }
            }
            val oldIter = remainingOld.iterator()
            while (oldIter.hasNext()) {
                val o = oldIter.next()
                if (o.anchor.isNotEmpty()) {
                    val idx = remainingNew.indexOfFirst { it.anchor == o.anchor && it.url != o.url }
                    if (idx >= 0) {
                        val n = remainingNew.removeAt(idx)
                        oldIter.remove()
                        changedLinks.add(o to n)
                    }
                }
            }

            val oldStyles = countEntityStyles(oldEntities)
            val newStyles = countEntityStyles(newEntities)
            val addedStyles = ArrayList<String>()
            val removedStyles = ArrayList<String>()
            val allKeys = LinkedHashSet<Int>().apply {
                addAll(oldStyles.keys)
                addAll(newStyles.keys)
            }
            for (styleRes in allKeys) {
                val oCnt = oldStyles[styleRes] ?: 0
                val nCnt = newStyles[styleRes] ?: 0
                if (nCnt > oCnt) addedStyles.add(LocaleController.getString(styleRes))
                else if (nCnt < oCnt) removedStyles.add(LocaleController.getString(styleRes))
            }

            return EntityDiffSummary(
                addedLinks = remainingNew,
                removedLinks = remainingOld,
                changedLinks = changedLinks,
                addedStyleNames = addedStyles,
                removedStyleNames = removedStyles,
            )
        }

        private fun countEntityStyles(entities: List<TLRPC.MessageEntity>?): Map<Int, Int> {
            if (entities.isNullOrEmpty()) return emptyMap()
            val map = LinkedHashMap<Int, Int>()
            for (e in entities) {
                val key = when (e) {
                    is TLRPC.TL_messageEntityBold -> R.string.Bold
                    is TLRPC.TL_messageEntityItalic -> R.string.Italic
                    is TLRPC.TL_messageEntityUnderline -> R.string.Underline
                    is TLRPC.TL_messageEntityStrike -> R.string.Strike
                    is TLRPC.TL_messageEntitySpoiler -> R.string.Spoiler
                    is TLRPC.TL_messageEntityCode, is TLRPC.TL_messageEntityPre -> R.string.Mono
                    is TLRPC.TL_messageEntityBlockquote -> R.string.Quote
                    is TLRPC.TL_messageEntityTextUrl -> R.string.CreateLink
                    else -> 0
                }
                if (key != 0) {
                    map[key] = (map[key] ?: 0) + 1
                }
            }
            return map
        }

        @JvmStatic
        fun isValidMessageId(dialogId: Long, messageId: Int): Boolean =
            dialogId != 0L && (messageId > 0 || (messageId != 0 && DialogObject.isEncryptedDialog(dialogId)))
    }
}
