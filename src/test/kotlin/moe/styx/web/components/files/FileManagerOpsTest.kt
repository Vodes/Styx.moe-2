package moe.styx.web.components.files

import com.github.mvysny.dynatest.DynaTest
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files

class FileManagerOpsTest : DynaTest({
    fun withTempRoots(block: suspend (rootA: File, rootB: File, outside: File, roots: List<ManagedRoot>) -> Unit) = runBlocking {
        val base = Files.createTempDirectory("styx-fm-test").toFile()
        try {
            val rootA = File(base, "anime").apply { mkdirs() }
            val rootB = File(base, "temp").apply { mkdirs() }
            val outside = File(base, "outside").apply { mkdirs() }
            val roots = listOf(
                ManagedRoot("anime", "Anime", rootA),
                ManagedRoot("temp", "Temp", rootB),
            )
            block(rootA, rootB, outside, roots)
        } finally {
            base.deleteRecursively()
        }
    }

    test("blocks paths outside allowed roots, root deletion/rename, and moving/copying a folder into itself") {
        withTempRoots { rootA, _, outside, roots ->
            val outsideFile = File(outside, "secret.txt").apply { writeText("nope") }
            val showDir = File(rootA, "Show").apply { mkdirs() }
            val nestedDir = File(showDir, "Sub").apply { mkdirs() }
            File(nestedDir, "ep01.mkv").writeText("video")

            // Outside paths are rejected
            check(FileManagerOps.deleteItems(roots, listOf(outsideFile)).isFailure)
            check(FileManagerOps.createDirectory(roots, outside, "bad").isFailure)
            check(FileManagerOps.renameItem(roots, outsideFile, "renamed.txt").isFailure)

            // Traversal via entry name is rejected
            check(FileManagerOps.createDirectory(roots, rootA, "../escape").isFailure)
            check(FileManagerOps.renameItem(roots, showDir, "../escape").isFailure)

            // Root itself cannot be deleted, renamed, or moved
            check(FileManagerOps.deleteItems(roots, listOf(rootA)).isFailure)
            check(FileManagerOps.renameItem(roots, rootA, "renamed-root").isFailure)
            check(FileManagerOps.inspectMovePlan(roots, listOf(rootA), nestedDir).isFailure)

            // Moving or copying a folder into itself or its descendant is rejected
            check(FileManagerOps.inspectMovePlan(roots, listOf(showDir), nestedDir).isFailure)
            check(FileManagerOps.inspectCopyPlan(roots, listOf(showDir), nestedDir).isFailure)
            check(FileManagerOps.inspectMovePlan(roots, listOf(showDir), rootA).isFailure)
        }
    }

    test("createDirectory, renameItem, copyItems, moveItems, and deleteItems handle collisions and recursion") {
        withTempRoots { rootA, rootB, _, roots ->
            // Create directory
            val srcDir = FileManagerOps.createDirectory(roots, rootA, "InputA").getOrThrow()
            val ep1 = File(srcDir, "ep01.mkv").apply { writeText("episode-one") }
            val subDir = File(srcDir, "Extras").apply { mkdirs() }
            File(subDir, "ncop.mkv").writeText("ncop")

            // Duplicate creation fails
            check(FileManagerOps.createDirectory(roots, rootA, "InputA").isFailure)

            // Rename
            val renamedEp = FileManagerOps.renameItem(roots, ep1, "ep01_fixed.mkv").getOrThrow()
            check(renamedEp.isFile && !ep1.exists())

            // Deduplicate nested selection
            val deduped = FileManagerOps.deduplicateSelection(listOf(srcDir, renamedEp, subDir))
            check(deduped.size == 1 && isSameCanonicalPath(deduped.first(), srcDir))

            // Copy across roots
            val copyOutcome = FileManagerOps.copyItems(roots, listOf(srcDir), rootB, overwrite = false).getOrThrow()
            val copiedDir = File(rootB, "InputA")
            check(copyOutcome.completedFiles == 2)
            check(File(copiedDir, "ep01_fixed.mkv").readText() == "episode-one")
            check(File(copiedDir, "Extras/ncop.mkv").readText() == "ncop")

            // Collision blocks copy without overwrite, succeeds with overwrite
            check(FileManagerOps.copyItems(roots, listOf(srcDir), rootB, overwrite = false).isFailure)
            File(copiedDir, "ep01_fixed.mkv").writeText("stale")
            FileManagerOps.copyItems(roots, listOf(srcDir), rootB, overwrite = true).getOrThrow()
            check(File(copiedDir, "ep01_fixed.mkv").readText() == "episode-one")

            // Move folder into destination subfolder
            val archiveDir = FileManagerOps.createDirectory(roots, rootA, "Archive").getOrThrow()
            val movePlan = FileManagerOps.inspectMovePlan(roots, listOf(srcDir), archiveDir, dbReferenceLookup = { emptyList() }).getOrThrow()
            check(movePlan.collisions.isEmpty())
            check(movePlan.summary.recursiveFileCount == 2)

            FileManagerOps.moveItems(roots, listOf(srcDir), archiveDir, overwrite = false).getOrThrow()
            check(!srcDir.exists())
            check(File(archiveDir, "InputA/ep01_fixed.mkv").isFile)

            // Delete recursively
            val deleteOutcome = FileManagerOps.deleteItems(roots, listOf(archiveDir, copiedDir)).getOrThrow()
            check(deleteOutcome.deletedFiles == 4)
            check(!archiveDir.exists() && !copiedDir.exists())
        }
    }

    test("symlink pointing outside allowed roots is rejected") {
        withTempRoots { rootA, _, outside, roots ->
            val outsideTarget = File(outside, "external.mkv").apply { writeText("external") }
            val linkPath = File(rootA, "sneaky-link.mkv").toPath()
            val createdLink = runCatching { Files.createSymbolicLink(linkPath, outsideTarget.toPath()) }.isSuccess
            if (createdLink) {
                check(!isPathWithinRoot(rootA, linkPath.toFile()))
                check(FileManagerOps.deleteItems(roots, listOf(linkPath.toFile())).isFailure)
                check(outsideTarget.exists())
            }
        }
    }
})
