package moe.styx.web.components.files

import com.vaadin.flow.component.grid.ColumnTextAlign
import com.vaadin.flow.component.grid.Grid
import com.vaadin.flow.component.grid.GridVariant
import com.vaadin.flow.component.html.Span
import com.vaadin.flow.component.orderedlayout.FlexComponent
import com.vaadin.flow.component.orderedlayout.HorizontalLayout
import com.vaadin.flow.component.treegrid.TreeGrid
import com.vaadin.flow.theme.lumo.LumoUtility
import moe.styx.common.extension.readableSize
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val modifiedDateFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

class FileTreeGrid(
    dataProvider: FileTreeDataProvider,
    multiSelect: Boolean = true,
    showModifiedColumn: Boolean = true,
    onItemDoubleClick: ((FileNode) -> Unit)? = null,
) : TreeGrid<FileNode>() {
    init {
        setSizeFull()
        setDataProvider(dataProvider)
        setSelectionMode(if (multiSelect) Grid.SelectionMode.MULTI else Grid.SelectionMode.SINGLE)
        addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES)

        addComponentHierarchyColumn { node ->
            HorizontalLayout().apply {
                isPadding = false
                isSpacing = false
                defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                addClassNames(LumoUtility.Gap.XSMALL)
                style.set("min-width", "0")
                style.set("max-width", "100%")

                val icon = fileIconFor(node).create().apply {
                    style.set("flex-shrink", "0")
                    if (node.isDirectory) {
                        addClassNames(LumoUtility.TextColor.PRIMARY)
                    } else {
                        addClassNames(LumoUtility.TextColor.SECONDARY)
                    }
                }
                val label = Span(node.name).apply {
                    style.set("overflow", "hidden")
                    style.set("text-overflow", "ellipsis")
                    style.set("white-space", "nowrap")
                    style.set("min-width", "0")
                    element.setAttribute("title", node.name)
                }
                add(icon, label)
            }
        }
            .setHeader("Name")
            .setFlexGrow(1)
            .setWidth("260px")
            .setResizable(true)

        addColumn { node ->
            if (node.isDirectory || node.isPlaceholder) "—" else node.size.readableSize()
        }
            .setHeader("Size")
            .setAutoWidth(true)
            .setFlexGrow(0)
            .setTextAlign(ColumnTextAlign.END)

        if (showModifiedColumn) {
            addColumn { node ->
                if (node.isPlaceholder) {
                    "—"
                } else {
                    node.lastModifiedMillis?.let { millis ->
                        modifiedDateFormatter.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
                    } ?: "—"
                }
            }
                .setHeader("Modified")
                .setAutoWidth(true)
                .setFlexGrow(0)
        }

        addItemDoubleClickListener { event ->
            val item = event.item ?: return@addItemDoubleClickListener
            if (item.isPlaceholder) return@addItemDoubleClickListener
            if (onItemDoubleClick != null) {
                onItemDoubleClick(item)
            } else if (item.isDirectory) {
                if (isExpanded(item)) collapse(item) else expand(item)
            }
        }
    }
}
