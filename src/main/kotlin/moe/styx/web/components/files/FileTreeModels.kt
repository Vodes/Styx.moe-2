package moe.styx.web.components.files

import org.vaadin.lineawesome.LineAwesomeIcon
import java.io.File

data class FileNode(
    val id: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long = 0L,
    val lastModifiedMillis: Long? = null,
    val localFile: File? = null,
    val isPlaceholder: Boolean = false,
)

interface FileNodeSource {
    val rootNode: FileNode
    fun listChildren(parent: FileNode): List<FileNode>
    fun hasChildren(node: FileNode): Boolean = node.isDirectory
}

private val videoExtensions = setOf("mkv", "mp4", "webm", "avi", "mov", "m4v", "ts", "m2ts", "flv", "wmv")
private val audioExtensions = setOf("flac", "aac", "opus", "mp3", "wav", "m4a", "ogg", "ac3", "eac3", "dts", "mka")
private val subtitleExtensions = setOf("ass", "ssa", "srt", "vtt", "sup", "sub", "idx")
private val imageExtensions = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "svg", "avif")
private val archiveExtensions = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "xz", "bz2", "zst")
private val textExtensions = setOf("txt", "log", "json", "toml", "yaml", "yml", "xml", "nfo", "md", "ini", "cfg")

fun fileIconFor(node: FileNode): LineAwesomeIcon {
    if (node.isPlaceholder) return LineAwesomeIcon.SPINNER_SOLID
    if (node.isDirectory) return LineAwesomeIcon.FOLDER_SOLID
    val ext = node.name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        in videoExtensions -> LineAwesomeIcon.FILE_VIDEO_SOLID
        in audioExtensions -> LineAwesomeIcon.FILE_AUDIO_SOLID
        in subtitleExtensions -> LineAwesomeIcon.CLOSED_CAPTIONING_SOLID
        in imageExtensions -> LineAwesomeIcon.FILE_IMAGE_SOLID
        in archiveExtensions -> LineAwesomeIcon.FILE_ARCHIVE_SOLID
        in textExtensions -> LineAwesomeIcon.FILE_ALT_SOLID
        else -> LineAwesomeIcon.FILE_SOLID
    }
}
