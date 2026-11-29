package moe.styx.web.components.files

import com.github.mvysny.dynatest.DynaTest
import com.vaadin.flow.data.provider.hierarchy.HierarchicalQuery
import java.nio.file.Files

class FileTreeDataProviderTest : DynaTest({
    test("lazy-loads directories, sorts folders first, filters names, and invalidates cache") {
        var listCalls = 0
        val childrenByParent = mutableMapOf(
            "/" to listOf(
                FileNode("/z-file.mkv", "z-file.mkv", isDirectory = false, size = 100),
                FileNode("/ShowB", "ShowB", isDirectory = true),
                FileNode("/ShowA", "ShowA", isDirectory = true),
                FileNode("/a-file.mkv", "a-file.mkv", isDirectory = false, size = 50),
            ),
            "/ShowA" to listOf(
                FileNode("/ShowA/Fool Night - 01.mkv", "Fool Night - 01.mkv", isDirectory = false, size = 500),
            ),
            "/ShowB" to listOf(
                FileNode("/ShowB/Other - 01.mkv", "Other - 01.mkv", isDirectory = false, size = 500),
            ),
        )

        val source = object : FileNodeSource {
            override val rootNode = FileNode("/", "/", isDirectory = true)
            override fun listChildren(parent: FileNode): List<FileNode> {
                listCalls += 1
                return childrenByParent[parent.id].orEmpty()
                    .sortedWith(compareBy<FileNode>({ !it.isDirectory }, { it.name.lowercase() }))
            }
        }

        val provider = FileTreeDataProvider(source)
        val rootChildren = provider.fetchChildren(HierarchicalQuery(null, null)).toList()
        check(listCalls == 1)
        check(rootChildren.map { it.name } == listOf("ShowA", "ShowB", "a-file.mkv", "z-file.mkv"))

        // Second fetch hits cache
        check(provider.getChildCount(HierarchicalQuery(null, null)) == 4)
        check(listCalls == 1)

        // Expand ShowA lazily
        val showA = rootChildren.first()
        val showAChildren = provider.fetchChildren(HierarchicalQuery(null, showA)).toList()
        check(listCalls == 2)
        check(showAChildren.map { it.name } == listOf("Fool Night - 01.mkv"))

        // Filtering keeps cached ancestor ShowA because its child matches "Fool"
        provider.setFilter("fool")
        val filteredRoot = provider.fetchChildren(HierarchicalQuery(null, null)).toList()
        check(filteredRoot.map { it.name } == listOf("ShowA"))

        // Clearing filter and invalidating reloads updated children
        provider.setFilter("")
        childrenByParent["/"] = childrenByParent.getValue("/") + FileNode("/ShowC", "ShowC", isDirectory = true)
        provider.reloadAll()
        val reloaded = provider.fetchChildren(HierarchicalQuery(null, null)).toList()
        check(reloaded.any { it.name == "ShowC" })
    }

    test("LocalFileNodeSource lists local directories lazily and respects directoriesOnly") {
        val base = Files.createTempDirectory("styx-tree-local").toFile()
        try {
            val dir = base.resolve("Season 1").apply { mkdirs() }
            dir.resolve("ep01.mkv").writeText("data")
            base.resolve("readme.txt").writeText("hi")

            val allSource = LocalFileNodeSource(base, directoriesOnly = false)
            val allItems = allSource.listChildren(allSource.rootNode)
            check(allItems.map { it.name } == listOf("Season 1", "readme.txt"))

            val dirOnlySource = LocalFileNodeSource(base, directoriesOnly = true)
            val dirItems = dirOnlySource.listChildren(dirOnlySource.rootNode)
            check(dirItems.map { it.name } == listOf("Season 1"))
            check(!dirOnlySource.hasChildren(dirItems.single()))
        } finally {
            base.deleteRecursively()
        }
    }

    test("asyncLoader returns loading placeholder until completed and caches errors without looping") {
        val pendingCallbacks = mutableListOf<Pair<FileNode, (Result<List<FileNode>>) -> Unit>>()
        var errorCount = 0

        val provider = FileTreeDataProvider(
            source = FtpFileNodeSource("/"),
            asyncLoader = { parent, onLoaded ->
                pendingCallbacks.add(parent to onLoaded)
            },
            onError = { errorCount += 1 },
        )

        // Initial fetch returns Loading... placeholder and starts one async load
        val initial = provider.fetchChildren(HierarchicalQuery(null, null)).toList()
        check(initial.size == 1 && initial.single().isPlaceholder && initial.single().name == "Loading...")
        check(pendingCallbacks.size == 1)

        // Repeated fetch while in-flight does not trigger a duplicate load
        provider.fetchChildren(HierarchicalQuery(null, null)).toList()
        check(pendingCallbacks.size == 1)

        // Completing the async load populates cache
        val showDir = FileNode("/ShowA", "ShowA", isDirectory = true)
        pendingCallbacks.removeFirst().second(Result.success(listOf(showDir)))
        val loaded = provider.fetchChildren(HierarchicalQuery(null, null)).toList()
        check(loaded == listOf(showDir))

        // Failed child load caches an error placeholder instead of re-triggering infinitely
        val childLoading = provider.fetchChildren(HierarchicalQuery(null, showDir)).toList()
        check(childLoading.single().isPlaceholder)
        check(pendingCallbacks.size == 1)

        pendingCallbacks.removeFirst().second(Result.failure(RuntimeException("timeout")))
        check(errorCount == 1)
        val afterError = provider.fetchChildren(HierarchicalQuery(null, showDir)).toList()
        check(afterError.single().isPlaceholder && afterError.single().name.contains("Failed"))
        check(pendingCallbacks.isEmpty())
    }
})
