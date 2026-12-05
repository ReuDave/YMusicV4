package io.ymusic.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import io.ymusic.download.DefaultDownloadDestination
import io.ymusic.download.DefaultDownloadStorage
import io.ymusic.download.DownloadFileNames
import io.ymusic.download.DownloadFolderAccessException
import kmpcommon.log.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.SyncFailedException

/**
 * Android [DefaultDownloadStorage]: `file://` destinations (app dirs) go through okio as usual; a
 * user-picked SAF folder (`content://` tree, stored as the download-location bucket) is handled here by
 * creating a document and streaming the finished scratch file in via `ContentResolver`.
 */
class AndroidDownloadStorage(
    private val context: Context,
    fileSystem: FileSystem,
    scratchDir: Path,
    private val logger: Logger?,
) : DefaultDownloadStorage(fileSystem, scratchDir) {

    override suspend fun publishToUri(
        scratchPath: String,
        fileName: String,
        destinationFolder: kmpcommon.uri.Uri,
        folder: String?,
    ): String = withContext(Dispatchers.IO) {
        // The built-in Download/yt-music destination is no SAF tree: publish it the platform's own way
        // (MediaStore on API 29+, the public Downloads directory below it).
        if (DefaultDownloadDestination.isDefault(destinationFolder.toString())) {
            return@withContext publishToDefault(scratchPath, fileName, folder)
        }
        val resolver = context.contentResolver
        val parent = Uri.parse(destinationFolder.toString()).let { uri ->
            // Defensive: accept a bare tree uri too, though the bucket stores a document uri.
            if (DocumentsContract.isDocumentUri(context, uri)) uri
            else DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        }
        // SAF would rename a clash itself ("name (1).ext"); pick the app-wide "name_1.ext" instead.
        val child = try {
            createFreeDocument(folderDirectory(parent, folder), fileName)
        } catch (e: SecurityException) {
            // The tree's persisted grant is gone or read-only: only re-picking the folder restores it.
            throw DownloadFolderAccessException(destinationFolder.toString(), e)
        } catch (e: FileNotFoundException) {
            // ExternalStorageProvider's "Missing file for primary:Music": the picked folder was deleted.
            throw DownloadFolderAccessException(destinationFolder.toString(), e)
        } catch (e: IllegalStateException) {
            // ExternalStorageProvider's own wording when File.createNewFile() refuses the path it picked.
            if (e.message?.startsWith("Failed to touch") == true) throw DownloadFolderAccessException(destinationFolder.toString(), e)
            throw e
        } catch (e: IllegalArgumentException) {
            // "Unknown authority …": the storage provider isn't reachable for this tree.
            // "Parent document isn't a directory": the picked folder was replaced or removed.
            val message = e.message.orEmpty()
            if (message.startsWith("Unknown authority") || message.startsWith("Parent document isn't a directory")) {
                throw DownloadFolderAccessException(destinationFolder.toString(), e)
            }
            throw e
        } catch (e: NullPointerException) {
            // Thrown provider-side (a null ContentProviderClient inside ExternalStorageProvider).
            throw DownloadFolderAccessException(destinationFolder.toString(), e)
        } ?: error("SAF createDocument failed in $destinationFolder")
        try {
            resolver.openOutputStream(child)?.use { out ->
                File(scratchPath).inputStream().use { it.copyTo(out) }
                // On disk before the task is marked complete; see DefaultDownloadStorage.publish.
                // A provider that streams through a pipe (cloud storage) has nothing here to sync.
                val fd = (out as? FileOutputStream)?.fd
                if (fd != null && OsConstants.S_ISREG(Os.fstat(fd).st_mode)) {
                    try {
                        fd.sync()
                    } catch (e: SyncFailedException) {
                        // Some SD cards refuse fsync after taking every byte: keep the download.
                        logger?.log(Logger.Level.WARN, "fsync refused while publishing a download", e)
                    }
                }
            } ?: error("SAF openOutputStream failed for $child")
        } catch (e: Exception) {
            // Drop the partial document so a retry doesn't leave a truncated "name.ext" beside "name_1.ext".
            try {
                DocumentsContract.deleteDocument(resolver, child)
            } catch (cleanupError: Exception) {
                e.addSuppressed(cleanupError)
            }
            // A grant revoked between createDocument and the write is the same lost-folder case.
            if (e is SecurityException) throw DownloadFolderAccessException(destinationFolder.toString(), e)
            throw e
        }
        child.toString()
    }

    /**
     * The child directory [folder] of [parent], created when it is missing; [parent] itself when [folder] is
     * null or sanitizes to nothing. SAF stores folders as documents, so this is the same call that makes a
     * playlist's own folder the first time one of its downloads lands.
     */
    private fun folderDirectory(parent: Uri, folder: String?): Uri {
        val name = folder?.let { DownloadFileNames.finalize(it) }.orEmpty()
        if (name.isEmpty()) return parent
        existingDirectory(parent, name)?.let { return it }
        return DocumentsContract.createDocument(
            context.contentResolver,
            parent,
            DocumentsContract.Document.MIME_TYPE_DIR,
            name,
        ) ?: parent
    }

    /** The [name] subdirectory of [parent], when the provider lists it. */
    private fun existingDirectory(parent: Uri, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        try {
            context.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == name && cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        return DocumentsContract.buildDocumentUriUsingTree(parent, cursor.getString(0))
                    }
                }
            }
        } catch (e: Exception) {
            // Unlistable: the createDocument below either reaches the existing folder anyway or makes one.
            logger?.log(Logger.Level.WARN, "provider can't list '$name'; creating it blind", e)
        }
        return null
    }

    /**
     * Android 10's Downloads provider answers "Invalid file path" for a name that is taken on disk but
     * missing from its listing (a file it never indexed): such names are skipped, a few at most.
     */
    private fun createFreeDocument(parent: Uri, fileName: String): Uri? {
        val taken = childNames(parent).toMutableSet()
        var attempt = 0
        while (true) {
            val name = DownloadFileNames.freeName(fileName) { it in taken }
            try {
                return DocumentsContract.createDocument(context.contentResolver, parent, mimeFor(name), name)
            } catch (e: IllegalArgumentException) {
                if (e.message?.startsWith("Invalid file path") != true || ++attempt >= MAX_UNLISTED_CLASHES) throw e
                taken += name
            }
        }
    }

    /** Empty when the provider can't list the folder (Android 10's Downloads provider overflows SQLite's
     *  variable limit past ~1000 files): createDocument then resolves a clash itself as "name (1).ext". */
    private fun childNames(parent: Uri): Set<String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
        val names = mutableSetOf<String>()
        try {
            context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) cursor.getString(0)?.let(names::add)
            }
        } catch (e: SQLiteException) {
            logger?.fork("child-names", mapOf("folder" to parent.toString()))
                ?.log(Logger.Level.WARN, "provider can't list the folder; leaving name clashes to it", e)
            return emptySet()
        }
        return names
    }

    /**
     * Publishes into the built-in `Download/yt-music`: MediaStore on API 29+ (no permission, the file
     * shows up in the Files app) and the legacy public Downloads directory on API 24–28 (behind
     * `WRITE_EXTERNAL_STORAGE`, which the manifest caps at 29).
     */
    private fun publishToDefault(scratchPath: String, fileName: String, folder: String?): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            publishToMediaStore(scratchPath, fileName, folder)
        } else {
            publishToPublicDownloads(scratchPath, fileName, folder)
        }

    /** MediaStore's `RELATIVE_PATH` for [folder] inside the built-in `Download/yt-music` destination. */
    private fun relativePathFor(folder: String?): String {
        val name = folder?.let { DownloadFileNames.finalize(it) }.orEmpty()
        return if (name.isEmpty()) DefaultDownloadDestination.RELATIVE_PATH else DefaultDownloadDestination.RELATIVE_PATH + name + "/"
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun publishToMediaStore(scratchPath: String, fileName: String, folder: String?): String {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relativePath = relativePathFor(folder)
        // Listed once: freeName probes several candidates, and each probe would be another query. Only this
        // folder's names count, so two playlists can each hold a file of the same name.
        val taken = mediaStoreNames(collection, relativePath)
        val name = DownloadFileNames.freeName(fileName) { it in taken }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mimeFor(name))
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val child = try {
            resolver.insert(collection, values)
        } catch (e: Exception) {
            throw DownloadFolderAccessException(DefaultDownloadDestination.URI, e)
        } ?: throw DownloadFolderAccessException(
            DefaultDownloadDestination.URI,
            IllegalStateException("MediaStore insert returned no uri for $name"),
        )
        try {
            resolver.openOutputStream(child)?.use { out ->
                File(scratchPath).inputStream().use { it.copyTo(out) }
            } ?: error("MediaStore openOutputStream failed for $child")
        } catch (e: Exception) {
            // Drop the pending row so a retry doesn't leave a truncated hidden file in the folder.
            try {
                resolver.delete(child, null, null)
            } catch (cleanupError: Exception) {
                e.addSuppressed(cleanupError)
            }
            throw DownloadFolderAccessException(DefaultDownloadDestination.URI, e)
        }
        // Every byte is written by now, so a failure from here must not delete the file (a retry would leave
        // a second copy beside it): both steps are best effort and the download keeps its file either way.
        syncFileDescriptor(child)
        try {
            resolver.update(child, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            logger?.log(Logger.Level.WARN, "could not clear IS_PENDING on $child", e)
        }
        return child.toString()
    }

    /** The names already taken in [collection]'s [relativePath] folder (for the free-name pick). */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun mediaStoreNames(collection: Uri, relativePath: String): Set<String> = try {
        val names = mutableSetOf<String>()
        context.contentResolver.query(
            collection,
            arrayOf(MediaStore.Downloads.DISPLAY_NAME),
            "${MediaStore.Downloads.RELATIVE_PATH} = ?",
            arrayOf(relativePath),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) cursor.getString(0)?.let(names::add)
        }
        names
    } catch (e: Exception) {
        // Providers can refuse the listing (and MediaStore can overflow SQLite's variable limit); the
        // collection then resolves a duplicate name itself.
        logger?.log(Logger.Level.WARN, "MediaStore listing failed; leaving name clashes to it", e)
        emptySet()
    }

    /**
     * Flushes a just-written document to disk: the task is marked complete right after publish returns (see
     * [DefaultDownloadStorage.publish]), so its bytes must be there. `openOutputStream` hands back a pipe
     * wrapper on some providers, so the write stream's own descriptor isn't reliably the file — reopening it
     * is, since fsync needs no write access. A provider that refuses both keeps the download.
     */
    private fun syncFileDescriptor(uri: Uri) {
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                val fd = descriptor.fileDescriptor
                if (OsConstants.S_ISREG(Os.fstat(fd).st_mode)) {
                    try {
                        fd.sync()
                    } catch (e: SyncFailedException) {
                        // Some SD cards refuse fsync after taking every byte: keep the download.
                        logger?.log(Logger.Level.WARN, "fsync refused while publishing a download", e)
                    }
                }
            }
        } catch (e: Exception) {
            logger?.log(Logger.Level.WARN, "could not reopen the published download to fsync it", e)
        }
    }

    @Suppress("DEPRECATION") // getExternalStoragePublicDirectory: deprecated in API 29, still the way below it
    private fun publishToPublicDownloads(scratchPath: String, fileName: String, folder: String?): String {
        val root = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            DefaultDownloadDestination.DIRECTORY_NAME,
        )
        val folderName = folder?.let { DownloadFileNames.finalize(it) }.orEmpty()
        val dir = if (folderName.isEmpty()) root else File(root, folderName)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw DownloadFolderAccessException(
                DefaultDownloadDestination.URI,
                IllegalStateException("could not create $dir"),
            )
        }
        val name = DownloadFileNames.freeName(fileName) { File(dir, it).exists() }
        val dest = File(dir, name)
        try {
            // Written here rather than with File.copyTo so the bytes are fsynced before the task is marked
            // complete; see DefaultDownloadStorage.publish.
            FileOutputStream(dest).use { out ->
                File(scratchPath).inputStream().use { it.copyTo(out) }
                try {
                    out.fd.sync()
                } catch (e: SyncFailedException) {
                    // Some SD cards refuse fsync after taking every byte: keep the download.
                    logger?.log(Logger.Level.WARN, "fsync refused while publishing a download", e)
                }
            }
        } catch (e: Exception) {
            dest.delete() // a partial file must not stay there looking like a finished download
            throw DownloadFolderAccessException(DefaultDownloadDestination.URI, e)
        }
        return Uri.fromFile(dest).toString()
    }

    private fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "opus" -> "audio/ogg"
        "vtt" -> "text/vtt"
        else -> "application/octet-stream"
    }

    private companion object {
        const val MAX_UNLISTED_CLASHES = 5
    }
}
