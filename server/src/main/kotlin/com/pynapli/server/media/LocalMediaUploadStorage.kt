package com.pynapli.server.media

import com.pynapli.shared.network.dto.MEDIA_VIDEO_MAX_BYTES
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.time.Clock
import java.util.UUID

class LocalMediaUploadStorage(
    rootDirectory: Path,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val rootDirectory = rootDirectory.toAbsolutePath().normalize()

    /**
     * Stores an upload. [staged] (SEC-3): the raw bytes go to a private staging file that no route
     * serves; [MediaContentVerifier] reads it, writes the clean copy with [saveClean] and deletes it.
     * [createOnly] mirrors the GCS `x-goog-if-generation-match: 0` precondition: an existing file is
     * never overwritten (the local PUT route always asks for it).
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
        if (staged) {
            if (createOnly && Files.exists(paths.stagedPath)) throw MediaException("MEDIA_UPLOAD_ALREADY_STORED")
            Files.write(paths.stagedPath, bytes, CREATE, TRUNCATE_EXISTING, WRITE)
            return LocalMediaUploadRecord(mediaAssetId, paths.stagedPath, paths.metadataPath, bytes.size)
        }
        if (createOnly && Files.exists(paths.dataPath)) throw MediaException("MEDIA_UPLOAD_ALREADY_STORED")
        return writeServed(mediaAssetId, contentType, bytes)
    }

    /** SEC-3: the server-made clean copy, served from the asset's normal file. Overwrites. */
    fun saveClean(
        mediaAssetId: UUID,
        contentType: String,
        bytes: ByteArray,
    ): LocalMediaUploadRecord {
        Files.createDirectories(mediaAssetId.localPaths().dataPath.parent)
        return writeServed(mediaAssetId, contentType, bytes)
    }

    /** Size of the staged upload, or null when there is none. Read before [loadStaged]. */
    fun stagedSize(mediaAssetId: UUID): Long? = mediaAssetId.localPaths().stagedPath.takeIf { Files.exists(it) }?.let(Files::size)

    fun loadStaged(mediaAssetId: UUID): ByteArray {
        val path = mediaAssetId.localPaths().stagedPath
        if (!Files.exists(path)) throw MediaException("MEDIA_ASSET_NOT_FOUND")
        return Files.readAllBytes(path)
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
        return Files.newInputStream(path).use { it.readNBytes(count) }
    }

    /** Size of the served file, or null when there is none. Read before loading it (finding 30). */
    fun servedSize(mediaAssetId: UUID): Long? = mediaAssetId.localPaths().dataPath.takeIf { Files.exists(it) }?.let(Files::size)

    private fun writeServed(
        mediaAssetId: UUID,
        contentType: String?,
        bytes: ByteArray,
    ): LocalMediaUploadRecord {
        val paths = mediaAssetId.localPaths()
        val dataPath = paths.dataPath
        val metadataPath = paths.metadataPath
        Files.write(dataPath, bytes, CREATE, TRUNCATE_EXISTING, WRITE)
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
            bytes = Files.readAllBytes(paths.dataPath),
        )
    }

    /** Removes a stored upload (staged and served), its metadata, its grid thumbnail and card rendition; a missing file is not an error. */
    fun deleteUpload(mediaAssetId: UUID) {
        val paths = mediaAssetId.localPaths()
        Files.deleteIfExists(paths.stagedPath)
        Files.deleteIfExists(paths.dataPath)
        Files.deleteIfExists(paths.metadataPath)
        Files.deleteIfExists(paths.thumbnailPath)
        Files.deleteIfExists(paths.cardPath)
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
)
