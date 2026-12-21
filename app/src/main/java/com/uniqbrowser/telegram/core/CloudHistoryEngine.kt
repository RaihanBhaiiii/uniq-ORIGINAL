package com.uniqbrowser.telegram.core

import kotlinx.coroutines.CancellationException
import java.security.SecureRandom

/**
 * Telegram cloud history sync engine.
 *
 * Separates the sync logic from TDLib and Android so every rule - encryption,
 * batching, incremental sync, persistent upload queue, retries, FLOOD_WAIT,
 * manifest recovery and duplicate-safe restore - is unit tested on the JVM.
 */
class CloudHistoryEngine(
    private val backend: VaultBackend,
    private val history: HistoryRepository,
    private val kv: KvStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val sleep: (Long) -> Unit = { ms -> if (ms > 0) Thread.sleep(ms) },
    private val batchSize: Int = 100,
    private val maxRows: Int = 1000,
    private val keyIterations: Int = VaultCrypto.PBKDF2_ITERATIONS
) {
    data class SetupResult(
        val success: Boolean,
        val alreadyInitialized: Boolean = false,
        val dataKey: ByteArray? = null,
        val vault: VaultInfo? = null,
        val error: String = ""
    )

    data class UnlockResult(
        val success: Boolean,
        val dataKey: ByteArray? = null,
        val envelopes: List<VaultCrypto.KeyEnvelope> = emptyList(),
        val error: String = ""
    )

    data class SyncResult(
        val success: Boolean,
        val uploadedBatches: Int = 0,
        val uploadedRecords: Int = 0,
        val pendingBatches: Int = 0,
        val manifestRevision: Int = 0,
        val totalBatches: Int = 0,
        val totalRecords: Int = 0,
        val nothingToSync: Boolean = false,
        val error: String = "",
        val retryable: Boolean = false
    )

    data class RestoreResult(
        val success: Boolean,
        val added: Int = 0,
        val skippedExisting: Int = 0,
        val skippedInvalid: Int = 0,
        val batchesRestored: Int = 0,
        val failedBatches: Int = 0,
        val totalBatches: Int = 0,
        val manifestSource: String = "",
        val error: String = ""
    )

    private val queueStorage = object : SyncQueue.QueueStorage {
        override fun load(): String? = kv.getString(KEY_QUEUE)
        override fun save(json: String) {
            kv.putString(KEY_QUEUE, json)
        }
    }

    // ---- Vault setup and unlock ---------------------------------------------

    /**
     * Creates the vault key the first time. If a key envelope already exists on
     * Telegram it is never overwritten - the user must restore/unlock instead.
     */
    suspend fun initializeVault(password: CharArray): SetupResult {
        if (password.size < MIN_PASSWORD_LENGTH) {
            return SetupResult(false, error = "Master password must be at least $MIN_PASSWORD_LENGTH characters")
        }
        return try {
            val vault = withRetry { backend.ensureVault() }
            val messages = withRetry { backend.listMessages() }
            val existing = messages.filter { it.text.startsWith(VaultMarkers.KEY_PREFIX) }
            if (existing.isNotEmpty()) {
                return SetupResult(
                    success = false,
                    alreadyInitialized = true,
                    vault = vault,
                    error = "A master password is already set for this Telegram vault"
                )
            }
            val dataKey = VaultCrypto.newDataKey(random)
            val envelope = VaultCrypto.wrapDataKey(dataKey, password, keyIterations, random)
            val keyText = VaultMarkers.KEY_PREFIX + VaultCrypto.keyEnvelopeToJson(envelope)
            val keyMessageId = withRetry { backend.sendText(keyText) }
            kv.putString(KEY_KEY_MESSAGE, keyMessageId.toString())
            val manifest = BackupManifest(updatedAt = now())
            val uploaded = uploadManifest(dataKey, manifest)
            kv.putString(KEY_VAULT_CHAT, vault.chatId.toString())
            kv.putString(KEY_VAULT_TITLE, vault.title)
            SetupResult(true, dataKey = dataKey, vault = vault)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            SetupResult(false, error = friendlyError(e))
        }
    }

    /** Unlocks the vault with the master password by trying every key envelope. */
    suspend fun unlockVault(password: CharArray): UnlockResult {
        return try {
            val messages = withRetry { backend.listMessages() }
            val envelopes = messages
                .filter { it.text.startsWith(VaultMarkers.KEY_PREFIX) }
                .sortedWith(compareByDescending<VaultMessage> { it.dateSeconds }.thenByDescending { it.messageId })
                .mapNotNull { message ->
                    VaultCrypto.keyEnvelopeFromJson(message.text.removePrefix(VaultMarkers.KEY_PREFIX))
                }
            if (envelopes.isEmpty()) {
                return UnlockResult(false, error = "No Telegram vault key was found. Connect and set up the vault first.")
            }
            for (envelope in envelopes) {
                val key = VaultCrypto.unwrapDataKey(envelope, password)
                if (key != null) return UnlockResult(true, dataKey = key, envelopes = envelopes)
            }
            UnlockResult(false, envelopes = envelopes, error = "Wrong master password")
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            UnlockResult(false, error = friendlyError(e))
        }
    }

    /**
     * Re-wraps the existing data key with a new master password, then removes the
     * old key envelopes. Uploading first means a network failure never locks the
     * user out of their data.
     */
    suspend fun changeMasterPassword(dataKey: ByteArray, newPassword: CharArray): Boolean {
        if (newPassword.size < MIN_PASSWORD_LENGTH) return false
        return try {
            val messages = withRetry { backend.listMessages() }
            val oldKeyMessages = messages.filter { it.text.startsWith(VaultMarkers.KEY_PREFIX) }
            val envelope = VaultCrypto.wrapDataKey(dataKey, newPassword, keyIterations, random)
            val newId = withRetry {
                backend.sendText(VaultMarkers.KEY_PREFIX + VaultCrypto.keyEnvelopeToJson(envelope))
            }
            val oldIds = oldKeyMessages.map { it.messageId }
            if (oldIds.isNotEmpty()) {
                runCatching { backend.deleteMessages(oldIds) }
            }
            kv.putString(KEY_KEY_MESSAGE, newId.toString())
            true
        } catch (_: Throwable) {
            false
        }
    }

    // ---- Synchronization -----------------------------------------------------

    /**
     * Uploads every new history row in encrypted, compressed batches.
     * Pending batches from earlier interrupted runs are retried first.
     */
    suspend fun syncBatch(dataKey: ByteArray, force: Boolean = false): SyncResult {
        if (dataKey.size != VaultCrypto.KEY_BYTES) {
            return SyncResult(false, error = "Vault is locked")
        }
        return try {
            val vault = withRetry { backend.ensureVault() }
            kv.putString(KEY_VAULT_CHAT, vault.chatId.toString())
            kv.putString(KEY_VAULT_TITLE, vault.title)
            val queue = SyncQueue(queueStorage)
            var manifest = loadManifest(dataKey) ?: cachedManifest() ?: BackupManifest(updatedAt = now())
            val fingerprints = loadFingerprints().toMutableSet()
            var uploadedBatches = 0
            var uploadedRecords = 0
            var anyChange = false
            var lastError = ""
            var retryable = false

            // Reuse messages already in the vault so an interrupted retry cannot duplicate.
            var remoteBatches = withRetry { backend.listMessages() }
                .filter { it.isDocument && (it.caption.startsWith(VaultMarkers.BATCH_PREFIX) || it.fileName.startsWith(VaultMarkers.BATCH_FILE_PREFIX)) }
                .associateBy { batchIdOf(it) }

            suspend fun uploadItem(item: SyncQueue.Item, isRetry: Boolean): Boolean {
                val fileName = VaultMarkers.BATCH_FILE_PREFIX + item.batchId + VaultMarkers.ENCRYPTED_SUFFIX
                val caption = VaultMarkers.BATCH_PREFIX + item.batchId
                var attempt = 1
                while (true) {
                    try {
                        // Before a retry, look for the batch again: the previous attempt
                        // may have reached Telegram even though the reply was lost.
                        if (attempt > 1) {
                            remoteBatches = backend.listMessages()
                                .filter { it.isDocument && (it.caption.startsWith(VaultMarkers.BATCH_PREFIX) || it.fileName.startsWith(VaultMarkers.BATCH_FILE_PREFIX)) }
                                .associateBy { batchIdOf(it) }
                        }
                        val existing = remoteBatches[item.batchId]
                        val (messageId, encryptedSize, sha) = if (existing != null && existing.messageId != 0L) {
                            // The previous attempt already delivered this batch; just index it.
                            Triple(existing.messageId, 0, "")
                        } else {
                            val payload = BatchPayload(item.createdAt, item.records).toJson().toByteArray(Charsets.UTF_8)
                            val encrypted = VaultCrypto.encrypt(payload, dataKey, random)
                            val sha = VaultCrypto.sha256Hex(encrypted)
                            val id = backend.uploadDocument(fileName, caption, encrypted)
                            Triple(id, encrypted.size, sha)
                        }
                        val batch = BackupBatch(
                            id = item.batchId,
                            messageId = messageId,
                            createdAt = item.createdAt,
                            recordCount = item.records.size,
                            sha256 = sha,
                            sizeBytes = encryptedSize,
                            fileName = fileName
                        )
                        manifest = manifest.withBatch(batch, now())
                        queue.remove(item.batchId)
                        item.records.forEach { fingerprints.add(it.fingerprint()) }
                        uploadedBatches++
                        uploadedRecords += item.records.size
                        anyChange = true
                        return true
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        val errorText = friendlyError(e)
                        if (attempt < retryPolicy.maxAttempts && retryPolicy.shouldRetry(attempt, e)) {
                            sleep(retryPolicy.delayMs(attempt, e, random))
                            attempt++
                            continue
                        }
                        val delay = retryPolicy.delayMs(attempt, e, random)
                        queue.markFailed(item.batchId, now(), delay, errorText)
                        lastError = errorText
                        retryable = e is TelegramException && e.isRetryable
                        return false
                    }
                }
            }

            // 1. Retry queued uploads that are due.
            for (item in queue.due(now(), force)) {
                if (!uploadItem(item, isRetry = true)) break
            }
            if (lastError.isNotBlank()) {
                saveFingerprints(fingerprints)
                return SyncResult(
                    success = false,
                    uploadedBatches = uploadedBatches,
                    uploadedRecords = uploadedRecords,
                    pendingBatches = queue.size(),
                    manifestRevision = manifest.indexRevision,
                    totalBatches = manifest.batches.size,
                    totalRecords = manifest.totalRecords(),
                    error = lastError,
                    retryable = retryable
                )
            }

            // 2. Collect new history rows and upload them in batches. Rows waiting in
            // the persistent queue are excluded so a pending batch is never duplicated.
            val pendingFingerprints = HashSet<String>()
            queue.items().forEach { item -> item.records.forEach { pendingFingerprints.add(it.fingerprint()) } }
            val rows = history.loadAll()
                .filter { it.isValidForSync() }
                .filterNot { fingerprints.contains(it.fingerprint()) || pendingFingerprints.contains(it.fingerprint()) }
                .take(maxRows)
            val chunks = rows.chunked(batchSize.coerceAtLeast(1))
            for (chunk in chunks) {
                val batchId = newBatchId()
                val item = SyncQueue.Item(batchId = batchId, createdAt = now(), records = chunk)
                queue.enqueue(item)
                if (!uploadItem(item, isRetry = false)) break
            }
            if (lastError.isNotBlank()) {
                saveFingerprints(fingerprints)
                return SyncResult(
                    success = false,
                    uploadedBatches = uploadedBatches,
                    uploadedRecords = uploadedRecords,
                    pendingBatches = queue.size(),
                    manifestRevision = manifest.indexRevision,
                    totalBatches = manifest.batches.size,
                    totalRecords = manifest.totalRecords(),
                    error = lastError,
                    retryable = retryable
                )
            }

            if (!anyChange) {
                // Nothing new to upload: do not write another manifest. Queued batches
                // that are still in backoff stay in the persistent queue.
                saveFingerprints(fingerprints)
                val current = cachedManifest() ?: manifest
                return SyncResult(
                    success = true,
                    nothingToSync = true,
                    uploadedBatches = 0,
                    uploadedRecords = 0,
                    pendingBatches = queue.size(),
                    manifestRevision = current.indexRevision,
                    totalBatches = current.batches.size,
                    totalRecords = current.totalRecords()
                )
            }

            uploadManifest(dataKey, manifest)
            saveFingerprints(fingerprints)
            kv.putString(KEY_LAST_SYNC, now().toString())
            SyncResult(
                success = true,
                uploadedBatches = uploadedBatches,
                uploadedRecords = uploadedRecords,
                pendingBatches = queue.size(),
                manifestRevision = manifest.indexRevision,
                totalBatches = manifest.batches.size,
                totalRecords = manifest.totalRecords()
            )
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            val queue = SyncQueue(queueStorage)
            SyncResult(
                success = false,
                pendingBatches = queue.size(),
                error = friendlyError(e),
                retryable = e is TelegramException && e.isRetryable
            )
        }
    }

    // ---- Restoration ---------------------------------------------------------

    /**
     * Downloads and decrypts every backup, merging history without overwriting
     * existing local rows. Missing or corrupt batches are skipped and reported.
     */
    suspend fun restoreAll(
        masterPassword: CharArray,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): RestoreResult {
        return try {
            onProgress(2, "Looking for your Telegram vault\u2026")
            val unlock = unlockVault(masterPassword)
            if (!unlock.success || unlock.dataKey == null) {
                return RestoreResult(false, error = unlock.error.ifBlank { "Could not unlock the vault" })
            }
            val dataKey = unlock.dataKey
            onProgress(10, "Reading backup index\u2026")
            val messages = withRetry { backend.listMessages() }
            val discovered = discoverManifest(dataKey, messages)
            val manifest: BackupManifest
            val source: String
            if (discovered != null) {
                manifest = discovered.first
                source = discovered.second
            } else {
                // Recovery path: rebuild the batch list from the vault messages.
                val rebuilt = rebuildManifestFromMessages(messages)
                if (rebuilt.batches.isEmpty()) {
                    return RestoreResult(false, error = "No readable backups were found in the Telegram vault")
                }
                manifest = rebuilt
                source = "rebuilt"
            }
            val batches = manifest.batches
                .filter { it.messageId != 0L && it.fileName.isNotBlank() }
                .distinctBy { it.id }
                .sortedBy { it.createdAt }
            if (batches.isEmpty()) {
                return RestoreResult(false, totalBatches = 0, manifestSource = source, error = "The backup index is empty")
            }
            var added = 0
            var skippedExisting = 0
            var skippedInvalid = 0
            var restored = 0
            var failed = 0
            var lastError = ""
            batches.forEachIndexed { index, batch ->
                val percent = 10 + ((index.toFloat() / batches.size) * 88f).toInt()
                onProgress(percent, "Restoring batch ${index + 1} of ${batches.size}\u2026")
                val result = restoreBatch(dataKey, batch)
                when {
                    result.error != null -> {
                        failed++
                        lastError = result.error
                    }
                    else -> {
                        val merge = history.mergeMissing(result.records)
                        added += merge.added
                        skippedExisting += merge.skippedExisting
                        skippedInvalid += merge.skippedInvalid
                        restored++
                    }
                }
            }
            kv.putString(KEY_LAST_RESTORE, now().toString())
            onProgress(100, "Restore complete")
            RestoreResult(
                success = restored > 0 || failed == 0,
                added = added,
                skippedExisting = skippedExisting,
                skippedInvalid = skippedInvalid,
                batchesRestored = restored,
                failedBatches = failed,
                totalBatches = batches.size,
                manifestSource = source,
                error = if (restored == 0 && failed > 0) {
                    "All batches failed: " + lastError.ifBlank { "corrupted or missing backups" }
                } else if (failed > 0) {
                    "$failed of ${batches.size} batches could not be restored"
                } else ""
            )
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            RestoreResult(false, error = friendlyError(e))
        }
    }

    private data class BatchRestore(val records: List<HistoryRecord>, val error: String?)

    private suspend fun restoreBatch(dataKey: ByteArray, batch: BackupBatch): BatchRestore {
        return try {
            val bytes = backend.downloadDocument(batch.messageId)
                ?: return BatchRestore(emptyList(), "missing backup ${batch.id}")
            if (bytes.isEmpty()) return BatchRestore(emptyList(), "empty backup ${batch.id}")
            val expected = batch.sha256
            if (expected.isNotBlank() && VaultCrypto.sha256Hex(bytes) != expected) {
                return BatchRestore(emptyList(), "checksum mismatch for ${batch.id}")
            }
            val plain = VaultCrypto.decrypt(bytes, dataKey)
                ?: return BatchRestore(emptyList(), "could not decrypt ${batch.id}")
            val payload = BatchPayload.parse(String(plain, Charsets.UTF_8))
                ?: return BatchRestore(emptyList(), "corrupted backup ${batch.id}")
            BatchRestore(payload.records, null)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            BatchRestore(emptyList(), friendlyError(e))
        }
    }

    // ---- Manifest helpers ----------------------------------------------------

    /** Reads the latest manifest from Telegram, preferring the pinned index. */
    suspend fun loadManifest(dataKey: ByteArray): BackupManifest? {
        val messages = withRetry { backend.listMessages() }
        return discoverManifest(dataKey, messages)?.first
    }

    private suspend fun discoverManifest(
        dataKey: ByteArray,
        messages: List<VaultMessage>
    ): Pair<BackupManifest, String>? {
        val candidates = messages
            .filter { it.isDocument && (it.caption.startsWith(VaultMarkers.MANIFEST_PREFIX) || it.fileName.startsWith(VaultMarkers.MANIFEST_FILE_PREFIX)) }
            .sortedWith(compareByDescending<VaultMessage> { it.dateSeconds }.thenByDescending { it.messageId })
        val pinned = runCatching { backend.getPinnedMessage() }.getOrNull()
        val ordered = ArrayList<VaultMessage>()
        if (pinned != null && pinned.isDocument &&
            (pinned.caption.startsWith(VaultMarkers.MANIFEST_PREFIX) || pinned.fileName.startsWith(VaultMarkers.MANIFEST_FILE_PREFIX))
        ) {
            ordered.add(pinned)
        }
        candidates.forEach { candidate ->
            if (ordered.none { existing -> existing.messageId == candidate.messageId }) {
                ordered.add(candidate)
            }
        }
        for ((position, message) in ordered.withIndex()) {
            val manifest = downloadAndParseManifest(dataKey, message.messageId)
            if (manifest != null) {
                cacheManifest(manifest)
                return manifest to if (position == 0 && pinned?.messageId == message.messageId) "pinned" else "scanned"
            }
        }
        return null
    }

    private suspend fun downloadAndParseManifest(dataKey: ByteArray, messageId: Long): BackupManifest? {
        return try {
            val bytes = backend.downloadDocument(messageId) ?: return null
            val plain = VaultCrypto.decrypt(bytes, dataKey) ?: return null
            BackupManifest.parse(String(plain, Charsets.UTF_8))
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            null
        }
    }

    private fun rebuildManifestFromMessages(messages: List<VaultMessage>): BackupManifest {
        val batches = messages
            .filter { it.isDocument && (it.caption.startsWith(VaultMarkers.BATCH_PREFIX) || it.fileName.startsWith(VaultMarkers.BATCH_FILE_PREFIX)) }
            .map { message ->
                val id = batchIdOf(message)
                BackupBatch(
                    id = id,
                    messageId = message.messageId,
                    createdAt = message.dateSeconds * 1000L,
                    recordCount = 0,
                    sha256 = "",
                    sizeBytes = 0,
                    fileName = message.fileName,
                    formatVersion = 1
                )
            }
            .filter { it.id.isNotBlank() }
            .distinctBy { it.id }
        return BackupManifest(updatedAt = now(), indexRevision = 0, batches = batches)
    }

    private suspend fun uploadManifest(dataKey: ByteArray, manifest: BackupManifest): Long {
        val revision = manifest.indexRevision.coerceAtLeast(0)
        val json = manifest.toJson().toByteArray(Charsets.UTF_8)
        val encrypted = VaultCrypto.encrypt(json, dataKey, random)
        val fileName = VaultMarkers.MANIFEST_FILE_PREFIX + revision + VaultMarkers.ENCRYPTED_SUFFIX
        val caption = VaultMarkers.MANIFEST_PREFIX + revision
        val messageId = backend.uploadDocument(fileName, caption, encrypted)
        runCatching { backend.pinMessage(messageId) }
        cacheManifest(manifest)
        return messageId
    }

    private fun batchIdOf(message: VaultMessage): String {
        if (message.caption.startsWith(VaultMarkers.BATCH_PREFIX)) {
            return message.caption.removePrefix(VaultMarkers.BATCH_PREFIX).trim()
        }
        var name = message.fileName
        if (name.startsWith(VaultMarkers.BATCH_FILE_PREFIX)) name = name.removePrefix(VaultMarkers.BATCH_FILE_PREFIX)
        if (name.endsWith(VaultMarkers.ENCRYPTED_SUFFIX)) name = name.removeSuffix(VaultMarkers.ENCRYPTED_SUFFIX)
        return name
    }

    // ---- Local state ---------------------------------------------------------

    fun cachedManifest(): BackupManifest? = kv.getString(KEY_MANIFEST)?.let { BackupManifest.parse(it) }

    fun localStats(): Stats {
        val manifest = cachedManifest()
        return Stats(
            lastSyncAt = kv.getString(KEY_LAST_SYNC)?.toLongOrNull() ?: 0L,
            lastRestoreAt = kv.getString(KEY_LAST_RESTORE)?.toLongOrNull() ?: 0L,
            batchCount = manifest?.batches?.size ?: 0,
            recordCount = manifest?.totalRecords() ?: 0,
            pendingBatches = SyncQueue(queueStorage).size(),
            vaultTitle = kv.getString(KEY_VAULT_TITLE).orEmpty(),
            vaultChatId = kv.getString(KEY_VAULT_CHAT)?.toLongOrNull() ?: 0L
        )
    }

    data class Stats(
        val lastSyncAt: Long = 0L,
        val lastRestoreAt: Long = 0L,
        val batchCount: Int = 0,
        val recordCount: Int = 0,
        val pendingBatches: Int = 0,
        val vaultTitle: String = "",
        val vaultChatId: Long = 0L
    )

    private fun saveFingerprints(keys: Set<String>) {
        val trimmed = if (keys.size > MAX_FINGERPRINTS) {
            keys.toList().takeLast(MAX_FINGERPRINTS).toSet()
        } else keys
        kv.putString(KEY_SYNCED, trimmed.joinToString("\n"))
    }

    private fun loadFingerprints(): Set<String> {
        val raw = kv.getString(KEY_SYNCED) ?: return emptySet()
        if (raw.isBlank()) return emptySet()
        return raw.split('\n').filter { it.isNotBlank() }.toSet()
    }

    private fun cacheManifest(manifest: BackupManifest) {
        kv.putString(KEY_MANIFEST, manifest.toJson())
    }

    private fun newBatchId(): String {
        val suffix = VaultCrypto.randomBytes(4, random).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return "b-" + now() + "-" + suffix
    }

    private suspend fun <T> withRetry(operation: suspend () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return operation()
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                if (!retryPolicy.shouldRetry(attempt, e)) throw e
                sleep(retryPolicy.delayMs(attempt, e, random))
                attempt++
            }
        }
    }

    private fun friendlyError(e: Throwable): String = when (e) {
        is TelegramException -> when {
            e.isFloodWait -> "Telegram rate limit: retry in ${e.floodWaitSeconds}s"
            else -> e.message ?: "Telegram error ${e.code}"
        }
        else -> e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }

    companion object {
        const val MIN_PASSWORD_LENGTH = 8
        const val MAX_FINGERPRINTS = 10_000
        const val KEY_LAST_SYNC = "tg_last_sync"
        const val KEY_LAST_RESTORE = "tg_last_restore"
        const val KEY_SYNCED = "tg_synced_fingerprints"
        const val KEY_MANIFEST = "tg_manifest_cache"
        const val KEY_QUEUE = "tg_upload_queue"
        const val KEY_VAULT_CHAT = "tg_vault_chat"
        const val KEY_VAULT_TITLE = "tg_vault_title"
        const val KEY_KEY_MESSAGE = "tg_key_message"
    }
}
