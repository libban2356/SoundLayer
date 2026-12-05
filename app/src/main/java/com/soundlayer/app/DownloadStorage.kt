package com.soundlayer.app

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import androidx.core.net.toUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.text.Normalizer
import java.util.UUID

internal const val DEFAULT_DOWNLOAD_PATH = "Download/SoundLayer/"

internal enum class DownloadFormat(val extension: String, val mime: String) {
    Wav("wav", "audio/wav"),
    Flac("flac", "audio/flac"),
    Ogg("ogg", "audio/ogg"),
    Opus("opus", "audio/ogg"),
    Mp3("mp3", "audio/mpeg"),
    Mp4("m4a", "audio/mp4"),
    Webm("webm", "audio/webm"),
    Matroska("mka", "audio/x-matroska"),
    Aac("aac", "audio/aac"),
    Amr("amr", "audio/amr"),
    AmrWb("awb", "audio/amr-wb"),
    Ac3("ac3", "audio/ac3"),
    Eac3("ec3", "audio/eac3"),
    Ts("ts", "video/mp2t"),
    Aiff("aiff", "audio/aiff"),
    AacLatm("loas", "audio/aac"),
    Midi("mid", "audio/midi"),
}

internal fun downloadFormat(file: File): DownloadFormat {
    val header = file.inputStream().buffered().use { input ->
        val bytes = ByteArray(256)
        bytes.copyOf(input.read(bytes).coerceAtLeast(0))
    }
    fun at(offset: Int, value: String) =
        header.size >= offset + value.length &&
            header.copyOfRange(offset, offset + value.length).contentEquals(value.toByteArray(Charsets.ISO_8859_1))
    val signature = when {
        (at(0, "RIFF") || at(0, "RF64")) && at(8, "WAVE") -> DownloadFormat.Wav
        at(0, "fLaC") -> DownloadFormat.Flac
        at(0, "OggS") -> if (at(28, "OpusHead")) DownloadFormat.Opus else DownloadFormat.Ogg
        at(0, "FORM") && (at(8, "AIFF") || at(8, "AIFC")) -> DownloadFormat.Aiff
        at(0, "#!AMR-WB") -> DownloadFormat.AmrWb
        at(0, "#!AMR") -> DownloadFormat.Amr
        at(4, "ftyp") || at(4, "moov") -> DownloadFormat.Mp4
        at(0, "\u001a\u0045\u00df\u00a3") -> if (header.toString(Charsets.ISO_8859_1).contains("webm")) {
            DownloadFormat.Webm
        } else DownloadFormat.Matroska
        at(0, "MThd") -> DownloadFormat.Midi
        at(0, "G") && at(188, "G") -> DownloadFormat.Ts
        else -> null
    }
    if (signature != null) return signature
    val retriever = MediaMetadataRetriever()
    val mime = try {
        runCatching {
            retriever.setDataSource(file.path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
        }.getOrNull()
    } finally {
        retriever.release()
    }
    return DownloadFormat.entries.firstOrNull { it.mime == mime }
        ?: when (mime) {
            "audio/x-wav" -> DownloadFormat.Wav
            "audio/aac-adts", "audio/mp4a-latm" -> DownloadFormat.Aac
            "audio/3gpp" -> DownloadFormat.Amr
            "video/webm" -> DownloadFormat.Webm
            "video/x-matroska" -> DownloadFormat.Matroska
            "video/mp4", "audio/3gpp2" -> DownloadFormat.Mp4
            else -> throw DownloadTransferException(DownloadProblem.InvalidAudio)
        }
}

internal fun downloadFileName(title: String, format: DownloadFormat, collision: Int = 0): String {
    val clean = Normalizer.normalize(title, Normalizer.Form.NFC)
        .replace(Regex("""[\p{C}<>:"/\\|?*]+"""), "_")
        .trim { it.isWhitespace() || it == '.' }
        .let { if (it.endsWith(".${format.extension}", ignoreCase = true)) it.dropLast(format.extension.length + 1) else it }
        .trimEnd { it.isWhitespace() || it == '.' }
        .ifBlank { "Audio" }
    val suffix = if (collision == 0) "" else " ($collision)"
    val stem = StringBuilder()
    var bytes = 0
    var index = 0
    while (index < clean.length) {
        val point = clean.codePointAt(index)
        val character = String(Character.toChars(point))
        bytes += character.toByteArray().size
        if (bytes > 180) break
        stem.append(character)
        index += Character.charCount(point)
    }
    return "${stem.toString().trimEnd { it.isWhitespace() || it == '.' }}$suffix.${format.extension}"
}

internal class DownloadStorage(private val context: Context) {
    private val resolver = context.contentResolver
    private val preferences = context.getSharedPreferences("download_storage", Context.MODE_PRIVATE)
    private val mutableTree = MutableStateFlow(preferences.getString("tree", null))
    val tree = mutableTree.asStateFlow()

    fun needsPermission(destination: String?): Boolean = destination == null && Build.VERSION.SDK_INT < 29 &&
        context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED

    fun setTree(uri: Uri?) {
        uri?.let {
            resolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            resolver.query(treeDocument(it), arrayOf(DocumentsContract.Document.COLUMN_FLAGS), null, null, null)
                ?.use { cursor ->
                    if (!cursor.moveToFirst() ||
                        cursor.getInt(0) and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE == 0
                    ) throw SecurityException()
                } ?: throw FileNotFoundException()
        }
        val selected = uri?.toString()
        persist("tree", selected)
        mutableTree.value = selected
    }

    fun folderLabel(destination: String?): String {
        val tree = destination?.toUri() ?: return DEFAULT_DOWNLOAD_PATH
        if (tree.authority == "com.android.externalstorage.documents") {
            val path = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
            if (!path.isNullOrEmpty()) return path.substringAfter("primary:")
        }
        return runCatching {
            resolver.query(treeDocument(tree), arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: tree.lastPathSegment.orEmpty()
    }

    fun available(reference: String, bytes: Long): Boolean = runCatching {
        val uri = reference.toUri()
        if (uri.scheme == "file") return@runCatching File(requireNotNull(uri.path)).let { it.isFile && it.length() == bytes }
        resolver.openAssetFileDescriptor(uri, "r")?.use {
            it.length == bytes || it.length < 0
        } == true
    }.getOrDefault(false)

    fun delete(reference: String): Boolean = runCatching {
        val uri = reference.toUri()
        when {
            uri.scheme == "file" -> File(requireNotNull(uri.path)).let { !it.exists() || it.delete() }
            DocumentsContract.isDocumentUri(context, uri) -> DocumentsContract.deleteDocument(resolver, uri)
            else -> resolver.delete(uri, null, null) != 0
        }
    }.getOrDefault(false)

    fun export(input: Uri, output: Uri, bytes: Long) {
        if (input == output) throw IOException()
        try {
            val read = if (input.scheme == "file") File(requireNotNull(input.path)).inputStream()
            else resolver.openInputStream(input) ?: throw FileNotFoundException()
            read.use { source ->
                val target = try {
                    resolver.openOutputStream(output, "w") ?: throw IOException()
                } catch (error: FileNotFoundException) {
                    throw IOException("Cannot open export destination", error)
                }
                val written = target.use(source::copyTo)
                if (written != bytes || !available(output.toString(), bytes)) throw IOException()
            }
        } catch (error: Exception) {
            delete(output.toString())
            throw error
        }
    }

    // Serialize publication and name allocation within this process. Transfers continue independently.
    @Synchronized
    fun publish(key: String, file: File, title: String, format: DownloadFormat, destination: String?): String {
        if (needsPermission(destination)) throw SecurityException()
        retryCleanup(key)
        val bytes = file.length()
        if (bytes <= 0) throw FileNotFoundException()
        val name = downloadFileName(title, format)
        var reference: String? = null
        try {
            val result = when {
                destination != null -> {
                    val tree = destination.toUri()
                    val parent = treeDocument(tree)
                    val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                    val names = resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                        ?.use { cursor -> buildSet<String> { while (cursor.moveToNext()) add(cursor.getString(0).lowercase()) } }
                        ?: throw IOException()
                    val finalName = uniqueName(title, format) { it.lowercase() in names }
                    val pending = DocumentsContract.createDocument(resolver, parent, "application/octet-stream",
                        ".soundlayer-${UUID.randomUUID()}.part") ?: throw IOException()
                    reference = pending.toString()
                    journal(key, reference)
                    copy(file, pending, bytes)
                    val published = DocumentsContract.renameDocument(resolver, pending, finalName) ?: throw IOException()
                    reference = published.toString()
                    journal(key, reference)
                    reference
                }
                Build.VERSION.SDK_INT >= 29 -> publishMedia(file, name, format, bytes) { uri ->
                    reference = uri.toString()
                    journal(key, reference)
                }
                else -> {
                    val root = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SoundLayer")
                    if (!root.isDirectory && !root.mkdirs()) throw IOException()
                    val pending = File.createTempFile(".soundlayer-", ".part", root)
                    reference = Uri.fromFile(pending).toString()
                    journal(key, reference)
                    file.inputStream().use { source -> pending.outputStream().use { source.copyTo(it) } }
                    if (pending.length() != bytes) throw IOException()
                    val final = File(root, uniqueName(title, format) { File(root, it).exists() })
                    Files.move(pending.toPath(), final.toPath())
                    reference = Uri.fromFile(final).toString()
                    journal(key, reference)
                    MediaScannerConnection.scanFile(context, arrayOf(final.path), arrayOf(format.mime), null)
                    reference
                }
            }
            if (!available(result, bytes)) throw IOException()
            return result
        } catch (error: Exception) {
            reference?.let { abandon(key, it) }
            throw error
        }
    }

    @RequiresApi(29)
    private fun publishMedia(file: File, name: String, format: DownloadFormat, bytes: Long, created: (Uri) -> Unit): String {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, format.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, DEFAULT_DOWNLOAD_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw IOException()
        created(uri)
        copy(file, uri, bytes)
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        if (resolver.update(uri, values, null, null) != 1) throw IOException()
        return uri.toString()
    }

    private fun copy(file: File, uri: Uri, bytes: Long) {
        val count = file.inputStream().use { source -> resolver.openOutputStream(uri, "w")?.use(source::copyTo) }
        if (count != bytes || !available(uri.toString(), bytes)) throw IOException()
    }

    private fun uniqueName(title: String, format: DownloadFormat, exists: (String) -> Boolean): String =
        generateSequence(0) { it + 1 }.map { downloadFileName(title, format, it) }.first { !exists(it) }

    private fun treeDocument(uri: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))

    private fun journal(key: String, reference: String) {
        persist("write:$key", reference)
    }

    private fun persist(key: String, value: String?) {
        // The result of the synchronous write is needed before publishing or replacing a file.
        @Suppress("UseKtx")
        val committed = preferences.edit().putString(key, value).commit()
        if (!committed) throw IOException()
    }

    fun committed(key: String) {
        preferences.edit { remove("write:$key") }
    }

    fun abandon(key: String, reference: String) {
        if (delete(reference) || missing(reference)) committed(key)
    }

    fun missing(reference: String): Boolean {
        val uri = reference.toUri()
        if (uri.scheme == "file") return !File(requireNotNull(uri.path)).exists()
        return try {
            resolver.query(uri, null, null, null, null)?.use { !it.moveToFirst() } ?: false
        } catch (_: FileNotFoundException) {
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun retryCleanup(key: String) {
        val orphan = preferences.getString("write:$key", null) ?: return
        abandon(key, orphan)
        if (preferences.contains("write:$key")) throw IOException()
    }

    fun recover(downloads: List<DownloadedAudio>) {
        preferences.all.forEach { (entry, reference) ->
            if (entry.startsWith("write:") && reference is String) {
                val key = entry.removePrefix("write:")
                if (downloads.any { it.source.key == key && it.reference == reference }) committed(key)
                else abandon(key, reference)
            }
        }
    }
}

internal fun storageError(error: Throwable): Int = when {
    error is SecurityException -> R.string.download_permission
    generateSequence(error) { it.cause }.any {
        it is ErrnoException && (it.errno == OsConstants.ENOSPC || it.errno == OsConstants.EDQUOT) ||
            it.message?.let { message -> "ENOSPC" in message || "EDQUOT" in message } == true
    } -> R.string.download_space
    error is FileNotFoundException -> R.string.download_missing
    else -> R.string.download_storage
}
