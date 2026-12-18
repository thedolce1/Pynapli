package com.pynapli.server.media

import com.pynapli.shared.network.dto.MEDIA_VIDEO_MAX_BYTES
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.time.Clock
import java.util.UUID

/**
 * [openRead] is the single way an upload's bytes are read (tests count it to prove a size check
 * happens before any byte is loaded, finding 30).
 */
class LocalMediaUploadStorage(
    rootDirectory: Path,
    private val clock: Clock = Clock.systemUTC(),
    private val openRead: (Path) -> InputStream = { Files.newInputStream(it) },
) {
    private val rootDirectory = rootDirectory.toAbsolutePath().normalize()

    /**
     * Stores an upload. [staged] (SEC-3): the raw bytes go to a private staging file that no route
     * serves; [MediaContentVerifier] reads it, writes the clean copy with [saveClean] and deletes it.
     * [createOnly] mirrors the GCS `x-goog-if-generation-match: 0` precondition: the file is created
     * atomically with CREATE_NEW, so an existing file is never overwritten or truncated, even by two
     * PUTs racing (the local PUT route always asks for it). A second PUT gets MEDIA_UPLOAD_ALREADY_STORED.
     */
    fun saveUpload(
        mediaAssetIdText: String,
        contentType: String?,
        bytes: ByteArray,
        staged: Boolean = false,
        createOnly: Boolean = false,
    ): LocalMediaUploadRecord {
        val mediaAssetId = mediaAssetIdText.toUuidOrThrow()
        if (bytes.isEmpty()) throw MediaException("INVALID_MEDIA_BYTE_SIZE")
        if (bytes.size > MEDIA_VIDEO_MAX_BYTES) throw MediaException("MEDIA_FILE_TOO_LARGE")

        val paths = mediaAssetId.localPaths()
        Files.createDirectories(paths.dataPath.parent)
        try {
            if (staged) {
                writeBytes(paths.stagedPath, bytes, createOnly)
                return LocalMediaUploadRecord(mediaAssetId, paths.stagedPath, paths.metadataPath, bytes.size)
            }
            return writeServed(mediaAssetId, contentType, bytes, createOnly)
        } catch (error: FileAlreadyExistsException) {
            throw MediaException("MEDIA_UPLOAD_ALREADY_STORED")
        }
    }

    /**
     * SEC-3: the server-made clean copy, served from the asset's normal file. Create-only, like the GCS
     * clean-copy write: throws [FileAlreadyExistsException] when a clean copy is already there.
     */
    fun saveClean(
        mediaAssetId: UUID,
        contentType: String,
        bytes: ByteArray,
    ): LocalMediaUploadRecord {
        Files.createDirectories(mediaAssetId.localPaths().dataPath.parent)
        return writeServed(mediaAssetId, contentType, bytes, createOnly = true)
    }

    /** Size of the staged upload, or null when there is none. Read before [loadStagedBounded]. */
    fun stagedSize(mediaAssetId: UUID): Long? =
        mediaAssetId
            .localPaths()
            .stagedPath
            .takeIf { Files.exists(it) }
            ?.let(Files::size)

    /**
     * The staged upload, reading at most [maxBytes] + 1 bytes whatever the file holds now (a PUT can't
     * grow it past the size check). Throws [MediaObjectMissingException] / [MediaObjectTooLargeException].
     */
    fun loadStagedBounded(
        mediaAssetId: UUID,
        maxBytes: Long,
    ): ByteArray = readFileBounded(mediaAssetId.localPaths().stagedPath, maxBytes)

    /** The served file, bounded the same way as [loadStagedBounded]. */
    fun loadServedBounded(
        mediaAssetId: UUID,
        maxBytes: Long,
    ): ByteArray = readFileBounded(mediaAssetId.localPaths().dataPath, maxBytes)

    private fun readFileBounded(
        path: Path,
        maxBytes: Long,
    ): ByteArray =
        try {
            openRead(path).use { readBounded(it, maxBytes) }
        } catch (error: NoSuchFileException) {
            throw MediaObjectMissingException()
        }

    private fun writeBytes(
        path: Path,
        bytes: ByteArray,
        createOnly: Boolean,
    ) {
        val options = if (createOnly) arrayOf<OpenOption>(CREATE_NEW, WRITE) else arrayOf<OpenOption>(CREATE, TRUNCATE_EXISTING, WRITE)
        Files.write(path, bytes, *options)
    }

    fun deleteStaged(mediaAssetId: UUID) {
        Files.deleteIfExists(mediaAssetId.localPaths().stagedPath)
    }

    /** The first [count] bytes of the served file, or null when there is none. */
    fun readServedHead(
        mediaAssetId: UUID,
        count: Int,
    ): ByteArray? {
        val path = mediaAssetId.localPaths().dataPath
        if (!Files.exists(path)) return null
        return openRead(path).use { it.readNBytes(count) }
    }

    /** Size of the served file, or null when there is none. Read before loading it (finding 30). */
    fun servedSize(mediaAssetId: UUID): Long? =
        mediaAssetId
            .localPaths()
            .dataPath
            .takeIf { Files.exists(it) }
            ?.let(Files::size)

    private fun writeServed(
        mediaAssetId: UUID,
        contentType: String?,
        bytes: ByteArray,
        createOnly: Boolean,
    ): LocalMediaUploadRecord {
        val paths = mediaAssetId.localPaths()
        val dataPath = paths.dataPath
        val metadataPath = paths.metadataPath
        writeBytes(dataPath, bytes, createOnly)
        Files.writeString(
            metadataPath,
            buildString {
                appendLine("mediaAssetId=$mediaAssetId")
                appendLine("contentType=${contentType ?: "application/octet-stream"}")
                appendLine("byteSize=${bytes.size}")
                appendLine("uploadedAt=${clock.instant()}")
            },
            CREATE,
            TRUNCATE_EXISTING,
            WRITE,
        )

        return LocalMediaUploadRecord(
            mediaAssetId = mediaAssetId,
            dataPath = dataPath,
            metadataPath = metadataPath,
            byteSize = bytes.size,
        )
    }

    fun loadUpload(mediaAssetIdText: String): LocalMediaUploadContent {
        val mediaAssetId = mediaAssetIdText.toUuidOrThrow()
        val paths = mediaAssetId.localPaths()
        if (!Files.exists(paths.dataPath)) throw MediaException("MEDIA_ASSET_NOT_FOUND")

        val metadata =
            if (Files.exists(paths.metadataPath)) {
                Files
                    .readAllLines(paths.metadataPath)
                    .mapNotNull { line ->
                        val separator = line.indexOf('=')
                        if (separator <= 0) {
                            null
                        } else {
                            line.substring(0, separator) to line.substring(separator + 1)
                        }
                    }.toMap()
            } else {
                emptyMap()
            }

        return LocalMediaUploadContent(
            mediaAssetId = mediaAssetId,
            contentType = metadata["contentType"] ?: "application/octet-stream",
            bytes = openRead(paths.dataPath).use { it.readAllBytes() },
        )
    }

    /**
     * Removes a stored upload (staged and served), its metadata, its grid thumbnail and card rendition,
     * and its private renditions (slice 3); a missing file is not an error.
     */
    fun deleteUpload(mediaAssetId: UUID) {
        val paths = mediaAssetId.localPaths()
        Files.deleteIfExists(paths.stagedPath)
        Files.deleteIfExists(paths.dataPath)
        Files.deleteIfExists(paths.metadataPath)
        Files.deleteIfExists(paths.thumbnailPath)
        Files.deleteIfExists(paths.cardPath)
        LocalPrivateRendition.entries.forEach { Files.deleteIfExists(paths.privateRenditionPath(mediaAssetId, it)) }
    }

    /** Slice 3: a server-made private rendition (MediaContentVerifier, the backfill); no client route ever writes it. */
    fun savePrivateRendition(
        mediaAssetId: UUID,
        rendition: LocalPrivateRendition,
        bytes: ByteArray,
    ) {
        val path = mediaAssetId.localPaths().privateRenditionPath(mediaAssetId, rendition)
        Files.createDirectories(path.parent)
        Files.write(path, bytes, CREATE, TRUNCATE_EXISTING, WRITE)
    }

    /** The private rendition's bytes, bounded like [loadServedBounded]; throws [MediaObjectMissingException] when absent. */
    fun loadPrivateRenditionBounded(
        mediaAssetId: UUID,
        rendition: LocalPrivateRendition,
        maxBytes: Long,
    ): ByteArray = readFileBounded(mediaAssetId.localPaths().privateRenditionPath(mediaAssetId, rendition), maxBytes)

    fun loadPrivateRendition(
        mediaAssetIdText: String,
        rendition: LocalPrivateRendition,
    ): ByteArray {
        val mediaAssetId = mediaAssetIdText.toUuidOrThrow()
        val path = mediaAssetId.localPaths().privateRenditionPath(mediaAssetId, rendition)
        if (!Files.exists(path)) throw MediaException("MEDIA_ASSET_NOT_FOUND")
        return Files.readAllBytes(path)
    }

    fun deletePrivateRendition(
        mediaAssetId: UUID,
        rendition: LocalPrivateRendition,
    ) {
        Files.deleteIfExists(mediaAssetId.localPaths().privateRenditionPath(mediaAssetId, rendition))
    }

    /** Server-made grid thumbnail (MediaThumbnailService); no client route ever writes it. */
    fun saveThumbnail(
        mediaAssetId: UUID,
        bytes: ByteArray,
    ) {
        val paths = mediaAssetId.localPaths()
        Files.createDirectories(paths.thumbnailPath.parent)
        Files.write(paths.thumbnailPath, bytes, CREATE, TRUNCATE_EXISTING, WRITE)
    }

    fun loadThumbnail(mediaAssetIdText: String): ByteArray {
        val paths = mediaAssetIdText.toUuidOrThrow().localPaths()
        if (!Files.exists(paths.thumbnailPath)) throw MediaException("MEDIA_ASSET_NOT_FOUND")
        return Files.readAllBytes(paths.thumbnailPath)
    }

    fun deleteThumbnail(mediaAssetId: UUID) {
        Files.deleteIfExists(mediaAssetId.localPaths().thumbnailPath)
    }

    /** Server-made card rendition (S2-5b, MediaThumbnailService); no client route ever writes it. */
    fun saveCard(
        mediaAssetId: UUID,
        bytes: ByteArray,
    ) {
        val paths = mediaAssetId.localPaths()
        Files.createDirectories(paths.cardPath.parent)
        Files.write(paths.cardPath, bytes, CREATE, TRUNCATE_EXISTING, WRITE)
    }

    fun loadCard(mediaAssetIdText: String): ByteArray {
        val paths = mediaAssetIdText.toUuidOrThrow().localPaths()
        if (!Files.exists(paths.cardPath)) throw MediaException("MEDIA_ASSET_NOT_FOUND")
        return Files.readAllBytes(paths.cardPath)
    }

    fun deleteCard(mediaAssetId: UUID) {
        Files.deleteIfExists(mediaAssetId.localPaths().cardPath)
    }

    private fun UUID.localPaths(): LocalMediaUploadPaths {
        val assetDirectory = rootDirectory.resolve(toString().take(2)).normalize()
        return LocalMediaUploadPaths(
            dataPath = assetDirectory.resolve("$this.bin"),
            stagedPath = assetDirectory.resolve("$this.staged.bin"),
            metadataPath = assetDirectory.resolve("$this.meta"),
            thumbnailPath = assetDirectory.resolve("$this.thumb.jpg"),
            cardPath = assetDirectory.resolve("$this.card.jpg"),
        )
    }

    private fun String.toUuidOrThrow(): UUID = runCatching { UUID.fromString(this) }.getOrElse { throw MediaException("INVALID_ID") }
}

