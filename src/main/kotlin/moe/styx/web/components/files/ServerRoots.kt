package moe.styx.web.components.files

import moe.styx.common.config.UnifiedConfig
import moe.styx.downloader.downloaderConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

data class ManagedRoot(
    val id: String,
    val label: String,
    val directory: File,
) {
    override fun toString(): String = label
}

fun configuredMediaDir(): File {
    val configured = runCatching { UnifiedConfig.current.base.mediaDir() }
        .getOrNull()
        ?.trim()
        ?.takeIf { it.isNotBlank() }
        ?: "/var/Anime"
    return File(configured)
}

fun resolveExistingDirectory(path: String?): File? {
    if (path.isNullOrBlank()) return null
    val current = File(path.trim())
    return generateSequence(current) { it.parentFile }.firstOrNull { it.isDirectory }
}

fun managedLocalRoots(
    extraPath: String? = null,
    includeFallbackCwd: Boolean = false,
): List<ManagedRoot> {
    val candidates = linkedMapOf<String, ManagedRoot>()

    fun addRoot(id: String, label: String, path: String?) {
        if (path.isNullOrBlank()) return
        val dir = File(path.trim()).let { if (it.isFile) it.parentFile else it } ?: return
        if (dir.isDirectory) {
            val key = canonicalPathForContainment(dir).toString()
            candidates.putIfAbsent(key, ManagedRoot(id = id, label = label, directory = dir))
        }
    }

    val mediaDir = configuredMediaDir()
    addRoot("anime", "Anime (${mediaDir.path})", mediaDir.path)

    runCatching { downloaderConfig.rssConfig }.getOrNull()?.let { rss ->
        addRoot("temp", "Downloader Temp (${rss.tempDir})", rss.tempDir)
        addRoot("seed", "Downloader Seed (${rss.seedDir})", rss.seedDir)
    }

    resolveExistingDirectory(extraPath)?.let { existing ->
        addRoot("current", "Current (${existing.absolutePath})", existing.absolutePath)
    }

    if (candidates.isEmpty() && includeFallbackCwd) {
        val cwd = File(".").absoluteFile.normalize()
        addRoot("cwd", "Working Directory (${cwd.path})", cwd.path)
    }

    return candidates.values.toList()
}

/**
 * Resolves a path for root-confinement checks:
 * - For existing paths, follows symlinks via [Path.toRealPath] so symlink escapes are caught.
 * - For not-yet-existing paths, resolves the nearest existing ancestor via [Path.toRealPath]
 *   and re-appends the normalized remaining relative segments.
 */
fun canonicalPathForContainment(file: File): Path {
    val absNormalized = file.toPath().toAbsolutePath().normalize()
    if (Files.exists(absNormalized)) {
        return runCatching { absNormalized.toRealPath() }.getOrElse { absNormalized }
    }
    var ancestor: Path? = absNormalized.parent
    val tail = ArrayDeque<Path>()
    absNormalized.fileName?.let { tail.addFirst(it) }
    while (ancestor != null && !Files.exists(ancestor)) {
        ancestor.fileName?.let { tail.addFirst(it) }
        ancestor = ancestor.parent
    }
    val realAncestor = if (ancestor != null) {
        runCatching { ancestor.toRealPath() }.getOrElse { ancestor }
    } else {
        absNormalized.root ?: absNormalized
    }
    var result = realAncestor
    for (segment in tail) {
        result = result.resolve(segment)
    }
    return result.normalize()
}

/**
 * Checks whether [candidate] (and, if it is a symlink itself, its own link location) lies inside [root].
 */
fun isPathWithinRoot(root: File, candidate: File): Boolean {
    val rootReal = canonicalPathForContainment(root)
    val candidatePath = candidate.toPath().toAbsolutePath().normalize()
    // For symlinks, also verify the symlink's parent resides within root and its target does not escape
    val resolved = canonicalPathForContainment(candidate)
    if (!resolved.startsWith(rootReal)) return false
    if (Files.isSymbolicLink(candidatePath)) {
        val linkParentReal = candidatePath.parent?.let { runCatching { it.toRealPath() }.getOrNull() } ?: return false
        if (!linkParentReal.startsWith(rootReal)) return false
    }
    return true
}

fun isSameCanonicalPath(a: File, b: File): Boolean =
    canonicalPathForContainment(a) == canonicalPathForContainment(b)

fun isDescendantOrSame(ancestor: File, candidate: File): Boolean =
    canonicalPathForContainment(candidate).startsWith(canonicalPathForContainment(ancestor))

fun findContainingRoot(roots: List<ManagedRoot>, candidate: File): ManagedRoot? =
    roots.firstOrNull { isPathWithinRoot(it.directory, candidate) }

fun isSymbolicLink(file: File): Boolean =
    Files.isSymbolicLink(file.toPath())

fun existsNoFollow(file: File): Boolean =
    Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
