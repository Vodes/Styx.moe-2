package moe.styx.web.components.files

import com.github.mvysny.karibudsl.v10.*
import com.github.mvysny.karibudsl.v23.tab
import com.github.mvysny.karibudsl.v23.tabSheet
import com.github.mvysny.kaributools.Badge
import com.github.mvysny.kaributools.BadgeVariant
import com.github.mvysny.kaributools.navigateTo
import com.vaadin.flow.component.AttachEvent
import com.vaadin.flow.component.DetachEvent
import com.vaadin.flow.component.button.Button
import com.vaadin.flow.component.button.ButtonVariant
import com.vaadin.flow.component.checkbox.Checkbox
import com.vaadin.flow.component.combobox.ComboBox
import com.vaadin.flow.component.details.Details
import com.vaadin.flow.component.dialog.Dialog
import com.vaadin.flow.component.html.Span
import com.vaadin.flow.component.orderedlayout.FlexComponent
import com.vaadin.flow.component.orderedlayout.HorizontalLayout
import com.vaadin.flow.component.orderedlayout.VerticalLayout
import com.vaadin.flow.component.progressbar.ProgressBar
import com.vaadin.flow.component.tabs.Tab
import com.vaadin.flow.component.tabs.TabSheet
import com.vaadin.flow.component.textfield.NumberField
import com.vaadin.flow.component.textfield.TextArea
import com.vaadin.flow.component.textfield.TextField
import com.vaadin.flow.data.value.ValueChangeMode
import com.vaadin.flow.theme.lumo.LumoUtility
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import moe.styx.common.extension.readableSize
import moe.styx.downloader.ftp.DEFAULT_FTP_RATE_LIMIT_BYTES_PER_SEC
import moe.styx.web.components.mux.BrowseRoot
import moe.styx.web.components.mux.PathPickMode
import moe.styx.web.components.mux.ServerPathBrowserDialog
import moe.styx.web.topNotification
import moe.styx.web.vaadin
import moe.styx.web.views.sub.MuxView
import org.vaadin.lineawesome.LineAwesomeIcon
import java.io.File

private enum class ClipboardMode {
    COPY,
    MOVE,
}

private data class FileClipboard(
    val mode: ClipboardMode,
    val items: List<File>,
)