data class LocalMediaUploadRecord(
    val mediaAssetId: UUID,
    val dataPath: Path,
    val metadataPath: Path,
    val byteSize: Int,
)

data class LocalMediaUploadContent(
    val mediaAssetId: UUID,
    val contentType: String,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is LocalMediaUploadContent &&
            mediaAssetId == other.mediaAssetId &&
            contentType == other.contentType &&
            bytes.contentEquals(other.bytes)

    override fun hashCode(): Int {
        var result = mediaAssetId.hashCode()
        result = 31 * result + contentType.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

private data class LocalMediaUploadPaths(
    val dataPath: Path,
    val stagedPath: Path,
    val metadataPath: Path,
    val thumbnailPath: Path,
    val cardPath: Path,
) {
    /** `{assetId}.v1-private-thumb-480.jpg` / `{assetId}.v1-private-1080.jpg`, next to the upload. */
    fun privateRenditionPath(
        mediaAssetId: UUID,
        rendition: LocalPrivateRendition,
    ): Path = dataPath.resolveSibling("$mediaAssetId.${rendition.variant}.jpg")
}

/** Slice 3: the two private renditions as local files ([MediaPrivateRenditions]). */
enum class LocalPrivateRendition(
    val variant: String,
) {
    THUMB(MediaPrivateRenditions.THUMB_VARIANT),
    VIEW(MediaPrivateRenditions.VIEW_VARIANT),
}
