package moe.styx.web.components.mux

import com.github.mvysny.karibudsl.v10.*
import com.vaadin.flow.component.button.ButtonVariant
import com.vaadin.flow.component.combobox.ComboBox
import com.vaadin.flow.component.dialog.Dialog
import com.vaadin.flow.component.html.Span
import com.vaadin.flow.component.orderedlayout.FlexComponent
import com.vaadin.flow.component.orderedlayout.VerticalLayout
import com.vaadin.flow.component.textfield.TextField
import com.vaadin.flow.data.value.ValueChangeMode
import com.vaadin.flow.theme.lumo.LumoUtility
import moe.styx.web.components.files.FileTreeDataProvider
import moe.styx.web.components.files.FileTreeGrid
import moe.styx.web.components.files.LocalFileNodeSource
import moe.styx.web.components.files.canonicalPathForContainment
import moe.styx.web.components.files.managedLocalRoots
import moe.styx.web.components.files.resolveExistingDirectory
import moe.styx.web.topNotification
import java.io.File

enum class PathPickMode {
    DIRECTORIES_ONLY,
    FILES_ONLY,
}

data class BrowseRoot(val label: String, val directory: File) {
    override fun toString(): String = label
}

fun availableBrowseRoots(initialPath: String? = null): List<BrowseRoot> =
    managedLocalRoots(extraPath = initialPath, includeFallbackCwd = true).map {
        BrowseRoot(label = it.label, directory = it.directory)
    }

private fun selectInitialRoot(roots: List<BrowseRoot>, initialPath: String?): BrowseRoot? {
    val existing = resolveExistingDirectory(initialPath) ?: return roots.firstOrNull()
    val targetPath = canonicalPathForContainment(existing)
    return roots.firstOrNull { root ->
        canonicalPathForContainment(root.directory) == targetPath
    } ?: roots.firstOrNull { root ->
        targetPath.startsWith(canonicalPathForContainment(root.directory))
    } ?: roots.firstOrNull()
}

class ServerPathBrowserDialog(
    private val pickMode: PathPickMode,
    initialPath: String? = null,
    private val roots: List<BrowseRoot> = availableBrowseRoots(initialPath),
    private val onSelect: (File) -> Unit,
) : Dialog() {
    private var selected: File? = null
    private var currentProvider: FileTreeDataProvider? = null
    private lateinit var treeContainer: VerticalLayout
    private lateinit var selectedLabel: Span
    private lateinit var filterField: TextField

    init {
        isDraggable = true
        isResizable = true
        width = "min(95vw, 900px)"
        height = "min(85vh, 700px)"

        val initialRoot = selectInitialRoot(roots, initialPath)
        val heading = if (pickMode == PathPickMode.DIRECTORIES_ONLY) "Select Folder" else "Select File"

        verticalLayout {
            setSizeFull()
            isPadding = false
            addClassNames(LumoUtility.Gap.SMALL)

            h3(heading) { addClassNames(LumoUtility.Margin.NONE) }

            horizontalLayout(false) {
                setWidthFull()
                defaultVerticalComponentAlignment = FlexComponent.Alignment.END
                style.set("flex-wrap", "wrap")

                val rootSelect = ComboBox<BrowseRoot>("Root Directory").apply {
                    style.set("flex", "2 1 240px")
                    setItems(roots)
                    setItemLabelGenerator { it.label }
                    value = initialRoot
                    addValueChangeListener { event ->
                        event.value?.let { renderTree(it.directory) }
                    }
                }
                add(rootSelect)

                filterField = textField("Filter") {
                    style.set("flex", "1 1 160px")
                    placeholder = "Filter names..."
                    isClearButtonVisible = true
                    valueChangeMode = ValueChangeMode.LAZY
                    addValueChangeListener { event ->
                        currentProvider?.setFilter(event.value)
                    }
                }
            }

            selectedLabel = span("No selection") {
                addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
                style.set("word-break", "break-all")
            }

            treeContainer = verticalLayout {
                setSizeFull()
                isPadding = false
                isSpacing = false
                style.set("min-height", "200px")
            }

            horizontalLayout(false) {
                setWidthFull()
                justifyContentMode = FlexComponent.JustifyContentMode.END
                style.set("flex-wrap", "wrap")

                button("Cancel") {
                    onClick { close() }
                }
                button("Use Root Folder") {
                    isVisible = pickMode == PathPickMode.DIRECTORIES_ONLY
                    onClick {
                        val rootDir = currentProvider?.rootNode()?.localFile ?: initialRoot?.directory ?: return@onClick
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
        val source = LocalFileNodeSource(
            rootDir = rootDir,
            directoriesOnly = pickMode == PathPickMode.DIRECTORIES_ONLY,
        )
        val provider = FileTreeDataProvider(source) { error ->
            topNotification("Could not read folder: ${error.message}")
        }
        provider.setFilter(filterField.value)
        currentProvider = provider

        val grid = FileTreeGrid(
            dataProvider = provider,
            multiSelect = false,
            showModifiedColumn = false,
        )
        grid.addSelectionListener { event ->
            val node = event.firstSelectedItem.orElse(null)
            val file = node?.localFile
            selected = file
            selectedLabel.text = file?.absolutePath ?: "Browsing: ${rootDir.absolutePath}"
        }
        treeContainer.add(grid)
    }
}
