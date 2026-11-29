package moe.styx.web.components.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import moe.styx.db.tables.MediaEntryTable
import moe.styx.web.dbClient
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.coroutines.CoroutineContext

data class DbFileReference(
    val entryGuid: String,
    val mediaId: String,
    val entryNumber: String,
    val filePath: String,
)

data class SelectionSummary(
    val items: List<File>,
    val directFolderCount: Int,
    val directFileCount: Int,
    val recursiveFileCount: Int,
    val totalBytes: Long,
    val dbReferences: List<DbFileReference> = emptyList(),
)

data class PathTransferMapping(
    val source: File,
    val destination: File,
    val collides: Boolean,
)

data class TransferPlan(
    val destDir: File,
    val mappings: List<PathTransferMapping>,
    val collisions: List<String>,
    val crossMount: Boolean,
    val summary: SelectionSummary,
)

data class TransferProgress(
    val currentItem: String,
    val completedFiles: Int,
    val totalFiles: Int,
    val bytesDone: Long,
    val totalBytes: Long,
)

data class TransferOutcome(
    val completedFiles: Int,
    val bytesTransferred: Long,
    val affectedPaths: List<File>,
)

data class DeleteOutcome(
    val deletedEntries: Int,
    val deletedFiles: Int,
    val freedBytes: Long,
)

