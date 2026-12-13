package com.issisx.filemanager

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

/** User-authorized Drive API; no server, no client secret, no persistent OAuth token. */
class DriveOffload(
    initialToken: String,
    private val journal: OffloadJournal,
    private val tokenRefresher: (() -> String?)? = null,
    private val transport: DriveTransport = HttpsDriveTransport(),
    private val storageAllowed: () -> Boolean = { android.os.Environment.isExternalStorageManager() },
    private val chunkSizeBytes: Int = CHUNK,
    private val sleepMillis: (Long) -> Unit = { Thread.sleep(it) },
    private val maxRetries: Int = 4,
    expectedAccountId: String? = null
) {
    @Volatile private var currentToken: String = initialToken
    @Volatile private var boundAccountId: String? = expectedAccountId
    private val cancelled = AtomicBoolean(false)

    companion object {
        const val SCOPE = "https://www.googleapis.com/auth/drive.file"
        const val OFFLOAD_ROOT_FOLDER = "File Manager Offloads"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"
        private const val FIELDS = "id,name,size,sha256Checksum,trashed,ownedByMe,capabilities(canDownload)"
        private const val CHUNK = 4 * 1024 * 1024 // 4 MiB (multiple of Drive's 256 KiB chunk requirement)
        private const val STREAM_BUF = 64 * 1024
        private val ALLOWED_HOSTS = setOf("www.googleapis.com", "upload.googleapis.com")
        private val RANGE_REGEX = Regex("^bytes=0-([0-9]+)$", RegexOption.IGNORE_CASE)

        fun active() {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
        }

        fun hash(root: File, item: Recovery.Item): String = hash(root, item, { active() }, null)

        internal fun hash(
            root: File,
            item: Recovery.Item,
            checkActive: () -> Unit,
            onProgress: ((Long, Long) -> Unit)? = null
        ): String {
            val file = FileActions.validatedSource(root, item)
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            var lastEmit = 0L
            file.inputStream().buffered().use { input ->
                val bytes = ByteArray(256 * 1024)
                while (true) {
                    checkActive()
                    val n = input.read(bytes)
                    if (n < 0) break
                    digest.update(bytes, 0, n)
                    count += n
                    if (onProgress != null && item.bytes > 0L) {
                        val now = System.nanoTime()
                        if (now - lastEmit >= 200_000_000L || count == item.bytes) {
                            onProgress(count, item.bytes)
                            lastEmit = now
                        }
                    }
                }
            }
            require(count == item.bytes) { "Local size changed" }
            FileActions.validatedSource(root, item)
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun matches(meta: JSONObject, id: String, bytes: Long, sha: String): Boolean =
            meta.optString("id") == id &&
                meta.has("trashed") && !meta.optBoolean("trashed", true) &&
                meta.optBoolean("ownedByMe", false) &&
                meta.optJSONObject("capabilities")?.optBoolean("canDownload", false) == true &&
                meta.optString("size").toLongOrNull() == bytes &&
                sha.matches(Regex("[0-9a-f]{64}")) &&
                meta.optString("sha256Checksum").equals(sha, true)

        /** Bounded 64-byte ASCII key for Drive appProperties (7 + 64 = 71 UTF-8 bytes <= 124-byte limit). */
        internal fun folderPropertyValue(pathKey: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(pathKey.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }

    enum class ErrorKind {
        AUTH_EXPIRED,
        PERMISSION_DENIED,
        QUOTA_EXCEEDED,
        RATE_LIMITED,
        TRANSIENT,
        CONFLICT,
        SESSION_EXPIRED,
        REMOTE_INVALID,
        INVALID_REQUEST
    }

    class DriveException(
        val kind: ErrorKind,
        val httpCode: Int,
        val reason: String,
        message: String,
        val retryAfterSeconds: Long? = null,
        val activationUrl: String? = null,
        val projectId: String? = null,
        cause: Throwable? = null
    ) : RuntimeException(message, cause) {
        val isRetryable: Boolean get() = kind == ErrorKind.RATE_LIMITED || kind == ErrorKind.TRANSIENT
        val stopsBatch: Boolean get() = kind == ErrorKind.AUTH_EXPIRED || kind == ErrorKind.PERMISSION_DENIED || kind == ErrorKind.QUOTA_EXCEEDED || kind == ErrorKind.RATE_LIMITED
        val isApiNotEnabled: Boolean get() = kind == ErrorKind.PERMISSION_DENIED && (reason == "accessNotConfigured" || reason == "SERVICE_DISABLED" || activationUrl != null)
    }

    data class Account(
        val id: String,
        val email: String,
        val quotaLimit: Long? = null,
        val quotaUsage: Long? = null
    ) {
        val quotaAvailable: Long?
            get() = if (quotaLimit != null && quotaUsage != null) (quotaLimit - quotaUsage).coerceAtLeast(0L) else null
    }

    data class Response(
        val code: Int,
        val body: String,
        val location: String?,
        val range: String?,
        val retryAfterSeconds: Long? = null
    )

    interface DriveTransport {
        fun execute(
            url: String,
            method: String,
            token: String,
            headers: Map<String, String> = emptyMap(),
            body: ByteArray? = null,
            streamLength: Long = -1L,
            streamWriter: (((ByteArray, Int, Int) -> Unit) -> Unit)? = null
        ): Response

        fun abortActive()
    }

    class HttpsDriveTransport(
        private val connectTimeoutMs: Int = 15_000,
        private val readTimeoutMs: Int = 60_000
    ) : DriveTransport {
        private val activeConnection = AtomicReference<HttpURLConnection?>(null)

        override fun abortActive() {
            activeConnection.getAndSet(null)?.disconnect()
        }

        override fun execute(
            url: String,
            method: String,
            token: String,
            headers: Map<String, String>,
            body: ByteArray?,
            streamLength: Long,
            streamWriter: (((ByteArray, Int, Int) -> Unit) -> Unit)?
        ): Response {
            val target = URL(url)
            require(
                target.protocol == "https" &&
                    target.host in ALLOWED_HOSTS &&
                    target.port in setOf(-1, 443) &&
                    target.userInfo == null
            ) { "Unexpected Drive endpoint" }
            val c = target.openConnection() as HttpsURLConnection
            activeConnection.set(c)
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = connectTimeoutMs
                c.readTimeout = readTimeoutMs
                c.requestMethod = method
                c.setRequestProperty("Authorization", "Bearer $token")
                headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
                if (streamWriter != null && streamLength >= 0L) {
                    c.doOutput = true
                    c.setFixedLengthStreamingMode(streamLength)
                    c.outputStream.use { out ->
                        streamWriter { buf, off, len -> out.write(buf, off, len) }
                    }
                } else if (body != null) {
                    c.doOutput = true
                    c.setFixedLengthStreamingMode(body.size)
                    c.outputStream.use { it.write(body) }
                }
                val status = c.responseCode
                val raw = try {
                    val stream = if (status in 200..299) c.inputStream else c.errorStream
                    stream?.use { Content.bounded(it, if (status in 200..299) 512 * 1024 else 64 * 1024) }
                } catch (_: IOException) {
                    null
                }
                val retryAfter = c.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                return Response(
                    code = status,
                    body = raw?.toString(Charsets.UTF_8).orEmpty(),
                    location = c.getHeaderField("Location"),
                    range = c.getHeaderField("Range"),
                    retryAfterSeconds = retryAfter
                )
            } finally {
                activeConnection.compareAndSet(c, null)
                c.disconnect()
            }
        }
    }

    data class BatchItemFailure(val path: String, val message: String)

    data class BatchResult(
        val total: Int,
        val attempted: Int,
        val verified: Int,
        val failed: Int,
        val paused: Int,
        val cancelled: Boolean,
        val blocker: String?,
        val failures: List<BatchItemFailure>
    )

    interface BatchListener {
        fun onItemStage(index: Int, total: Int, item: Recovery.Item, stage: String) {}
        fun onItemProgress(index: Int, total: Int, item: Recovery.Item, itemSent: Long, itemTotal: Long, batchSent: Long, batchTotal: Long) {}
    }

    fun cancel() {
        cancelled.set(true)
        transport.abortActive()
    }

    private fun checkActive() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
    }

    private fun parseDriveError(code: Int, body: String, retryAfterSeconds: Long?): DriveException {
        var reason = ""
        var apiMessage = ""
        var activationUrl: String? = null
        var projectId: String? = null
        if (body.isNotBlank()) {
            try {
                val err = JSONObject(body).optJSONObject("error")
                if (err != null) {
                    apiMessage = err.optString("message").trim()
                    val list = err.optJSONArray("errors")
                    if (list != null && list.length() > 0) {
                        reason = list.optJSONObject(0)?.optString("reason").orEmpty()
                    }
                    val details = err.optJSONArray("details")
                    if (details != null) {
                        for (i in 0 until details.length()) {
                            val d = details.optJSONObject(i) ?: continue
                            if (reason.isEmpty()) reason = d.optString("reason").orEmpty()
                            val consumer = d.optJSONObject("metadata")?.optString("consumer").orEmpty()
                            if (consumer.startsWith("projects/")) {
                                projectId = consumer.removePrefix("projects/").takeIf { it.isNotBlank() }
                            }
                            val links = d.optJSONArray("links")
                            if (links != null) {
                                for (j in 0 until links.length()) {
                                    val u = links.optJSONObject(j)?.optString("url").orEmpty()
                                    if (u.startsWith("https://console.developers.google.com/") || u.startsWith("https://console.cloud.google.com/")) {
                                        activationUrl = u
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Non-JSON error body from proxy/gateway; classify by HTTP status.
            }
        }
        if (activationUrl == null && apiMessage.isNotEmpty()) {
            activationUrl = Regex("https://console\\.(?:developers|cloud)\\.google\\.com/[^\\s\"')]+")
                .find(apiMessage)?.value?.trimEnd('.', ',', ';')
        }
        if (projectId == null && activationUrl != null) {
            projectId = Regex("[?&]project=([A-Za-z0-9_-]+)").find(activationUrl)?.groupValues?.get(1)
        }
        if (projectId == null && apiMessage.isNotEmpty()) {
            projectId = Regex("project\\s+([0-9]{6,20})").find(apiMessage)?.groupValues?.get(1)
        }
        if (activationUrl == null && (reason == "accessNotConfigured" || reason == "SERVICE_DISABLED")) {
            activationUrl = if (projectId != null) {
                "https://console.developers.google.com/apis/api/drive.googleapis.com/overview?project=$projectId"
            } else {
                "https://console.cloud.google.com/apis/library/drive.googleapis.com"
            }
        }
        val kind = when {
            code == 401 || reason == "authError" -> ErrorKind.AUTH_EXPIRED
            code == 403 && reason in setOf("storageQuotaExceeded", "quotaExceeded", "teamDriveFileLimitExceeded") -> ErrorKind.QUOTA_EXCEEDED
            code == 429 || (code == 403 && reason in setOf("rateLimitExceeded", "userRateLimitExceeded", "sharingRateLimitExceeded")) -> ErrorKind.RATE_LIMITED
            code == 403 -> ErrorKind.PERMISSION_DENIED
            code == 409 -> ErrorKind.CONFLICT
            code == 404 || code == 410 -> ErrorKind.SESSION_EXPIRED
            code in setOf(408, 500, 502, 503, 504) -> ErrorKind.TRANSIENT
            else -> ErrorKind.INVALID_REQUEST
        }
        val detail = when (kind) {
            ErrorKind.AUTH_EXPIRED -> "Drive authorization expired (HTTP 401); reconnect Google Drive to resume"
            ErrorKind.QUOTA_EXCEEDED -> "Google Drive storage quota exceeded; originals retained"
            ErrorKind.RATE_LIMITED -> "Drive rate limited (HTTP $code); retry to resume"
            ErrorKind.PERMISSION_DENIED -> if (reason == "accessNotConfigured" || reason == "SERVICE_DISABLED") {
                "Google Drive API is not enabled yet for Cloud project${projectId?.let { " $it" } ?: ""} (HTTP 403 · accessNotConfigured). Enable Drive API once or use Android Drive Picker."
            } else {
                "Drive access denied (HTTP 403${if (reason.isNotEmpty()) " · $reason" else ""}); check Drive API access and OAuth registration"
            }
            ErrorKind.TRANSIENT -> "Temporary Drive service error (HTTP $code); retry to resume"
            ErrorKind.CONFLICT -> "Drive file ID conflict (HTTP 409)"
            ErrorKind.SESSION_EXPIRED -> "Drive upload session expired (HTTP $code)"
            else -> "Drive HTTP $code${if (reason.isNotEmpty()) " ($reason)" else ""}${if (apiMessage.isNotEmpty()) ": ${apiMessage.take(120)}" else ""}"
        }
        return DriveException(kind, code, reason, detail, retryAfterSeconds, activationUrl, projectId)
    }

    private fun bindAccount(account: Account) {
        val expected = boundAccountId
        if (expected == null) {
            boundAccountId = account.id
        } else if (expected != account.id) {
            throw DriveException(
                ErrorKind.AUTH_EXPIRED,
                401,
                "accountMismatch",
                "Drive account mismatch; paused without sending data"
            )
        }
    }

    private fun verifyTokenAccount(token: String, expectedId: String): Boolean {
        return try {
            checkActive()
            val r = transport.execute(
                url = "$API/about?fields=user(permissionId,emailAddress)",
                method = "GET",
                token = token
            )
            if (r.code !in 200..299) return false
            val actualId = JSONObject(r.body).optJSONObject("user")?.optString("permissionId").orEmpty()
            actualId.isNotBlank() && actualId == expectedId
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun executeOnce(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        streamLength: Long = -1L,
        streamWriter: (((ByteArray, Int, Int) -> Unit) -> Unit)? = null
    ): Response {
        checkActive()
        return try {
            val first = transport.execute(url, method, currentToken, headers, body, streamLength, streamWriter)
            if (first.code == 401 && tokenRefresher != null) {
                checkActive()
                val refreshed = tokenRefresher.invoke()
                if (!refreshed.isNullOrBlank() && refreshed != currentToken) {
                    val expected = boundAccountId
                    if (expected != null && !verifyTokenAccount(refreshed, expected)) {
                        throw DriveException(
                            ErrorKind.AUTH_EXPIRED,
                            401,
                            "accountMismatch",
                            "Refreshed Drive token did not match the approved account; paused without sending data"
                        )
                    }
                    currentToken = refreshed
                    checkActive()
                    return transport.execute(url, method, currentToken, headers, body, streamLength, streamWriter)
                }
            }
            first
        } catch (e: IOException) {
            checkActive()
            throw DriveException(
                ErrorKind.TRANSIENT,
                0,
                "networkError",
                "Network error communicating with Google Drive: ${e.message ?: e.javaClass.simpleName}",
                cause = e
            )
        }
    }

    private fun backoffMs(attempt: Int, retryAfterSeconds: Long?): Long {
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            return (retryAfterSeconds.coerceAtMost(30L) * 1000L)
        }
        return (1000L shl attempt.coerceAtMost(4)).coerceAtMost(16_000L)
    }

    private fun requestWithRetry(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        acceptCodes: Set<Int> = emptySet(),
        onRetry: ((Int, Long, String) -> Unit)? = null
    ): Response {
        var attempt = 0
        while (true) {
            checkActive()
            val error: DriveException = try {
                val r = executeOnce(url, method, headers, body)
                if (r.code in 200..299 || r.code in acceptCodes) return r
                parseDriveError(r.code, r.body, r.retryAfterSeconds)
            } catch (e: DriveException) {
                e
            }
            if (!error.isRetryable || attempt >= maxRetries) throw error
            val delay = backoffMs(attempt, error.retryAfterSeconds)
            attempt++
            onRetry?.invoke(attempt, delay, error.message ?: "Retrying")
            sleepMillis(delay)
        }
    }

    private fun ok(r: Response): JSONObject {
        if (r.code !in 200..299) throw parseDriveError(r.code, r.body, r.retryAfterSeconds)
        return JSONObject(r.body)
    }

    private fun id(value: String): String {
        require(value.matches(Regex("[A-Za-z0-9_-]{1,200}"))) { "Invalid Drive file ID" }
        return value
    }

    fun account(): Account {
        val json = ok(requestWithRetry("$API/about?fields=user(permissionId,emailAddress),storageQuota(limit,usage)"))
        val user = json.getJSONObject("user")
        val quota = json.optJSONObject("storageQuota")
        val account = Account(
            id = user.getString("permissionId"),
            email = user.getString("emailAddress"),
            quotaLimit = quota?.optString("limit")?.toLongOrNull(),
            quotaUsage = quota?.optString("usage")?.toLongOrNull()
        )
        require(account.id.isNotBlank() && account.email.isNotBlank()) { "Drive account identity unavailable" }
        bindAccount(account)
        return account
    }

    private fun metadata(remote: String): JSONObject? {
        val r = requestWithRetry("$API/files/${id(remote)}?fields=$FIELDS", acceptCodes = setOf(404))
        return if (r.code == 404) null else ok(r)
    }

    private fun newId(): String =
        id(ok(requestWithRetry("$API/files/generateIds?count=1&space=drive")).getJSONArray("ids").getString(0))

    private val folderCache = HashMap<String, String>()

    private fun ensureFolder(name: String, pathKey: String, parentId: String?): String {
        val propValue = folderPropertyValue(pathKey)
        folderCache[propValue]?.let { return it }
        val q = buildString {
            append("mimeType='").append(FOLDER_MIME).append("' and trashed=false")
            append(" and appProperties has { key='fm_path' and value='").append(propValue).append("' }")
            if (parentId != null) append(" and '").append(id(parentId)).append("' in parents")
        }
        val encoded = URLEncoder.encode(q, "UTF-8")
        val found = ok(requestWithRetry("$API/files?q=$encoded&spaces=drive&fields=files(id)&pageSize=1"))
            .optJSONArray("files")
        if (found != null && found.length() > 0) {
            val existingId = id(found.getJSONObject(0).getString("id"))
            folderCache[propValue] = existingId
            return existingId
        }
        val body = JSONObject()
            .put("name", name)
            .put("mimeType", FOLDER_MIME)
            .put("appProperties", JSONObject().put("fm_path", propValue))
        if (parentId != null) body.put("parents", JSONArray().put(id(parentId)))
        val created = ok(
            requestWithRetry(
                url = "$API/files?fields=id",
                method = "POST",
                headers = mapOf("Content-Type" to "application/json; charset=UTF-8"),
                body = body.toString().toByteArray(Charsets.UTF_8)
            )
        )
        val createdId = id(created.getString("id"))
        folderCache[propValue] = createdId
        return createdId
    }

    private fun resolveDestinationFolder(itemPath: String): String {
        var currentId = ensureFolder(OFFLOAD_ROOT_FOLDER, "__root__", null)
        val parentRel = itemPath.substringBeforeLast('/', "")
        if (parentRel.isEmpty()) return currentId
        var prefix = ""
        for (segment in parentRel.split('/').filter { it.isNotEmpty() }) {
            prefix = if (prefix.isEmpty()) segment else "$prefix/$segment"
            currentId = ensureFolder(segment, prefix, currentId)
        }
        return currentId
    }

    private fun begin(item: Recovery.Item, remoteId: String, parentFolderId: String? = null): String {
        val meta = JSONObject()
            .put("id", remoteId)
            .put("name", item.file.name)
            .put("description", "File Manager offload. Original relative path: ${item.path}")
            .put("mimeType", "application/octet-stream")
        if (parentFolderId != null) {
            meta.put("parents", JSONArray().put(id(parentFolderId)))
        }
        val r = requestWithRetry(
            url = "$UPLOAD?uploadType=resumable&fields=$FIELDS",
            method = "POST",
            headers = mapOf(
                "Content-Type" to "application/json; charset=UTF-8",
                "X-Upload-Content-Type" to "application/octet-stream",
                "X-Upload-Content-Length" to item.bytes.toString()
            ),
            body = meta.toString().toByteArray(Charsets.UTF_8)
        )
        return r.location ?: error("Drive did not provide upload session")
    }

    private fun offset(r: Response, total: Long): Long {
        val range = r.range?.trim() ?: return 0L
        val last = RANGE_REGEX.matchEntire(range)?.groupValues?.get(1)?.toLongOrNull()
            ?: error("Invalid Drive upload range")
        require(last in 0 until total) { "Invalid Drive offset" }
        return last + 1
    }

    private fun probeSession(session: String, totalBytes: Long): Response =
        requestWithRetry(
            url = session,
            method = "PUT",
            headers = mapOf("Content-Range" to "bytes */$totalBytes"),
            body = byteArrayOf(),
            acceptCodes = setOf(308, 404, 410)
        )

    fun upload(
        root: File,
        item: Recovery.Item,
        account: Account,
        progress: (Long, Long) -> Unit,
        onStatus: ((String) -> Unit)? = null,
        mirrorFolders: Boolean = false
    ): OffloadJournal.Entry {
        checkActive()
        bindAccount(account)
        val sha = hash(root, item, { checkActive() }) { hashed, total ->
            val pct = if (total > 0L) ((hashed * 100L) / total).toInt().coerceIn(0, 100) else 100
            onStatus?.invoke("Preparing SHA-256 · ${item.file.name} ($pct%)")
        }
        val existing = journal.find(account.id, item, sha)
        var entry = if (existing != null) {
            existing.copy(
                accountEmail = account.email,
                status = if (existing.verified) OffloadJournal.Status.VERIFIED else OffloadJournal.Status.UPLOADING,
                lastError = "",
                attempts = existing.attempts + 1,
                updatedAt = System.currentTimeMillis()
            )
        } else {
            OffloadJournal.Entry(
                account = account.id,
                path = item.path,
                bytes = item.bytes,
                modified = item.modified,
                sha = sha,
                remote = newId(),
                session = "",
                verified = false,
                removed = false,
                status = OffloadJournal.Status.UPLOADING,
                bytesUploaded = 0L,
                lastError = "",
                attempts = 1,
                updatedAt = System.currentTimeMillis(),
                accountEmail = account.email
            )
        }
        if (entry.remote.isEmpty()) {
            entry = entry.copy(remote = newId())
        }
        journal.promoteWithSha(entry)

        var meta = metadata(entry.remote)
        if (meta != null && !matches(meta, entry.remote, item.bytes, sha)) {
            // Remote copy was trashed, corrupted, or replaced; allocate a fresh ID so retry succeeds cleanly.
            entry = entry.copy(
                remote = newId(),
                session = "",
                verified = false,
                removed = false,
                status = OffloadJournal.Status.UPLOADING,
                bytesUploaded = 0L,
                lastError = ""
            )
            journal.save(entry)
            meta = null
        }

        if (meta == null) {
            var session = entry.session
            var position = 0L
            var completed = false

            if (session.isNotEmpty()) {
                val probe = probeSession(session, item.bytes)
                when (probe.code) {
                    200, 201 -> {
                        completed = true
                        position = item.bytes
                    }
                    308 -> {
                        position = offset(probe, item.bytes)
                        entry = entry.copy(bytesUploaded = position)
                        journal.save(entry)
                        progress(position, item.bytes)
                    }
                    404, 410 -> {
                        // Session may have expired or already finalized on Drive; check metadata before restarting.
                        meta = metadata(entry.remote)
                        if (meta != null && matches(meta, entry.remote, item.bytes, sha)) {
                            completed = true
                            position = item.bytes
                        } else {
                            if (meta != null) entry = entry.copy(remote = newId())
                            session = ""
                            position = 0L
                            entry = entry.copy(session = "", bytesUploaded = 0L)
                            journal.save(entry)
                        }
                    }
                    else -> throw parseDriveError(probe.code, probe.body, probe.retryAfterSeconds)
                }
            }

            if (!completed) {
                var restarts = 0
                uploadLoop@ while (!completed) {
                    checkActive()
                    if (session.isEmpty()) {
                        val parentFolderId = if (mirrorFolders) resolveDestinationFolder(item.path) else null
                        session = try {
                            begin(item, entry.remote, parentFolderId)
                        } catch (e: DriveException) {
                            if (e.kind == ErrorKind.CONFLICT) {
                                val existingMeta = metadata(entry.remote)
                                if (existingMeta != null && matches(existingMeta, entry.remote, item.bytes, sha)) {
                                    meta = existingMeta
                                    completed = true
                                    break@uploadLoop
                                }
                                entry = entry.copy(remote = newId(), session = "", bytesUploaded = 0L)
                                journal.save(entry)
                                begin(item, entry.remote, parentFolderId)
                            } else {
                                throw e
                            }
                        }
                        entry = entry.copy(session = session, bytesUploaded = position)
                        journal.save(entry)
                    }

                    val file = FileActions.validatedSource(root, item)
                    RandomAccessFile(file, "r").use { input ->
                        input.seek(position)
                        if (item.bytes == 0L) {
                            val response = requestWithRetry(
                                url = session,
                                method = "PUT",
                                headers = mapOf("Content-Type" to "application/octet-stream"),
                                body = byteArrayOf()
                            ) { attempt, delay, _ ->
                                onStatus?.invoke("Retrying empty file (${attempt}/${maxRetries}) in ${delay / 1000}s…")
                            }
                            require(response.code in 200..299) { "Drive empty upload HTTP ${response.code}" }
                            progress(0L, 0L)
                            completed = true
                        } else {
                            var chunkRetries = 0
                            while (position < item.bytes) {
                                checkActive()
                                val chunkLen = minOf(chunkSizeBytes.toLong(), item.bytes - position)
                                val end = position + chunkLen - 1L
                                val startPos = position
                                val headers = mapOf(
                                    "Content-Type" to "application/octet-stream",
                                    "Content-Range" to "bytes $startPos-$end/${item.bytes}"
                                )

                                val response: Response? = try {
                                    executeOnce(
                                        url = session,
                                        method = "PUT",
                                        headers = headers,
                                        streamLength = chunkLen,
                                        streamWriter = { write ->
                                            val buf = ByteArray(STREAM_BUF)
                                            var remaining = chunkLen
                                            var sent = 0L
                                            var lastEmit = 0L
                                            input.seek(startPos)
                                            while (remaining > 0L) {
                                                checkActive()
                                                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                                val n = input.read(buf, 0, toRead)
                                                if (n < 0) throw IOException("Local file truncated during upload")
                                                write(buf, 0, n)
                                                remaining -= n
                                                sent += n
                                                val now = System.nanoTime()
                                                if (now - lastEmit >= 150_000_000L || remaining == 0L) {
                                                    progress(startPos + sent, item.bytes)
                                                    lastEmit = now
                                                }
                                            }
                                        }
                                    )
                                } catch (e: DriveException) {
                                    if (!e.isRetryable || chunkRetries >= maxRetries) throw e
                                    val delay = backoffMs(chunkRetries, e.retryAfterSeconds)
                                    chunkRetries++
                                    onStatus?.invoke("Retrying after network error ($chunkRetries/$maxRetries) in ${delay / 1000}s…")
                                    sleepMillis(delay)
                                    val probe = probeSession(session, item.bytes)
                                    when (probe.code) {
                                        200, 201 -> {
                                            position = item.bytes
                                            completed = true
                                            break
                                        }
                                        308 -> {
                                            position = offset(probe, item.bytes)
                                            entry = entry.copy(bytesUploaded = position)
                                            journal.save(entry)
                                            progress(position, item.bytes)
                                            continue
                                        }
                                        404, 410 -> {
                                            require(restarts++ < 1) { "Drive upload session expired repeatedly; retry to resume" }
                                            session = ""
                                            position = 0L
                                            entry = entry.copy(session = "", bytesUploaded = 0L)
                                            journal.save(entry)
                                            break
                                        }
                                        else -> throw parseDriveError(probe.code, probe.body, probe.retryAfterSeconds)
                                    }
                                }

                                if (response == null) continue
                                when (response.code) {
                                    200, 201 -> {
                                        require(end + 1 == item.bytes) { "Premature upload completion" }
                                        position = item.bytes
                                        completed = true
                                        chunkRetries = 0
                                        entry = entry.copy(bytesUploaded = position)
                                        journal.save(entry)
                                        progress(position, item.bytes)
                                    }
                                    308 -> {
                                        val next = offset(response, item.bytes)
                                        if (next > position && next <= end + 1) {
                                            position = next
                                            chunkRetries = 0
                                            entry = entry.copy(bytesUploaded = position)
                                            journal.save(entry)
                                            progress(position, item.bytes)
                                        } else if (chunkRetries < maxRetries) {
                                            val delay = backoffMs(chunkRetries, response.retryAfterSeconds)
                                            chunkRetries++
                                            onStatus?.invoke("Resuming chunk ($chunkRetries/$maxRetries) in ${delay / 1000}s…")
                                            sleepMillis(delay)
                                        } else {
                                            error("Drive upload made no confirmed progress; retry to resume")
                                        }
                                    }
                                    404, 410 -> {
                                        val checkMeta = metadata(entry.remote)
                                        if (checkMeta != null && matches(checkMeta, entry.remote, item.bytes, sha)) {
                                            meta = checkMeta
                                            position = item.bytes
                                            completed = true
                                            break
                                        }
                                        require(restarts++ < 1) { "Drive upload session expired; retry to resume" }
                                        session = ""
                                        position = 0L
                                        entry = entry.copy(session = "", bytesUploaded = 0L)
                                        journal.save(entry)
                                        break
                                    }
                                    else -> {
                                        val err = parseDriveError(response.code, response.body, response.retryAfterSeconds)
                                        if (!err.isRetryable || chunkRetries >= maxRetries) throw err
                                        val delay = backoffMs(chunkRetries, err.retryAfterSeconds)
                                        chunkRetries++
                                        onStatus?.invoke("Drive ${response.code}, retrying ($chunkRetries/$maxRetries) in ${delay / 1000}s…")
                                        sleepMillis(delay)
                                        val probe = probeSession(session, item.bytes)
                                        when (probe.code) {
                                            200, 201 -> {
                                                position = item.bytes
                                                completed = true
                                                break
                                            }
                                            308 -> {
                                                position = offset(probe, item.bytes)
                                                entry = entry.copy(bytesUploaded = position)
                                                journal.save(entry)
                                                progress(position, item.bytes)
                                            }
                                            404, 410 -> {
                                                require(restarts++ < 1) { "Drive upload session expired; retry to resume" }
                                                session = ""
                                                position = 0L
                                                entry = entry.copy(session = "", bytesUploaded = 0L)
                                                journal.save(entry)
                                                break
                                            }
                                            else -> throw parseDriveError(probe.code, probe.body, probe.retryAfterSeconds)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                require(completed) { "Drive has not confirmed completion" }
            }
            if (meta == null) meta = metadata(entry.remote)
        } else {
            progress(item.bytes, item.bytes)
        }

        require(meta != null && matches(meta, entry.remote, item.bytes, sha)) {
            "Drive SHA-256, size or download access not verified; original retained"
        }
        val postSha = hash(root, item, { checkActive() }) { hashed, total ->
            val pct = if (total > 0L) ((hashed * 100L) / total).toInt().coerceIn(0, 100) else 100
            onStatus?.invoke("Verifying local SHA-256 · ${item.file.name} ($pct%)")
        }
        require(postSha == sha) {
            "Local content changed during transfer; original retained"
        }
        entry = entry.copy(
            verified = true,
            session = "",
            removed = false,
            status = OffloadJournal.Status.VERIFIED,
            bytesUploaded = item.bytes,
            lastError = "",
            updatedAt = System.currentTimeMillis()
        )
        journal.save(entry)
        return entry
    }

    /** Enqueue and transfer a batch with durable state, cancellation support, and per-file error isolation. */
    fun uploadBatch(
        root: File,
        account: Account,
        items: List<Recovery.Item>,
        listener: BatchListener = object : BatchListener {},
        mirrorFolders: Boolean = false
    ): BatchResult {
        bindAccount(account)
        val unique = items.distinctBy { it.path }
        val queued = journal.enqueueBatch(account, unique)
        val totalBytes = unique.sumOf { it.bytes }
        var completedBytes = 0L
        var attempted = 0
        var verified = 0
        var failed = 0
        var paused = 0
        var wasCancelled = false
        var blocker: String? = null
        val failures = ArrayList<BatchItemFailure>()

        for ((index, item) in unique.withIndex()) {
            if (cancelled.get() || Thread.currentThread().isInterrupted || !storageAllowed()) {
                wasCancelled = true
                break
            }
            attempted++
            listener.onItemStage(index, unique.size, item, "Hashing ${item.file.name}")
            try {
                upload(
                    root = root,
                    item = item,
                    account = account,
                    progress = { sent, total ->
                        listener.onItemProgress(index, unique.size, item, sent, total, completedBytes + sent, totalBytes)
                    },
                    onStatus = { msg -> listener.onItemStage(index, unique.size, item, msg) },
                    mirrorFolders = mirrorFolders
                )
                verified++
                completedBytes += item.bytes
            } catch (_: InterruptedException) {
                wasCancelled = true
                paused++
                val wasInterrupted = Thread.interrupted()
                try {
                    val latest = journal.findByFile(account.id, item) ?: queued[index]
                    if (!latest.verified && !latest.removed) {
                        journal.save(
                            latest.copy(
                                status = OffloadJournal.Status.PAUSED,
                                lastError = "Paused; resume to continue",
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }
                } finally {
                    if (wasInterrupted) Thread.currentThread().interrupt()
                }
                break
            } catch (e: Exception) {
                val msg = (e.message ?: e.javaClass.simpleName).take(240)
                val latest = journal.findByFile(account.id, item) ?: queued[index]
                if (e is DriveException && e.reason == "accountMismatch") {
                    wasCancelled = true
                    paused++
                    blocker = msg
                    if (!latest.verified && !latest.removed) {
                        journal.save(
                            latest.copy(
                                status = OffloadJournal.Status.PAUSED,
                                lastError = msg,
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }
                    break
                }
                failed++
                failures.add(BatchItemFailure(item.path, msg))
                if (!latest.verified && !latest.removed) {
                    journal.save(
                        latest.copy(
                            status = OffloadJournal.Status.FAILED,
                            lastError = msg,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
                if (e is DriveException && e.stopsBatch) {
                    blocker = msg
                    break
                }
            }
        }
        return BatchResult(
            total = unique.size,
            attempted = attempted,
            verified = verified,
            failed = failed,
            paused = paused,
            cancelled = wasCancelled,
            blocker = blocker,
            failures = failures
        )
    }

    /** Fetch server metadata again and rehash local contents before an explicitly authorized delete. */
    fun removeVerified(root: File, account: Account, item: Recovery.Item, entry: OffloadJournal.Entry): FileActions.Change {
        checkActive()
        bindAccount(account)
        require(
            entry.verified &&
                !entry.removed &&
                entry.account == account.id &&
                entry.path == item.path &&
                entry.bytes == item.bytes &&
                entry.modified == item.modified
        ) { "No matching verified receipt" }
        require(hash(root, item, { checkActive() }) == entry.sha) { "Local content changed; original retained" }
        val meta = metadata(entry.remote)
        if (meta == null || !matches(meta, entry.remote, entry.bytes, entry.sha)) {
            val reason = when {
                meta == null -> "Drive copy missing; original retained"
                meta.optBoolean("trashed", false) -> "Drive copy was trashed; original retained"
                !meta.optBoolean("ownedByMe", false) -> "Drive copy ownership check failed; original retained"
                meta.optJSONObject("capabilities")?.optBoolean("canDownload", false) != true -> "Drive copy is not downloadable; original retained"
                else -> "Drive copy size or SHA-256 mismatch; original retained"
            }
            journal.save(
                entry.copy(
                    verified = false,
                    status = OffloadJournal.Status.FAILED,
                    lastError = reason,
                    updatedAt = System.currentTimeMillis()
                )
            )
            throw DriveException(ErrorKind.REMOTE_INVALID, 200, "remoteInvalid", reason)
        }
        check(storageAllowed()) { "Local permission revoked" }
        return FileActions.delete(root, item)
    }
}
