package moe.styx.web.components.mux

import com.github.mvysny.karibudsl.v10.*
import com.vaadin.flow.component.button.ButtonVariant
import com.vaadin.flow.component.combobox.ComboBox
import com.vaadin.flow.component.dialog.Dialog
import com.vaadin.flow.component.grid.Grid
import com.vaadin.flow.component.html.Span
import com.vaadin.flow.component.orderedlayout.FlexComponent
import com.vaadin.flow.component.orderedlayout.VerticalLayout
import moe.styx.common.extension.readableSize
import moe.styx.downloader.downloaderConfig
import moe.styx.web.topNotification
import org.vaadin.filesystemdataprovider.FileTypeResolver
import org.vaadin.filesystemdataprovider.FilesystemData
import org.vaadin.filesystemdataprovider.FilesystemDataProvider
import java.io.File

enum class PathPickMode {
    DIRECTORIES_ONLY,
    FILES_ONLY,
}

data class BrowseRoot(val label: String, val directory: File) {
    override fun toString(): String = label
}

private fun resolveExistingDir(path: String?): File? {
    if (path.isNullOrBlank()) return null
    val current = File(path.trim())
    return generateSequence(current) { it.parentFile }.firstOrNull { it.isDirectory }
}

fun availableBrowseRoots(initialPath: String? = null): List<BrowseRoot> {
    val candidates = linkedMapOf<String, BrowseRoot>()
    fun addRoot(label: String, path: String?) {
        if (path.isNullOrBlank()) return
        val dir = File(path).let { if (it.isFile) it.parentFile else it } ?: return
        if (dir.isDirectory) {
            val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            candidates.putIfAbsent(key, BrowseRoot(label, dir))
        }
    }

    addRoot("Anime (/var/Anime)", "/var/Anime")
    runCatching { downloaderConfig.rssConfig }.getOrNull()?.let { rss ->
        addRoot("Downloader Temp (${rss.tempDir})", rss.tempDir)
        addRoot("Downloader Seed (${rss.seedDir})", rss.seedDir)
    }

    resolveExistingDir(initialPath)?.let { existing ->
        addRoot("Current (${existing.absolutePath})", existing.absolutePath)
    }

    if (candidates.isEmpty()) {
        addRoot("Working Directory", File(".").absolutePath)
    }
    return candidates.values.toList()
}

private fun selectInitialRoot(roots: List<BrowseRoot>, initialPath: String?): BrowseRoot? {
    val existing = resolveExistingDir(initialPath) ?: return roots.firstOrNull()
    val targetPath = runCatching { existing.canonicalPath }.getOrElse { existing.absolutePath }
    return roots.firstOrNull { root ->
        runCatching { root.directory.canonicalPath }.getOrElse { root.directory.absolutePath } == targetPath
    } ?: roots.firstOrNull()
}

class ServerPathBrowserDialog(
    private val pickMode: PathPickMode,
    initialPath: String? = null,
    private val roots: List<BrowseRoot> = availableBrowseRoots(initialPath),
    private val onSelect: (File) -> Unit,
) : Dialog() {
    private var selected: File? = null
    private lateinit var treeContainer: VerticalLayout
    private lateinit var selectedLabel: Span

    init {
        isDraggable = true
        isResizable = true
        setSizeFull()
        maxWidth = "900px"
        maxHeight = "700px"

        val initialRoot = selectInitialRoot(roots, initialPath)
        val heading = if (pickMode == PathPickMode.DIRECTORIES_ONLY) "Select Folder" else "Select File"

        verticalLayout {
            setSizeFull()
            h3(heading)

            val rootSelect = ComboBox<BrowseRoot>("Root Directory").apply {
                setWidthFull()
                setItems(roots)
                setItemLabelGenerator { it.label }
                value = initialRoot
                addValueChangeListener { event ->
                    event.value?.let { renderTree(it.directory) }
                }
            }
            add(rootSelect)

            selectedLabel = span("No selection")
            treeContainer = verticalLayout {
                setSizeFull()
                isPadding = false
                isSpacing = false
            }

            horizontalLayout {
                setWidthFull()
                justifyContentMode = FlexComponent.JustifyContentMode.END
                button("Cancel") {
                    onClick { close() }
                }
                button("Use Root Folder") {
                    isVisible = pickMode == PathPickMode.DIRECTORIES_ONLY
                    onClick {
                        val rootDir = rootSelect.value?.directory ?: return@onClick
                        onSelect(rootDir)
                        close()
                    }
                }
                button("Select") {
                    addThemeVariants(ButtonVariant.LUMO_PRIMARY)
                    onClick {
                        val chosen = selected
                        if (chosen == null) {
                            topNotification("Please select an item first.")
                            return@onClick
                        }
                        if (pickMode == PathPickMode.DIRECTORIES_ONLY && !chosen.isDirectory) {
                            topNotification("Please select a folder.")
                            return@onClick
                        }
                        if (pickMode == PathPickMode.FILES_ONLY && !chosen.isFile) {
                            topNotification("Please select a file.")
                            return@onClick
                        }
                        onSelect(chosen)
                        close()
                    }
                }
            }
        }

        initialRoot?.let { renderTree(it.directory) }
    }

    private fun renderTree(rootDir: File) {
        selected = null
        selectedLabel.text = "Browsing: ${rootDir.absolutePath}"
        treeContainer.removeAll()
        val provider = FilesystemDataProvider(FilesystemData(rootDir, true))
        treeContainer.treeGrid(provider) {
            setSizeFull()
            setSelectionMode(Grid.SelectionMode.SINGLE)
            addComponentHierarchyColumn { file ->
                horizontalLayout {
                    defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                    add(FileTypeResolver.getIcon(file).create())
                    nativeLabel(file.name) {
                        setWidthFull()
                    }
                    if (!file.isDirectory) {
                        nativeLabel(file.length().readableSize())
                    }
                }
            }
            addSelectionListener { event ->
                val item = event.firstSelectedItem.orElse(null)
                selected = item
                selectedLabel.text = item?.absolutePath ?: "Browsing: ${rootDir.absolutePath}"
            }
        }
    }
}
