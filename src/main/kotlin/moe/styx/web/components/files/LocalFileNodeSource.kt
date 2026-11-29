package moe.styx.web.components.files

import java.io.File

fun File.toFileNode(): FileNode {
    val canonicalId = canonicalPathForContainment(this).toString()
    val isDir = isDirectory
    return FileNode(
        id = canonicalId,
        name = name.ifBlank { absolutePath },
        isDirectory = isDir,
        size = if (isDir) 0L else length().coerceAtLeast(0L),
        lastModifiedMillis = lastModified().takeIf { it > 0L },
        localFile = this,
    )
}

class LocalFileNodeSource(
    private val rootDir: File,
    private val directoriesOnly: Boolean = false,
) : FileNodeSource {
    override val rootNode: FileNode = rootDir.toFileNode()

    override fun listChildren(parent: FileNode): List<FileNode> {
        val dir = parent.localFile ?: File(parent.id)
        if (!dir.isDirectory || !isPathWithinRoot(rootDir, dir)) return emptyList()
        val entries = dir.listFiles() ?: return emptyList()
        return entries.asSequence()
            .filter { candidate ->
                if (directoriesOnly && !candidate.isDirectory) return@filter false
                isPathWithinRoot(rootDir, candidate)
            }
            .map { it.toFileNode() }
            .sortedWith(compareBy<FileNode>({ !it.isDirectory }, { it.name.lowercase() }))
            .toList()
    }

    override fun hasChildren(node: FileNode): Boolean {
        if (!node.isDirectory) return false
        val dir = node.localFile ?: File(node.id)
        if (!dir.isDirectory || !isPathWithinRoot(rootDir, dir)) return false
        if (!directoriesOnly) return true
        return dir.listFiles()?.any { it.isDirectory && isPathWithinRoot(rootDir, it) } == true
    }
}
