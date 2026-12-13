package com.issisx.filemanager

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Main-path verification for DriveOffload and OffloadJournal using real disposable files,
 * real Android SQLite (Robolectric), and an in-process Drive v3 resumable-upload harness.
 * Note: Not a substitute for live Google OAuth / live Drive API device verification.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DriveOffloadTest {
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var dbName: String
    private lateinit var journal: OffloadJournal
    private lateinit var transport: LocalDriveTransport

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        root = Files.createTempDirectory("drive-offload-test-").toFile().canonicalFile
        dbName = "drive-offload-test-${UUID.randomUUID()}.db"
        journal = OffloadJournal(context, dbName)
        transport = LocalDriveTransport()
    }

    @After
    fun tearDown() {
        DriveTransferService.clientFactory = { req, j ->
            DriveOffload(
                initialToken = req.token,
                journal = j,
                tokenRefresher = req.tokenRefresher,
                expectedAccountId = req.account.id
            )
        }
        DriveTransferService.documentClientFactory = { ctx, _, j ->
            DocumentOffload(
                journal = j,
                transport = DocumentOffload.ContentResolverTransport(ctx.applicationContext)
            )
        }
        journal.close()
        context.deleteDatabase(dbName)
        context.deleteDatabase("drive_offload.db")
        root.deleteRecursively()
    }

    private fun createFile(relativePath: String, content: ByteArray): Recovery.Item {
        val f = File(root, relativePath)
        f.parentFile?.mkdirs()
        f.writeBytes(content)
        return Recovery.Item(f, relativePath, f.length(), f.lastModified())
    }

    private fun newClient(
        token: String = transport.validToken,
        tokenRefresher: (() -> String?)? = null,
        storageAllowed: () -> Boolean = { true },
        chunkSizeBytes: Int = 256 * 1024
    ): DriveOffload = DriveOffload(
        initialToken = token,
        journal = journal,
        tokenRefresher = tokenRefresher,
        transport = transport,
        storageAllowed = storageAllowed,
        chunkSizeBytes = chunkSizeBytes,
        sleepMillis = { /* fast deterministic retries in unit tests */ },
        maxRetries = 3
    )

    @Test
    fun batchUploadVerifiesContentAndRetainsOriginals() {
        val small = createFile("docs/report.txt", "verified drive batch payload".repeat(200).toByteArray())
        val multiChunk = createFile("media/clip.bin", ByteArray(600 * 1024) { (it * 31).toByte() })
        val empty = createFile("docs/empty.txt", ByteArray(0))

        val client = newClient()
        val account = client.account()
        assertEquals("acct-1", account.id)
        assertEquals("tester@example.com", account.email)
        assertEquals(10_000_000_000L, account.quotaAvailable)

        val result = client.uploadBatch(root, account, listOf(small, multiChunk, empty))
        assertEquals(3, result.verified)
        assertEquals(0, result.failed)
        assertFalse(result.cancelled)

        // Originals must never be removed by upload.
        assertTrue(small.file.exists())
        assertTrue(multiChunk.file.exists())
        assertTrue(empty.file.exists())

        // Receipts persisted and remote content matches byte-for-byte.
        val receipts = journal.receipts(account.id)
        assertEquals(3, receipts.size)
        assertTrue(receipts.all { it.verified && !it.removed && it.status == OffloadJournal.Status.VERIFIED })
        val multiReceipt = receipts.first { it.path == multiChunk.path }
        assertArrayEquals(multiChunk.file.readBytes(), transport.storedBytes(multiReceipt.remote))
    }

    @Test
    fun interruptedBatchPersistsAndResumesFromConfirmedOffset() {
        val large = createFile("backup/archive.bin", ByteArray(700 * 1024) { (it * 17).toByte() })
        val second = createFile("backup/notes.txt", "second file in batch".toByteArray())

        val firstClient = newClient(chunkSizeBytes = 256 * 1024)
        val account = firstClient.account()
        var cancelledOnce = false

        val interrupted = firstClient.uploadBatch(
            root,
            account,
            listOf(large, second),
            object : DriveOffload.BatchListener {
                override fun onItemProgress(
                    index: Int,
                    total: Int,
                    item: Recovery.Item,
                    itemSent: Long,
                    itemTotal: Long,
                    batchSent: Long,
                    batchTotal: Long
                ) {
                    if (!cancelledOnce && index == 0 && itemSent >= 256 * 1024) {
                        cancelledOnce = true
                        firstClient.cancel()
                    }
                }
            }
        )
        assertTrue(interrupted.cancelled)
        assertEquals(0, interrupted.verified)

        // Close and reopen journal to verify persistence across restarts.
        journal.close()
        journal = OffloadJournal(context, dbName)
        val persisted = journal.allReceipts()
        assertEquals(2, persisted.size)
        val pausedLarge = persisted.first { it.path == large.path }
        val queuedSecond = persisted.first { it.path == second.path }
        assertEquals(OffloadJournal.Status.PAUSED, pausedLarge.status)
        assertTrue(pausedLarge.session.isNotEmpty())
        assertEquals(OffloadJournal.Status.QUEUED, queuedSecond.status)

        // Resume with a fresh client: should probe session and complete both files.
        val resumeClient = newClient(chunkSizeBytes = 256 * 1024)
        val resumed = resumeClient.uploadBatch(root, account, listOf(large, second))
        assertEquals(2, resumed.verified)
        assertEquals(0, resumed.failed)
        assertTrue(transport.probeRequests.get() >= 1)
        assertArrayEquals(large.file.readBytes(), transport.storedBytes(pausedLarge.remote))
    }

    @Test
    fun transientRateLimitAnd401TokenRefreshRecoverAutomatically() {
        val file = createFile("docs/retry.bin", ByteArray(300 * 1024) { (it * 7).toByte() })
        transport.failNextChunkResponses.addAll(listOf(429, 503))

        var refreshed = false
        val client = newClient(
            token = "expired-token",
            tokenRefresher = {
                refreshed = true
                transport.validToken
            },
            chunkSizeBytes = 256 * 1024
        )
        val account = client.account()
        assertTrue("Expected silent token refresh on HTTP 401", refreshed)

        val entry = client.upload(root, file, account, { _, _ -> })
        assertTrue(entry.verified)
        assertArrayEquals(file.file.readBytes(), transport.storedBytes(entry.remote))
    }

    @Test
    fun approvedLocalRemovalRequiresFreshRemoteAndLocalVerification() {
        val good = createFile("clean/good.bin", "safe to remove after verify".toByteArray())
        val tamperedLocal = createFile("clean/changed.bin", "original local content".toByteArray())
        val trashedRemote = createFile("clean/trashed.bin", "remote will be trashed".toByteArray())

        val client = newClient()
        val account = client.account()
        val batch = client.uploadBatch(root, account, listOf(good, tamperedLocal, trashedRemote))
        assertEquals(3, batch.verified)

        val goodEntry = journal.findByFile(account.id, good)!!
        val changedEntry = journal.findByFile(account.id, tamperedLocal)!!
        val trashedEntry = journal.findByFile(account.id, trashedRemote)!!

        // 1. Tampered local content must block deletion and keep local file.
        tamperedLocal.file.writeBytes("modified local content".toByteArray())
        try {
            client.removeVerified(root, account, tamperedLocal, changedEntry)
            fail("Expected modified local file to block deletion")
        } catch (_: IllegalArgumentException) {
            assertTrue(tamperedLocal.file.exists())
        }

        // 2. Trashed remote copy must block deletion, retain local file, and mark receipt unverified.
        transport.markTrashed(trashedEntry.remote)
        try {
            client.removeVerified(root, account, trashedRemote, trashedEntry)
            fail("Expected trashed remote file to block deletion")
        } catch (e: DriveOffload.DriveException) {
            assertEquals(DriveOffload.ErrorKind.REMOTE_INVALID, e.kind)
            assertTrue(trashedRemote.file.exists())
            val updated = journal.findByFile(account.id, trashedRemote)!!
            assertFalse(updated.verified)
            assertEquals(OffloadJournal.Status.FAILED, updated.status)
        }

        // 3. Re-uploading a previously trashed file allocates a fresh remote ID and succeeds.
        val reuploaded = client.upload(root, trashedRemote, account, { _, _ -> })
        assertTrue(reuploaded.verified)
        assertTrue(reuploaded.remote != trashedEntry.remote)

        // 4. Revoked storage permission must block deletion.
        val deniedClient = newClient(storageAllowed = { false })
        try {
            deniedClient.removeVerified(root, account, good, goodEntry)
            fail("Expected revoked storage permission to block deletion")
        } catch (_: IllegalStateException) {
            assertTrue(good.file.exists())
        }

        // 5. Verified remote + unchanged local + permission granted deletes local original.
        val deleted = client.removeVerified(root, account, good, goodEntry)
        assertEquals(good.path, deleted.source.path)
        assertFalse(good.file.exists())
    }

    @Test
    fun journalMigratesV1SchemaNonDestructively() {
        val v1DbName = "drive-v1-${UUID.randomUUID()}.db"
        val dbFile = context.getDatabasePath(v1DbName)
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.version = 1
            db.execSQL(
                "CREATE TABLE transfers(account TEXT NOT NULL,path TEXT NOT NULL,bytes INTEGER NOT NULL,modified INTEGER NOT NULL,sha TEXT NOT NULL,remote TEXT NOT NULL,session TEXT NOT NULL,verified INTEGER NOT NULL,removed INTEGER NOT NULL,PRIMARY KEY(account,path,bytes,modified,sha))"
            )
            val sha = "a".repeat(64)
            db.execSQL(
                "INSERT INTO transfers VALUES('acct-1','Download/old.zip',1024,1700000000000,'$sha','remote_v1','',1,0)"
            )
            db.execSQL(
                "INSERT INTO transfers VALUES('acct-1','Download/pending.zip',2048,1700000000000,'$sha','remote_v1_p','https://www.googleapis.com/upload/s1',0,0)"
            )
        }

        val migrated = OffloadJournal(context, v1DbName)
        try {
            val entries = migrated.allReceipts()
            assertEquals(2, entries.size)
            val verified = entries.first { it.path == "Download/old.zip" }
            val pending = entries.first { it.path == "Download/pending.zip" }
            assertEquals(OffloadJournal.Status.VERIFIED, verified.status)
            assertEquals(1024L, verified.bytesUploaded)
            assertEquals(OffloadJournal.Status.PAUSED, pending.status)
            assertEquals("https://www.googleapis.com/upload/s1", pending.session)
        } finally {
            migrated.close()
            context.deleteDatabase(v1DbName)
        }
    }

    @Test
    fun httpsTransportRejectsUnexpectedHostsAndCleartext() {
        val https = DriveOffload.HttpsDriveTransport()
        try {
            https.execute("http://www.googleapis.com/drive/v3/about", "GET", "tok")
            fail("Expected HTTP endpoint to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            https.execute("https://evil.example.com/drive/v3/about", "GET", "tok")
            fail("Expected non-Google host to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun mirrorFoldersCreatesAndReusesNestedDriveFoldersWithoutDuplicates() {
        val photo1 = createFile("DCIM/Camera/img1.jpg", "photo one payload".toByteArray())
        val photo2 = createFile("DCIM/Camera/img2.jpg", "photo two payload".toByteArray())
        val dl = createFile("Download/manual.pdf", "manual pdf payload".toByteArray())
        val topLevel = createFile("notes.txt", "root level file".toByteArray())

        val client1 = newClient()
        val account = client1.account()
        val firstBatch = client1.uploadBatch(root, account, listOf(photo1, dl, topLevel), mirrorFolders = true)
        assertEquals(3, firstBatch.verified)
        assertEquals(0, firstBatch.failed)

        // Expected folder tree: root("File Manager Offloads"), "DCIM", "DCIM/Camera", "Download" = 4 folders total.
        assertEquals(4, transport.folderCount())
        val rootFolderId = transport.folderIdByPath("__root__")!!
        val cameraFolderId = transport.folderIdByPath("DCIM/Camera")!!
        val downloadFolderId = transport.folderIdByPath("Download")!!

        assertEquals(cameraFolderId, transport.storedParent(journal.findByFile(account.id, photo1)!!.remote))
        assertEquals(downloadFolderId, transport.storedParent(journal.findByFile(account.id, dl)!!.remote))
        assertEquals(rootFolderId, transport.storedParent(journal.findByFile(account.id, topLevel)!!.remote))

        // A brand-new client (empty in-memory folderCache) should query Drive and reuse existing folders without creating duplicates.
        val client2 = newClient()
        val secondBatch = client2.uploadBatch(root, account, listOf(photo2), mirrorFolders = true)
        assertEquals(1, secondBatch.verified)
        assertEquals(4, transport.folderCount())
        assertEquals(cameraFolderId, transport.storedParent(journal.findByFile(account.id, photo2)!!.remote))
    }

    @Test
    fun driveTransferServiceRunsBatchAndSupportsPause() {
        val item1 = createFile("DCIM/batch_a.bin", ByteArray(300 * 1024) { (it * 13).toByte() })
        val item2 = createFile("DCIM/batch_b.bin", ByteArray(300 * 1024) { (it * 29).toByte() })
        val account = newClient().account()

        DriveTransferService.clientFactory = { req, serviceJournal ->
            DriveOffload(
                initialToken = req.token,
                journal = serviceJournal,
                tokenRefresher = req.tokenRefresher,
                transport = transport,
                storageAllowed = { true },
                chunkSizeBytes = 128 * 1024,
                sleepMillis = {},
                maxRetries = 2
            )
        }

        val started = DriveTransferService.startBatch(
            context,
            DriveTransferService.JobRequest(
                token = transport.validToken,
                account = account,
                root = root,
                items = listOf(item1, item2),
                mirrorFolders = true
            )
        )
        assertTrue("Expected DriveTransferService.startBatch to accept job", started)
        // Starting a second batch while one is active must be rejected.
        assertFalse(
            DriveTransferService.startBatch(
                context,
                DriveTransferService.JobRequest(transport.validToken, account, root, listOf(item1), mirrorFolders = false)
            )
        )

        val startIntent = Shadows.shadowOf(context as android.app.Application).nextStartedService
        assertNotNull("Expected foreground service start intent", startIntent)
        // Access token must never be placed in Intent extras.
        assertTrue(startIntent.extras == null || startIntent.extras!!.isEmpty)

        val controller = Robolectric.buildService(DriveTransferService::class.java, startIntent)
            .create()
            .startCommand(0, 1)

        val deadline = System.currentTimeMillis() + 10_000L
        while (DriveTransferService.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertFalse("Expected background batch to finish within timeout", DriveTransferService.isRunning())
        val finalState = DriveTransferService.state
        assertNotNull(finalState.lastResult)
        assertEquals(2, finalState.lastResult!!.verified)
        assertEquals(0, finalState.lastResult!!.failed)
        assertEquals(100, finalState.batchPercent)

        // Verify pause mid-transfer cleanly cancels and leaves partial progress resumable.
        val pauseItem = createFile("DCIM/pause_me.bin", ByteArray(512 * 1024) { (it * 5).toByte() })
        val chunkLatch = CountDownLatch(1)
        transport.onChunkHook = {
            chunkLatch.countDown()
            DriveTransferService.requestPause()
        }
        assertTrue(
            DriveTransferService.startBatch(
                context,
                DriveTransferService.JobRequest(transport.validToken, account, root, listOf(pauseItem), mirrorFolders = false)
            )
        )
        val secondIntent = Shadows.shadowOf(context as android.app.Application).nextStartedService
        controller.withIntent(secondIntent).startCommand(0, 2)
        assertTrue("Expected at least one chunk before pause", chunkLatch.await(5, TimeUnit.SECONDS))

        val pauseDeadline = System.currentTimeMillis() + 10_000L
        while (DriveTransferService.isRunning() && System.currentTimeMillis() < pauseDeadline) {
            Thread.sleep(20)
        }
        assertFalse(DriveTransferService.isRunning())
        assertTrue("Expected paused batch to report cancelled=true", DriveTransferService.state.lastResult!!.cancelled)
        assertTrue("Original file must remain untouched after pause", pauseItem.file.exists())

        transport.onChunkHook = null
        controller.destroy()
    }

    @Test
    fun refreshedTokenForDifferentOrUnverifiableAccountPausesWithoutUploading() {
        val file = createFile("docs/sensitive.bin", ByteArray(300 * 1024) { (it * 11).toByte() })
        val account = newClient().account()

        // Case A: 401 refresh returns a token belonging to a DIFFERENT Google Drive account (acct-2).
        transport.forceNextChunk401.set(true)
        val mismatchClient = DriveOffload(
            initialToken = transport.validToken,
            journal = journal,
            tokenRefresher = { transport.otherAccountToken },
            transport = transport,
            storageAllowed = { true },
            chunkSizeBytes = 128 * 1024,
            sleepMillis = {},
            maxRetries = 2,
            expectedAccountId = account.id
        )
        val mismatchResult = mismatchClient.uploadBatch(root, account, listOf(file))
        assertTrue("Expected mismatch batch to pause", mismatchResult.cancelled)
        assertEquals(0, mismatchResult.verified)
        assertEquals(0, mismatchResult.failed)
        assertEquals(1, mismatchResult.paused)
        assertNotNull(mismatchResult.blocker)
        assertEquals(0, transport.uploadCountForToken(transport.otherAccountToken))
        assertTrue("Original file must remain untouched", file.file.exists())
        val pausedEntry = journal.findByFile(account.id, file)!!
        assertEquals(OffloadJournal.Status.PAUSED, pausedEntry.status)

        // Case B: 401 refresh returns a token whose /about account identity cannot be verified.
        transport.forceNextChunk401.set(true)
        val unverifiableClient = DriveOffload(
            initialToken = transport.validToken,
            journal = journal,
            tokenRefresher = { transport.unverifiableToken },
            transport = transport,
            storageAllowed = { true },
            chunkSizeBytes = 128 * 1024,
            sleepMillis = {},
            maxRetries = 2,
            expectedAccountId = account.id
        )
        val unverifiableResult = unverifiableClient.uploadBatch(root, account, listOf(file))
        assertTrue("Expected unverifiable token refresh to pause", unverifiableResult.cancelled)
        assertEquals(0, unverifiableResult.verified)
        assertEquals(0, transport.uploadCountForToken(transport.unverifiableToken))
        assertTrue(file.file.exists())
    }

    @Test
    fun rejectedForegroundServiceStartRollsBackStateWithoutCrash() {
        val file = createFile("docs/fgs.bin", "fgs payload".toByteArray())
        val account = newClient().account()
        val rejectingApp = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent?): ComponentName? {
                throw IllegalStateException("ForegroundServiceStartNotAllowedException simulated")
            }
        }

        val started = DriveTransferService.startBatch(
            rejectingApp,
            DriveTransferService.JobRequest(
                token = transport.validToken,
                account = account,
                root = root,
                items = listOf(file),
                mirrorFolders = true
            )
        )
        assertFalse("Rejected foreground service launch must return false", started)
        assertFalse("Service state must not stay wedged as running", DriveTransferService.isRunning())
        assertNotNull(DriveTransferService.lastStartError)

        // Verify a subsequent valid launch succeeds (proving pendingJob was rolled back).
        DriveTransferService.clientFactory = { req, serviceJournal ->
            DriveOffload(
                initialToken = req.token,
                journal = serviceJournal,
                tokenRefresher = req.tokenRefresher,
                transport = transport,
                storageAllowed = { true },
                chunkSizeBytes = 128 * 1024,
                sleepMillis = {},
                maxRetries = 2,
                expectedAccountId = req.account.id
            )
        }
        assertTrue(
            "Subsequent foreground launch should succeed after rollback",
            DriveTransferService.startBatch(
                context,
                DriveTransferService.JobRequest(transport.validToken, account, root, listOf(file), mirrorFolders = false)
            )
        )
        val intent = Shadows.shadowOf(context as android.app.Application).nextStartedService
        val controller = Robolectric.buildService(DriveTransferService::class.java, intent)
            .create()
            .startCommand(0, 1)
        val deadline = System.currentTimeMillis() + 10_000L
        while (DriveTransferService.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals(1, DriveTransferService.state.lastResult!!.verified)
        controller.destroy()
    }

    @Test
    fun earlyPauseBeforeServiceStartPreventsUploadAndMarksPaused() {
        val file = createFile("DCIM/early_pause.bin", ByteArray(256 * 1024) { (it * 3).toByte() })
        val account = newClient().account()

        DriveTransferService.clientFactory = { req, serviceJournal ->
            DriveOffload(
                initialToken = req.token,
                journal = serviceJournal,
                tokenRefresher = req.tokenRefresher,
                transport = transport,
                storageAllowed = { true },
                chunkSizeBytes = 128 * 1024,
                sleepMillis = {},
                maxRetries = 2,
                expectedAccountId = req.account.id
            )
        }

        assertTrue(
            DriveTransferService.startBatch(
                context,
                DriveTransferService.JobRequest(transport.validToken, account, root, listOf(file), mirrorFolders = false)
            )
        )
        // Pause immediately BEFORE onStartCommand / worker thread even starts.
        DriveTransferService.requestPause()

        val startIntent = Shadows.shadowOf(context as android.app.Application).nextStartedService
        val controller = Robolectric.buildService(DriveTransferService::class.java, startIntent)
            .create()
            .startCommand(0, 1)

        val deadline = System.currentTimeMillis() + 10_000L
        while (DriveTransferService.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertFalse(DriveTransferService.isRunning())
        val result = DriveTransferService.state.lastResult!!
        assertTrue("Early pause must cancel batch", result.cancelled)
        assertEquals(0, result.verified)
        assertEquals(0, transport.uploadCountForToken(transport.validToken))
        assertTrue("Original file must remain intact", file.file.exists())
        controller.destroy()
    }

    @Test
    fun mirrorFoldersHandlesDeepNestedLongUtf8PathsWithinDrivePropertyLimit() {
        val deepDir = "Documents/2026-Projects/Android-Backups/アーカイブ-日本語フォルダ/Very-Long-Nested-Subdirectory-Name-Exceeding-Google-Drive-124-Byte-AppProperty-Limit/Final-Export"
        assertTrue(
            "Test path must exceed Drive's 117-byte raw value ceiling",
            deepDir.toByteArray(Charsets.UTF_8).size > 150
        )
        val f1 = createFile("$deepDir/file_one.bin", "first deep payload".toByteArray())
        val f2 = createFile("$deepDir/file_two.bin", "second deep payload".toByteArray())

        val client1 = newClient()
        val account = client1.account()
        val first = client1.uploadBatch(root, account, listOf(f1), mirrorFolders = true)
        assertEquals(1, first.verified)
        assertEquals(0, first.failed)
        val countAfterFirst = transport.folderCount()
        assertEquals(7, countAfterFirst) // root + 6 nested segments

        // Cold client must look up and reuse the exact same bounded folder properties without duplicates.
        val client2 = newClient()
        val second = client2.uploadBatch(root, account, listOf(f2), mirrorFolders = true)
        assertEquals(1, second.verified)
        assertEquals(countAfterFirst, transport.folderCount())
        val deepFolderId = transport.folderIdByPath(deepDir)!!
        assertEquals(deepFolderId, transport.storedParent(journal.findByFile(account.id, f1)!!.remote))
        assertEquals(deepFolderId, transport.storedParent(journal.findByFile(account.id, f2)!!.remote))
    }

    @Test
    fun duplicateOffloadTargetsRespectsKeepOneAndExplicitSelection() {
        val keep = createFile("DCIM/keep.jpg", "same".toByteArray())
        val extra1 = createFile("Download/copy1.jpg", "same".toByteArray())
        val extra2 = createFile("Backup/copy2.jpg", "same".toByteArray())
        val members = listOf(keep, extra1, extra2)

        // Default (no manual selection): keeps copy #1, offloads only extras.
        assertEquals(listOf(extra1, extra2), RecoveryActivity.duplicateOffloadTargets(members, emptySet()))
        // After "Select extras (keep 1)": offloads only the selected extras, never the keeper.
        assertEquals(listOf(extra1, extra2), RecoveryActivity.duplicateOffloadTargets(members, setOf(extra1.path, extra2.path)))
        // Explicit user subset selection: honors exact selected items in group.
        assertEquals(listOf(extra2), RecoveryActivity.duplicateOffloadTargets(members, setOf(extra2.path, "other/unrelated.txt")))
    }

    @Test
    fun accessNotConfiguredErrorExtractsActivationUrlAndProjectId() {
        val raw403 = """
            {
              "error": {
                "code": 403,
                "message": "Google Drive API has not been used in project 987654321098 before or it is disabled. Enable it by visiting https://console.developers.google.com/apis/api/drive.googleapis.com/overview?project=987654321098 then retry.",
                "errors": [
                  {
                    "domain": "usageLimits",
                    "reason": "accessNotConfigured",
                    "message": "Google Drive API has not been used in project 987654321098 before or it is disabled."
                  }
                ],
                "status": "PERMISSION_DENIED",
                "details": [
                  {
                    "@type": "type.googleapis.com/google.rpc.Help",
                    "links": [
                      {
                        "description": "Google developers console API activation",
                        "url": "https://console.developers.google.com/apis/api/drive.googleapis.com/overview?project=987654321098"
                      }
                    ]
                  },
                  {
                    "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                    "reason": "SERVICE_DISABLED",
                    "domain": "googleapis.com",
                    "metadata": {
                      "consumer": "projects/987654321098",
                      "service": "drive.googleapis.com"
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        transport.customAboutResponse = DriveOffload.Response(403, raw403, null, null)
        val client = newClient()
        try {
            client.account()
            fail("Expected HTTP 403 accessNotConfigured to throw DriveException")
        } catch (e: DriveOffload.DriveException) {
            assertTrue("Expected isApiNotEnabled=true", e.isApiNotEnabled)
            assertEquals("987654321098", e.projectId)
            assertEquals(
                "https://console.developers.google.com/apis/api/drive.googleapis.com/overview?project=987654321098",
                e.activationUrl
            )
        } finally {
            transport.customAboutResponse = null
        }
    }

    @Test
    fun documentOffloadVerifiesSha256ReadBackAndProtectsOriginalsOnRemoval() {
        val cameraClip = createFile("DCIM/Camera/20230919_210744.mp4", ByteArray(420 * 1024) { (it * 23).toByte() })
        val secondClip = createFile("DCIM/Camera/tampered_dest.mp4", "important video bytes".repeat(300).toByteArray())

        val memDocTransport = InMemoryDocumentTransport()
        val uri1 = android.net.Uri.parse("content://com.google.android.apps.docs.storage/document/acc%3D1%3Bdoc%3Dclip1")
        val uri2 = android.net.Uri.parse("content://com.google.android.apps.docs.storage/document/acc%3D1%3Bdoc%3Dclip2")

        DriveTransferService.documentClientFactory = { _, _, serviceJournal ->
            DocumentOffload(
                journal = serviceJournal,
                transport = memDocTransport,
                storageAllowed = { true }
            )
        }

        val account = DriveOffload.Account(DocumentOffload.ACCOUNT_ID, DocumentOffload.providerLabel(uri1))
        assertEquals("Google Drive (Android Picker)", account.email)

        val started = DriveTransferService.startBatch(
            context,
            DriveTransferService.JobRequest(
                token = "",
                account = account,
                root = root,
                items = listOf(cameraClip, secondClip),
                mirrorFolders = false,
                documentTargets = DocumentOffload.TargetSpec(
                    perFileUris = mapOf(
                        cameraClip.path to uri1,
                        secondClip.path to uri2
                    )
                ),
                promptDeleteAfterVerify = true
            )
        )
        assertTrue(started)
        val startIntent = Shadows.shadowOf(context as android.app.Application).nextStartedService
        val controller = Robolectric.buildService(DriveTransferService::class.java, startIntent)
            .create()
            .startCommand(0, 1)

        val deadline = System.currentTimeMillis() + 10_000L
        while (DriveTransferService.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertFalse(DriveTransferService.isRunning())
        val finalState = DriveTransferService.state
        assertTrue(finalState.promptDeleteAfterVerify)
        assertEquals(2, finalState.lastResult!!.verified)
        assertEquals(0, finalState.lastResult!!.failed)
        assertTrue(cameraClip.file.exists())
        assertTrue(secondClip.file.exists())
        assertArrayEquals(cameraClip.file.readBytes(), memDocTransport.bytesAt(uri1))

        val serviceJournal = OffloadJournal(context)
        try {
            val docClient = DocumentOffload(serviceJournal, memDocTransport, storageAllowed = { true })
            val entry1 = serviceJournal.findByFile(DocumentOffload.ACCOUNT_ID, cameraClip)!!
            val entry2 = serviceJournal.findByFile(DocumentOffload.ACCOUNT_ID, secondClip)!!
            assertTrue(DocumentOffload.isDocumentReceipt(entry1))

            // Tampering with destination bytes on Drive/Provider must block local deletion and mark receipt failed.
            memDocTransport.tamper(uri2, "corrupted remote payload".toByteArray())
            try {
                docClient.removeVerified(root, secondClip, entry2)
                fail("Expected tampered destination stream to block local deletion")
            } catch (e: DriveOffload.DriveException) {
                assertEquals(DriveOffload.ErrorKind.REMOTE_INVALID, e.kind)
                assertTrue("Original local file must remain untouched", secondClip.file.exists())
                val downgraded = serviceJournal.findByFile(DocumentOffload.ACCOUNT_ID, secondClip)!!
                assertFalse(downgraded.verified)
            }

            // Untampered destination + unchanged local SHA-256 allows verified local deletion.
            val change = docClient.removeVerified(root, cameraClip, entry1)
            assertEquals(cameraClip.path, change.source.path)
            assertFalse("Verified local original should be deleted", cameraClip.file.exists())
        } finally {
            serviceJournal.close()
            controller.destroy()
        }
    }

    @Test
    fun storageToolkitValidatesMediaCategoriesFolderCreationRenameAndIndexOverview() {
        val video = createFile("DCIM/Camera/movie.MP4", "video".toByteArray())
        val archive = createFile("Download/backup.tar.gz", "archive".toByteArray())
        assertTrue(StorageToolkit.MediaCategory.VIDEO.matches(video))
        assertFalse(StorageToolkit.MediaCategory.IMAGE.matches(video))
        assertTrue(StorageToolkit.MediaCategory.ARCHIVE.matches(archive))

        // Safe folder creation + rejection of traversal/protected paths/duplicates.
        val createdRel = StorageToolkit.createFolder(root, "DCIM", "OffloadStaging")
        assertEquals("DCIM/OffloadStaging", createdRel)
        assertTrue(File(root, createdRel).isDirectory)
        try {
            StorageToolkit.createFolder(root, "DCIM", "../escape")
            fail("Expected path separator in folder name to be rejected")
        } catch (_: IllegalArgumentException) {}
        try {
            StorageToolkit.createFolder(root, "Android/data", "blocked")
            fail("Expected Android/data protected location to be rejected")
        } catch (_: IllegalArgumentException) {}

        // Safe file rename without overwrite.
        val existing = createFile("DCIM/Camera/taken.mp4", "other".toByteArray())
        try {
            StorageToolkit.renameFile(root, video, "taken.mp4")
            fail("Expected rename onto existing file to be rejected")
        } catch (_: IllegalArgumentException) {
            assertTrue(video.file.exists())
            assertTrue(existing.file.exists())
        }
        val renamed = StorageToolkit.renameFile(root, video, "vacation_2026.mp4")
        assertFalse(video.file.exists())
        assertEquals("DCIM/Camera/vacation_2026.mp4", renamed.destination!!.path)
        assertTrue(renamed.destination!!.file.exists())

        // Non-blocking IndexOverview reads SQLite stats cleanly.
        val idx = Index(context)
        try {
            val overview = StorageToolkit.readSharedIndexOverview(idx, root)
            assertEquals(0, overview.indexedFiles)
            assertFalse(overview.modelStatus.isBlank())
        } finally {
            idx.dispose()
            context.deleteDatabase("intelligence.db")
        }
    }

    private class InMemoryDocumentTransport : DocumentOffload.DocumentTransport {
        private val blobs = ConcurrentHashMap<String, ByteArray>()

        fun bytesAt(uri: android.net.Uri): ByteArray = blobs.getValue(uri.toString())

        fun tamper(uri: android.net.Uri, newBytes: ByteArray) {
            blobs[uri.toString()] = newBytes
        }

        override fun openOutput(uri: android.net.Uri): java.io.OutputStream {
            return object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    blobs[uri.toString()] = toByteArray()
                }
            }
        }

        override fun openInput(uri: android.net.Uri): java.io.InputStream {
            val data = blobs[uri.toString()] ?: throw java.io.IOException("Missing URI $uri")
            return data.inputStream()
        }

        override fun resolveInTree(
            treeUri: android.net.Uri,
            relativePath: String,
            mimeType: String,
            mirrorFolders: Boolean
        ): android.net.Uri {
            val key = if (mirrorFolders) relativePath else relativePath.substringAfterLast('/')
            return android.net.Uri.parse("$treeUri/${android.net.Uri.encode(key)}")
        }

        override fun exists(uri: android.net.Uri): Boolean = blobs.containsKey(uri.toString())

        override fun deleteIncomplete(uri: android.net.Uri) {
            blobs.remove(uri.toString())
        }
    }

    /** In-process Drive v3 resumable-upload protocol harness for deterministic JVM verification. */
    private class LocalDriveTransport : DriveOffload.DriveTransport {
        val validToken = "valid-access-token"
        val otherAccountToken = "other-account-token"
        val unverifiableToken = "unverifiable-token"
        private val idSeq = AtomicInteger(1)
        val probeRequests = AtomicInteger(0)
        val failNextChunkResponses = ArrayDeque<Int>()
        val forceNextChunk401 = AtomicBoolean(false)
        @Volatile var onChunkHook: (() -> Unit)? = null
        @Volatile var customAboutResponse: DriveOffload.Response? = null

        private data class StoredFile(
            val id: String,
            val name: String,
            val bytes: ByteArray,
            val parentId: String? = null,
            var trashed: Boolean = false
        )

        private data class StoredFolder(
            val id: String,
            val name: String,
            val fmPath: String,
            val parentId: String?
        )

        private data class UploadSession(
            val id: String,
            val name: String,
            val totalLength: Long,
            val parentId: String?,
            val data: ByteArrayOutputStream = ByteArrayOutputStream()
        )

        private val files = ConcurrentHashMap<String, StoredFile>()
        private val folders = ConcurrentHashMap<String, StoredFolder>()
        private val sessions = ConcurrentHashMap<String, UploadSession>()
        private val uploadsByToken = ConcurrentHashMap<String, AtomicInteger>()

        override fun abortActive() = Unit

        fun storedBytes(remoteId: String): ByteArray = files.getValue(remoteId).bytes

        fun storedParent(remoteId: String): String? = files.getValue(remoteId).parentId

        fun folderCount(): Int = folders.size

        fun folderIdByPath(rawPath: String): String? {
            val expectedProp = DriveOffload.folderPropertyValue(rawPath)
            return folders.values.firstOrNull { it.fmPath == expectedProp }?.id
        }

        fun uploadCountForToken(token: String): Int = uploadsByToken[token]?.get() ?: 0

        fun markTrashed(remoteId: String) {
            files.getValue(remoteId).trashed = true
        }

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private fun metaJson(f: StoredFile): String = JSONObject()
            .put("id", f.id)
            .put("name", f.name)
            .put("size", f.bytes.size.toString())
            .put("sha256Checksum", sha256(f.bytes))
            .put("trashed", f.trashed)
            .put("ownedByMe", true)
            .put("capabilities", JSONObject().put("canDownload", true))
            .toString()

        override fun execute(
            url: String,
            method: String,
            token: String,
            headers: Map<String, String>,
            body: ByteArray?,
            streamLength: Long,
            streamWriter: (((ByteArray, Int, Int) -> Unit) -> Unit)?
        ): DriveOffload.Response {
            val uri = URI(url)
            val path = uri.path.orEmpty()
            val query = uri.rawQuery.orEmpty()

            if (method == "GET" && path == "/drive/v3/about") {
                customAboutResponse?.let { return it }
                return when (token) {
                    validToken -> {
                        val json = JSONObject()
                            .put("user", JSONObject().put("permissionId", "acct-1").put("emailAddress", "tester@example.com"))
                            .put("storageQuota", JSONObject().put("limit", "15000000000").put("usage", "5000000000"))
                        DriveOffload.Response(200, json.toString(), null, null)
                    }
                    otherAccountToken -> {
                        val json = JSONObject()
                            .put("user", JSONObject().put("permissionId", "acct-2").put("emailAddress", "other@example.com"))
                            .put("storageQuota", JSONObject().put("limit", "15000000000").put("usage", "1000000000"))
                        DriveOffload.Response(200, json.toString(), null, null)
                    }
                    unverifiableToken -> {
                        DriveOffload.Response(503, """{"error":{"code":503,"message":"Service Unavailable"}}""", null, null)
                    }
                    else -> DriveOffload.Response(
                        code = 401,
                        body = """{"error":{"code":401,"message":"Invalid Credentials","errors":[{"reason":"authError"}]}}""",
                        location = null,
                        range = null
                    )
                }
            }

            if (token != validToken && token != otherAccountToken) {
                return DriveOffload.Response(
                    code = 401,
                    body = """{"error":{"code":401,"message":"Invalid Credentials","errors":[{"reason":"authError"}]}}""",
                    location = null,
                    range = null
                )
            }
            val payload = when {
                streamWriter != null -> ByteArrayOutputStream().apply {
                    streamWriter { buf, off, len -> write(buf, off, len) }
                }.toByteArray()
                body != null -> body
                else -> ByteArray(0)
            }

            return when {
                method == "GET" && path == "/drive/v3/files/generateIds" -> {
                    val id = "remote_file_${idSeq.getAndIncrement()}"
                    DriveOffload.Response(200, JSONObject().put("ids", JSONArray().put(id)).toString(), null, null)
                }
                method == "GET" && path == "/drive/v3/files" -> {
                    val qParam = query.split("&").firstOrNull { it.startsWith("q=") }?.removePrefix("q=").orEmpty()
                    val decodedQ = URLDecoder.decode(qParam, "UTF-8")
                    val fmPathMatch = Regex("value='([^']*)'").find(decodedQ)?.groupValues?.get(1)
                    val parentMatch = Regex("'([^']+)' in parents").find(decodedQ)?.groupValues?.get(1)
                    val matched = folders.values.filter { f ->
                        (fmPathMatch == null || f.fmPath == fmPathMatch) &&
                            (parentMatch == null || f.parentId == parentMatch)
                    }
                    val arr = JSONArray()
                    matched.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name)) }
                    DriveOffload.Response(200, JSONObject().put("files", arr).toString(), null, null)
                }
                method == "POST" && path == "/drive/v3/files" -> {
                    val reqJson = JSONObject(payload.toString(Charsets.UTF_8))
                    val props = reqJson.optJSONObject("appProperties")
                    if (props != null) {
                        val keys = props.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = props.optString(k)
                            val totalBytes = k.toByteArray(Charsets.UTF_8).size + v.toByteArray(Charsets.UTF_8).size
                            if (totalBytes > 124) {
                                return DriveOffload.Response(
                                    400,
                                    """{"error":{"code":400,"message":"appProperties entry exceeds 124 UTF-8 bytes ($totalBytes)"}}""",
                                    null,
                                    null
                                )
                            }
                        }
                    }
                    val id = "remote_folder_${idSeq.getAndIncrement()}"
                    val name = reqJson.getString("name")
                    val fmPath = props?.optString("fm_path").orEmpty()
                    val parentId = reqJson.optJSONArray("parents")?.optString(0)?.takeIf { it.isNotEmpty() }
                    folders[id] = StoredFolder(id, name, fmPath, parentId)
                    DriveOffload.Response(200, JSONObject().put("id", id).toString(), null, null)
                }
                method == "GET" && path.startsWith("/drive/v3/files/") -> {
                    val id = path.removePrefix("/drive/v3/files/")
                    val stored = files[id]
                    if (stored == null) DriveOffload.Response(404, """{"error":{"code":404,"message":"File not found"}}""", null, null)
                    else DriveOffload.Response(200, metaJson(stored), null, null)
                }
                method == "POST" && path == "/upload/drive/v3/files" && query.contains("uploadType=resumable") -> {
                    uploadsByToken.computeIfAbsent(token) { AtomicInteger(0) }.incrementAndGet()
                    val reqJson = JSONObject(payload.toString(Charsets.UTF_8))
                    val id = reqJson.getString("id")
                    if (files.containsKey(id)) {
                        DriveOffload.Response(409, """{"error":{"code":409,"message":"Duplicate ID"}}""", null, null)
                    } else {
                        val total = headers.getValue("X-Upload-Content-Length").toLong()
                        val parentId = reqJson.optJSONArray("parents")?.optString(0)?.takeIf { it.isNotEmpty() }
                        val sessionId = "sess_${idSeq.getAndIncrement()}"
                        sessions[sessionId] = UploadSession(id, reqJson.getString("name"), total, parentId)
                        DriveOffload.Response(200, "", "https://www.googleapis.com/upload/session/$sessionId", null)
                    }
                }
                method == "PUT" && path.startsWith("/upload/session/") -> {
                    if (forceNextChunk401.compareAndSet(true, false)) {
                        return DriveOffload.Response(
                            401,
                            """{"error":{"code":401,"message":"Invalid Credentials","errors":[{"reason":"authError"}]}}""",
                            null,
                            null
                        )
                    }
                    uploadsByToken.computeIfAbsent(token) { AtomicInteger(0) }.incrementAndGet()
                    val sessionId = path.removePrefix("/upload/session/")
                    val session = sessions[sessionId]
                        ?: return DriveOffload.Response(404, """{"error":{"code":404,"message":"Session not found"}}""", null, null)
                    val range = headers["Content-Range"]
                    if (range != null && range.startsWith("bytes */")) {
                        probeRequests.incrementAndGet()
                        val uploaded = session.data.size()
                        val hdr = if (uploaded > 0) "bytes=0-${uploaded - 1}" else null
                        return DriveOffload.Response(308, "", null, hdr)
                    }
                    if (failNextChunkResponses.isNotEmpty()) {
                        val failCode = failNextChunkResponses.removeFirst()
                        val reason = if (failCode == 429) "rateLimitExceeded" else "backendError"
                        return DriveOffload.Response(
                            failCode,
                            """{"error":{"code":$failCode,"message":"Injected $failCode","errors":[{"reason":"$reason"}]}}""",
                            null,
                            null
                        )
                    }
                    if (session.totalLength == 0L) {
                        val stored = StoredFile(session.id, session.name, ByteArray(0), session.parentId)
                        files[session.id] = stored
                        sessions.remove(sessionId)
                        return DriveOffload.Response(200, metaJson(stored), null, null)
                    }
                    val m = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(range.orEmpty())
                        ?: return DriveOffload.Response(400, """{"error":{"code":400,"message":"Bad Content-Range"}}""", null, null)
                    val start = m.groupValues[1].toLong()
                    val end = m.groupValues[2].toLong()
                    val total = m.groupValues[3].toLong()
                    if (start != session.data.size().toLong() || payload.size.toLong() != (end - start + 1)) {
                        return DriveOffload.Response(400, """{"error":{"code":400,"message":"Offset mismatch"}}""", null, null)
                    }
                    session.data.write(payload)
                    onChunkHook?.invoke()
                    if (session.data.size().toLong() == total) {
                        val stored = StoredFile(session.id, session.name, session.data.toByteArray(), session.parentId)
                        files[session.id] = stored
                        sessions.remove(sessionId)
                        DriveOffload.Response(200, metaJson(stored), null, null)
                    } else {
                        DriveOffload.Response(308, "", null, "bytes=0-${session.data.size() - 1}")
                    }
                }
                else -> DriveOffload.Response(404, """{"error":{"code":404,"message":"Unknown path $path"}}""", null, null)
            }
        }
    }
}
