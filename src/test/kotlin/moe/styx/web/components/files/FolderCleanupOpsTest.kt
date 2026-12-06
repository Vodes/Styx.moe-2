package moe.styx.web.components.files

import com.github.mvysny.dynatest.DynaTest
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files

class FolderCleanupOpsTest : DynaTest({
    fun withTempRoots(block: suspend (rootDir: File, outsideDir: File, roots: List<ManagedRoot>) -> Unit) = runBlocking {
        val base = Files.createTempDirectory("styx-cleanup-test").toFile()
        try {
            val rootDir = File(base, "downloads").apply { mkdirs() }
            val outsideDir = File(base, "outside").apply { mkdirs() }
            val roots = listOf(ManagedRoot("downloads", "Downloads", rootDir))
            block(rootDir, outsideDir, roots)
        } finally {
            base.deleteRecursively()
        }
    }

    test("deletes junk files recursively, flattens single-MKV folders, removes empty dirs, and groups MKVs by Title [Group]") {
        withTempRoots { rootDir, _, roots ->
            // Loose junk at root and nested junk
            val rootUrl = File(rootDir, "site.URL").apply { writeText("[InternetShortcut]") }
            val emptyExisting = File(rootDir, "AlreadyEmpty").apply { mkdirs() }

            // Two per-episode NZB folders for Oshi no Ko [SubsPlus+] with .nfo/.url leftovers
            val ep1Dir = File(rootDir, "Oshi.no.Ko.S02E01-SubsPlus").apply { mkdirs() }
            File(ep1Dir, "[SubsPlus+] Oshi no Ko - S02E01 (NF WEB 1080p AVC AAC) [E01A6580].mkv").writeText("ep1")
            File(ep1Dir, "release.NFO").writeText("nfo1")

            val ep2Dir = File(rootDir, "Oshi.no.Ko.S02E02-SubsPlus").apply { mkdirs() }
            File(ep2Dir, "[SubsPlus+] Oshi no Ko - S02E02 (NF WEB 1080p AVC AAC) [1234ABCD].mkv").writeText("ep2")
            File(ep2Dir, "link.url").writeText("url2")

            // Single loose episode with no matching folder -> stays loose (extracts from folder, skips grouping)
            val singleDir = File(rootDir, "Given.S01E10-smol").apply { mkdirs() }
            val singleMkvName = "Given.S01E10.1080p.BluRay.Opus2.0.x265-smol.mkv"
            File(singleDir, singleMkvName).writeText("given10")
            File(singleDir, "info.nfo").writeText("nfo-single")

            // Folder with 2+ MKVs -> untouched (only its nested .nfo deleted)
            val batchDir = File(rootDir, "BatchShow").apply { mkdirs() }
            File(batchDir, "ep01.mkv").writeText("b1")
            File(batchDir, "ep02.mkv").writeText("b2")
            val batchNfo = File(batchDir, "batch.nfo").writeText("batch-nfo").let { File(batchDir, "batch.nfo") }

            // Folder with 1 MKV + extra .srt -> extracts MKV but keeps folder because .srt remains
            val withSubsDir = File(rootDir, "HasSubs").apply { mkdirs() }
            val subEpName = "Whisper.Me.a.Love.Song.S01E08.1080p.WEBRip.DDP2.0.x265-smol.mkv"
            File(withSubsDir, subEpName).writeText("whisper")
            val subsFile = File(withSubsDir, "extra.srt").apply { writeText("subs") }

            val plan = FolderCleanupOps.inspectCleanupPlan(roots, rootDir, dbReferenceLookup = { emptyList() }).getOrThrow()

            check(plan.hasActions)
            check(plan.junkFilesToDelete.size == 5)
            check(plan.directoriesToCreate.map { it.name } == listOf("Oshi no Ko [SubsPlus+]"))
            check(plan.moves.size == 4)
            val expectedEmptyDirs = setOf(
                "AlreadyEmpty",
                "Oshi.no.Ko.S02E01-SubsPlus",
                "Oshi.no.Ko.S02E02-SubsPlus",
                "Given.S01E10-smol",
            )
            check(plan.emptyDirsToDelete.map { it.name }.toSet() == expectedEmptyDirs)
            check(plan.warnings.any { it.contains("Given.S01E10") })

            val outcome = FolderCleanupOps.executeCleanupPlan(roots, plan).getOrThrow()
            check(outcome.deletedJunkFiles == 5)
            check(outcome.createdDirs == 1)
            check(outcome.movedFiles == 4)
            check(outcome.deletedEmptyDirs == 4)
            check(outcome.skippedAtExecution == 0)

            // Verify final filesystem state
            check(!rootUrl.exists())
            check(!emptyExisting.exists())
            check(!ep1Dir.exists())
            check(!ep2Dir.exists())
            check(!singleDir.exists())
            check(!batchNfo.exists())

            val groupedDir = File(rootDir, "Oshi no Ko [SubsPlus+]")
            check(File(groupedDir, "[SubsPlus+] Oshi no Ko - S02E01 (NF WEB 1080p AVC AAC) [E01A6580].mkv").isFile)
            check(File(groupedDir, "[SubsPlus+] Oshi no Ko - S02E02 (NF WEB 1080p AVC AAC) [1234ABCD].mkv").isFile)
            check(File(rootDir, singleMkvName).isFile)
            check(File(rootDir, subEpName).isFile)
            check(withSubsDir.isDirectory && subsFile.isFile)
            check(File(batchDir, "ep01.mkv").isFile && File(batchDir, "ep02.mkv").isFile)

            // Re-running cleanup should now find nothing to do
            val secondPlan = FolderCleanupOps.inspectCleanupPlan(roots, rootDir, dbReferenceLookup = { emptyList() }).getOrThrow()
            check(!secondPlan.hasActions)
        }
    }

    test("sorts a single loose or extracted MKV into an existing Title [Group] folder and reuses a 1-episode group folder on 2nd episode") {
        withTempRoots { rootDir, _, roots ->
            // Existing populated folder with 2 episodes
            val existingGroup = File(rootDir, "Oshi no Ko [SubsPlus+]").apply { mkdirs() }
            File(existingGroup, "[SubsPlus+] Oshi no Ko - S02E01 (NF WEB 1080p AVC AAC).mkv").writeText("e1")
            File(existingGroup, "[SubsPlus+] Oshi no Ko - S02E02 (NF WEB 1080p AVC AAC).mkv").writeText("e2")

            // Single new episode inside an NZB folder
            val ep3Dir = File(rootDir, "Oshi.no.Ko.S02E03-NZB").apply { mkdirs() }
            val ep3Name = "[SubsPlus+] Oshi no Ko - S02E03 (NF WEB 1080p AVC AAC).mkv"
            File(ep3Dir, ep3Name).writeText("e3")
            File(ep3Dir, "release.nfo").writeText("nfo")

            // Existing group folder with only 1 episode + 1 loose matching episode at root
            val oneEpGroup = File(rootDir, "Given [smol]").apply { mkdirs() }
            val given1 = File(oneEpGroup, "Given.S01E01.1080p.BluRay.Opus2.0.x265-smol.mkv").apply { writeText("g1") }
            val given2Name = "Given.S01E02.1080p.BluRay.Opus2.0.x265-smol.mkv"
            File(rootDir, given2Name).writeText("g2")

            val plan = FolderCleanupOps.inspectCleanupPlan(roots, rootDir, dbReferenceLookup = { emptyList() }).getOrThrow()

            // Neither existing folder should be created or deleted
            check(plan.directoriesToCreate.isEmpty())
            check(plan.emptyDirsToDelete.map { it.name } == listOf("Oshi.no.Ko.S02E03-NZB"))
            // Only ep3 and given2 move (given1 stays in place!)
            check(plan.moves.size == 2)
            check(plan.moves.none { isSameCanonicalPath(it.source, given1) })

            FolderCleanupOps.executeCleanupPlan(roots, plan).getOrThrow()
            check(!ep3Dir.exists())
            check(File(existingGroup, ep3Name).isFile)
            check(given1.isFile)
            check(File(oneEpGroup, given2Name).isFile)
        }
    }

    test("protects against collisions, skips unparseable files with warnings, enforces root bounds, and reports DB references") {
        withTempRoots { rootDir, outsideDir, roots ->
            // Outside root is rejected
            check(FolderCleanupOps.inspectCleanupPlan(roots, outsideDir, dbReferenceLookup = { emptyList() }).isFailure)

            // Extraction collision: root already has ep01.mkv with same filename as subfolder's ep01.mkv
            val looseFile = File(rootDir, "random_episode.mkv").apply { writeText("original") }
            val collidingSub = File(rootDir, "DuplicateFolder").apply { mkdirs() }
            val subDuplicate = File(collidingSub, "random_episode.mkv").apply { writeText("duplicate") }

            // Group destination collision: existing group folder already has ep01.mkv, and root also has a copy
            val existingGroup = File(rootDir, "Invincible [FLUX]").apply { mkdirs() }
            val ep1Name = "Invincible.2021.S02E01.1080p.AMZN.WEB-DL.DDP5.1.H.264-FLUX.mkv"
            val ep2Name = "Invincible.2021.S02E02.1080p.AMZN.WEB-DL.DDP5.1.H.264-FLUX.mkv"
            val existingEp1 = File(existingGroup, ep1Name).apply { writeText("kept") }
            File(existingGroup, ep2Name).writeText("ep2")
            val looseDupEp1 = File(rootDir, ep1Name).apply { writeText("loose-dup") }

            // File without release group
            val noGroupDir = File(rootDir, "NoGroupDir").apply { mkdirs() }
            val noGroupMkv = File(noGroupDir, "Some Show - 01 (1080p).mkv").apply { writeText("nogroup") }

            val fakeRef = DbFileReference("guid-1", "media-1", "01", noGroupMkv.absolutePath)
            val plan = FolderCleanupOps.inspectCleanupPlan(
                allowedRoots = roots,
                targetDir = rootDir,
                dbReferenceLookup = { targets ->
                    if (targets.any { isSameCanonicalPath(it, noGroupMkv) }) listOf(fakeRef) else emptyList()
                },
            ).getOrThrow()

            check(plan.dbReferences == listOf(fakeRef))
            check(plan.warnings.any { it.contains("already exists in target folder") })
            check(plan.warnings.any { it.contains("destination already exists") })
            check(plan.warnings.any { it.contains("No release group found") })

            FolderCleanupOps.executeCleanupPlan(roots, plan).getOrThrow()

            // Existing files must never be overwritten
            check(looseFile.readText() == "original")
            check(subDuplicate.readText() == "duplicate")
            check(existingEp1.readText() == "kept")
            check(looseDupEp1.readText() == "loose-dup")
            // Single MKV without group still extracted cleanly and empty dir removed
            check(!noGroupDir.exists())
            check(File(rootDir, noGroupMkv.name).isFile)
        }
    }
})
