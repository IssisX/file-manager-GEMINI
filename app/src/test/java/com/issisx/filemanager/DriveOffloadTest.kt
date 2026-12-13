package com.issisx.filemanager

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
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
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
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
        DriveTransferService.documentClientFactory = { ctx, _ ->
            DocumentOffload(
                transport = DocumentOffload.ContentResolverTransport(ctx.applicationContext)
            )
        }
        TestFsDocumentsProvider.reset()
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

    private fun setupTestDocumentsProvider(backingRoot: File) {
        TestFsDocumentsProvider.reset()
        TestFsDocumentsProvider.backingRoot = backingRoot.canonicalFile
        val info = android.content.pm.ProviderInfo().apply {
            authority = TEST_DOC_AUTHORITY
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(TestFsDocumentsProvider::class.java).create(info)
    }

    @Test
    fun documentOffloadRejectsSameFolderSourceAndSelfTargetWithoutOverwritingOrDeleting() {
        val originalBytes = "irreplaceable camera clip payload".repeat(120).toByteArray()
        val source = createFile("DCIM/Camera/clip.mp4", originalBytes)
        // Mount provider directly over `root` so DCIM/Camera in the provider is the physical source folder.
        setupTestDocumentsProvider(root)

        val docOffload = DocumentOffload(
            transport = DocumentOffload.ContentResolverTransport(context),
            storageAllowed = { true }
        )

        // 1. Tree target pointing to the source file's own directory (`DCIM/Camera`).
        val sameFolderTreeUri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root/DCIM/Camera")
        val treeResult = docOffload.transferBatch(
            root = root,
            items = listOf(source),
            targets = DocumentOffload.TargetSpec(treeUri = sameFolderTreeUri, mirrorFolders = false)
        )
        assertEquals("Tree result: ${treeResult.failures}", 0, treeResult.verified)
        assertEquals(1, treeResult.failed)
        assertTrue("Source file must not be deleted", source.file.exists())
        assertArrayEquals("Source file bytes must not be truncated or altered", originalBytes, source.file.readBytes())
        assertEquals(0, TestFsDocumentsProvider.deleteCalls.get())

        // 2. Explicit per-file URI resolving to the exact same physical source file (`Os.fstat` / FD match).
        val selfDocUri = DocumentsContract.buildDocumentUri(TEST_DOC_AUTHORITY, "root/DCIM/Camera/clip.mp4")
        val directResult = docOffload.transferBatch(
            root = root,
            items = listOf(source),
            targets = DocumentOffload.TargetSpec(perFileUris = mapOf(source.path to selfDocUri))
        )
        assertEquals(0, directResult.verified)
        assertEquals(1, directResult.failed)
        assertTrue(
            "Expected self-target rejection, got: ${directResult.failures}",
            directResult.failures.single().message.contains("source file", ignoreCase = true)
        )
        assertTrue("Source file must remain intact after self-URI rejection", source.file.exists())
        assertArrayEquals(originalBytes, source.file.readBytes())
        assertEquals(0, TestFsDocumentsProvider.deleteCalls.get())
    }

    @Test
    fun documentOffloadRefusesExistingDestinationAndPreservesPreexistingBytes() {
        val sourceBytes = "new local version of report".toByteArray()
        val existingDestBytes = "preexisting destination document that must never be overwritten".toByteArray()
        val source = createFile("Documents/report.pdf", sourceBytes)

        val providerDir = File(root, "_saf_dest").apply { mkdirs() }
        val preexistingFlat = File(providerDir, "report.pdf").apply { writeBytes(existingDestBytes) }
        val preexistingMirrored = File(providerDir, "mirrored/Documents/report.pdf").apply {
            parentFile?.mkdirs()
            writeBytes(existingDestBytes)
        }
        setupTestDocumentsProvider(providerDir)

        val docOffload = DocumentOffload(
            transport = DocumentOffload.ContentResolverTransport(context),
            storageAllowed = { true }
        )

        // Flat tree copy into folder that already has `report.pdf`.
        val rootTreeUri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root")
        val flatRes = docOffload.transferBatch(
            root = root,
            items = listOf(source),
            targets = DocumentOffload.TargetSpec(treeUri = rootTreeUri, mirrorFolders = false)
        )
        assertEquals(0, flatRes.verified)
        assertEquals(1, flatRes.failed)
        assertTrue(
            "Expected already-exists failure, got: ${flatRes.failures}",
            flatRes.failures.single().message.contains("already exists", ignoreCase = true)
        )
        assertTrue(preexistingFlat.exists())
        assertArrayEquals("Preexisting destination must not be overwritten or deleted", existingDestBytes, preexistingFlat.readBytes())
        assertArrayEquals(sourceBytes, source.file.readBytes())

        // Mirrored tree copy into folder where `Documents/report.pdf` already exists.
        val mirroredTreeUri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root/mirrored")
        val mirrorRes = docOffload.transferBatch(
            root = root,
            items = listOf(source),
            targets = DocumentOffload.TargetSpec(treeUri = mirroredTreeUri, mirrorFolders = true)
        )
        assertEquals(0, mirrorRes.verified)
        assertEquals(1, mirrorRes.failed)
        assertTrue(preexistingMirrored.exists())
        assertArrayEquals(existingDestBytes, preexistingMirrored.readBytes())

        // Explicit per-file URI pointing to an existing populated document must also refuse overwrite and never delete it.
        val existingDocUri = DocumentsContract.buildDocumentUri(TEST_DOC_AUTHORITY, "root/report.pdf")
        val explicitRes = docOffload.transferBatch(
            root = root,
            items = listOf(source),
            targets = DocumentOffload.TargetSpec(perFileUris = mapOf(source.path to existingDocUri))
        )
        assertEquals(0, explicitRes.verified)
        assertEquals(1, explicitRes.failed)
        assertTrue(preexistingFlat.exists())
        assertArrayEquals(existingDestBytes, preexistingFlat.readBytes())
        assertEquals(0, TestFsDocumentsProvider.deleteCalls.get())
    }

    @Test
    fun documentOffloadHandlesFlatSameNameInputsWithoutClobberingFirstCopy() {
        val bytesA = "first notes from folder A".toByteArray()
        val bytesB = "second notes from folder B".toByteArray()
        val itemA = createFile("Work/notes.txt", bytesA)
        val itemB = createFile("Personal/notes.txt", bytesB)

        val providerDir = File(root, "_saf_same_name").apply {
            File(this, "flat").mkdirs()
            File(this, "mirrored").mkdirs()
        }
        setupTestDocumentsProvider(providerDir)
        val docOffload = DocumentOffload(
            transport = DocumentOffload.ContentResolverTransport(context),
            storageAllowed = { true }
        )

        // Flat mode (`mirrorFolders = false`): first succeeds, second collides and fails without clobbering or deleting first!
        val flatTree = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root/flat")
        val flatResult = docOffload.transferBatch(
            root = root,
            items = listOf(itemA, itemB),
            targets = DocumentOffload.TargetSpec(treeUri = flatTree, mirrorFolders = false)
        )
        assertEquals("Flat failures: ${flatResult.failures}", 1, flatResult.verified)
        assertEquals(1, flatResult.failed)
        val savedFlat = File(providerDir, "flat/notes.txt")
        assertTrue("First copied document must still exist", savedFlat.isFile)
        assertArrayEquals("First copied document must retain itemA's bytes", bytesA, savedFlat.readBytes())
        assertTrue(itemA.file.exists())
        assertTrue(itemB.file.exists())

        // Mirrored mode (`mirrorFolders = true`): both succeed in distinct subdirectories.
        val mirroredTree = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root/mirrored")
        val mirroredResult = docOffload.transferBatch(
            root = root,
            items = listOf(itemA, itemB),
            targets = DocumentOffload.TargetSpec(treeUri = mirroredTree, mirrorFolders = true)
        )
        assertEquals("Mirrored failures: ${mirroredResult.failures}", 2, mirroredResult.verified)
        assertEquals(0, mirroredResult.failed)
        assertArrayEquals(bytesA, File(providerDir, "mirrored/Work/notes.txt").readBytes())
        assertArrayEquals(bytesB, File(providerDir, "mirrored/Personal/notes.txt").readBytes())
    }

    @Test
    fun documentOffloadInterruptedCopyCleansUpOnlyNewlyCreatedTarget() {
        val largeBytes = ByteArray(650 * 1024) { (it * 19).toByte() }
        val large = createFile("Movies/large.mp4", largeBytes)
        val preexistingBytes = "preexisting sibling file".toByteArray()

        val providerDir = File(root, "_saf_interrupt").apply { mkdirs() }
        val preexisting = File(providerDir, "keep.txt").apply { writeBytes(preexistingBytes) }
        setupTestDocumentsProvider(providerDir)
        val treeUri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root")

        // Case A: Mid-stream provider write failure (after partial bytes hit disk).
        TestFsDocumentsProvider.failWriteAfterBytes["large.mp4"] = 64 * 1024
        val failingClient = DocumentOffload(
            transport = DocumentOffload.ContentResolverTransport(context),
            storageAllowed = { true }
        )
        val failedRes = failingClient.transferBatch(
            root = root,
            items = listOf(large),
            targets = DocumentOffload.TargetSpec(treeUri = treeUri, mirrorFolders = false)
        )
        assertEquals(0, failedRes.verified)
        assertEquals(1, failedRes.failed)
        assertFalse("Newly created incomplete target must be deleted", File(providerDir, "large.mp4").exists())
        assertTrue("Preexisting destination sibling must remain untouched", preexisting.exists())
        assertArrayEquals(preexistingBytes, preexisting.readBytes())
        assertArrayEquals("Local source must remain intact", largeBytes, large.file.readBytes())

        // Case B: User cancellation mid-copy (after first 256 KiB chunk).
        TestFsDocumentsProvider.failWriteAfterBytes.clear()
        val cancellingClient = DocumentOffload(
            transport = DocumentOffload.ContentResolverTransport(context),
            storageAllowed = { true }
        )
        val cancelRes = cancellingClient.transferBatch(
            root = root,
            items = listOf(large),
            targets = DocumentOffload.TargetSpec(treeUri = treeUri, mirrorFolders = false),
            listener = object : DriveOffload.BatchListener {
                override fun onItemProgress(
                    index: Int,
                    total: Int,
                    item: Recovery.Item,
                    itemSent: Long,
                    itemTotal: Long,
                    batchSent: Long,
                    batchTotal: Long
                ) {
                    if (itemSent >= 256 * 1024) {
                        cancellingClient.cancel()
                    }
                }
            }
        )
        assertTrue(cancelRes.cancelled)
        assertEquals(0, cancelRes.verified)
        assertFalse("Cancelled partial target must be deleted", File(providerDir, "large.mp4").exists())
        assertTrue(preexisting.exists())
        assertArrayEquals(preexistingBytes, preexisting.readBytes())
        assertArrayEquals(largeBytes, large.file.readBytes())
    }

    @Test
    fun documentOffloadStaysCopyOnlyRejectsDuplicateUrisAndAccuratelyClassifiesProviders() {
        // 1. Provider classification never labels local providers as Google Drive.
        val localExt = DocumentOffload.classifyProvider(
            Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADownload")
        )
        assertTrue(localExt.isLocalProvider)
        assertFalse(localExt.isGoogleDriveProvider)
        assertFalse(localExt.label.contains("Google Drive", ignoreCase = true))

        val localDownloads = DocumentOffload.classifyProvider(
            Uri.parse("content://com.android.providers.downloads.documents/document/42")
        )
        assertTrue(localDownloads.isLocalProvider)
        assertFalse(localDownloads.isGoogleDriveProvider)

        val driveSaf = DocumentOffload.classifyProvider(
            Uri.parse("content://com.google.android.apps.docs.storage/document/acc%3D1%3Bdoc%3D99")
        )
        assertTrue(driveSaf.isGoogleDriveProvider)
        assertFalse(driveSaf.isLocalProvider)
        assertTrue(driveSaf.label.contains("copy-only", ignoreCase = true))

        // 2. Duplicate explicit target URIs in a batch fail both colliding items without writing.
        val clip1 = createFile("DCIM/Camera/a.mp4", "clip-A".repeat(100).toByteArray())
        val clip2 = createFile("DCIM/Camera/b.mp4", "clip-B".repeat(100).toByteArray())
        val providerDir = File(root, "_saf_service").apply { mkdirs() }
        setupTestDocumentsProvider(providerDir)

        val rootDocUri = DocumentsContract.buildDocumentUri(TEST_DOC_AUTHORITY, "root")
        val sharedTargetUri = DocumentsContract.createDocument(
            context.contentResolver,
            rootDocUri,
            "video/mp4",
            "shared.mp4"
        )!!
        val docOffload = DocumentOffload(
            transport = DocumentOffload.ContentResolverTransport(context),
            storageAllowed = { true }
        )
        val dupResult = docOffload.transferBatch(
            root = root,
            items = listOf(clip1, clip2),
            targets = DocumentOffload.TargetSpec(
                perFileUris = mapOf(clip1.path to sharedTargetUri, clip2.path to sharedTargetUri)
            )
        )
        assertEquals(0, dupResult.verified)
        assertEquals(2, dupResult.failed)
        assertEquals(0L, File(providerDir, "shared.mp4").length())

        // 3. DriveTransferService runs picker copy via real ContentResolverTransport, suppresses delete prompts,
        //    and NEVER records VERIFIED cloud receipts in OffloadJournal.
        val uri1 = DocumentsContract.createDocument(context.contentResolver, rootDocUri, "video/mp4", "a_out.mp4")!!
        val uri2 = DocumentsContract.createDocument(context.contentResolver, rootDocUri, "video/mp4", "b_out.mp4")!!
        DriveTransferService.documentClientFactory = { ctx, _ ->
            DocumentOffload(
                transport = DocumentOffload.ContentResolverTransport(ctx.applicationContext),
                storageAllowed = { true }
            )
        }
        val copyAccount = DriveOffload.Account(DocumentOffload.COPY_ONLY_ACCOUNT_ID, DocumentOffload.providerLabel(uri1))
        val started = DriveTransferService.startBatch(
            context,
            DriveTransferService.JobRequest(
                token = "",
                account = copyAccount,
                root = root,
                items = listOf(clip1, clip2),
                mirrorFolders = false,
                documentTargets = DocumentOffload.TargetSpec(
                    perFileUris = mapOf(clip1.path to uri1, clip2.path to uri2)
                ),
                promptDeleteAfterVerify = true // Even if caller passes true, service MUST force false for picker copies.
            )
        )
        assertTrue(started)
        val startIntent = Shadows.shadowOf(context as android.app.Application).nextStartedService
        val controller = Robolectric.buildService(DriveTransferService::class.java, startIntent)
            .create()
            .startCommand(0, 1)
        try {
            val deadline = System.currentTimeMillis() + 10_000L
            while (DriveTransferService.isRunning() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertFalse(DriveTransferService.isRunning())
            val finalState = DriveTransferService.state
            assertTrue(finalState.isPickerCopy)
            assertFalse("Picker copy must never prompt post-copy local deletion", finalState.promptDeleteAfterVerify)
            assertEquals(2, finalState.lastResult!!.verified)
            assertEquals(0, finalState.lastResult!!.failed)
            assertArrayEquals(clip1.file.readBytes(), File(providerDir, "a_out.mp4").readBytes())
            assertArrayEquals(clip2.file.readBytes(), File(providerDir, "b_out.mp4").readBytes())
            assertTrue(clip1.file.exists())
            assertTrue(clip2.file.exists())

            val serviceJournal = OffloadJournal(context)
            try {
                assertTrue(
                    "Provider stream read-back must never write VERIFIED offload receipts",
                    serviceJournal.allReceipts().isEmpty()
                )
            } finally {
                serviceJournal.close()
            }
        } finally {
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

    companion object {
        private const val TEST_DOC_AUTHORITY = "com.issisx.filemanager.testdocs"
    }

    /**
     * Real [DocumentsProvider] backed by a temporary directory on disk so tests exercise Android's
     * actual [android.content.ContentResolver] + [DocumentsContract] URI, cursor, FD stat, create,
     * and delete contracts under Robolectric.
     */
    class TestFsDocumentsProvider : DocumentsProvider() {
        companion object {
            @Volatile lateinit var backingRoot: File
            val failWriteAfterBytes = ConcurrentHashMap<String, Int>()
            val deleteCalls = AtomicInteger(0)

            private val DEFAULT_ROOT_PROJECTION = arrayOf(
                DocumentsContract.Root.COLUMN_ROOT_ID,
                DocumentsContract.Root.COLUMN_DOCUMENT_ID,
                DocumentsContract.Root.COLUMN_TITLE,
                DocumentsContract.Root.COLUMN_FLAGS
            )
            private val DEFAULT_DOC_PROJECTION = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_FLAGS
            )

            fun reset() {
                failWriteAfterBytes.clear()
                deleteCalls.set(0)
            }
        }

        override fun onCreate(): Boolean = true

        private fun fileForDocId(docId: String): File {
            val base = backingRoot.canonicalFile
            val rel = when {
                docId == "root" -> ""
                docId.startsWith("root/") -> docId.removePrefix("root/")
                else -> throw SecurityException("Unknown document ID prefix: $docId")
            }
            val target = if (rel.isEmpty()) base else File(base, rel).canonicalFile
            if (target.path != base.path && !target.path.startsWith(base.path + File.separator)) {
                throw SecurityException("Document ID escapes provider root: $docId")
            }
            return target
        }

        private fun docIdForFile(file: File): String {
            val base = backingRoot.canonicalFile.path
            val target = file.canonicalFile.path
            return if (target == base) "root" else "root/" + target.removePrefix(base + File.separator).replace(File.separatorChar, '/')
        }

        override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
            return try {
                val parent = fileForDocId(parentDocumentId)
                val child = fileForDocId(documentId)
                child.path == parent.path || child.path.startsWith(parent.path + File.separator)
            } catch (_: Exception) {
                false
            }
        }

        override fun queryRoots(projection: Array<out String>?): Cursor {
            val c = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
            c.newRow()
                .add(DocumentsContract.Root.COLUMN_ROOT_ID, "test-root")
                .add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, "root")
                .add(DocumentsContract.Root.COLUMN_TITLE, "Test SAF Storage")
                .add(DocumentsContract.Root.COLUMN_FLAGS, DocumentsContract.Root.FLAG_SUPPORTS_CREATE or DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD)
            return c
        }

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
            val file = fileForDocId(documentId)
            if (!file.exists()) throw FileNotFoundException("No document for $documentId")
            val c = MatrixCursor(projection ?: DEFAULT_DOC_PROJECTION)
            includeFile(c, file)
            return c
        }

        override fun queryChildDocuments(
            parentDocumentId: String,
            projection: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val parent = fileForDocId(parentDocumentId)
            if (!parent.isDirectory) throw FileNotFoundException("Not a directory: $parentDocumentId")
            val c = MatrixCursor(projection ?: DEFAULT_DOC_PROJECTION)
            parent.listFiles()?.sortedBy { it.name }?.forEach { child -> includeFile(c, child) }
            return c
        }

        override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
            val parent = fileForDocId(parentDocumentId)
            if (!parent.isDirectory) throw FileNotFoundException("Parent not directory: $parentDocumentId")
            var target = File(parent, displayName)
            // Mirror real Android FileSystemProvider behavior: auto-suffix on collision if caller failed to pre-check.
            var suffix = 1
            while (target.exists()) {
                val stem = displayName.substringBeforeLast('.', displayName)
                val ext = displayName.substringAfterLast('.', "")
                val alt = if (ext.isEmpty() || stem == displayName) "$displayName ($suffix)" else "$stem ($suffix).$ext"
                target = File(parent, alt)
                suffix++
            }
            if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                if (!target.mkdir()) throw IOException("Failed to mkdir $target")
            } else {
                if (!target.createNewFile()) throw IOException("Failed to createNewFile $target")
            }
            return docIdForFile(target)
        }

        override fun deleteDocument(documentId: String) {
            deleteCalls.incrementAndGet()
            val file = fileForDocId(documentId)
            if (!file.exists() || !file.deleteRecursively()) {
                throw FileNotFoundException("Failed to delete $documentId")
            }
        }

        override fun openDocument(
            documentId: String,
            mode: String,
            signal: CancellationSignal?
        ): ParcelFileDescriptor {
            val file = fileForDocId(documentId)
            if (!file.exists()) throw FileNotFoundException("Missing $documentId")
            val failCap = if (mode.contains('w')) failWriteAfterBytes[file.name] else null
            if (failCap != null) {
                val pipe = ParcelFileDescriptor.createReliablePipe()
                val readSide = pipe[0]
                val writeSide = pipe[1]
                Thread {
                    var total = 0
                    try {
                        ParcelFileDescriptor.AutoCloseInputStream(readSide).use { input ->
                            FileOutputStream(file).use { fos ->
                                val buf = ByteArray(16 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    val allowed = (failCap - total).coerceAtLeast(0)
                                    if (allowed > 0) {
                                        fos.write(buf, 0, minOf(n, allowed))
                                        fos.flush()
                                    }
                                    total += n
                                    if (total >= failCap) {
                                        try {
                                            readSide.closeWithError("Simulated provider write drop after $failCap bytes")
                                        } catch (_: Exception) {}
                                        break
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }.start()
                return writeSide
            }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        }

        private fun includeFile(cursor: MatrixCursor, file: File) {
            val docId = docIdForFile(file)
            val mime = if (file.isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
            val flags = if (file.isDirectory) {
                DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or DocumentsContract.Document.FLAG_SUPPORTS_DELETE
            } else {
                DocumentsContract.Document.FLAG_SUPPORTS_WRITE or DocumentsContract.Document.FLAG_SUPPORTS_DELETE
            }
            val row = cursor.newRow()
            for (col in cursor.columnNames) {
                when (col) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> row.add(docId)
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> row.add(if (docId == "root") "root" else file.name)
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> row.add(mime)
                    DocumentsContract.Document.COLUMN_SIZE -> row.add(if (file.isFile) file.length() else 0L)
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> row.add(file.lastModified())
                    DocumentsContract.Document.COLUMN_FLAGS -> row.add(flags)
                    else -> row.add(null)
                }
            }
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
