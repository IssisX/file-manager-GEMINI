package com.issisx.filemanager

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.system.Os
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Copy-only export through Android's Storage Access Framework (`ACTION_CREATE_DOCUMENT`
 * or `ACTION_OPEN_DOCUMENT_TREE`).
 *
 * Safety & Durability Rules:
 * - Never overwrites or reuses an existing document in a destination tree.
 * - Rejects duplicate destination URIs within a batch and destinations resolving to the source file.
 * - Cleans up an incomplete target document ONLY if it was newly created by this attempt.
 * - Never writes `VERIFIED` cloud-offload receipts or enables local original removal: Android SAF
 *   providers may return cached/staged bytes before network upload completes. Authoritative cloud
 *   verification and verified local deletion remain exclusive to Direct Google Drive API (`DriveOffload`).
 */
class DocumentOffload(
    private val transport: DocumentTransport,
    private val storageAllowed: () -> Boolean = { Environment.isExternalStorageManager() }
) {
    private val cancelled = AtomicBoolean(false)

    data class ProviderInfo(
        val label: String,
        val isGoogleDriveProvider: Boolean,
        val isLocalProvider: Boolean
    )

    companion object {
        const val COPY_ONLY_ACCOUNT_ID = "saf_copy_only"
        private const val BUF_SIZE = 256 * 1024

        fun mimeTypeFor(file: File): String {
            val ext = file.extension.lowercase(Locale.ROOT)
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }

        fun classifyProvider(uri: Uri?): ProviderInfo {
            if (uri == null) {
                return ProviderInfo("Android Document Picker (copy-only)", isGoogleDriveProvider = false, isLocalProvider = false)
            }
            val scheme = uri.scheme.orEmpty().lowercase(Locale.ROOT)
            val auth = uri.authority.orEmpty().lowercase(Locale.ROOT)
            return when {
                scheme == "file" ||
                    auth == "com.android.externalstorage.documents" ||
                    auth.startsWith("com.android.externalstorage") ->
                    ProviderInfo("Device Shared Storage (local · copy-only)", isGoogleDriveProvider = false, isLocalProvider = true)
                auth.startsWith("com.android.providers.downloads") ->
                    ProviderInfo("Device Downloads (local · copy-only)", isGoogleDriveProvider = false, isLocalProvider = true)
                auth.startsWith("com.android.providers.media") ->
                    ProviderInfo("Device Media Provider (local · copy-only)", isGoogleDriveProvider = false, isLocalProvider = true)
                auth.startsWith("com.google.android.apps.docs") ->
                    ProviderInfo("Google Drive Provider (staged · copy-only)", isGoogleDriveProvider = true, isLocalProvider = false)
                auth.contains("com.microsoft.skydrive") ->
                    ProviderInfo("OneDrive Provider (staged · copy-only)", isGoogleDriveProvider = false, isLocalProvider = false)
                auth.contains("com.dropbox") ->
                    ProviderInfo("Dropbox Provider (staged · copy-only)", isGoogleDriveProvider = false, isLocalProvider = false)
                auth.contains("nextcloud") ->
                    ProviderInfo("Nextcloud Provider (staged · copy-only)", isGoogleDriveProvider = false, isLocalProvider = false)
                auth.isNotBlank() ->
                    ProviderInfo("Document Provider ($auth · copy-only)", isGoogleDriveProvider = false, isLocalProvider = false)
                else ->
                    ProviderInfo("Android Document Picker (copy-only)", isGoogleDriveProvider = false, isLocalProvider = false)
            }
        }

        fun providerLabel(uri: Uri): String = classifyProvider(uri).label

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

    data class CreatedTarget(
        val uri: Uri,
        val createdByThisAttempt: Boolean
    )

    interface DocumentTransport {
        fun openOutput(uri: Uri): OutputStream
        fun openInput(uri: Uri): InputStream
        /**
         * Creates a brand-new document inside [treeUri] for [relativePath].
         * MUST fail without modifying or returning any preexisting document if a file or folder
         * with the target name already exists.
         */
        fun createNewInTree(treeUri: Uri, relativePath: String, mimeType: String, mirrorFolders: Boolean): CreatedTarget
        fun isSamePhysicalFile(sourceFile: File, targetUri: Uri): Boolean
        fun ensureTargetNotPopulated(targetUri: Uri)
        fun deleteIncomplete(uri: Uri)
    }

    class ContentResolverTransport(private val context: Context) : DocumentTransport {
        private val resolver = context.contentResolver
        private val folderCache = HashMap<String, Uri>()

        private data class ChildDoc(
            val documentId: String,
            val displayName: String,
            val mimeType: String,
            val uri: Uri
        ) {
            val isDirectory: Boolean get() = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
        }

        override fun openOutput(uri: Uri): OutputStream =
            resolver.openOutputStream(uri) ?: throw IOException("Storage provider did not return a writable stream")

        override fun openInput(uri: Uri): InputStream =
            resolver.openInputStream(uri) ?: throw IOException("Storage provider did not allow reading back written stream")

        override fun isSamePhysicalFile(sourceFile: File, targetUri: Uri): Boolean {
            val canonicalSource = try {
                sourceFile.canonicalFile
            } catch (_: Exception) {
                sourceFile.absoluteFile
            }
            if (targetUri.scheme.equals("file", ignoreCase = true)) {
                val targetFile = targetUri.path?.let(::File)
                if (targetFile != null) {
                    val canonicalTarget = try { targetFile.canonicalFile } catch (_: Exception) { targetFile.absoluteFile }
                    if (canonicalTarget == canonicalSource) return true
                }
            }
            if (targetUri.authority.equals("com.android.externalstorage.documents", ignoreCase = true)) {
                try {
                    val docId = DocumentsContract.getDocumentId(targetUri)
                    if (docId.startsWith("primary:", ignoreCase = true)) {
                        val rel = docId.substringAfter(':')
                        val extRoot = Environment.getExternalStorageDirectory().canonicalFile
                        val candidate = File(extRoot, rel).canonicalFile
                        if (candidate == canonicalSource) return true
                    }
                } catch (_: Exception) {
                }
            }
            // Non-destructive read-only FD check catches any local filesystem provider alias, bind mount, or custom DocumentsProvider.
            return try {
                resolver.openFileDescriptor(targetUri, "r")?.use { pfd ->
                    val sameInode = try {
                        val srcStat = Os.stat(canonicalSource.absolutePath)
                        val dstStat = Os.fstat(pfd.fileDescriptor)
                        srcStat.st_ino != 0L && srcStat.st_dev == dstStat.st_dev && srcStat.st_ino == dstStat.st_ino
                    } catch (_: Exception) {
                        false
                    }
                    if (sameInode) return@use true
                    val fdNum = try { pfd.fd } catch (_: Exception) { -1 }
                    if (fdNum >= 0) {
                        val fdPath = File("/proc/self/fd/$fdNum")
                        if (fdPath.exists() && fdPath.canonicalFile == canonicalSource) return@use true
                    }
                    false
                } == true
            } catch (_: Exception) {
                false
            }
        }

        override fun ensureTargetNotPopulated(targetUri: Uri) {
            val existingSize = try {
                resolver.query(
                    targetUri,
                    arrayOf(DocumentsContract.Document.COLUMN_SIZE),
                    null as Bundle?,
                    null
                )?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
                } ?: 0L
            } catch (_: Exception) {
                0L
            }
            if (existingSize > 0L) {
                throw IOException("Selected destination document already contains data ($existingSize bytes); refusing to overwrite")
            }
        }

        override fun deleteIncomplete(uri: Uri) {
            try {
                DocumentsContract.deleteDocument(resolver, uri)
            } catch (_: Exception) {
                // Best-effort cleanup strictly for documents created during the failed attempt.
            }
        }

        override fun createNewInTree(
            treeUri: Uri,
            relativePath: String,
            mimeType: String,
            mirrorFolders: Boolean
        ): CreatedTarget {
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
            val existingChildren = listChildren(treeUri, currentParentUri)
            if (existingChildren.any { it.displayName == fileName }) {
                throw IOException("Destination '$fileName' already exists in selected folder; refusing to overwrite")
            }
            val existingIds = existingChildren.mapTo(HashSet()) { it.documentId }
            val createdUri = DocumentsContract.createDocument(resolver, currentParentUri, mimeType, fileName)
                ?: throw IOException("Could not create '$fileName' in selected destination folder")
            val createdId = try {
                DocumentsContract.getDocumentId(createdUri)
            } catch (_: Exception) {
                null
            }
            if (createdId != null && createdId in existingIds) {
                throw IOException("Provider returned an existing document for '$fileName'; refusing to overwrite")
            }
            return CreatedTarget(uri = createdUri, createdByThisAttempt = true)
        }

        private fun ensureTreeSubfolder(treeUri: Uri, parentDocUri: Uri, name: String, cacheKey: String): Uri {
            folderCache[cacheKey]?.let { return it }
            val children = listChildren(treeUri, parentDocUri)
            val sameName = children.firstOrNull { it.displayName == name }
            if (sameName != null) {
                if (!sameName.isDirectory) {
                    throw IOException("Cannot create folder '$name': a file with that name already exists")
                }
                folderCache[cacheKey] = sameName.uri
                return sameName.uri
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

        private fun listChildren(treeUri: Uri, parentDocUri: Uri): List<ChildDoc> {
            val parentId = DocumentsContract.getDocumentId(parentDocUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            val out = ArrayList<ChildDoc>()
            val cursor = resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null as Bundle?,
                null
            ) ?: throw IOException("Could not inspect destination folder contents")
            cursor.use { c ->
                while (c.moveToNext()) {
                    val childId = c.getString(0) ?: continue
                    val disp = c.getString(1) ?: continue
                    val mime = c.getString(2).orEmpty()
                    out.add(
                        ChildDoc(
                            documentId = childId,
                            displayName = disp,
                            mimeType = mime,
                            uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        )
                    )
                }
            }
            return out
        }
    }

    fun cancel() {
        cancelled.set(true)
    }

    private fun checkActive() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
    }

    fun copyOne(
        root: File,
        item: Recovery.Item,
        target: CreatedTarget,
        progress: (Long, Long) -> Unit,
        onStatus: ((String) -> Unit)? = null
    ) {
        checkActive()
        val targetUri = target.uri
        val label = providerLabel(targetUri)
        val sourceFile = FileActions.validatedSource(root, item)
        if (transport.isSamePhysicalFile(sourceFile, targetUri)) {
            throw IOException("Destination resolves to the source file itself; refusing to overwrite")
        }
        if (!target.createdByThisAttempt) {
            transport.ensureTargetNotPopulated(targetUri)
        }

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
            require(written == item.bytes) { "Local size changed during copy ($written vs ${item.bytes})" }
            val sourceSha = sourceDigest.digest().joinToString("") { "%02x".format(it) }

            // Provider stream read-back check (verifies provider stream bytes only; not cloud commit proof).
            onStatus?.invoke("Checking provider stream · ${item.file.name}")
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
                            onStatus?.invoke("Checking provider stream · ${item.file.name} ($pct%)")
                            lastVerifyEmit = now
                        }
                    }
                }
            }
            val remoteSha = remoteDigest.digest().joinToString("") { "%02x".format(it) }
            require(readBack == item.bytes && remoteSha.equals(sourceSha, ignoreCase = true)) {
                "Provider stream size or checksum mismatch ($readBack/${item.bytes} bytes)"
            }

            val postLocalSha = DriveOffload.hash(root, item, { checkActive() }, null)
            require(postLocalSha.equals(sourceSha, ignoreCase = true)) {
                "Local content changed during copy"
            }
        } catch (t: Throwable) {
            if (target.createdByThisAttempt) {
                transport.deleteIncomplete(targetUri)
            }
            throw t
        }
    }

    fun transferBatch(
        root: File,
        items: List<Recovery.Item>,
        targets: TargetSpec,
        listener: DriveOffload.BatchListener = object : DriveOffload.BatchListener {}
    ): DriveOffload.BatchResult {
        val unique = items.distinctBy { it.path }
        val totalBytes = unique.sumOf { it.bytes }
        var completedBytes = 0L
        var attempted = 0
        var copied = 0
        var failed = 0
        var paused = 0
        var wasCancelled = false
        val failures = ArrayList<DriveOffload.BatchItemFailure>()

        // Detect any duplicate destination URIs up-front so neither colliding item writes to or overwrites the shared URI.
        val uriFrequency = HashMap<String, Int>()
        for (item in unique) {
            val u = targets.perFileUris[item.path]?.toString()
            if (u != null) uriFrequency[u] = (uriFrequency[u] ?: 0) + 1
        }
        val usedTargetUris = HashSet<String>()

        for ((index, item) in unique.withIndex()) {
            if (cancelled.get() || Thread.currentThread().isInterrupted || !storageAllowed()) {
                wasCancelled = true
                break
            }
            attempted++
            listener.onItemStage(index, unique.size, item, "Preparing ${item.file.name}")
            try {
                val explicitUri = targets.perFileUris[item.path]
                if (explicitUri != null && (uriFrequency[explicitUri.toString()] ?: 0) > 1) {
                    throw IOException("Duplicate destination URI selected for multiple files in batch; refusing to overwrite")
                }
                val createdTarget = when {
                    explicitUri != null -> CreatedTarget(uri = explicitUri, createdByThisAttempt = false)
                    targets.treeUri != null -> transport.createNewInTree(
                        targets.treeUri,
                        item.path,
                        mimeTypeFor(item.file),
                        targets.mirrorFolders
                    )
                    else -> throw IllegalArgumentException("No destination selected for ${item.file.name}")
                }
                val uriKey = createdTarget.uri.toString()
                if (!usedTargetUris.add(uriKey)) {
                    if (createdTarget.createdByThisAttempt) {
                        transport.deleteIncomplete(createdTarget.uri)
                    }
                    throw IOException("Destination URI already used in this batch; refusing to overwrite")
                }
                copyOne(
                    root = root,
                    item = item,
                    target = createdTarget,
                    progress = { sent, total ->
                        listener.onItemProgress(index, unique.size, item, sent, total, completedBytes + sent, totalBytes)
                    },
                    onStatus = { msg -> listener.onItemStage(index, unique.size, item, msg) }
                )
                copied++
                completedBytes += item.bytes
            } catch (_: InterruptedException) {
                wasCancelled = true
                paused++
                break
            } catch (e: Exception) {
                failed++
                val msg = (e.message ?: e.javaClass.simpleName).take(240)
                failures.add(DriveOffload.BatchItemFailure(item.path, msg))
            }
        }
        return DriveOffload.BatchResult(
            total = unique.size,
            attempted = attempted,
            verified = copied,
            failed = failed,
            paused = paused,
            cancelled = wasCancelled,
            blocker = null,
            failures = failures
        )
    }
}
