package moe.styx.web.components.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import moe.styx.common.extension.equalsAny
import moe.styx.common.extension.toFileSystemCompliantName
import moe.styx.downloader.parsing.group
import moe.styx.downloader.parsing.isLikelyFtpRelease
import moe.styx.downloader.parsing.parseMetadata
import moe.styx.downloader.parsing.title
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

enum class CleanupMoveKind {
    EXTRACT_SINGLE,
    GROUP,
    EXTRACT_AND_GROUP,
}

data class CleanupMove(
    val source: File,
    val destination: File,
    val kind: CleanupMoveKind,
)

data class CleanupPlan(
    val targetDir: File,
    val junkFilesToDelete: List<File>,
    val directoriesToCreate: List<File>,
    val moves: List<CleanupMove>,
    val emptyDirsToDelete: List<File>,
    val warnings: List<String>,
    val dbReferences: List<DbFileReference> = emptyList(),
) {
    val hasActions: Boolean
        get() = junkFilesToDelete.isNotEmpty() ||
            directoriesToCreate.isNotEmpty() ||
            moves.isNotEmpty() ||
            emptyDirsToDelete.isNotEmpty()

    val totalOperations: Int
        get() = junkFilesToDelete.size + directoriesToCreate.size + moves.size + emptyDirsToDelete.size
}

data class CleanupOutcome(
    val deletedJunkFiles: Int,
    val createdDirs: Int,
    val movedFiles: Int,
    val deletedEmptyDirs: Int,
    val skippedAtExecution: Int,
)

private val junkExtensions = setOf("nfo", "url")
private val ignoredPseudoGroups = arrayOf("E-AC-3", "EAC3", "EAC-3")

private data class VideoCandidate(
    val originalFile: File,
    val extractedFromDir: File?,
)