class FileManagerOverview(
    private val initialPath: String? = null,
    private val roots: List<ManagedRoot> = managedLocalRoots(includeFallbackCwd = true),
    private val ftpSession: FtpBrowserSession = FtpBrowserSession(),
    private val dbReferenceLookup: (List<File>) -> List<DbFileReference> = FileManagerOps::findReferencedDbEntries,
) : KComposite() {
    private var viewScope: CoroutineScope? = null
    private var currentRoot: ManagedRoot? = selectInitialRoot()
    private var localProvider: FileTreeDataProvider? = null
    private var localGrid: FileTreeGrid? = null
    private var localSelection: Set<FileNode> = emptySet()
    private var clipboard: FileClipboard? = null

    private var ftpProvider: FileTreeDataProvider? = null
    private var ftpGrid: FileTreeGrid? = null
    private var ftpSelection: Set<FileNode> = emptySet()
    private var ftpRootPath: String = "/"
    private var ftpDefaultWorkdir: String = "/"
    private var ftpAutoConnectAttempted: Boolean = false
    private var ftpConnecting: Boolean = false

    private var lastTransferId: String? = null
    private var lastTransferStatus: FileTransferStatus? = null
    private var lastTransferLogCount: Int = -1
    private var lastCompletedDestination: String? = null

    private lateinit var tabSheet: TabSheet
    private lateinit var localTab: Tab
    private lateinit var ftpTab: Tab

    // Local tab widgets
    private lateinit var rootSelect: ComboBox<ManagedRoot>
    private lateinit var localFilterField: TextField
    private lateinit var diskSpaceLabel: Span
    private lateinit var newFolderButton: Button
    private lateinit var renameButton: Button
    private lateinit var copyButton: Button
    private lateinit var cutButton: Button
    private lateinit var pasteButton: Button
    private lateinit var cleanupButton: Button
    private lateinit var deleteButton: Button
    private lateinit var clipboardBanner: HorizontalLayout
    private lateinit var clipboardSummaryLabel: Span
    private lateinit var localTreeHost: VerticalLayout
    private lateinit var localSelectionLabel: Span

    // FTP tab widgets
    private lateinit var ftpStatusBadge: Badge
    private lateinit var ftpRootLabel: Span
    private lateinit var ftpConnectButton: Button
    private lateinit var ftpToggleRootButton: Button
    private lateinit var ftpRefreshButton: Button
    private lateinit var ftpFilterField: TextField
    private lateinit var ftpTreeHost: VerticalLayout
    private lateinit var ftpSelectionLabel: Span
    private lateinit var ftpDestField: TextField
    private lateinit var ftpSpeedLimitField: NumberField
    private lateinit var ftpSkipExistingCheckbox: Checkbox
    private lateinit var ftpDownloadButton: Button

    // Transfer card widgets
    private lateinit var transferSection: VerticalLayout
    private lateinit var transferTitleLabel: Span
    private lateinit var transferStatusBadge: Badge
    private lateinit var transferCancelButton: Button
    private lateinit var transferJumpLocalButton: Button
    private lateinit var transferDismissButton: Button
    private lateinit var transferMetaLabel: Span
    private lateinit var transferProgressBar: ProgressBar
    private lateinit var transferLogDetails: Details
    private lateinit var transferLogArea: TextArea

    val root = ui {
        verticalLayout {
            setWidthFull()
            maxWidth = "1400px"
            addClassNames(LumoUtility.Gap.MEDIUM, LumoUtility.Padding.Horizontal.SMALL)

            horizontalLayout(false) {
                setWidthFull()
                defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                style.set("flex-wrap", "wrap")
                h2("Server File Manager") { addClassNames(LumoUtility.Margin.NONE) }
                button("Manual Muxing", LineAwesomeIcon.FILM_SOLID.create()) {
                    addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY)
                    onClick { navigateTo(MuxView::class) }
                }
            }
            span("Browse, organize, and clean up server folders, or pull files and folders from the default FTP server.") {
                addClassNames(LumoUtility.TextColor.SECONDARY, LumoUtility.FontSize.SMALL)
            }

            tabSheet = tabSheet {
                setWidthFull()

                localTab = tab("Local Files") {
                    verticalLayout(false) {
                        buildLocalTab(this)
                    }
                }
                ftpTab = tab("FTP Server") {
                    verticalLayout(false) {
                        buildFtpTab(this)
                    }
                }

                addSelectedChangeListener { event ->
                    if (event.selectedTab == ftpTab && !ftpAutoConnectAttempted && ftpSession.isConfigured()) {
                        ftpAutoConnectAttempted = true
                        connectFtpAsync()
                    }
                }
            }

            transferSection = verticalLayout(false) {
                setWidthFull()
                isVisible = false
                addClassNames(
                    LumoUtility.Padding.MEDIUM,
                    LumoUtility.Border.ALL,
                    LumoUtility.BorderColor.CONTRAST_20,
                    LumoUtility.BorderRadius.MEDIUM,
                    LumoUtility.Gap.SMALL,
                )

                horizontalLayout(false) {
                    setWidthFull()
                    defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                    style.set("flex-wrap", "wrap")

                    transferTitleLabel = span("Transfer") {
                        addClassNames(LumoUtility.FontWeight.SEMIBOLD)
                        style.set("word-break", "break-word")
                    }
                    transferStatusBadge = Badge("Idle").apply { addThemeVariants(BadgeVariant.CONTRAST) }
                    add(transferStatusBadge)
                    transferCancelButton = button("Cancel", LineAwesomeIcon.STOP_CIRCLE_SOLID.create()) {
                        addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_ERROR)
                        isVisible = false
                        onClick {
                            if (FileTransferJobManager.cancelCurrentJob()) {
                                topNotification("Cancelling transfer...")
                            }
                        }
                    }
                    transferJumpLocalButton = button("Show in Local Files", LineAwesomeIcon.FOLDER_OPEN_SOLID.create()) {
                        addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY)
                        isVisible = false
                        onClick {
                            val targetPath = lastCompletedDestination ?: return@onClick
                            tabSheet.selectedTab = localTab
                            navigateLocalToPath(targetPath)
                        }
                    }
                    transferDismissButton = button("Dismiss") {
                        addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY)
                        isVisible = false
                        onClick { FileTransferJobManager.clearFinished() }
                    }
                }

                transferMetaLabel = span("") {
                    addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
                    style.set("word-break", "break-word")
                }
                transferProgressBar = progressBar {
                    setWidthFull()
                    min = 0.0
                    max = 1.0
                    value = 0.0
                }
                transferLogDetails = details("Transfer Log") {
                    setWidthFull()
                    isOpened = false
                    transferLogArea = textArea {
                        setWidthFull()
                        height = "180px"
                        isReadOnly = true
                        style.set("font-family", "monospace")
                    }
                }
            }
        }
    }

    init {
        currentRoot?.let { renderLocalTree(it, expandToPath = initialPath) }
        updateLocalActionStates()
        updateFtpActionStates()
        refreshFtpEmptyState()
    }

    override fun onAttach(attachEvent: AttachEvent) {
        super.onAttach(attachEvent)
        val scope = CoroutineScope(SupervisorJob() + vaadin(attachEvent.ui))
        viewScope = scope
        scope.launch {
            FileTransferJobManager.state.collect { snapshot ->
                renderTransferSnapshot(snapshot)
            }
        }
    }

    override fun onDetach(detachEvent: DetachEvent) {
        super.onDetach(detachEvent)
        viewScope?.cancel()
        viewScope = null
        ftpSession.disconnectAsync()
    }

    private fun buildLocalTab(container: VerticalLayout) = with(container) {
        setWidthFull()
        isPadding = false
        addClassNames(LumoUtility.Gap.SMALL, LumoUtility.Padding.Top.SMALL)

        horizontalLayout(false) {
            setWidthFull()
            defaultVerticalComponentAlignment = FlexComponent.Alignment.END
            style.set("flex-wrap", "wrap")

            rootSelect = ComboBox<ManagedRoot>("Root Directory").apply {
                style.set("flex", "2 1 220px")
                setItems(roots)
                setItemLabelGenerator { it.label }
                value = currentRoot
                addValueChangeListener { event ->
                    val chosen = event.value ?: return@addValueChangeListener
                    currentRoot = chosen
                    renderLocalTree(chosen)
                    if (ftpDestField.value.isNullOrBlank()) {
                        ftpDestField.value = chosen.directory.absolutePath
                    }
                }
            }
            add(rootSelect)

            localFilterField = textField("Filter") {
                style.set("flex", "1 1 160px")
                placeholder = "Filter files or folders..."
                isClearButtonVisible = true
                valueChangeMode = ValueChangeMode.LAZY
                addValueChangeListener { event ->
                    localProvider?.setFilter(event.value)
                }
            }

            button("Refresh", LineAwesomeIcon.SYNC_SOLID.create()) {
                addThemeVariants(ButtonVariant.LUMO_SMALL)
                onClick { refreshLocalTree() }
            }

            diskSpaceLabel = span("") {
                addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
                style.set("padding-bottom", "0.45rem")
            }
        }

        horizontalLayout(false) {
            setWidthFull()
            defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
            style.set("flex-wrap", "wrap")
            addClassNames(LumoUtility.Gap.XSMALL)

            newFolderButton = button("New Folder", LineAwesomeIcon.FOLDER_PLUS_SOLID.create()) {
                addThemeVariants(ButtonVariant.LUMO_SMALL)
                onClick { openCreateFolderDialog() }
            }
            renameButton = button("Rename", LineAwesomeIcon.EDIT_SOLID.create()) {
                addThemeVariants(ButtonVariant.LUMO_SMALL)
                onClick { openRenameDialog() }
            }
            copyButton = button("Copy", LineAwesomeIcon.COPY_SOLID.create()) {
                addThemeVariants(ButtonVariant.LUMO_SMALL)
                onClick { queueClipboard(ClipboardMode.COPY) }
            }
            cutButton = button("Cut", LineAwesomeIcon.CUT_SOLID.create()) {
                addThemeVariants(ButtonVariant.LUMO_SMALL)
                onClick { queueClipboard(ClipboardMode.MOVE) }
            }
            pasteButton = button("Paste", LineAwesomeIcon.PASTE_SOLID.create()) {
                addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY)
                onClick { triggerPasteIntoCurrentTarget() }
            }
            cleanupButton = button("Clean Up", LineAwesomeIcon.BROOM_SOLID.create()) {
                addThemeVariants(ButtonVariant.LUMO_SMALL)
                setTooltipText("Delete .nfo/.url files, flatten single-MKV folders, remove empty folders, and group MKVs by Title [Group]")
                onClick { openCleanupConfirmDialog() }
            }
            deleteButton = button("Delete", LineAwesomeIcon.TRASH_SOLID.create()) {
                addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_ERROR)
                onClick { openDeleteConfirmDialog() }
            }
        }

        clipboardBanner = horizontalLayout(false) {
            setWidthFull()
            isVisible = false
            defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
            style.set("flex-wrap", "wrap")
            addClassNames(
                LumoUtility.Padding.SMALL,
                LumoUtility.Border.ALL,
                LumoUtility.BorderColor.PRIMARY_50,
                LumoUtility.BorderRadius.MEDIUM,
                LumoUtility.Gap.SMALL,
            )

            clipboardSummaryLabel = span("") {
                addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.FontWeight.MEDIUM)
                style.set("word-break", "break-word")
            }
            button("Paste Into Selection / Root") {
                addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY)
                onClick { triggerPasteIntoCurrentTarget() }
            }
            button("Choose Destination...") {
                addThemeVariants(ButtonVariant.LUMO_SMALL)
                onClick { openDestinationPickerForClipboard() }
            }
            button("Clear") {
                addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY)
                onClick {
                    clipboard = null
                    updateLocalActionStates()
                }
            }
        }

        localTreeHost = verticalLayout(false) {
            setWidthFull()
            height = "min(56vh, 540px)"
            minHeight = "260px"
            isPadding = false
            isSpacing = false
            addClassNames(LumoUtility.Border.ALL, LumoUtility.BorderColor.CONTRAST_20, LumoUtility.BorderRadius.MEDIUM)
        }

        localSelectionLabel = span("No items selected") {
            addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
            style.set("word-break", "break-all")
        }
    }

    private fun buildFtpTab(container: VerticalLayout) = with(container) {
        setWidthFull()
        isPadding = false
        addClassNames(LumoUtility.Gap.SMALL, LumoUtility.Padding.Top.SMALL)

        horizontalLayout(false) {
            setWidthFull()
            defaultVerticalComponentAlignment = FlexComponent.Alignment.END
            style.set("flex-wrap", "wrap")
            addClassNames(LumoUtility.Gap.SMALL)

            verticalLayout(false) {
                isPadding = false
                isSpacing = false
                style.set("flex", "1 1 200px")
                horizontalLayout(false) {
                    defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                    style.set("flex-wrap", "wrap")
                    ftpStatusBadge = Badge(if (ftpSession.isConfigured()) "Disconnected" else "Not Configured").apply {
                        addThemeVariants(BadgeVariant.CONTRAST)
                    }
                    add(ftpStatusBadge)
                    ftpRootLabel = span("") {
                        addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
                        style.set("word-break", "break-all")
                    }
                }
            }

            ftpFilterField = textField("Filter") {
                style.set("flex", "1 1 160px")
                placeholder = "Filter remote files..."
                isClearButtonVisible = true
                valueChangeMode = ValueChangeMode.LAZY
                addValueChangeListener { event ->
                    ftpProvider?.setFilter(event.value)
                }
            }

            ftpConnectButton = button("Connect", LineAwesomeIcon.PLUG_SOLID.create()) {
                addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY)
                onClick { connectFtpAsync() }
            }
            ftpToggleRootButton = button("Switch to /", LineAwesomeIcon.LEVEL_UP_ALT_SOLID.create()) {
                addThemeVariants(ButtonVariant.LUMO_SMALL)
                isVisible = false
                onClick { toggleFtpRoot() }
            }
            ftpRefreshButton = button("Refresh", LineAwesomeIcon.SYNC_SOLID.create()) {
                addThemeVariants(ButtonVariant.LUMO_SMALL)
                isEnabled = false
                onClick { refreshFtpTree() }
            }
        }

        ftpTreeHost = verticalLayout(false) {
            setWidthFull()
            height = "min(50vh, 480px)"
            minHeight = "240px"
            isPadding = false
            isSpacing = false
            addClassNames(LumoUtility.Border.ALL, LumoUtility.BorderColor.CONTRAST_20, LumoUtility.BorderRadius.MEDIUM)
        }

        ftpSelectionLabel = span("No remote items selected") {
            addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
            style.set("word-break", "break-all")
        }

        verticalLayout(false) {
            setWidthFull()
            addClassNames(
                LumoUtility.Padding.MEDIUM,
                LumoUtility.Border.ALL,
                LumoUtility.BorderColor.CONTRAST_20,
                LumoUtility.BorderRadius.MEDIUM,
                LumoUtility.Gap.SMALL,
            )

            h4("Download Selection to Server") { addClassNames(LumoUtility.Margin.NONE) }

            horizontalLayout(false) {
                setWidthFull()
                defaultVerticalComponentAlignment = FlexComponent.Alignment.END
                style.set("flex-wrap", "wrap")

                ftpDestField = textField("Destination Local Folder") {
                    style.set("flex", "2 1 240px")
                    value = currentRoot?.directory?.absolutePath.orEmpty()
                    placeholder = "/var/Anime/2026"
                    valueChangeMode = ValueChangeMode.LAZY
                    addValueChangeListener { updateFtpActionStates() }
                }

                iconButton(LineAwesomeIcon.FOLDER_OPEN_SOLID.create()) {
                    setTooltipText("Browse destination folder")
                    onClick {
                        val pickerRoots = roots.map { BrowseRoot(it.label, it.directory) }
                        ServerPathBrowserDialog(
                            pickMode = PathPickMode.DIRECTORIES_ONLY,
                            initialPath = ftpDestField.value,
                            roots = pickerRoots,
                        ) { dir ->
                            ftpDestField.value = dir.absolutePath
                        }.open()
                    }
                }

                ftpSpeedLimitField = numberField("Speed Cap (MB/s)") {
                    width = "150px"
                    min = 0.0
                    step = 5.0
                    value = DEFAULT_FTP_RATE_LIMIT_BYTES_PER_SEC / 1_000_000.0
                    setTooltipText("Maximum download speed in MB/s (0 = unlimited)")
                }
            }

            horizontalLayout(false) {
                setWidthFull()
                defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                style.set("flex-wrap", "wrap")
                addClassNames(LumoUtility.Gap.MEDIUM)

                ftpSkipExistingCheckbox = checkBox("Skip existing files with matching size") {
                    value = true
                }

                ftpDownloadButton = button("Download to Server", LineAwesomeIcon.DOWNLOAD_SOLID.create()) {
                    addThemeVariants(ButtonVariant.LUMO_PRIMARY)
                    onClick { startFtpDownload() }
                }
            }
        }
    }

    private fun selectInitialRoot(): ManagedRoot? {
        val target = resolveExistingDirectory(initialPath)
        if (target != null) {
            findContainingRoot(roots, target)?.let { return it }
        }
        return roots.firstOrNull()
    }

    private fun renderLocalTree(root: ManagedRoot, expandToPath: String? = null) {
        localSelection = emptySet()
        localTreeHost.removeAll()
        updateDiskSpaceLabel(root.directory)

        val source = LocalFileNodeSource(root.directory)
        val provider = FileTreeDataProvider(source) { error ->
            topNotification("Could not list folder: ${error.message}")
        }
        provider.setFilter(localFilterField.value)
        localProvider = provider

        val grid = FileTreeGrid(
            dataProvider = provider,
            multiSelect = true,
            showModifiedColumn = true,
        )
        grid.addSelectionListener { event ->
            localSelection = event.allSelectedItems
            updateLocalActionStates()
        }
        localGrid = grid
        localTreeHost.add(grid)

        if (!expandToPath.isNullOrBlank()) {
            expandLocalPath(root.directory, File(expandToPath))
        }
        updateLocalActionStates()
    }

    private fun expandLocalPath(rootDir: File, target: File) {
        val grid = localGrid ?: return
        val effectiveTarget = if (target.isFile) target.parentFile ?: target else target
        if (!effectiveTarget.exists() || !isPathWithinRoot(rootDir, effectiveTarget)) return
        val rootCanonical = canonicalPathForContainment(rootDir)
        val targetCanonical = canonicalPathForContainment(effectiveTarget)
        if (rootCanonical == targetCanonical) return

        val relative = rootCanonical.relativize(targetCanonical)
        var current = rootDir
        val chain = mutableListOf<FileNode>()
        for (segment in relative) {
            current = File(current, segment.toString())
            if (current.exists()) {
                chain.add(current.toFileNode())
            }
        }
        if (chain.isNotEmpty()) {
            grid.expand(chain)
            grid.select(chain.last())
        }
    }

    private fun navigateLocalToPath(path: String) {
        val target = File(path)
        val containing = findContainingRoot(roots, target) ?: return
        if (currentRoot != containing) {
            currentRoot = containing
            rootSelect.value = containing
        }
        renderLocalTree(containing, expandToPath = path)
    }

    private fun refreshLocalTree() {
        val root = currentRoot ?: return
        localProvider?.reloadAll()
        updateDiskSpaceLabel(root.directory)
        localGrid?.deselectAll()
        localSelection = emptySet()
        updateLocalActionStates()
    }

    private fun updateDiskSpaceLabel(dir: File) {
        val total = dir.totalSpace
        val usable = dir.usableSpace
        diskSpaceLabel.text = if (total > 0L) {
            "Free: ${usable.readableSize()} / ${total.readableSize()}"
        } else {
            ""
        }
    }

    private fun resolveTargetFolderForLocalAction(): File? {
        val rootDir = currentRoot?.directory ?: return null
        val selectedFiles = localSelection.mapNotNull { it.localFile }
        return when {
            selectedFiles.isEmpty() -> rootDir

            selectedFiles.size == 1 -> {
                val item = selectedFiles.first()
                if (item.isDirectory) item else item.parentFile ?: rootDir
            }

            else -> {
                val commonParents = selectedFiles.mapNotNull { it.parentFile }.distinctBy { canonicalPathForContainment(it) }
                if (commonParents.size == 1) commonParents.first() else rootDir
            }
        }
    }

    private fun updateLocalActionStates() {
        val busy = FileTransferJobManager.isRunning()
        val selectedFiles = localSelection.mapNotNull { it.localFile }
        val hasRoot = currentRoot != null

        newFolderButton.isEnabled = hasRoot && !busy
        renameButton.isEnabled = selectedFiles.size == 1 && !busy
        copyButton.isEnabled = selectedFiles.isNotEmpty() && !busy
        cutButton.isEnabled = selectedFiles.isNotEmpty() && !busy
        cleanupButton.isEnabled = hasRoot && !busy
        deleteButton.isEnabled = selectedFiles.isNotEmpty() && !busy

        val activeClipboard = clipboard
        pasteButton.isEnabled = activeClipboard != null && hasRoot && !busy
        clipboardBanner.isVisible = activeClipboard != null
        if (activeClipboard != null) {
            val modeLabel = if (activeClipboard.mode == ClipboardMode.MOVE) "Move (Cut)" else "Copy"
            val destPreview = resolveTargetFolderForLocalAction()?.absolutePath ?: ""
            clipboardSummaryLabel.text =
                "Clipboard ($modeLabel): ${activeClipboard.items.size} item(s) — Target: $destPreview"
        }

        localSelectionLabel.text = when {
            selectedFiles.isEmpty() -> currentRoot?.let { "Root: ${it.directory.absolutePath}" } ?: "No root configured"
            selectedFiles.size == 1 -> selectedFiles.first().absolutePath
            else -> "${selectedFiles.size} item(s) selected"
        }
    }

    private fun queueClipboard(mode: ClipboardMode) {
        val selectedFiles = FileManagerOps.deduplicateSelection(localSelection.mapNotNull { it.localFile })
        if (selectedFiles.isEmpty()) {
            topNotification("Select at least one file or folder first.")
            return
        }
        clipboard = FileClipboard(mode = mode, items = selectedFiles)
        updateLocalActionStates()
        val verb = if (mode == ClipboardMode.MOVE) "cut for moving" else "copied to clipboard"
        topNotification("${selectedFiles.size} item(s) $verb. Select a destination folder and click Paste.")
    }

    private fun openCreateFolderDialog() {
        val parentDir = resolveTargetFolderForLocalAction() ?: return
        val dialog = Dialog().apply {
            width = "min(92vw, 440px)"
            verticalLayout {
                isPadding = false
                setWidthFull()
                h3("New Folder") { addClassNames(LumoUtility.Margin.NONE) }
                span("Parent: ${parentDir.absolutePath}") {
                    addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
                    style.set("word-break", "break-all")
                }
                val nameField = textField("Folder Name") {
                    setWidthFull()
                    placeholder = "New Folder"
                    isAutofocus = true
                }
                horizontalLayout(false) {
                    setWidthFull()
                    justifyContentMode = FlexComponent.JustifyContentMode.END
                    button("Cancel") { onClick { close() } }
                    button("Create") {
                        addThemeVariants(ButtonVariant.LUMO_PRIMARY)
                        onClick {
                            FileManagerOps.createDirectory(roots, parentDir, nameField.value)
                                .onSuccess { created ->
                                    topNotification("Created folder: ${created.name}")
                                    close()
                                    refreshLocalTree()
                                }
                                .onFailure { err ->
                                    topNotification(err.message ?: "Could not create folder.", 4000)
                                }
                        }
                    }
                }
            }
        }
        dialog.open()
    }

    private fun openRenameDialog() {
        val target = localSelection.mapNotNull { it.localFile }.singleOrNull() ?: return
        val dialog = Dialog().apply {
            width = "min(92vw, 460px)"
            verticalLayout {
                isPadding = false
                setWidthFull()
                h3("Rename") { addClassNames(LumoUtility.Margin.NONE) }
                span(target.absolutePath) {
                    addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
                    style.set("word-break", "break-all")
                }
                val nameField = textField("New Name") {
                    setWidthFull()
                    value = target.name
                    isAutofocus = true
                }
                horizontalLayout(false) {
                    setWidthFull()
                    justifyContentMode = FlexComponent.JustifyContentMode.END
                    button("Cancel") { onClick { close() } }
                    button("Rename") {
                        addThemeVariants(ButtonVariant.LUMO_PRIMARY)
                        onClick {
                            FileManagerOps.renameItem(roots, target, nameField.value)
                                .onSuccess { renamed ->
                                    topNotification("Renamed to ${renamed.name}")
                                    close()
                                    refreshLocalTree()
                                }
                                .onFailure { err ->
                                    topNotification(err.message ?: "Could not rename item.", 4000)
                                }
                        }
                    }
                }
            }
        }
        dialog.open()
    }

    private fun triggerPasteIntoCurrentTarget() {
        val destDir = resolveTargetFolderForLocalAction() ?: return
        executeClipboardInto(destDir)
    }

    private fun openDestinationPickerForClipboard() {
        val pickerRoots = roots.map { BrowseRoot(it.label, it.directory) }
        ServerPathBrowserDialog(
            pickMode = PathPickMode.DIRECTORIES_ONLY,
            initialPath = resolveTargetFolderForLocalAction()?.absolutePath,
            roots = pickerRoots,
        ) { chosenDir ->
            executeClipboardInto(chosenDir)
        }.open()
    }

    private fun executeClipboardInto(destDir: File) {
        val clip = clipboard ?: return
        when (clip.mode) {
            ClipboardMode.MOVE -> openMoveConfirmDialog(clip.items, destDir)
            ClipboardMode.COPY -> inspectAndRunCopy(clip.items, destDir)
        }
    }

    private fun inspectAndRunCopy(sources: List<File>, destDir: File) {
        val scope = viewScope
        if (scope == null) {
            val plan = runBlocking { FileManagerOps.inspectCopyPlan(roots, sources, destDir) }.getOrElse {
                topNotification(it.message ?: "Cannot copy items.", 4000)
                return
            }
            handleCopyPlan(plan)
            return
        }
        scope.launch {
            val planResult = FileManagerOps.inspectCopyPlan(roots, sources, destDir)
            planResult.onFailure {
                topNotification(it.message ?: "Cannot copy items.", 4000)
            }.onSuccess { plan ->
                handleCopyPlan(plan)
            }
        }
    }

    private fun handleCopyPlan(plan: TransferPlan) {
        if (plan.collisions.isEmpty()) {
            FileTransferJobManager.startLocalCopy(roots, plan.summary.items, plan.destDir, overwrite = false)
                .onSuccess {
                    clipboard = null
                    updateLocalActionStates()
                }
                .onFailure { topNotification(it.message ?: "Could not start copy.", 4000) }
            return
        }

        val dialog = Dialog().apply {
            width = "min(94vw, 560px)"
            verticalLayout {
                isPadding = false
                setWidthFull()
                addClassNames(LumoUtility.Gap.SMALL)

                h3("Confirm Copy Overwrite") { addClassNames(LumoUtility.Margin.NONE) }
                span(
                    "Copy ${plan.summary.items.size} item(s) (${plan.summary.recursiveFileCount} file(s), " +
                        "${plan.summary.totalBytes.readableSize()}) into ${plan.destDir.absolutePath}?"
                ) {
                    style.set("word-break", "break-word")
                }

                renderCollisionWarningBox(this, plan.collisions)
                val overwriteCheck = checkBox("Overwrite existing items in destination") { value = false }

                horizontalLayout(false) {
                    setWidthFull()
                    justifyContentMode = FlexComponent.JustifyContentMode.END
                    button("Cancel") { onClick { close() } }
                    val confirmBtn = button("Copy & Overwrite") {
                        addThemeVariants(ButtonVariant.LUMO_PRIMARY)
                        isEnabled = false
                        onClick {
                            FileTransferJobManager.startLocalCopy(roots, plan.summary.items, plan.destDir, overwrite = true)
                                .onSuccess {
                                    clipboard = null
                                    updateLocalActionStates()
                                    close()
                                }
                                .onFailure { topNotification(it.message ?: "Could not start copy.", 4000) }
                        }
                    }
                    overwriteCheck.addValueChangeListener { confirmBtn.isEnabled = it.value == true }
                }
            }
        }
        dialog.open()
    }

    internal fun openMoveConfirmDialog(sources: List<File>, destDir: File) {
        val scope = viewScope
        if (scope == null) {
            val plan = runBlocking { FileManagerOps.inspectMovePlan(roots, sources, destDir, dbReferenceLookup) }.getOrElse {
                topNotification(it.message ?: "Cannot move items.", 4000)
                return
            }
            showMoveConfirmDialog(plan)
            return
        }

        val loadingDialog = buildScanningDialog("Preparing Move...")
        loadingDialog.open()
        scope.launch {
            val planResult = FileManagerOps.inspectMovePlan(roots, sources, destDir, dbReferenceLookup)
            if (!loadingDialog.isOpened) return@launch
            loadingDialog.close()
            planResult.onFailure {
                topNotification(it.message ?: "Cannot move items.", 4000)
            }.onSuccess { plan ->
                showMoveConfirmDialog(plan)
            }
        }
    }

    private fun showMoveConfirmDialog(plan: TransferPlan) {
        val dialog = Dialog().apply {
            width = "min(94vw, 620px)"
            verticalLayout {
                isPadding = false
                setWidthFull()
                addClassNames(LumoUtility.Gap.SMALL)

                h3("Confirm Move") { addClassNames(LumoUtility.Margin.NONE) }
                span(
                    "Move ${formatSelectionCounts(plan.summary)} (${plan.summary.recursiveFileCount} file(s), " +
                        "${plan.summary.totalBytes.readableSize()}) into ${plan.destDir.absolutePath}?"
                ) {
                    style.set("word-break", "break-word")
                }

                if (plan.crossMount) {
                    verticalLayout(false) {
                        setWidthFull()
                        addClassNames(
                            LumoUtility.Padding.SMALL,
                            LumoUtility.Border.ALL,
                            LumoUtility.BorderColor.PRIMARY_50,
                            LumoUtility.BorderRadius.SMALL,
                        )
                        span("Different filesystems detected: items will be copied first and then removed from the source.") {
                            addClassNames(LumoUtility.FontSize.SMALL)
                        }
                    }
                }

                renderScrollablePathList(
                    this,
                    plan.mappings.map { mapping ->
                        val tag = if (mapping.collides) " [EXISTS]" else ""
                        "${mapping.source.absolutePath} -> ${mapping.destination.absolutePath}$tag"
                    },
                )

                if (plan.summary.dbReferences.isNotEmpty()) {
                    renderDbWarningBox(
                        this,
                        plan.summary.dbReferences,
                        "Moving these files will NOT update their database paths automatically.",
                    )
                }

                var overwriteCheck: Checkbox? = null
                if (plan.collisions.isNotEmpty()) {
                    renderCollisionWarningBox(this, plan.collisions)
                    overwriteCheck = checkBox("Overwrite existing items in destination") { value = false }
                }

                horizontalLayout(false) {
                    setWidthFull()
                    justifyContentMode = FlexComponent.JustifyContentMode.END
                    button("Cancel") { onClick { close() } }
                    val confirmBtn = button("Move") {
                        addThemeVariants(ButtonVariant.LUMO_PRIMARY)
                        isEnabled = plan.collisions.isEmpty()
                        onClick {
                            val overwrite = overwriteCheck?.value == true
                            FileTransferJobManager.startLocalMove(roots, plan.summary.items, plan.destDir, overwrite = overwrite)
                                .onSuccess {
                                    clipboard = null
                                    updateLocalActionStates()
                                    close()
                                }
                                .onFailure { topNotification(it.message ?: "Could not start move.", 4000) }
                        }
                    }
                    overwriteCheck?.addValueChangeListener { confirmBtn.isEnabled = it.value == true }
                }
            }
        }
        dialog.open()
    }

    internal fun openDeleteConfirmDialog() {
        val selectedFiles = localSelection.mapNotNull { it.localFile }
        if (selectedFiles.isEmpty()) return

        val scope = viewScope
        if (scope == null) {
            val summary = runBlocking { FileManagerOps.inspectSelection(roots, selectedFiles, dbReferenceLookup) }.getOrElse {
                topNotification(it.message ?: "Cannot inspect selection.", 4000)
                return
            }
            showDeleteConfirmDialog(summary)
            return
        }

        val loadingDialog = buildScanningDialog("Inspecting Selection...")
        loadingDialog.open()
        scope.launch {
            val summaryResult = FileManagerOps.inspectSelection(roots, selectedFiles, dbReferenceLookup)
            if (!loadingDialog.isOpened) return@launch
            loadingDialog.close()
            summaryResult.onFailure {
                topNotification(it.message ?: "Cannot delete selection.", 4000)
            }.onSuccess { summary ->
                showDeleteConfirmDialog(summary)
            }
        }
    }

    private fun showDeleteConfirmDialog(summary: SelectionSummary) {
        val dialog = Dialog().apply {
            width = "min(94vw, 620px)"
            verticalLayout {
                isPadding = false
                setWidthFull()
                addClassNames(LumoUtility.Gap.SMALL)

                h3("Confirm Permanent Deletion") { addClassNames(LumoUtility.Margin.NONE) }
                span(
                    "Permanently delete ${formatSelectionCounts(summary)} " +
                        "(${summary.recursiveFileCount} total file(s), ${summary.totalBytes.readableSize()})? " +
                        "This cannot be undone."
                ) {
                    style.set("word-break", "break-word")
                }

                renderScrollablePathList(this, summary.items.map { it.absolutePath })

                if (summary.dbReferences.isNotEmpty()) {
                    renderDbWarningBox(
                        this,
                        summary.dbReferences,
                        "Deleting these files will break existing playback links unless the database entries are updated or removed.",
                    )
                }

                horizontalLayout(false) {
                    setWidthFull()
                    justifyContentMode = FlexComponent.JustifyContentMode.END
                    button("Cancel") { onClick { close() } }
                    button("Delete Permanently") {
                        addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_ERROR)
                        onClick {
                            FileTransferJobManager.startLocalDelete(roots, summary.items)
                                .onSuccess {
                                    localGrid?.deselectAll()
                                    localSelection = emptySet()
                                    updateLocalActionStates()
                                    close()
                                }
                                .onFailure { topNotification(it.message ?: "Could not start deletion.", 4000) }
                        }
                    }
                }
            }
        }
        dialog.open()
    }

    internal fun openCleanupConfirmDialog() {
        val targetDir = resolveTargetFolderForLocalAction() ?: return
        val scope = viewScope
        if (scope == null) {
            val plan = runBlocking {
                FolderCleanupOps.inspectCleanupPlan(roots, targetDir, dbReferenceLookup)
            }.getOrElse {
                topNotification(it.message ?: "Cannot inspect folder for cleanup.", 4000)
                return
            }
            showCleanupConfirmDialog(plan)
            return
        }

        val loadingDialog = buildScanningDialog(
            title = "Scanning Folder for Cleanup...",
            subtitle = "Scanning files, parsing titles, and checking database references...",
        )
        loadingDialog.open()
        scope.launch {
            val planResult = FolderCleanupOps.inspectCleanupPlan(roots, targetDir, dbReferenceLookup)
            if (!loadingDialog.isOpened) return@launch
            loadingDialog.close()
            planResult.onFailure {
                topNotification(it.message ?: "Cannot inspect folder for cleanup.", 4000)
            }.onSuccess { plan ->
                showCleanupConfirmDialog(plan)
            }
        }
    }

    private fun showCleanupConfirmDialog(plan: CleanupPlan) {
        val dialog = Dialog().apply {
            width = "min(94vw, 680px)"
            verticalLayout {
                isPadding = false
                setWidthFull()
                addClassNames(LumoUtility.Gap.SMALL)

                h3("Confirm Folder Cleanup") { addClassNames(LumoUtility.Margin.NONE) }
                span("Target: ${plan.targetDir.absolutePath}") {
                    addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
                    style.set("word-break", "break-all")
                }

                if (!plan.hasActions) {
                    span("No cleanup actions needed in this folder.") {
                        addClassNames(LumoUtility.FontSize.SMALL)
                    }
                } else {
                    span("Planned actions: ${formatCleanupSummary(plan)}.") {
                        style.set("word-break", "break-word")
                    }
                    renderScrollablePathList(this, buildCleanupPreviewLines(plan), maxHeightCss = "240px")
                }

                if (plan.warnings.isNotEmpty()) {
                    details("Skipped / Warnings (${plan.warnings.size})") {
                        setWidthFull()
                        isOpened = !plan.hasActions
                        verticalLayout(false) {
                            setWidthFull()
                            maxHeight = "150px"
                            style.set("overflow-y", "auto")
                            addClassNames(LumoUtility.Gap.XSMALL, LumoUtility.Padding.Top.XSMALL)
                            plan.warnings.forEach { warning ->
                                span("• $warning") {
                                    addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY)
                                    style.set("word-break", "break-word")
                                }
                            }
                        }
                    }
                }

                if (plan.dbReferences.isNotEmpty()) {
                    renderDbWarningBox(
                        this,
                        plan.dbReferences,
                        "Moving or deleting these files will NOT update their database paths automatically.",
                    )
                }

                horizontalLayout(false) {
                    setWidthFull()
                    justifyContentMode = FlexComponent.JustifyContentMode.END
                    if (!plan.hasActions) {
                        button("Close") {
                            addThemeVariants(ButtonVariant.LUMO_PRIMARY)
                            onClick { close() }
                        }
                    } else {
                        button("Cancel") { onClick { close() } }
                        button("Run Cleanup") {
                            addThemeVariants(ButtonVariant.LUMO_PRIMARY)
                            onClick {
                                FileTransferJobManager.startLocalCleanup(roots, plan)
                                    .onSuccess {
                                        localGrid?.deselectAll()
                                        localSelection = emptySet()
                                        updateLocalActionStates()
                                        close()
                                    }
                                    .onFailure { topNotification(it.message ?: "Could not start cleanup.", 4000) }
                            }
                        }
                    }
                }
            }
        }
        dialog.open()
    }

    private fun formatCleanupSummary(plan: CleanupPlan): String = buildList {
        if (plan.junkFilesToDelete.isNotEmpty()) add("delete ${plan.junkFilesToDelete.size} junk file(s)")
        if (plan.directoriesToCreate.isNotEmpty()) add("create ${plan.directoriesToCreate.size} folder(s)")
        if (plan.moves.isNotEmpty()) add("move ${plan.moves.size} file(s)")
        if (plan.emptyDirsToDelete.isNotEmpty()) add("remove ${plan.emptyDirsToDelete.size} empty folder(s)")
    }.joinToString(", ")

    private fun buildCleanupPreviewLines(plan: CleanupPlan): List<String> = buildList {
        plan.junkFilesToDelete.forEach { file ->
            add("[DEL FILE] ${FolderCleanupOps.relativePathLabel(plan.targetDir, file)}")
        }
        plan.directoriesToCreate.forEach { dir ->
            add("[MKDIR] ${FolderCleanupOps.relativePathLabel(plan.targetDir, dir)}/")
        }
        plan.moves.forEach { move ->
            val tag = when (move.kind) {
                CleanupMoveKind.EXTRACT_SINGLE -> "[EXTRACT]"
                CleanupMoveKind.GROUP -> "[GROUP]"
                CleanupMoveKind.EXTRACT_AND_GROUP -> "[MOVE]"
            }
            val src = FolderCleanupOps.relativePathLabel(plan.targetDir, move.source)
            val dst = FolderCleanupOps.relativePathLabel(plan.targetDir, move.destination)
            add("$tag $src -> $dst")
        }
        plan.emptyDirsToDelete.forEach { dir ->
            add("[DEL DIR] ${FolderCleanupOps.relativePathLabel(plan.targetDir, dir)}/")
        }
    }

    private fun buildScanningDialog(
        title: String,
        subtitle: String = "Calculating sizes and checking database references...",
    ): Dialog = Dialog().apply {
        isCloseOnOutsideClick = false
        width = "min(90vw, 380px)"
        verticalLayout {
            isPadding = false
            h4(title) { addClassNames(LumoUtility.Margin.NONE) }
            progressBar {
                setWidthFull()
                isIndeterminate = true
            }
            span(subtitle) {
                addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
            }
        }
    }

    private fun formatSelectionCounts(summary: SelectionSummary): String {
        val parts = buildList {
            if (summary.directFolderCount > 0) add("${summary.directFolderCount} folder(s)")
            if (summary.directFileCount > 0) add("${summary.directFileCount} file(s)")
        }
        return parts.joinToString(" and ").ifBlank { "${summary.items.size} item(s)" }
    }

    private fun renderScrollablePathList(
        host: VerticalLayout,
        lines: List<String>,
        maxHeightCss: String = "180px",
    ) {
        host.verticalLayout(false) {
            setWidthFull()
            maxHeight = maxHeightCss
            style.set("overflow-y", "auto")
            addClassNames(
                LumoUtility.Padding.SMALL,
                LumoUtility.Border.ALL,
                LumoUtility.BorderColor.CONTRAST_20,
                LumoUtility.BorderRadius.SMALL,
                LumoUtility.Gap.XSMALL,
            )
            lines.forEach { line ->
                span(line) {
                    addClassNames(LumoUtility.FontSize.XSMALL)
                    style.set("font-family", "monospace")
                    style.set("word-break", "break-all")
                }
            }
        }
    }

    private fun renderCollisionWarningBox(host: VerticalLayout, collisions: List<String>) {
        host.verticalLayout(false) {
            setWidthFull()
            addClassNames(
                LumoUtility.Padding.SMALL,
                LumoUtility.Border.ALL,
                LumoUtility.BorderColor.WARNING,
                LumoUtility.BorderRadius.SMALL,
                LumoUtility.Gap.XSMALL,
            )
            span("Destination already contains ${collisions.size} item(s) with the same name:") {
                addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.FontWeight.SEMIBOLD)
            }
            collisions.take(8).forEach { name ->
                span("• $name") { addClassNames(LumoUtility.FontSize.XSMALL) }
            }
            if (collisions.size > 8) {
                span("...and ${collisions.size - 8} more") {
                    addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY)
                }
            }
        }
    }

    private fun renderDbWarningBox(host: VerticalLayout, refs: List<DbFileReference>, consequence: String) {
        host.verticalLayout(false) {
            setWidthFull()
            addClassNames(
                LumoUtility.Padding.SMALL,
                LumoUtility.Border.ALL,
                LumoUtility.BorderColor.ERROR,
                LumoUtility.BorderRadius.SMALL,
                LumoUtility.Gap.XSMALL,
            )
            span("Warning: ${refs.size} database MediaEntry record(s) reference files under this selection.") {
                addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.FontWeight.SEMIBOLD, LumoUtility.TextColor.ERROR)
            }
            span(consequence) { addClassNames(LumoUtility.FontSize.XSMALL) }
            refs.take(6).forEach { ref ->
                span("• Ep ${ref.entryNumber}: ${ref.filePath}") {
                    addClassNames(LumoUtility.FontSize.XSMALL)
                    style.set("font-family", "monospace")
                    style.set("word-break", "break-all")
                }
            }
            if (refs.size > 6) {
                span("...and ${refs.size - 6} more database entry reference(s)") {
                    addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY)
                }
            }
        }
    }

    // --- FTP Tab Logic ---

    private fun refreshFtpEmptyState() {
        ftpTreeHost.removeAll()
        val msg = if (ftpSession.isConfigured()) {
            "Click Connect (or switch to this tab) to browse the default FTP server."
        } else {
            "No default FTP server is configured (Downloader-Config.defaultFTPConnectionString is empty)."
        }
        ftpTreeHost.verticalLayout {
            setWidthFull()
            addClassNames(LumoUtility.Padding.MEDIUM)
            span(msg) { addClassNames(LumoUtility.TextColor.SECONDARY, LumoUtility.FontSize.SMALL) }
        }
    }

    private fun connectFtpAsync() {
        if (ftpConnecting) return
        if (!ftpSession.isConfigured()) {
            topNotification("Default FTP connection string is not configured.")
            return
        }
        val scope = viewScope ?: return
        ftpConnecting = true
        setFtpStatus("Connecting...", BadgeVariant.CONTRAST)
        ftpConnectButton.isEnabled = false
        ftpTreeHost.removeAll()
        ftpTreeHost.verticalLayout {
            setWidthFull()
            addClassNames(LumoUtility.Padding.MEDIUM)
            progressBar {
                width = "220px"
                isIndeterminate = true
            }
            span("Connecting to default FTP server...") {
                addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
            }
        }

        scope.launch {
            val result = ftpSession.connect()
            ftpConnecting = false
            ftpConnectButton.isEnabled = true
            result.onSuccess { info ->
                ftpDefaultWorkdir = info.defaultWorkdir
                ftpRootPath = info.currentRoot
                setFtpStatus("Connected: ${info.host}:${info.port}", BadgeVariant.SUCCESS)
                ftpConnectButton.text = "Reconnect"
                renderFtpTree(ftpRootPath)
            }.onFailure { err ->
                setFtpStatus("Connection Failed", BadgeVariant.ERROR)
                ftpTreeHost.removeAll()
                ftpTreeHost.verticalLayout {
                    setWidthFull()
                    addClassNames(LumoUtility.Padding.MEDIUM)
                    span("Could not connect to FTP server: ${err.message}") {
                        addClassNames(LumoUtility.TextColor.ERROR, LumoUtility.FontSize.SMALL)
                    }
                }
            }
            updateFtpActionStates()
        }
    }

    private fun renderFtpTree(rootPath: String) {
        ftpSelection = emptySet()
        ftpRootPath = rootPath
        ftpRootLabel.text = "Root: $rootPath"
        ftpTreeHost.removeAll()

        val source = FtpFileNodeSource(rootPath)
        val provider = FileTreeDataProvider(
            source = source,
            asyncLoader = { parent, onLoaded ->
                val scope = viewScope
                if (scope == null) {
                    onLoaded(Result.failure(IllegalStateException("View is not attached.")))
                } else {
                    scope.launch {
                        val loaded = try {
                            Result.success(ftpSession.listEntries(parent.id).map { it.toFileNode() })
                        } catch (ex: Throwable) {
                            if (ex is kotlinx.coroutines.CancellationException) throw ex
                            Result.failure(ex)
                        }
                        onLoaded(loaded)
                    }
                }
            },
            onError = { error ->
                topNotification("FTP listing error: ${error.message}", 4000)
            },
        )
        provider.setFilter(ftpFilterField.value)
        ftpProvider = provider

        val grid = FileTreeGrid(
            dataProvider = provider,
            multiSelect = true,
            showModifiedColumn = true,
        )
        grid.addSelectionListener { event ->
            ftpSelection = event.allSelectedItems.filterNot { it.isPlaceholder }.toSet()
            updateFtpActionStates()
        }
        ftpGrid = grid
        ftpTreeHost.add(grid)
        updateFtpActionStates()
    }

    private fun toggleFtpRoot() {
        if (!ftpSession.isConnected()) return
        val nextRoot = if (ftpRootPath == "/") ftpDefaultWorkdir else "/"
        renderFtpTree(nextRoot)
    }

    private fun refreshFtpTree() {
        ftpProvider?.reloadAll()
        ftpGrid?.deselectAll()
        ftpSelection = emptySet()
        updateFtpActionStates()
    }

    private fun setFtpStatus(text: String, variant: BadgeVariant) {
        ftpStatusBadge.text = text
        ftpStatusBadge.removeThemeVariants(BadgeVariant.PRIMARY, BadgeVariant.SUCCESS, BadgeVariant.ERROR, BadgeVariant.CONTRAST)
        ftpStatusBadge.addThemeVariants(variant)
    }

    private fun updateFtpActionStates() {
        val connected = ftpSession.isConnected()
        val busy = FileTransferJobManager.isRunning()
        val configured = ftpSession.isConfigured()

        ftpConnectButton.isEnabled = configured && !ftpConnecting
        ftpRefreshButton.isEnabled = connected && !ftpConnecting
        ftpToggleRootButton.isVisible = connected && ftpDefaultWorkdir != "/"
        ftpToggleRootButton.text = if (ftpRootPath == "/") "Switch to Default Dir" else "Switch to /"

        val hasDest = !ftpDestField.value.isNullOrBlank()
        ftpDownloadButton.isEnabled = connected && ftpSelection.isNotEmpty() && hasDest && !busy

        ftpSelectionLabel.text = when {
            !connected -> "Not connected"
            ftpSelection.isEmpty() -> "Select one or more remote files or folders to download"
            ftpSelection.size == 1 -> ftpSelection.first().id
            else -> "${ftpSelection.size} remote item(s) selected"
        }
    }

    private fun startFtpDownload() {
        val destText = ftpDestField.value?.trim().orEmpty()
        if (destText.isBlank()) {
            topNotification("Please choose a local destination folder.")
            return
        }
        val destDir = File(destText)
        val speedCapMBps = (ftpSpeedLimitField.value ?: 0.0).coerceAtLeast(0.0)
        FileTransferJobManager.startFtpDownload(
            connectionString = ftpSession.configuredConnectionString(),
            selectedNodes = ftpSelection.toList(),
            destinationDir = destDir,
            allowedRoots = roots,
            skipExistingMatchingSize = ftpSkipExistingCheckbox.value == true,
            rateLimitMBps = speedCapMBps,
        ).onSuccess {
            topNotification("Started FTP download to ${destDir.absolutePath}")
        }.onFailure { err ->
            topNotification(err.message ?: "Could not start FTP download.", 4000)
        }
    }

    // --- Transfer Progress Rendering ---

    internal fun renderTransferSnapshot(snap: FileTransferSnapshot?) {
        if (snap == null) {
            transferSection.isVisible = false
            lastTransferId = null
            lastTransferStatus = null
            lastTransferLogCount = -1
            updateLocalActionStates()
            updateFtpActionStates()
            return
        }

        val statusChanged = lastTransferId != snap.id || lastTransferStatus != snap.status
        val justFinished = statusChanged && snap.status != FileTransferStatus.RUNNING

        lastTransferId = snap.id
        lastTransferStatus = snap.status
        lastCompletedDestination = snap.primaryResultPath ?: snap.destinationDir

        transferSection.isVisible = true
        transferTitleLabel.text = snap.title

        if (statusChanged) {
            transferStatusBadge.text = snap.status.name
            transferStatusBadge.removeThemeVariants(
                BadgeVariant.PRIMARY,
                BadgeVariant.SUCCESS,
                BadgeVariant.ERROR,
                BadgeVariant.CONTRAST,
            )
            transferStatusBadge.addThemeVariants(
                when (snap.status) {
                    FileTransferStatus.RUNNING -> BadgeVariant.PRIMARY
                    FileTransferStatus.COMPLETED -> BadgeVariant.SUCCESS
                    FileTransferStatus.FAILED, FileTransferStatus.CANCELLED -> BadgeVariant.ERROR
                }
            )
            if (snap.status == FileTransferStatus.FAILED) {
                transferLogDetails.isOpened = true
            }
        }

        val running = snap.status == FileTransferStatus.RUNNING
        transferCancelButton.isVisible = running
        transferDismissButton.isVisible = !running
        transferJumpLocalButton.isVisible = snap.status == FileTransferStatus.COMPLETED &&
            snap.kind != FileTransferKind.LOCAL_DELETE &&
            !lastCompletedDestination.isNullOrBlank()

        val metaParts = buildList {
            if (snap.phase.isNotBlank()) add(snap.phase)
            if (!snap.currentItem.isNullOrBlank()) add(snap.currentItem)
            if (snap.totalFiles > 0) {
                val unit = if (snap.kind == FileTransferKind.LOCAL_CLEANUP) "action(s)" else "file(s)"
                add("${snap.completedFiles}/${snap.totalFiles} $unit")
            }
            if (snap.totalBytes > 0L) add("${snap.bytesDone.readableSize()} / ${snap.totalBytes.readableSize()}")
            if (running && snap.speedBytesPerSec > 0L) add("${snap.speedBytesPerSec.readableSize()}/s")
            if (!snap.errorMessage.isNullOrBlank()) add("Error: ${snap.errorMessage}")
        }
        transferMetaLabel.text = metaParts.joinToString(" · ")

        when {
            running && snap.totalBytes <= 0L && snap.totalFiles <= 0 -> {
                transferProgressBar.isIndeterminate = true
            }

            snap.totalBytes > 0L -> {
                transferProgressBar.isIndeterminate = false
                transferProgressBar.value = (snap.bytesDone.toDouble() / snap.totalBytes.toDouble()).coerceIn(0.0, 1.0)
            }

            snap.totalFiles > 0 -> {
                transferProgressBar.isIndeterminate = false
                transferProgressBar.value = (snap.completedFiles.toDouble() / snap.totalFiles.toDouble()).coerceIn(0.0, 1.0)
            }

            else -> {
                transferProgressBar.isIndeterminate = false
                transferProgressBar.value = if (snap.status == FileTransferStatus.COMPLETED) 1.0 else 0.0
            }
        }

        if (lastTransferLogCount != snap.logs.size || !running) {
            lastTransferLogCount = snap.logs.size
            transferLogDetails.summaryText = "Transfer Log (${snap.logs.size} line(s))"
            transferLogArea.value = snap.logs.joinToString("\n")
        }

        if (justFinished) {
            refreshLocalTree()
        } else {
            updateLocalActionStates()
            updateFtpActionStates()
        }
    }
}
