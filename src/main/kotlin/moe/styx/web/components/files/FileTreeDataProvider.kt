package moe.styx.web.components.files

import com.vaadin.flow.data.provider.hierarchy.AbstractBackEndHierarchicalDataProvider
import com.vaadin.flow.data.provider.hierarchy.HierarchicalQuery
import java.util.concurrent.ConcurrentHashMap
import java.util.stream.Stream

class FileTreeDataProvider(
    private val source: FileNodeSource,
    private val asyncLoader: ((parent: FileNode, onLoaded: (Result<List<FileNode>>) -> Unit) -> Unit)? = null,
    private val onError: ((Throwable) -> Unit)? = null,
) : AbstractBackEndHierarchicalDataProvider<FileNode, Void>() {
    private val cache = ConcurrentHashMap<String, List<FileNode>>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var filterText: String = ""

    fun rootNode(): FileNode = source.rootNode

    fun setFilter(query: String?) {
        val normalized = query?.trim().orEmpty()
        if (filterText == normalized) return
        filterText = normalized
        refreshAll()
    }

    fun currentFilter(): String = filterText

    fun invalidate(parentId: String? = null) {
        if (parentId == null) {
            cache.clear()
            inFlight.clear()
        } else {
            cache.remove(parentId)
            inFlight.remove(parentId)
        }
    }

    fun invalidateSubtree(prefixId: String) {
        cache.keys.removeIf { it == prefixId || it.startsWith("$prefixId/") || it.startsWith("$prefixId\\") }
        inFlight.removeIf { it == prefixId || it.startsWith("$prefixId/") || it.startsWith("$prefixId\\") }
    }

    fun reloadAll() {
        cache.clear()
        inFlight.clear()
        refreshAll()
    }

    override fun getId(item: FileNode): Any = item.id

    override fun hasChildren(item: FileNode): Boolean =
        !item.isPlaceholder && item.isDirectory && source.hasChildren(item)

    override fun getChildCount(query: HierarchicalQuery<FileNode, Void>): Int {
        val parent = query.parent ?: source.rootNode
        return filteredChildrenOf(parent).size
    }

    override fun fetchChildrenFromBackEnd(query: HierarchicalQuery<FileNode, Void>): Stream<FileNode> {
        val parent = query.parent ?: source.rootNode
        val items = filteredChildrenOf(parent)
        val offset = query.offset.coerceAtLeast(0)
        if (offset >= items.size) return Stream.empty()
        val end = (offset + query.limit).coerceAtMost(items.size)
        return items.subList(offset, end).stream()
    }

    private fun childrenOf(parent: FileNode): List<FileNode> {
        cache[parent.id]?.let { return it }

        val loader = asyncLoader
        if (loader != null) {
            if (inFlight.add(parent.id)) {
                loader(parent) { result ->
                    inFlight.remove(parent.id)
                    result.onSuccess { loaded ->
                        cache[parent.id] = loaded
                    }.onFailure { error ->
                        cache[parent.id] = listOf(
                            FileNode(
                                id = "__error__:${parent.id}",
                                name = "Failed to load — click Refresh",
                                isDirectory = false,
                                isPlaceholder = true,
                            )
                        )
                        onError?.invoke(error)
                    }
                    if (parent.id == source.rootNode.id) {
                        refreshAll()
                    } else {
                        refreshItem(parent, true)
                    }
                }
            }
            return listOf(
                FileNode(
                    id = "__loading__:${parent.id}",
                    name = "Loading...",
                    isDirectory = false,
                    isPlaceholder = true,
                )
            )
        }

        return try {
            val loaded = source.listChildren(parent)
            cache[parent.id] = loaded
            loaded
        } catch (ex: Throwable) {
            onError?.invoke(ex)
            emptyList()
        }
    }

    private fun filteredChildrenOf(parent: FileNode): List<FileNode> {
        val children = childrenOf(parent)
        val activeFilter = filterText
        if (activeFilter.isBlank()) return children
        return children.filter { node ->
            node.isPlaceholder || matchesFilter(node, activeFilter)
        }
    }

    private fun matchesFilter(node: FileNode, query: String): Boolean {
        if (node.name.contains(query, ignoreCase = true)) return true
        if (!node.isDirectory) return false
        val cachedChildren = cache[node.id] ?: return false
        return cachedChildren.any { !it.isPlaceholder && matchesFilter(it, query) }
    }
}