private suspend inline fun <T> runCleanupCatching(crossinline block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (ce: CancellationException) {
    throw ce
} catch (ex: Throwable) {
    Result.failure(ex)
}

object FolderCleanupOps {
    suspend fun inspectCleanupPlan(
        allowedRoots: List<ManagedRoot>,
        targetDir: File,
        dbReferenceLookup: (List<File>) -> List<DbFileReference> = FileManagerOps::findReferencedDbEntries,
    ): Result<CleanupPlan> = runCleanupCatching {
        withContext(Dispatchers.IO) {
            val containingRoot = FileManagerOps.requireWithinRoots(allowedRoots, targetDir)
            require(existsNoFollow(targetDir) && !isSymbolicLink(targetDir) && targetDir.isDirectory) {
                "Cleanup target is not a valid directory: ${targetDir.path}"
            }

            val warnings = mutableListOf<String>()

            // Phase 1: Recursively find *.nfo and *.url files (case-insensitive, never following symlinks).
            val junkFiles = mutableListOf<File>()
            val junkCanonicalPaths = mutableSetOf<Path>()
            Files.walkFileTree(
                targetDir.toPath(),
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        coroutineContext.ensureActive()
                        if (attrs.isSymbolicLink || !isPathWithinRoot(containingRoot.directory, dir.toFile())) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        coroutineContext.ensureActive()
                        if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                        val asFile = file.toFile()
                        if (!isPathWithinRoot(containingRoot.directory, asFile)) return FileVisitResult.CONTINUE
                        if (asFile.extension.lowercase() in junkExtensions) {
                            junkFiles.add(asFile)
                            junkCanonicalPaths.add(canonicalPathForContainment(asFile))
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE
                },
            )

            val directEntries = listDirectEntries(targetDir)
            val directChildDirs = directEntries.filter { isRegularDirectory(it) }
            val directLooseMkvs = directEntries.filter { isRegularMkv(it) }

            // Phase 2: Find single *.mkv files in direct child folders to extract to targetDir.
            val extractedCandidates = mutableListOf<VideoCandidate>()
            val extractedSourceCanonicalByDir = mutableMapOf<Path, Path>()
            val claimedRootDestinations = mutableSetOf<Path>()
            directEntries.forEach { claimedRootDestinations.add(canonicalPathForContainment(it)) }

            for (childDir in directChildDirs) {
                coroutineContext.ensureActive()
                val childEntries = listDirectEntries(childDir)
                val childMkvs = childEntries.filter { isRegularMkv(it) }
                if (childMkvs.size != 1) continue

                val mkv = childMkvs.single()
                val virtualTarget = File(targetDir, mkv.name)
                val virtualTargetCanonical = canonicalPathForContainment(virtualTarget)
                if (existsNoFollow(virtualTarget) || virtualTargetCanonical in claimedRootDestinations) {
                    warnings.add(
                        "Skipped extracting '${relativePathLabel(targetDir, mkv)}': '${mkv.name}' already exists in target folder."
                    )
                    continue
                }

                claimedRootDestinations.add(virtualTargetCanonical)
                extractedCandidates.add(VideoCandidate(originalFile = mkv, extractedFromDir = childDir))
                extractedSourceCanonicalByDir[canonicalPathForContainment(childDir)] = canonicalPathForContainment(mkv)
            }

            // Phase 3: Determine which direct child directories are already empty or become empty after Phases 1 & 2.
            val candidateEmptyDirs = linkedMapOf<Path, File>()
            val existingActiveDirsByLowerName = linkedMapOf<String, File>()
            val candidateEmptyDirsByLowerName = linkedMapOf<String, File>()

            for (childDir in directChildDirs) {
                coroutineContext.ensureActive()
                val dirCanonical = canonicalPathForContainment(childDir)
                val extractedFromHere = extractedSourceCanonicalByDir[dirCanonical]
                val childEntries = listDirectEntries(childDir)
                val remainingEntries = childEntries.filter { entry ->
                    val entryCanonical = canonicalPathForContainment(entry)
                    entryCanonical !in junkCanonicalPaths && entryCanonical != extractedFromHere
                }
                if (remainingEntries.isEmpty()) {
                    candidateEmptyDirs[dirCanonical] = childDir
                    candidateEmptyDirsByLowerName.putIfAbsent(childDir.name.lowercase(), childDir)
                } else {
                    existingActiveDirsByLowerName.putIfAbsent(childDir.name.lowercase(), childDir)
                }
            }

            // Phase 4: Group loose + extracted *.mkv files using Anitomy metadata.
            val allVideoCandidates = directLooseMkvs.map { VideoCandidate(originalFile = it, extractedFromDir = null) } + extractedCandidates
            val groupedByKey = linkedMapOf<String, MutableList<VideoCandidate>>()
            val preferredNameByKey = mutableMapOf<String, String>()

            for (candidate in allVideoCandidates) {
                coroutineContext.ensureActive()
                val fileName = candidate.originalFile.name
                val parsed = parseMetadata(fileName)
                val parsedTitle = parsed.title?.trim()
                val rawGroup = parsed.group?.trim()
                val parsedGroup = when {
                    rawGroup != null && rawGroup.equalsAny(*ignoredPseudoGroups) -> null
                    parsed.isLikelyFtpRelease -> "GerFTP"
                    else -> rawGroup
                }

                if (parsedTitle.isNullOrBlank()) {
                    warnings.add("No title found for '$fileName'.")
                    continue
                }
                if (parsedGroup.isNullOrBlank()) {
                    warnings.add("No release group found for '$fileName'.")
                    continue
                }

                val folderName = "$parsedTitle [$parsedGroup]".toFileSystemCompliantName().trim()
                val validatedName = FileManagerOps.validateEntryName(folderName).getOrElse {
                    warnings.add("Invalid group folder name '$folderName' for '$fileName'.")
                    continue
                }
                val key = validatedName.lowercase()
                preferredNameByKey.putIfAbsent(key, validatedName)
                groupedByKey.getOrPut(key) { mutableListOf() }.add(candidate)
            }

            val dirsToCreate = mutableListOf<File>()
            val moves = mutableListOf<CleanupMove>()
            val handledCandidates = mutableSetOf<Path>()
            val claimedMoveDestinations = mutableSetOf<Path>()

            for ((key, entries) in groupedByKey) {
                coroutineContext.ensureActive()
                val existingActive = existingActiveDirsByLowerName[key]
                val existingEmpty = candidateEmptyDirsByLowerName[key]
                val groupDir = existingActive ?: existingEmpty ?: File(targetDir, preferredNameByKey.getValue(key))

                if (!isPathWithinRoot(containingRoot.directory, groupDir)) {
                    warnings.add("Skipped group '${groupDir.name}': destination is outside allowed roots.")
                    continue
                }
                if (existsNoFollow(groupDir) && (!groupDir.isDirectory || isSymbolicLink(groupDir))) {
                    warnings.add("Skipped group '${groupDir.name}': a non-directory item with that name already exists.")
                    continue
                }

                val qualifies = entries.size >= 2 || existingActive != null
                if (!qualifies) {
                    warnings.add(
                        "Skipped sorting '${entries.single().originalFile.name}': only 1 file and folder '${groupDir.name}' does not exist."
                    )
                    continue
                }

                val groupDirCanonical = canonicalPathForContainment(groupDir)
                val groupMoves = mutableListOf<CleanupMove>()
                var keptExistingInPlace = false

                for (entry in entries) {
                    val src = entry.originalFile
                    val srcCanonical = canonicalPathForContainment(src)
                    val srcParent = src.parentFile
                    if (srcParent != null && isSameCanonicalPath(srcParent, groupDir)) {
                        // Already inside the target group directory; leave it in place instead of moving out and back in.
                        handledCandidates.add(srcCanonical)
                        keptExistingInPlace = true
                        continue
                    }

                    val dest = File(groupDir, src.name)
                    if (!isPathWithinRoot(containingRoot.directory, dest)) {
                        warnings.add("Skipped moving '${src.name}' into '${groupDir.name}': destination is outside allowed roots.")
                        continue
                    }
                    val destCanonical = canonicalPathForContainment(dest)
                    if (existsNoFollow(dest) || destCanonical in claimedMoveDestinations) {
                        warnings.add("Skipped moving '${src.name}' into '${groupDir.name}': destination already exists.")
                        continue
                    }

                    val kind = if (entry.extractedFromDir != null) {
                        CleanupMoveKind.EXTRACT_AND_GROUP
                    } else {
                        CleanupMoveKind.GROUP
                    }
                    groupMoves.add(CleanupMove(source = src, destination = dest, kind = kind))
                    claimedMoveDestinations.add(destCanonical)
                    handledCandidates.add(srcCanonical)
                }

                if (groupMoves.isNotEmpty() || keptExistingInPlace) {
                    // If this folder was slated for empty deletion (e.g. had 1 episode and now gets another), keep it.
                    candidateEmptyDirs.remove(groupDirCanonical)
                    if (!existsNoFollow(groupDir)) {
                        dirsToCreate.add(groupDir)
                    }
                    moves.addAll(groupMoves)
                }
            }

            // Remaining extracted single MKVs that were not grouped still move up to targetDir.
            for (candidate in extractedCandidates) {
                val srcCanonical = canonicalPathForContainment(candidate.originalFile)
                if (srcCanonical in handledCandidates) continue
                val dest = File(targetDir, candidate.originalFile.name)
                val destCanonical = canonicalPathForContainment(dest)
                if (existsNoFollow(dest) || destCanonical in claimedMoveDestinations) {
                    warnings.add(
                        "Skipped extracting '${relativePathLabel(targetDir, candidate.originalFile)}': '${dest.name}' already exists."
                    )
                    // File stays in its subfolder, so that subfolder will not become empty.
                    candidate.extractedFromDir?.let { candidateEmptyDirs.remove(canonicalPathForContainment(it)) }
                    continue
                }
                claimedMoveDestinations.add(destCanonical)
                moves.add(CleanupMove(source = candidate.originalFile, destination = dest, kind = CleanupMoveKind.EXTRACT_SINGLE))
            }

            val sortedJunk = junkFiles.sortedBy { relativePathLabel(targetDir, it).lowercase() }
            val sortedDirsToCreate = dirsToCreate
                .distinctBy { canonicalPathForContainment(it) }
                .sortedBy { it.name.lowercase() }
            val sortedMoves = moves.sortedBy { relativePathLabel(targetDir, it.source).lowercase() }
            val sortedEmptyDirs = candidateEmptyDirs.values
                .filter { dir -> !allowedRoots.any { isSameCanonicalPath(it.directory, dir) } }
                .sortedBy { it.name.lowercase() }

            // Phase 5: Check DB references for files that will be moved or deleted.
            val affectedFiles = (sortedMoves.map { it.source } + sortedJunk).distinctBy { canonicalPathForContainment(it) }
            val dbRefs = if (affectedFiles.isNotEmpty()) dbReferenceLookup(affectedFiles) else emptyList()

            CleanupPlan(
                targetDir = targetDir,
                junkFilesToDelete = sortedJunk,
                directoriesToCreate = sortedDirsToCreate,
                moves = sortedMoves,
                emptyDirsToDelete = sortedEmptyDirs,
                warnings = warnings,
                dbReferences = dbRefs,
            )
        }
    }

    suspend fun executeCleanupPlan(
        allowedRoots: List<ManagedRoot>,
        plan: CleanupPlan,
        onProgress: (TransferProgress) -> Unit = {},
        onLog: (String) -> Unit = {},
    ): Result<CleanupOutcome> = runCleanupCatching {
        withContext(Dispatchers.IO) {
            FileManagerOps.requireWithinRoots(allowedRoots, plan.targetDir)
            require(existsNoFollow(plan.targetDir) && !isSymbolicLink(plan.targetDir) && plan.targetDir.isDirectory) {
                "Cleanup target is no longer a valid directory: ${plan.targetDir.path}"
            }

            val totalOps = plan.totalOperations.coerceAtLeast(1)
            var doneOps = 0
            var deletedJunk = 0
            var createdDirs = 0
            var movedFiles = 0
            var deletedEmptyDirs = 0
            var skipped = 0

            fun reportProgress(label: String) {
                doneOps += 1
                onProgress(
                    TransferProgress(
                        currentItem = label,
                        completedFiles = doneOps,
                        totalFiles = totalOps,
                        bytesDone = 0L,
                        totalBytes = 0L,
                    )
                )
            }

            // 1. Delete junk files (*.nfo, *.url)
            for (junk in plan.junkFilesToDelete) {
                coroutineContext.ensureActive()
                FileManagerOps.requireWithinRoots(allowedRoots, junk)
                FileManagerOps.requireNotRoot(allowedRoots, junk)
                val rel = relativePathLabel(plan.targetDir, junk)
                if (existsNoFollow(junk) && !isSymbolicLink(junk) && junk.isFile) {
                    Files.delete(junk.toPath())
                    deletedJunk += 1
                    onLog("Deleted junk file: $rel")
                } else {
                    skipped += 1
                    onLog("Skipped missing/changed junk file: $rel")
                }
                reportProgress(junk.name)
            }

            // 2. Create new group directories
            for (dir in plan.directoriesToCreate) {
                coroutineContext.ensureActive()
                FileManagerOps.requireWithinRoots(allowedRoots, dir)
                val rel = relativePathLabel(plan.targetDir, dir)
                if (!existsNoFollow(dir)) {
                    Files.createDirectory(dir.toPath())
                    createdDirs += 1
                    onLog("Created folder: $rel")
                } else if (dir.isDirectory && !isSymbolicLink(dir)) {
                    onLog("Folder already exists: $rel")
                } else {
                    skipped += 1
                    onLog("Skipped creating folder (conflict): $rel")
                }
                reportProgress(dir.name)
            }

            // 3. Move files (never overwrite existing destination)
            for (move in plan.moves) {
                coroutineContext.ensureActive()
                FileManagerOps.requireWithinRoots(allowedRoots, move.source)
                FileManagerOps.requireNotRoot(allowedRoots, move.source)
                FileManagerOps.requireWithinRoots(allowedRoots, move.destination)
                val relSrc = relativePathLabel(plan.targetDir, move.source)
                val relDst = relativePathLabel(plan.targetDir, move.destination)

                if (!existsNoFollow(move.source) || isSymbolicLink(move.source)) {
                    skipped += 1
                    onLog("Skipped move (source missing): $relSrc")
                } else if (existsNoFollow(move.destination)) {
                    skipped += 1
                    onLog("Skipped move (destination already exists): $relSrc -> $relDst")
                } else {
                    val destParent = move.destination.parentFile
                    if (destParent == null || !destParent.isDirectory || isSymbolicLink(destParent)) {
                        skipped += 1
                        onLog("Skipped move (destination folder missing): $relSrc -> $relDst")
                    } else {
                        Files.move(move.source.toPath(), move.destination.toPath())
                        movedFiles += 1
                        onLog("Moved: $relSrc -> $relDst")
                    }
                }
                reportProgress(move.source.name)
            }

            // 4. Delete empty direct child directories (re-verifying emptiness on disk before deleting)
            for (emptyDir in plan.emptyDirsToDelete) {
                coroutineContext.ensureActive()
                FileManagerOps.requireWithinRoots(allowedRoots, emptyDir)
                FileManagerOps.requireNotRoot(allowedRoots, emptyDir)
                val rel = relativePathLabel(plan.targetDir, emptyDir)
                val dirPath = emptyDir.toPath()
                if (Files.exists(dirPath, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isSymbolicLink(dirPath) &&
                    Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS) &&
                    isDirectoryEmpty(dirPath)
                ) {
                    Files.delete(dirPath)
                    deletedEmptyDirs += 1
                    onLog("Deleted empty folder: $rel")
                } else {
                    skipped += 1
                    onLog("Skipped folder (no longer empty or missing): $rel")
                }
                reportProgress(emptyDir.name)
            }

            CleanupOutcome(
                deletedJunkFiles = deletedJunk,
                createdDirs = createdDirs,
                movedFiles = movedFiles,
                deletedEmptyDirs = deletedEmptyDirs,
                skippedAtExecution = skipped,
            )
        }
    }

    fun relativePathLabel(baseDir: File, target: File): String {
        val basePath = canonicalPathForContainment(baseDir)
        val targetPath = canonicalPathForContainment(target)
        return runCatching {
            basePath.relativize(targetPath).toString().replace('\\', '/')
        }.getOrElse { target.name }
    }

    private fun listDirectEntries(dir: File): List<File> =
        runCatching {
            Files.list(dir.toPath()).use { stream ->
                stream.map { it.toFile() }.toList()
            }
        }.getOrDefault(emptyList())

    private fun isRegularDirectory(file: File): Boolean {
        val path = file.toPath()
        return !Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
    }

    private fun isRegularMkv(file: File): Boolean {
        val path = file.toPath()
        return !Files.isSymbolicLink(path) &&
            Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
            file.extension.equals("mkv", ignoreCase = true)
    }

    private fun isDirectoryEmpty(dir: Path): Boolean =
        Files.list(dir).use { !it.findFirst().isPresent }
}