private suspend inline fun <T> runSuspendCatching(crossinline block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (ce: CancellationException) {
    throw ce
} catch (ex: Throwable) {
    Result.failure(ex)
}

object FileManagerOps {
    fun validateEntryName(name: String?): Result<String> {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("Name cannot be blank."))
        if (trimmed == "." || trimmed == "..") {
            return Result.failure(IllegalArgumentException("Name cannot be '.' or '..'."))
        }
        if ('/' in trimmed || '\\' in trimmed || '\u0000' in trimmed) {
            return Result.failure(IllegalArgumentException("Name cannot contain path separators."))
        }
        return Result.success(trimmed)
    }

    /**
     * Removes items that are descendants of another selected folder so multi-select operations
     * do not double-process nested entries.
     */
    fun deduplicateSelection(files: Collection<File>): List<File> {
        val sorted = files
            .distinctBy { canonicalPathForContainment(it) }
            .sortedBy { canonicalPathForContainment(it).nameCount }
        val kept = mutableListOf<File>()
        for (candidate in sorted) {
            val candidatePath = canonicalPathForContainment(candidate)
            val coveredByParent = kept.any { parent ->
                parent.isDirectory && candidatePath.startsWith(canonicalPathForContainment(parent))
            }
            if (!coveredByParent) {
                kept.add(candidate)
            }
        }
        return kept
    }

    fun requireWithinRoots(allowedRoots: List<ManagedRoot>, candidate: File): ManagedRoot =
        findContainingRoot(allowedRoots, candidate)
            ?: throw SecurityException("Path is outside allowed server roots: ${candidate.path}")

    fun requireNotRoot(allowedRoots: List<ManagedRoot>, candidate: File) {
        if (allowedRoots.any { isSameCanonicalPath(it.directory, candidate) }) {
            throw IllegalArgumentException("Cannot move, rename, or delete a configured root directory.")
        }
    }

    suspend fun inspectSelection(
        allowedRoots: List<ManagedRoot>,
        files: Collection<File>,
        dbReferenceLookup: (List<File>) -> List<DbFileReference> = ::findReferencedDbEntries,
    ): Result<SelectionSummary> = runSuspendCatching {
        withContext(Dispatchers.IO) {
            val deduped = deduplicateSelection(files)
            require(deduped.isNotEmpty()) { "No items selected." }
            deduped.forEach { file ->
                coroutineContext.ensureActive()
                requireWithinRoots(allowedRoots, file)
                require(existsNoFollow(file)) { "Path does not exist: ${file.path}" }
            }
            val stats = countFilesAndBytes(deduped, coroutineContext)
            SelectionSummary(
                items = deduped,
                directFolderCount = deduped.count { it.isDirectory && !isSymbolicLink(it) },
                directFileCount = deduped.count { !it.isDirectory || isSymbolicLink(it) },
                recursiveFileCount = stats.first,
                totalBytes = stats.second,
                dbReferences = dbReferenceLookup(deduped),
            )
        }
    }

    suspend fun inspectCopyPlan(
        allowedRoots: List<ManagedRoot>,
        sources: Collection<File>,
        destDir: File,
    ): Result<TransferPlan> = inspectTransferPlan(
        allowedRoots = allowedRoots,
        sources = sources,
        destDir = destDir,
        isMove = false,
        dbReferenceLookup = { emptyList() },
    )

    suspend fun inspectMovePlan(
        allowedRoots: List<ManagedRoot>,
        sources: Collection<File>,
        destDir: File,
        dbReferenceLookup: (List<File>) -> List<DbFileReference> = ::findReferencedDbEntries,
    ): Result<TransferPlan> = inspectTransferPlan(
        allowedRoots = allowedRoots,
        sources = sources,
        destDir = destDir,
        isMove = true,
        dbReferenceLookup = dbReferenceLookup,
    )

    private suspend fun inspectTransferPlan(
        allowedRoots: List<ManagedRoot>,
        sources: Collection<File>,
        destDir: File,
        isMove: Boolean,
        dbReferenceLookup: (List<File>) -> List<DbFileReference>,
    ): Result<TransferPlan> = runSuspendCatching {
        withContext(Dispatchers.IO) {
            requireWithinRoots(allowedRoots, destDir)
            require(destDir.isDirectory) { "Destination is not a directory: ${destDir.path}" }

            val deduped = deduplicateSelection(sources)
            require(deduped.isNotEmpty()) { "No items selected." }

            val destStore = runCatching { Files.getFileStore(destDir.toPath()) }.getOrNull()
            var crossMount = false
            val mappings = deduped.map { src ->
                coroutineContext.ensureActive()
                requireWithinRoots(allowedRoots, src)
                require(existsNoFollow(src)) { "Source does not exist: ${src.path}" }
                if (isMove) requireNotRoot(allowedRoots, src)

                val target = File(destDir, src.name)
                requireWithinRoots(allowedRoots, target)

                if (isSameCanonicalPath(src, target)) {
                    throw IllegalArgumentException("'${src.name}' is already in ${destDir.absolutePath}.")
                }
                if (src.isDirectory && !isSymbolicLink(src) && isDescendantOrSame(src, target)) {
                    throw IllegalArgumentException("Cannot ${if (isMove) "move" else "copy"} folder '${src.name}' into itself.")
                }

                if (isMove && destStore != null) {
                    val srcStore = runCatching { Files.getFileStore(src.toPath()) }.getOrNull()
                    if (srcStore != null && srcStore != destStore) {
                        crossMount = true
                    }
                }

                PathTransferMapping(
                    source = src,
                    destination = target,
                    collides = existsNoFollow(target),
                )
            }

            val stats = countFilesAndBytes(deduped, coroutineContext)
            val summary = SelectionSummary(
                items = deduped,
                directFolderCount = deduped.count { it.isDirectory && !isSymbolicLink(it) },
                directFileCount = deduped.count { !it.isDirectory || isSymbolicLink(it) },
                recursiveFileCount = stats.first,
                totalBytes = stats.second,
                dbReferences = if (isMove) dbReferenceLookup(deduped) else emptyList(),
            )

            TransferPlan(
                destDir = destDir,
                mappings = mappings,
                collisions = mappings.filter { it.collides }.map { it.destination.name },
                crossMount = crossMount,
                summary = summary,
            )
        }
    }

    fun createDirectory(
        allowedRoots: List<ManagedRoot>,
        parentDir: File,
        folderName: String,
    ): Result<File> = runCatching {
        requireWithinRoots(allowedRoots, parentDir)
        require(parentDir.isDirectory) { "Parent path is not a directory: ${parentDir.path}" }
        val safeName = validateEntryName(folderName).getOrThrow()
        val newDir = File(parentDir, safeName)
        requireWithinRoots(allowedRoots, newDir)
        if (existsNoFollow(newDir)) {
            throw IOException("An item named '$safeName' already exists.")
        }
        Files.createDirectory(newDir.toPath())
        newDir
    }

    fun renameItem(
        allowedRoots: List<ManagedRoot>,
        target: File,
        newName: String,
    ): Result<File> = runCatching {
        requireWithinRoots(allowedRoots, target)
        requireNotRoot(allowedRoots, target)
        require(existsNoFollow(target)) { "Item does not exist: ${target.path}" }
        val safeName = validateEntryName(newName).getOrThrow()
        val parent = target.parentFile ?: throw IllegalArgumentException("Item has no parent directory.")
        val renamed = File(parent, safeName)
        requireWithinRoots(allowedRoots, renamed)
        if (target.name == safeName) return@runCatching target
        if (existsNoFollow(renamed)) {
            throw IOException("An item named '$safeName' already exists.")
        }
        Files.move(target.toPath(), renamed.toPath())
        renamed
    }

    suspend fun copyItems(
        allowedRoots: List<ManagedRoot>,
        sources: Collection<File>,
        destDir: File,
        overwrite: Boolean = false,
        onProgress: (TransferProgress) -> Unit = {},
    ): Result<TransferOutcome> = runSuspendCatching {
        val plan = inspectCopyPlan(allowedRoots, sources, destDir).getOrThrow()
        if (!overwrite && plan.collisions.isNotEmpty()) {
            throw IOException("Destination already contains: ${plan.collisions.joinToString(", ")}")
        }

        withContext(Dispatchers.IO) {
            val totalFiles = plan.summary.recursiveFileCount.coerceAtLeast(1)
            val totalBytes = plan.summary.totalBytes
            var completedFiles = 0
            var bytesDone = 0L
            val outputs = mutableListOf<File>()

            for (mapping in plan.mappings) {
                coroutineContext.ensureActive()
                if (overwrite && existsNoFollow(mapping.destination)) {
                    deleteRecursivelyNoFollow(mapping.destination.toPath(), coroutineContext)
                }
                copySingleRecursive(
                    source = mapping.source.toPath(),
                    destination = mapping.destination.toPath(),
                    context = coroutineContext,
                    onFileChunk = { name, delta ->
                        bytesDone += delta
                        onProgress(TransferProgress(name, completedFiles, totalFiles, bytesDone, totalBytes))
                    },
                    onFileComplete = { name ->
                        completedFiles += 1
                        onProgress(TransferProgress(name, completedFiles, totalFiles, bytesDone, totalBytes))
                    },
                )
                outputs.add(mapping.destination)
            }

            TransferOutcome(completedFiles = completedFiles, bytesTransferred = bytesDone, affectedPaths = outputs)
        }
    }

    suspend fun moveItems(
        allowedRoots: List<ManagedRoot>,
        sources: Collection<File>,
        destDir: File,
        overwrite: Boolean = false,
        onProgress: (TransferProgress) -> Unit = {},
    ): Result<TransferOutcome> = runSuspendCatching {
        val plan = inspectMovePlan(allowedRoots, sources, destDir, dbReferenceLookup = { emptyList() }).getOrThrow()
        if (!overwrite && plan.collisions.isNotEmpty()) {
            throw IOException("Destination already contains: ${plan.collisions.joinToString(", ")}")
        }

        withContext(Dispatchers.IO) {
            val totalFiles = plan.summary.recursiveFileCount.coerceAtLeast(1)
            val totalBytes = plan.summary.totalBytes
            var completedFiles = 0
            var bytesDone = 0L
            val outputs = mutableListOf<File>()

            for (mapping in plan.mappings) {
                coroutineContext.ensureActive()
                val srcPath = mapping.source.toPath()
                val dstPath = mapping.destination.toPath()

                if (overwrite && existsNoFollow(mapping.destination)) {
                    deleteRecursivelyNoFollow(dstPath, coroutineContext)
                }

                val movedFast = try {
                    Files.move(srcPath, dstPath)
                    true
                } catch (_: IOException) {
                    false
                }

                if (movedFast) {
                    val itemStats = countFilesAndBytes(listOf(mapping.destination), coroutineContext)
                    completedFiles += itemStats.first
                    bytesDone += itemStats.second
                    onProgress(TransferProgress(mapping.source.name, completedFiles, totalFiles, bytesDone, totalBytes))
                } else {
                    copySingleRecursive(
                        source = srcPath,
                        destination = dstPath,
                        context = coroutineContext,
                        onFileChunk = { name, delta ->
                            bytesDone += delta
                            onProgress(TransferProgress(name, completedFiles, totalFiles, bytesDone, totalBytes))
                        },
                        onFileComplete = { name ->
                            completedFiles += 1
                            onProgress(TransferProgress(name, completedFiles, totalFiles, bytesDone, totalBytes))
                        },
                    )
                    deleteRecursivelyNoFollow(srcPath, coroutineContext)
                }
                outputs.add(mapping.destination)
            }

            TransferOutcome(completedFiles = completedFiles, bytesTransferred = bytesDone, affectedPaths = outputs)
        }
    }

    suspend fun deleteItems(
        allowedRoots: List<ManagedRoot>,
        targets: Collection<File>,
        onProgress: (TransferProgress) -> Unit = {},
    ): Result<DeleteOutcome> = runSuspendCatching {
        withContext(Dispatchers.IO) {
            val deduped = deduplicateSelection(targets)
            require(deduped.isNotEmpty()) { "No items selected." }
            deduped.forEach { target ->
                coroutineContext.ensureActive()
                requireWithinRoots(allowedRoots, target)
                requireNotRoot(allowedRoots, target)
                require(existsNoFollow(target)) { "Item does not exist: ${target.path}" }
            }

            val stats = countFilesAndBytes(deduped, coroutineContext)
            val totalFiles = stats.first.coerceAtLeast(1)
            val totalBytes = stats.second
            var deletedEntries = 0
            var deletedFiles = 0
            var freedBytes = 0L

            for (target in deduped) {
                coroutineContext.ensureActive()
                val result = deleteRecursivelyNoFollow(target.toPath(), coroutineContext) { name, size, isFile ->
                    deletedEntries += 1
                    if (isFile) {
                        deletedFiles += 1
                        freedBytes += size
                    }
                    onProgress(TransferProgress(name, deletedFiles, totalFiles, freedBytes, totalBytes))
                }
                if (result == 0 && !existsNoFollow(target)) {
                    deletedEntries += 1
                }
            }

            DeleteOutcome(deletedEntries = deletedEntries, deletedFiles = deletedFiles, freedBytes = freedBytes)
        }
    }

    fun findReferencedDbEntries(targets: List<File>): List<DbFileReference> {
        if (targets.isEmpty()) return emptyList()
        val normalizedTargets = targets.map { file ->
            val path = canonicalPathForContainment(file).toString().replace('\\', '/').trimEnd('/')
            path to (file.isDirectory && !isSymbolicLink(file))
        }
        return runCatching {
            val allEntries = dbClient.transaction {
                MediaEntryTable.query { selectAll().toList() }
            }
            allEntries.mapNotNull { entry ->
                val rawPath = entry.filePath.trim()
                if (rawPath.isBlank()) return@mapNotNull null
                val normalizedEntry = runCatching {
                    canonicalPathForContainment(File(rawPath)).toString()
                }.getOrElse { rawPath }.replace('\\', '/').trimEnd('/')

                val matches = normalizedTargets.any { (targetPath, isDir) ->
                    normalizedEntry == targetPath || (isDir && normalizedEntry.startsWith("$targetPath/"))
                }
                if (matches) {
                    DbFileReference(
                        entryGuid = entry.GUID,
                        mediaId = entry.mediaID,
                        entryNumber = entry.entryNumber,
                        filePath = rawPath,
                    )
                } else {
                    null
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun countFilesAndBytes(targets: List<File>, context: CoroutineContext): Pair<Int, Long> {
        var fileCount = 0
        var byteCount = 0L
        for (target in targets) {
            context.ensureActive()
            val rootPath = target.toPath()
            if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) continue
            if (Files.isSymbolicLink(rootPath) || !Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) {
                fileCount += 1
                byteCount += runCatching { Files.size(rootPath) }.getOrDefault(0L)
                continue
            }
            Files.walkFileTree(
                rootPath,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        context.ensureActive()
                        fileCount += 1
                        if (!attrs.isSymbolicLink) {
                            byteCount += attrs.size().coerceAtLeast(0L)
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE
                },
            )
        }
        return fileCount to byteCount
    }

    private fun copySingleRecursive(
        source: Path,
        destination: Path,
        context: CoroutineContext,
        onFileChunk: (String, Long) -> Unit,
        onFileComplete: (String) -> Unit,
    ) {
        if (Files.isSymbolicLink(source)) {
            context.ensureActive()
            val linkTarget = Files.readSymbolicLink(source)
            Files.createSymbolicLink(destination, linkTarget)
            onFileComplete(source.fileName?.toString() ?: source.toString())
            return
        }
        if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            copyFileStreamed(source, destination, context, onFileChunk)
            onFileComplete(source.fileName?.toString() ?: source.toString())
            return
        }

        Files.walkFileTree(
            source,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    context.ensureActive()
                    val rel = source.relativize(dir)
                    val targetDir = destination.resolve(rel)
                    Files.createDirectories(targetDir)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    context.ensureActive()
                    val rel = source.relativize(file)
                    val targetFile = destination.resolve(rel)
                    if (attrs.isSymbolicLink) {
                        val linkTarget = Files.readSymbolicLink(file)
                        Files.createSymbolicLink(targetFile, linkTarget)
                    } else {
                        copyFileStreamed(file, targetFile, context, onFileChunk)
                    }
                    onFileComplete(file.fileName?.toString() ?: file.toString())
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun copyFileStreamed(
        source: Path,
        destination: Path,
        context: CoroutineContext,
        onChunk: (String, Long) -> Unit,
    ) {
        val name = source.fileName?.toString() ?: source.toString()
        destination.parent?.let { Files.createDirectories(it) }
        val buffer = ByteArray(256 * 1024)
        var completed = false
        try {
            Files.newInputStream(source).use { input ->
                Files.newOutputStream(destination).use { output ->
                    while (true) {
                        context.ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read > 0) {
                            output.write(buffer, 0, read)
                            onChunk(name, read.toLong())
                        }
                    }
                }
            }
            runCatching {
                Files.setLastModifiedTime(destination, Files.getLastModifiedTime(source))
            }
            completed = true
        } finally {
            if (!completed) {
                runCatching { Files.deleteIfExists(destination) }
            }
        }
    }

    private fun deleteRecursivelyNoFollow(
        target: Path,
        context: CoroutineContext,
        onDeleted: ((name: String, size: Long, isFile: Boolean) -> Unit)? = null,
    ): Int {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return 0
        if (Files.isSymbolicLink(target) || !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            context.ensureActive()
            val size = if (Files.isSymbolicLink(target)) 0L else runCatching { Files.size(target) }.getOrDefault(0L)
            Files.delete(target)
            onDeleted?.invoke(target.fileName?.toString() ?: target.toString(), size, true)
            return 1
        }
        var count = 0
        Files.walkFileTree(
            target,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    context.ensureActive()
                    val size = if (attrs.isSymbolicLink) 0L else attrs.size().coerceAtLeast(0L)
                    Files.delete(file)
                    count += 1
                    onDeleted?.invoke(file.fileName?.toString() ?: file.toString(), size, true)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    context.ensureActive()
                    Files.delete(dir)
                    count += 1
                    onDeleted?.invoke(dir.fileName?.toString() ?: dir.toString(), 0L, false)
                    return FileVisitResult.CONTINUE
                }
            },
        )
        return count
    }
}
