package com.issisx.filemanager

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

/**
 * Modular file management, media classification, and Content & OCR Index diagnostics helpers
 * respecting the shared-storage canonical path and no-overwrite safety rules.
 */
object StorageToolkit {

    enum class MediaCategory(val label: String, private val extensions: Set<String>) {
        ALL("All", emptySet()),
        VIDEO(
            "Videos",
            setOf("mp4", "mkv", "mov", "avi", "webm", "m4v", "3gp", "ts", "mts", "m2ts", "flv", "wmv")
        ),
        IMAGE(
            "Images",
            setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "dng", "raw", "arw", "cr2", "nef", "svg", "tif", "tiff")
        ),
        ARCHIVE(
            "Archives",
            setOf("zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "iso", "img", "dmg", "zst", "lz4")
        ),
        AUDIO(
            "Audio",
            setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "wma", "aiff", "alac")
        ),
        DOCS(
            "Docs & APKs",
            setOf("pdf", "docx", "doc", "xlsx", "xls", "pptx", "ppt", "txt", "md", "csv", "json", "xml", "html", "apk", "aab", "xapk", "epub")
        );

        fun matches(item: Recovery.Item): Boolean {
            if (this == ALL) return true
            val ext = item.file.extension.lowercase(Locale.ROOT)
            return ext in extensions
        }
    }

    data class IndexIssue(
        val path: String,
        val state: String,
        val detail: String
    )

    data class IndexOverview(
        val modelStatus: String,
        val neuralReady: Boolean,
        val totalEntries: Int,
        val indexedFiles: Int,
        val chunks: Int,
        val embeddedChunks: Int,
        val stateSummary: String,
        val issues: List<IndexIssue>
    )

    private fun resolveSafe(root: File, path: String): File {
        require(
            !path.startsWith("/") &&
                path.split('/').none { it == "." || it == ".." } &&
                (path.isEmpty() || path.split('/').none { it.isEmpty() })
        ) { "Invalid relative path" }
        require(
            path != "Android/data" && !path.startsWith("Android/data/") &&
                path != "Android/obb" && !path.startsWith("Android/obb/")
        ) { "Protected location" }
        val result = File(root, path).absoluteFile
        require(
            result.canonicalFile == result &&
                (result == root || result.path.startsWith(root.path + File.separator))
        ) { "Unsafe or redirected path" }
        return result
    }

    fun validateSingleName(rawName: String, label: String): String {
        val clean = rawName.trim()
        require(clean.isNotEmpty()) { "$label cannot be empty" }
        require(clean != "." && clean != "..") { "Invalid $label" }
        require(!clean.contains('/') && !clean.contains('\\') && !clean.contains('\u0000')) {
            "$label cannot contain path separators"
        }
        require(clean.toByteArray(Charsets.UTF_8).size <= 255) { "$label is too long" }
        return clean
    }

    /** Creates a new folder under [parentRel] without overwriting any existing file or folder. */
    fun createFolder(root: File, parentRel: String, rawName: String): String {
        val base = root.canonicalFile
        val cleanName = validateSingleName(rawName, "Folder name")
        val parentDir = resolveSafe(base, parentRel)
        require(parentDir.isDirectory) { "Parent folder unavailable" }
        val newRel = if (parentRel.isEmpty()) cleanName else "$parentRel/$cleanName"
        val target = resolveSafe(base, newRel)
        require(!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "A file or folder named '$cleanName' already exists"
        }
        Files.createDirectory(target.toPath())
        return newRel
    }

    /** Safely renames [expected] inside its current directory with full unchanged-source validation and no overwrite. */
    fun renameFile(root: File, expected: Recovery.Item, rawNewName: String): FileActions.Change {
        val base = root.canonicalFile
        val cleanName = validateSingleName(rawNewName, "File name")
        val from = FileActions.validatedSource(base, expected)
        val parentRel = expected.path.substringBeforeLast('/', "")
        val newRel = if (parentRel.isEmpty()) cleanName else "$parentRel/$cleanName"
        val target = resolveSafe(base, newRel)
        require(target != from) { "Enter a different file name" }
        require(!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "A file or folder named '$cleanName' already exists"
        }
        Files.move(from.toPath(), target.toPath())
        return FileActions.Change(
            expected,
            Recovery.Item(target, newRel, expected.bytes, expected.modified)
        )
    }

    /** Fast non-blocking inspection of persisted shared-storage content index coverage and issues. */
    fun readSharedIndexOverview(index: Index, storageRoot: File): IndexOverview {
        val status = try {
            index.modelStatus()
        } catch (e: Exception) {
            "Local encoder unavailable: ${e.message ?: e.javaClass.simpleName}"
        }
        val neuralReady = status.startsWith("Neural model:")
        val rootKey = "shared:" + storageRoot.canonicalFile.absolutePath
        val db = index.readableDatabase

        var totalEntries = 0
        var indexedFiles = 0
        val states = ArrayList<String>()
        db.rawQuery(
            "SELECT state, count(*) FROM files WHERE root=? GROUP BY state ORDER BY count(*) DESC",
            arrayOf(rootKey)
        ).use { c ->
            while (c.moveToNext()) {
                val st = c.getString(0).orEmpty()
                val count = c.getInt(1)
                totalEntries += count
                if (st == "indexed" || st == "partial") indexedFiles += count
                states.add("$st: $count")
            }
        }

        var chunks = 0
        var embedded = 0
        db.rawQuery(
            "SELECT count(*), count(CASE WHEN vector IS NOT NULL THEN 1 END) FROM chunks WHERE root=?",
            arrayOf(rootKey)
        ).use { c ->
            if (c.moveToFirst()) {
                chunks = c.getInt(0)
                embedded = c.getInt(1)
            }
        }

        val issues = ArrayList<IndexIssue>()
        db.rawQuery(
            "SELECT path, state, detail FROM files WHERE root=? AND state NOT IN ('indexed','unsupported') ORDER BY modified DESC LIMIT 80",
            arrayOf(rootKey)
        ).use { c ->
            while (c.moveToNext()) {
                issues.add(
                    IndexIssue(
                        path = c.getString(0).orEmpty(),
                        state = c.getString(1).orEmpty(),
                        detail = c.getString(2).orEmpty()
                    )
                )
            }
        }

        return IndexOverview(
            modelStatus = status,
            neuralReady = neuralReady,
            totalEntries = totalEntries,
            indexedFiles = indexedFiles,
            chunks = chunks,
            embeddedChunks = embedded,
            stateSummary = if (states.isEmpty()) "No files indexed yet" else states.joinToString(" · "),
            issues = issues
        )
    }
}
