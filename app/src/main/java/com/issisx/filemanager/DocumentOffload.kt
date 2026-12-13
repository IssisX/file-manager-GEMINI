package com.issisx.filemanager

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-Cloud-Console-setup verified offload through Android's Storage Access Framework
 * (Google Drive Android DocumentProvider via ACTION_CREATE_DOCUMENT, or external/cloud
 * folder providers via ACTION_OPEN_DOCUMENT_TREE).
 *
 * Guarantees:
 * - Never deletes local originals during transfer.
 * - Computes local SHA-256 while streaming, then reads back the destination Uri stream
 *   to verify exact byte length and SHA-256 integrity before marking a receipt VERIFIED.
 * - Re-verifies both local SHA-256 and remote Uri readability/SHA-256 before any
 *   explicitly approved local original deletion.
 */
class DocumentOffload(
    private val journal: OffloadJournal,
    private val transport: DocumentTransport,
    private val storageAllowed: () -> Boolean = { Environment.isExternalStorageManager() }
) {
    private val cancelled = AtomicBoolean(false)

    companion object {
        const val ACCOUNT_ID = "android_document_picker"
        private const val BUF_SIZE = 256 * 1024

        fun isDocumentReceipt(entry: OffloadJournal.Entry): Boolean =
            entry.account == ACCOUNT_ID || entry.remote.startsWith("content://")

        fun mimeTypeFor(file: File): String {
            val ext = file.extension.lowercase(Locale.ROOT)
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }

        fun providerLabel(uri: Uri): String {
            val auth = uri.authority.orEmpty().lowercase(Locale.ROOT)
            return when {
                auth.contains("com.google.android.apps.docs") -> "Google Drive (Android Picker)"
                auth.contains("com.microsoft.skydrive") -> "OneDrive (Android Picker)"
                auth.contains("com.dropbox") -> "Dropbox (Android Picker)"
                auth.contains("nextcloud") -> "Nextcloud (Android Picker)"
                auth.contains("com.android.externalstorage") -> "External / Device Storage"
                auth.contains("com.android.providers.downloads") -> "Downloads Storage"
                auth.isNotBlank() -> "Document Provider ($auth)"
                else -> "Android Document Picker"
            }
        }

        fun apkSigningSha1(context: Context): String? {
            return try {
                val info = context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
                val signingInfo = info.signingInfo ?: return null
                val sigs = if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners else signingInfo.signingCertificateHistory
                val cert = sigs?.firstOrNull()?.toByteArray() ?: return null
                MessageDigest.getInstance("SHA-1").digest(cert).joinToString(":") { "%02X".format(it) }
            } catch (_: Exception) {
                null
            }
        }
    }

    data class TargetSpec(
        val perFileUris: Map<String, Uri> = emptyMap(),
        val treeUri: Uri? = null,
        val mirrorFolders: Boolean = false
    )

    interface DocumentTransport {
        fun openOutput(uri: Uri): OutputStream
        fun openInput(uri: Uri): InputStream
        fun resolveInTree(treeUri: Uri, relativePath: String, mimeType: String, mirrorFolders: Boolean): Uri
        fun exists(uri: Uri): Boolean
        fun deleteIncomplete(uri: Uri)
    }

    class ContentResolverTransport(private val context: Context) : DocumentTransport {
        private val resolver = context.contentResolver
        private val folderCache = HashMap<String, Uri>()

        override fun openOutput(uri: Uri): OutputStream =
            resolver.openOutputStream(uri) ?: throw IOException("Storage provider did not return a writable stream")

        override fun openInput(uri: Uri): InputStream =
            resolver.openInputStream(uri) ?: throw IOException("Storage provider did not allow reading back saved copy")

        override fun exists(uri: Uri): Boolean {
            return try {
                resolver.query(
                    uri,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                    null,
                    null,
                    null
                )?.use { it.moveToFirst() } == true
            } catch (_: Exception) {
                false
            }
        }

        override fun deleteIncomplete(uri: Uri) {
            try {
                DocumentsContract.deleteDocument(resolver, uri)
            } catch (_: Exception) {
                // Best-effort cleanup for partial destination files; providers without delete leave local source untouched.
            }
        }

        override fun resolveInTree(treeUri: Uri, relativePath: String, mimeType: String, mirrorFolders: Boolean): Uri {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            var currentParentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            val parentRel = if (mirrorFolders) relativePath.substringBeforeLast('/', "") else ""
            if (parentRel.isNotEmpty()) {
                var prefix = ""
                for (segment in parentRel.split('/').filter { it.isNotEmpty() }) {
                    prefix = if (prefix.isEmpty()) segment else "$prefix/$segment"
                    currentParentUri = ensureTreeSubfolder(treeUri, currentParentUri, segment, prefix)
                }
            }
            val fileName = relativePath.substringAfterLast('/')
            findChildInTree(treeUri, currentParentUri, fileName, wantDirectory = false)?.let { existing ->
                return existing
            }
            return DocumentsContract.createDocument(resolver, currentParentUri, mimeType, fileName)
                ?: throw IOException("Could not create '$fileName' in selected destination folder")
        }

        private fun ensureTreeSubfolder(treeUri: Uri, parentDocUri: Uri, name: String, cacheKey: String): Uri {
            folderCache[cacheKey]?.let { return it }
            val existing = findChildInTree(treeUri, parentDocUri, name, wantDirectory = true)
            if (existing != null) {
                folderCache[cacheKey] = existing
                return existing
            }
            val created = DocumentsContract.createDocument(
                resolver,
                parentDocUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                name
            ) ?: throw IOException("Could not create folder '$name' in selected destination")
            folderCache[cacheKey] = created
            return created
        }

        private fun findChildInTree(treeUri: Uri, parentDocUri: Uri, targetName: String, wantDirectory: Boolean): Uri? {
            val parentId = DocumentsContract.getDocumentId(parentDocUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null,
                null,
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val childId = c.getString(0) ?: continue
                    val disp = c.getString(1) ?: continue
                    val mime = c.getString(2).orEmpty()
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    if (disp == targetName && isDir == wantDirectory) {
                        return DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    }
                }
            }
            return null
        }
    }

    fun cancel() {
        cancelled.set(true)
    }

    private fun checkActive() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
    }

    fun transferOne(
        root: File,
        item: Recovery.Item,
        targetUri: Uri,
        createdFromTree: Boolean,
        progress: (Long, Long) -> Unit,
        onStatus: ((String) -> Unit)? = null
    ): OffloadJournal.Entry {
        checkActive()
        val label = providerLabel(targetUri)
        val sourceFile = FileActions.validatedSource(root, item)
        val sourceDigest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        var lastEmit = 0L

        onStatus?.invoke("Copying ${item.file.name} to $label")
        try {
            sourceFile.inputStream().buffered(BUF_SIZE).use { input ->
                transport.openOutput(targetUri).use { out ->
                    val buf = ByteArray(BUF_SIZE)
                    while (true) {
                        checkActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        sourceDigest.update(buf, 0, n)
                        out.write(buf, 0, n)
                        written += n
                        val now = System.nanoTime()
                        if (now - lastEmit >= 120_000_000L || written == item.bytes) {
                            progress(written, item.bytes)
                            lastEmit = now
                        }
                    }
                    out.flush()
                }
            }
        } catch (t: Throwable) {
            if (createdFromTree) transport.deleteIncomplete(targetUri)
            throw t
        }
        require(written == item.bytes) { "Local size changed during copy ($written vs ${item.bytes})" }
        val sourceSha = sourceDigest.digest().joinToString("") { "%02x".format(it) }

        // Read back the written destination Uri to verify byte-for-byte SHA-256 integrity.
        onStatus?.invoke("Verifying SHA-256 on $label · ${item.file.name}")
        val remoteDigest = MessageDigest.getInstance("SHA-256")
        var readBack = 0L
        var lastVerifyEmit = 0L
        transport.openInput(targetUri).buffered(BUF_SIZE).use { input ->
            val buf = ByteArray(BUF_SIZE)
            while (true) {
                checkActive()
                val n = input.read(buf)
                if (n < 0) break
                remoteDigest.update(buf, 0, n)
                readBack += n
                if (item.bytes > 0L) {
                    val now = System.nanoTime()
                    if (now - lastVerifyEmit >= 200_000_000L || readBack == item.bytes) {
                        val pct = ((readBack * 100L) / item.bytes).toInt().coerceIn(0, 100)
                        onStatus?.invoke("Verifying SHA-256 · ${item.file.name} ($pct%)")
                        lastVerifyEmit = now
                    }
                }
            }
        }
        val remoteSha = remoteDigest.digest().joinToString("") { "%02x".format(it) }
        require(readBack == item.bytes && remoteSha.equals(sourceSha, ignoreCase = true)) {
            "Destination SHA-256 or size mismatch ($readBack/${item.bytes} bytes); local original retained"
        }

        // Re-check local source did not change while streaming.
        val postLocalSha = DriveOffload.hash(root, item, { checkActive() }, null)
        require(postLocalSha.equals(sourceSha, ignoreCase = true)) {
            "Local content changed during transfer; local original retained"
        }

        val entry = OffloadJournal.Entry(
            account = ACCOUNT_ID,
            path = item.path,
            bytes = item.bytes,
            modified = item.modified,
            sha = sourceSha,
            remote = targetUri.toString(),
            session = "",
            verified = true,
            removed = false,
            status = OffloadJournal.Status.VERIFIED,
            bytesUploaded = item.bytes,
            lastError = "",
            attempts = 1,
            updatedAt = System.currentTimeMillis(),
            accountEmail = label
        )
        journal.promoteWithSha(entry)
        return entry
    }

    fun transferBatch(
        root: File,
        items: List<Recovery.Item>,
        targets: TargetSpec,
        listener: DriveOffload.BatchListener = object : DriveOffload.BatchListener {}
    ): DriveOffload.BatchResult {
        val unique = items.distinctBy { it.path }
        val sampleUri = targets.treeUri ?: targets.perFileUris.values.firstOrNull()
        val label = sampleUri?.let(::providerLabel) ?: "Android Document Picker"
        val account = DriveOffload.Account(ACCOUNT_ID, label)
        journal.saveAccount(account)
        val queued = journal.enqueueBatch(account, unique)
        val totalBytes = unique.sumOf { it.bytes }
        var completedBytes = 0L
        var attempted = 0
        var verified = 0
        var failed = 0
        var paused = 0
        var wasCancelled = false
        val failures = ArrayList<DriveOffload.BatchItemFailure>()

        for ((index, item) in unique.withIndex()) {
            if (cancelled.get() || Thread.currentThread().isInterrupted || !storageAllowed()) {
                wasCancelled = true
                break
            }
            attempted++
            listener.onItemStage(index, unique.size, item, "Preparing ${item.file.name}")
            try {
                val (targetUri, fromTree) = when {
                    targets.perFileUris[item.path] != null -> targets.perFileUris.getValue(item.path) to false
                    targets.treeUri != null -> transport.resolveInTree(
                        targets.treeUri,
                        item.path,
                        mimeTypeFor(item.file),
                        targets.mirrorFolders
                    ) to true
                    else -> throw IllegalArgumentException("No destination selected for ${item.file.name}")
                }
                transferOne(
                    root = root,
                    item = item,
                    targetUri = targetUri,
                    createdFromTree = fromTree,
                    progress = { sent, total ->
                        listener.onItemProgress(index, unique.size, item, sent, total, completedBytes + sent, totalBytes)
                    },
                    onStatus = { msg -> listener.onItemStage(index, unique.size, item, msg) }
                )
                verified++
                completedBytes += item.bytes
            } catch (_: InterruptedException) {
                wasCancelled = true
                paused++
                val wasInterrupted = Thread.interrupted()
                try {
                    val latest = journal.findByFile(ACCOUNT_ID, item) ?: queued[index]
                    if (!latest.verified && !latest.removed) {
                        journal.save(
                            latest.copy(
                                status = OffloadJournal.Status.PAUSED,
                                bytesUploaded = 0L,
                                lastError = "Paused; pick destination again to transfer",
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }
                } finally {
                    if (wasInterrupted) Thread.currentThread().interrupt()
                }
                break
            } catch (e: Exception) {
                failed++
                val msg = (e.message ?: e.javaClass.simpleName).take(240)
                failures.add(DriveOffload.BatchItemFailure(item.path, msg))
                val latest = journal.findByFile(ACCOUNT_ID, item) ?: queued[index]
                if (!latest.verified && !latest.removed) {
                    journal.save(
                        latest.copy(
                            status = OffloadJournal.Status.FAILED,
                            bytesUploaded = 0L,
                            lastError = msg,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
            }
        }
        return DriveOffload.BatchResult(
            total = unique.size,
            attempted = attempted,
            verified = verified,
            failed = failed,
            paused = paused,
            cancelled = wasCancelled,
            blocker = null,
            failures = failures
        )
    }

    /** Re-verify both local SHA-256 and saved Document Uri SHA-256 before explicitly approved deletion. */
    fun removeVerified(
        root: File,
        item: Recovery.Item,
        entry: OffloadJournal.Entry,
        onStatus: ((String) -> Unit)? = null
    ): FileActions.Change {
        checkActive()
        require(
            entry.verified &&
                !entry.removed &&
                isDocumentReceipt(entry) &&
                entry.path == item.path &&
                entry.bytes == item.bytes &&
                entry.modified == item.modified &&
                entry.sha.matches(Regex("[0-9a-fA-F]{64}"))
        ) { "No matching verified receipt" }

        val localSha = DriveOffload.hash(root, item, { checkActive() }, null)
        require(localSha.equals(entry.sha, ignoreCase = true)) { "Local content changed; original retained" }

        val targetUri = Uri.parse(entry.remote)
        if (!transport.exists(targetUri)) {
            val reason = "Destination copy is missing or permission expired; local original retained"
            journal.save(entry.copy(verified = false, status = OffloadJournal.Status.FAILED, lastError = reason, updatedAt = System.currentTimeMillis()))
            throw DriveOffload.DriveException(DriveOffload.ErrorKind.REMOTE_INVALID, 404, "remoteMissing", reason)
        }

        val digest = MessageDigest.getInstance("SHA-256")
        var readBytes = 0L
        try {
            transport.openInput(targetUri).buffered(BUF_SIZE).use { input ->
                val buf = ByteArray(BUF_SIZE)
                while (true) {
                    checkActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    readBytes += n
                }
            }
        } catch (e: Exception) {
            if (e is InterruptedException) throw e
            val reason = "Cannot read saved destination copy (${e.message ?: e.javaClass.simpleName}); local original retained"
            journal.save(entry.copy(verified = false, status = OffloadJournal.Status.FAILED, lastError = reason, updatedAt = System.currentTimeMillis()))
            throw DriveOffload.DriveException(DriveOffload.ErrorKind.REMOTE_INVALID, 403, "remoteUnreadable", reason, cause = e)
        }
        val remoteSha = digest.digest().joinToString("") { "%02x".format(it) }
        if (readBytes != entry.bytes || !remoteSha.equals(entry.sha, ignoreCase = true)) {
            val reason = "Saved destination copy size or SHA-256 mismatch; local original retained"
            journal.save(entry.copy(verified = false, status = OffloadJournal.Status.FAILED, lastError = reason, updatedAt = System.currentTimeMillis()))
            throw DriveOffload.DriveException(DriveOffload.ErrorKind.REMOTE_INVALID, 200, "remoteMismatch", reason)
        }

        onStatus?.invoke("Verified destination SHA-256 · removing local original")
        check(storageAllowed()) { "Local permission revoked" }
        return FileActions.delete(root, item)
    }
}
