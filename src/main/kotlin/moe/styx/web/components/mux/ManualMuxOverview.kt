package moe.styx.web.components.mux

import com.github.mvysny.karibudsl.v10.*
import com.github.mvysny.kaributools.Badge
import com.github.mvysny.kaributools.BadgeVariant
import com.vaadin.flow.component.AttachEvent
import com.vaadin.flow.component.DetachEvent
import com.vaadin.flow.component.UI
import com.vaadin.flow.component.button.Button
import com.vaadin.flow.component.button.ButtonVariant
import com.vaadin.flow.component.checkbox.Checkbox
import com.vaadin.flow.component.details.Details
import com.vaadin.flow.component.dialog.Dialog
import com.vaadin.flow.component.grid.Grid
import com.vaadin.flow.component.grid.GridVariant
import com.vaadin.flow.component.html.H3
import com.vaadin.flow.component.html.Span
import com.vaadin.flow.component.orderedlayout.FlexComponent
import com.vaadin.flow.component.orderedlayout.HorizontalLayout
import com.vaadin.flow.component.orderedlayout.VerticalLayout
import com.vaadin.flow.component.progressbar.ProgressBar
import com.vaadin.flow.component.radiobutton.RadioButtonGroup
import com.vaadin.flow.component.textfield.IntegerField
import com.vaadin.flow.component.textfield.TextArea
import com.vaadin.flow.component.textfield.TextField
import com.vaadin.flow.data.value.ValueChangeMode
import com.vaadin.flow.router.QueryParameters
import com.vaadin.flow.theme.lumo.LumoUtility
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.styx.common.data.Media
import moe.styx.common.data.ProcessingOptions
import moe.styx.downloader.muxing.EpisodeSyncOverride
import moe.styx.downloader.muxing.ManualMuxDryRunResult
import moe.styx.downloader.muxing.ManualMuxMode
import moe.styx.downloader.muxing.ManualMuxRequest
import moe.styx.downloader.muxing.MuxPlanDto
import moe.styx.downloader.muxing.dryRunManualMux
import moe.styx.downloader.utils.inspectMedia
import moe.styx.web.components.media.ImportDialog
import moe.styx.web.components.media.MediaChooseDialog
import moe.styx.web.topNotification
import moe.styx.web.vaadin
import org.vaadin.lineawesome.LineAwesomeIcon
import java.io.File

class ManualMuxOverview(
    initialMedia: Media? = null,
    private val initialShowDir: File? = null,
) : KComposite() {
    private var associatedMedia: Media? = initialMedia
    private var mode: ManualMuxMode = ManualMuxMode.BATCH
    private val episodeSyncOverrides = linkedMapOf<String, EpisodeSyncOverride>()
    private var lastDryRunResult: ManualMuxDryRunResult? = null
    private var previewFresh: Boolean = false
    private var lastSuggestedOutDir: String? = null
    private var lastRenderedJobId: String? = null
    private var lastRenderedStatus: MuxJobStatus? = null
    private var lastRenderedEpisodes: List<EpisodeRunState>? = null
    private var lastRenderedLogCount: Int = -1
    private var lastJobOutputs: List<String> = emptyList()

    private var viewScope: CoroutineScope? = null
    private var activeDryRunJob: Job? = null

    private lateinit var mediaBanner: HorizontalLayout
    private lateinit var modeSelector: RadioButtonGroup<ManualMuxMode>
    private lateinit var targetField: TextField
    private lateinit var donorField: TextField
    private lateinit var inspectTargetButton: Button
    private lateinit var inspectDonorButton: Button
    private lateinit var inPlaceCheckbox: Checkbox
    private lateinit var outDirField: TextField
    private lateinit var outDirBrowseButton: Button
    private lateinit var outNameField: TextField
    private lateinit var mkvTitleField: TextField
    private lateinit var showNameField: TextField
    private lateinit var episodePaddingField: IntegerField
    private lateinit var overwriteCheckbox: Checkbox
    private lateinit var singleOptionsRow: HorizontalLayout
    private lateinit var episodeField: TextField
    private lateinit var explicitOutputField: TextField
    private lateinit var batchOptionsRow: HorizontalLayout
    private lateinit var targetSeasonField: IntegerField
    private lateinit var donorSeasonField: IntegerField
    private lateinit var ignoreSeasonCheckbox: Checkbox
    private lateinit var episodeOffsetField: IntegerField
    private lateinit var skipUnmatchedCheckbox: Checkbox

    private lateinit var optionsForm: MuxOptionsForm
    private lateinit var previewButton: Button
    private lateinit var startMuxButton: Button
    private lateinit var cancelButton: Button
    private lateinit var previewStatusBadge: Span
    private lateinit var previewDetails: Details
    private lateinit var previewPanel: MuxPreviewPanel

    private lateinit var executionSection: VerticalLayout
    private lateinit var jobStatusBadge: Badge
    private lateinit var importOutputsButton: Button
    private lateinit var openFilesAfterMuxButton: Button
    private lateinit var jobProgressLabel: Span
    private lateinit var jobProgressBar: ProgressBar
    private lateinit var episodeProgressGrid: Grid<EpisodeRunState>
    private lateinit var jobMetaLabel: Span
    private lateinit var jobLogArea: TextArea

    val root = ui {
        verticalLayout {
            setWidthFull()
            maxWidth = "1400px"
            addClassNames(LumoUtility.Gap.MEDIUM)

            horizontalLayout(false) {
                setWidthFull()
                defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                style.set("flex-wrap", "wrap")
                h2("Manual Muxing (muxtools-styx)") { addClassNames(LumoUtility.Margin.NONE) }
                button("File Manager", LineAwesomeIcon.FOLDER_OPEN_SOLID.create()) {
                    addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY)
                    setTooltipText("Open server file manager to clean up or organize folders")
                    onClick { openFileManager() }
                }
            }
            span(
                "Select two folders, two files, or a single folder/file to preview and run muxtools-styx operations directly on server files without modifying the Styx database."
            ) {
                addClassNames(LumoUtility.TextColor.SECONDARY, LumoUtility.FontSize.SMALL)
            }

            mediaBanner = horizontalLayout(false) {
                setWidthFull()
                isVisible = associatedMedia != null
                defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                style.set("flex-wrap", "wrap")
                addClassNames(LumoUtility.Padding.SMALL, LumoUtility.Border.ALL, LumoUtility.BorderColor.PRIMARY_50, LumoUtility.BorderRadius.MEDIUM)
                associatedMedia?.let { media ->
                    span("Show: ${media.name}") { addClassNames(LumoUtility.FontWeight.SEMIBOLD) }
                    initialShowDir?.takeIf { it.isDirectory }?.let { showDir ->
                        button("Use Show Folder as Donor") {
                            addThemeVariants(ButtonVariant.LUMO_SMALL)
                            onClick {
                                modeSelector.value = ManualMuxMode.BATCH
                                donorField.value = showDir.absolutePath
                            }
                        }
                        button("Use Show Folder as Output") {
                            addThemeVariants(ButtonVariant.LUMO_SMALL)
                            onClick {
                                lastSuggestedOutDir = null
                                inPlaceCheckbox.value = false
                                outDirField.value = showDir.absolutePath
                            }
                        }
                    }
                    button("Unlink") {
                        addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY)
                        onClick {
                            associatedMedia = null
                            mediaBanner.isVisible = false
                        }
                    }
                }
            }

            verticalLayout(false) {
                setWidthFull()
                addClassNames(
                    LumoUtility.Padding.MEDIUM,
                    LumoUtility.Border.ALL,
                    LumoUtility.BorderColor.CONTRAST_20,
                    LumoUtility.BorderRadius.MEDIUM,
                    LumoUtility.Gap.SMALL
                )

                horizontalLayout(false) {
                    setWidthFull()
                    defaultVerticalComponentAlignment = FlexComponent.Alignment.END
                    style.set("flex-wrap", "wrap")
                    modeSelector = radioButtonGroup<ManualMuxMode>("Mode") {
                        setItems(ManualMuxMode.BATCH, ManualMuxMode.SINGLE)
                        setItemLabelGenerator {
                            when (it) {
                                ManualMuxMode.BATCH -> "Batch (Folders)"
                                ManualMuxMode.SINGLE -> "Single (Files)"
                            }
                        }
                        value = ManualMuxMode.BATCH
                        addValueChangeListener {
                            mode = it.value ?: ManualMuxMode.BATCH
                            episodeSyncOverrides.clear()
                            updateModeControls()
                            markPreviewStale()
                        }
                    }
                    button("Swap Target / Donor", LineAwesomeIcon.EXCHANGE_ALT_SOLID.create()) {
                        addThemeVariants(ButtonVariant.LUMO_SMALL)
                        setTooltipText("Swap target and donor paths")
                        onClick { swapTargetAndDonor() }
                    }
                }

                horizontalLayout(false) {
                    setWidthFull()
                    defaultVerticalComponentAlignment = FlexComponent.Alignment.END
                    targetField = textField("Target Folder") {
                        setWidthFull()
                        placeholder = "/var/Anime/Show"
                        valueChangeMode = ValueChangeMode.LAZY
                        addValueChangeListener {
                            episodeSyncOverrides.clear()
                            suggestDefaultOutDir(it.value)
                            markPreviewStale()
                        }
                    }
                    iconButton(LineAwesomeIcon.FOLDER_OPEN_SOLID.create()) {
                        setTooltipText("Browse server files/folders")
                        onClick {
                            val pickMode = if (mode == ManualMuxMode.BATCH) PathPickMode.DIRECTORIES_ONLY else PathPickMode.FILES_ONLY
                            ServerPathBrowserDialog(pickMode, targetField.value) { file ->
                                targetField.value = file.absolutePath
                            }.open()
                        }
                    }
                    inspectTargetButton = iconButton(LineAwesomeIcon.INFO_CIRCLE_SOLID.create()) {
                        setTooltipText("Inspect target file tracks")
                        isVisible = false
                        onClick { openInspectDialog(targetField.value) }
                    }
                }

                horizontalLayout(false) {
                    setWidthFull()
                    defaultVerticalComponentAlignment = FlexComponent.Alignment.END
                    donorField = textField("Donor Folder (Optional)") {
                        setWidthFull()
                        placeholder = "Leave empty for single-source cleanup / restyle / tagging"
                        valueChangeMode = ValueChangeMode.LAZY
                        addValueChangeListener {
                            episodeSyncOverrides.clear()
                            syncDonorAvailability()
                            markPreviewStale()
                        }
                    }
                    iconButton(LineAwesomeIcon.FOLDER_OPEN_SOLID.create()) {
                        setTooltipText("Browse donor files/folders")
                        onClick {
                            val pickMode = if (mode == ManualMuxMode.BATCH) PathPickMode.DIRECTORIES_ONLY else PathPickMode.FILES_ONLY
                            ServerPathBrowserDialog(pickMode, donorField.value.ifBlank { targetField.value }) { file ->
                                donorField.value = file.absolutePath
                            }.open()
                        }
                    }
                    iconButton(LineAwesomeIcon.TIMES_SOLID.create()) {
                        setTooltipText("Clear donor")
                        onClick { donorField.clear() }
                    }
                    inspectDonorButton = iconButton(LineAwesomeIcon.INFO_CIRCLE_SOLID.create()) {
                        setTooltipText("Inspect donor file tracks")
                        isVisible = false
                        onClick { openInspectDialog(donorField.value) }
                    }
                }
            }

            verticalLayout(false) {
                setWidthFull()
                addClassNames(
                    LumoUtility.Padding.MEDIUM,
                    LumoUtility.Border.ALL,
                    LumoUtility.BorderColor.CONTRAST_20,
                    LumoUtility.BorderRadius.MEDIUM,
                    LumoUtility.Gap.SMALL
                )

                h4("Output & Matching")
                horizontalLayout(false) {
                    defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                    style.set("flex-wrap", "wrap")
                    inPlaceCheckbox = checkBox("In-place metadata edit") {
                        setTooltipText(
                            "Edit MKV tags/track names in place via mkvpropedit (requires no donor and only Fix tagging / Normalize track names)"
                        )
                        addValueChangeListener {
                            updateOutputControls()
                            markPreviewStale()
                        }
                    }
                    overwriteCheckbox = checkBox("Overwrite existing outputs") {
                        addValueChangeListener { markPreviewStale() }
                    }
                }

                horizontalLayout(false) {
                    setWidthFull()
                    defaultVerticalComponentAlignment = FlexComponent.Alignment.END
                    outDirField = textField("Output Directory") {
                        setWidthFull()
                        placeholder = "/var/Anime/Show/premux"
                        valueChangeMode = ValueChangeMode.LAZY
                        addValueChangeListener { event ->
                            if (event.isFromClient) lastSuggestedOutDir = null
                            markPreviewStale()
                        }
                    }
                    outDirBrowseButton = iconButton(LineAwesomeIcon.FOLDER_OPEN_SOLID.create()) {
                        setTooltipText("Browse output directory")
                        onClick {
                            ServerPathBrowserDialog(PathPickMode.DIRECTORIES_ONLY, outDirField.value.ifBlank { targetField.value }) { file ->
                                lastSuggestedOutDir = null
                                outDirField.value = file.absolutePath
                            }.open()
                        }
                    }
                }

                horizontalLayout(false) {
                    setWidthFull()
                    style.set("flex-wrap", "wrap")
                    outNameField = textField("Output Name Template") {
                        width = "420px"
                        value = $$"$show$ - S01E$ep$ (CR WEB-DL $res$ $aformat_ja$) [Styx]"
                        valueChangeMode = ValueChangeMode.LAZY
                        setTooltipText(
                            $$"Supports muxtools tokens such as $show$, $ep$, $res$, $aformat_ja$, $aformat$, $vcodec$, $depth$. $crc32$ is unsupported."
                        )
                        addValueChangeListener { markPreviewStale() }
                    }
                    mkvTitleField = textField("MKV Title Template") {
                        width = "260px"
                        value = $$"$show$ - S01E$ep$"
                        valueChangeMode = ValueChangeMode.LAZY
                        addValueChangeListener { markPreviewStale() }
                    }
                    showNameField = textField("Show Name Override") {
                        width = "240px"
                        value = associatedMedia?.let { it.nameEN?.takeIf { en -> en.isNotBlank() } ?: it.name } ?: ""
                        placeholder = "Auto-parsed from filename"
                        valueChangeMode = ValueChangeMode.LAZY
                        addValueChangeListener { markPreviewStale() }
                    }
                    episodePaddingField = integerField("Episode Padding") {
                        width = "160px"
                        min = 2
                        value = 2
                        isStepButtonsVisible = true
                        addValueChangeListener { markPreviewStale() }
                    }
                }

                singleOptionsRow = horizontalLayout(false) {
                    setWidthFull()
                    isVisible = false
                    style.set("flex-wrap", "wrap")
                    episodeField = textField("Episode Override") {
                        width = "180px"
                        placeholder = "Auto-parsed"
                        valueChangeMode = ValueChangeMode.LAZY
                        addValueChangeListener { markPreviewStale() }
                    }
                    explicitOutputField = textField("Explicit Output File (-o, Optional)") {
                        setWidthFull()
                        placeholder = "Overrides Output Dir & Output Name Template when set"
                        valueChangeMode = ValueChangeMode.LAZY
                        addValueChangeListener { markPreviewStale() }
                    }
                }

                batchOptionsRow = horizontalLayout(false) {
                    setWidthFull()
                    defaultVerticalComponentAlignment = FlexComponent.Alignment.END
                    style.set("flex-wrap", "wrap")
                    targetSeasonField = integerField("Target Season Override") {
                        width = "200px"
                        min = 0
                        placeholder = "Auto"
                        setTooltipText("Override season for all target files when matching (0 allows specials)")
                        valueChangeMode = ValueChangeMode.LAZY
                        addValueChangeListener { markPreviewStale() }
                    }
                    donorSeasonField = integerField("Donor Season Override") {
                        width = "200px"
                        min = 0
                        placeholder = "Auto"
                        setTooltipText("Override season for all donor files when matching (0 allows specials)")
                        valueChangeMode = ValueChangeMode.LAZY
                        addValueChangeListener { markPreviewStale() }
                    }
                    episodeOffsetField = integerField("Episode Offset") {
                        width = "180px"
                        value = 0
                        isStepButtonsVisible = true
                        setTooltipText("Offset applied to donor episode numbers when matching")
                        valueChangeMode = ValueChangeMode.LAZY
                        addValueChangeListener { markPreviewStale() }
                    }
                    ignoreSeasonCheckbox = checkBox("Ignore season") {
                        setTooltipText(
                            "Match target and donor by episode number only, ignoring season tags (multi-season duplicates still fail safely)"
                        )
                        addValueChangeListener {
                            syncSeasonControls()
                            markPreviewStale()
                        }
                    }
                    skipUnmatchedCheckbox = checkBox("Skip unmatched targets") {
                        setTooltipText("Skip unmatched or unparseable files in target folder instead of failing preflight")
                        addValueChangeListener { markPreviewStale() }
                    }
                }
            }

            horizontalLayout(false) {
                setWidthFull()
                defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                style.set("flex-wrap", "wrap")
                span("Presets:") { addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY) }
                button("Standard Merge") {
                    addThemeVariants(ButtonVariant.LUMO_SMALL)
                    setTooltipText("Fill missing donor audio/subs, remove unnecessary tracks, restyle ASS, fix tags, and normalize track names")
                    onClick { applyStandardMergePreset() }
                }
                button("Single-Source Cleanup") {
                    addThemeVariants(ButtonVariant.LUMO_SMALL)
                    setTooltipText("Remove unnecessary tracks, restyle ASS, fix tags, and normalize track names")
                    onClick { applySingleCleanupPreset() }
                }
                button("In-Place Metadata Fix") {
                    addThemeVariants(ButtonVariant.LUMO_SMALL)
                    setTooltipText("Edit tags and track names in place without remuxing (requires no donor)")
                    onClick { applyInPlaceMetadataPreset() }
                }
                button("Reset Options") {
                    addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY)
                    onClick { resetOptionsPreset() }
                }
            }

            optionsForm = MuxOptionsForm {
                markPreviewStale()
            }
            add(optionsForm)

            horizontalLayout(false) {
                setWidthFull()
                defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                style.set("flex-wrap", "wrap")

                previewButton = button("Preview (Dry Run)") {
                    addThemeVariants(ButtonVariant.LUMO_PRIMARY)
                    onClick { runDryRun() }
                }
                startMuxButton = button("Start Mux") {
                    addThemeVariants(ButtonVariant.LUMO_SUCCESS, ButtonVariant.LUMO_CONTRAST)
                    onClick { startMuxExecution() }
                }
                cancelButton = button("Cancel") {
                    addThemeVariants(ButtonVariant.LUMO_ERROR)
                    isVisible = false
                    onClick { cancelRunningOperation() }
                }
                previewStatusBadge = span("Preview not yet run") {
                    addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
                }
            }

            verticalLayout(false) {
                setWidthFull()
                addClassNames(
                    LumoUtility.Padding.MEDIUM,
                    LumoUtility.Border.ALL,
                    LumoUtility.BorderColor.CONTRAST_20,
                    LumoUtility.BorderRadius.MEDIUM,
                    LumoUtility.Gap.SMALL
                )
                previewDetails = details {
                    setWidthFull()
                    summary = H3("Dry-Run Preview").apply {
                        addClassNames(LumoUtility.Margin.NONE)
                    }
                    isOpened = true
                    previewPanel = MuxPreviewPanel(
                        onInspectFile = ::openInspectDialog,
                        onPreviewPlan = ::openMuxPreviewDialog,
                        onRemoveOverride = ::removeEpisodeSyncOverride,
                        onClearOverrides = ::clearEpisodeSyncOverrides,
                    )
                    add(previewPanel)
                }
            }

            executionSection = verticalLayout(false) {
                setWidthFull()
                isVisible = false
                addClassNames(
                    LumoUtility.Padding.MEDIUM,
                    LumoUtility.Border.ALL,
                    LumoUtility.BorderColor.CONTRAST_20,
                    LumoUtility.BorderRadius.MEDIUM,
                    LumoUtility.Gap.SMALL
                )

                horizontalLayout(false) {
                    defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                    style.set("flex-wrap", "wrap")
                    h3("Execution Progress")
                    jobStatusBadge = Badge("Idle").apply { addThemeVariants(BadgeVariant.CONTRAST) }
                    add(jobStatusBadge)
                    importOutputsButton = button("Import Outputs...") {
                        addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL)
                        isVisible = false
                        onClick { openImportOutputs() }
                    }
                    openFilesAfterMuxButton = button("Clean Up in File Manager", LineAwesomeIcon.FOLDER_OPEN_SOLID.create()) {
                        addThemeVariants(ButtonVariant.LUMO_SMALL)
                        isVisible = false
                        onClick { openFileManager() }
                    }
                }
                jobProgressLabel = span("") { addClassNames(LumoUtility.FontSize.SMALL) }
                jobProgressBar = progressBar {
                    setWidthFull()
                    min = 0.0
                    max = 1.0
                    value = 0.0
                }
                episodeProgressGrid = grid<EpisodeRunState> {
                    setWidthFull()
                    isAllRowsVisible = true
                    addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES)
                    selectionMode = Grid.SelectionMode.NONE
                    addColumn { it.episode }.setHeader("Episode").setAutoWidth(true).setFlexGrow(0)
                    addColumn { it.status.name }.setHeader("Status").setAutoWidth(true).setFlexGrow(0)
                    addColumn { it.output?.let { p -> File(p).name } ?: File(it.target).name }.setHeader("File").setFlexGrow(2)
                    addColumn { it.error ?: "" }.setHeader("Note").setFlexGrow(1)
                }
                jobMetaLabel = span("") { addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY) }
                jobLogArea = textArea("Live Logs") {
                    setWidthFull()
                    height = "260px"
                    isReadOnly = true
                    style.set("font-family", "monospace")
                }
            }
        }
    }

    init {
        updateModeControls()
        syncDonorAvailability()
        updateOutputControls()
    }

    override fun onAttach(attachEvent: AttachEvent) {
        super.onAttach(attachEvent)
        val scope = CoroutineScope(SupervisorJob() + vaadin(attachEvent.ui))
        viewScope = scope
        scope.launch {
            MuxJobManager.state.filterNotNull().collect { renderJobSnapshot(it) }
        }
    }

    override fun onDetach(detachEvent: DetachEvent) {
        super.onDetach(detachEvent)
        activeDryRunJob = null
        viewScope?.cancel()
        viewScope = null
    }

    fun buildRequest(): Result<ManualMuxRequest> {
        val targetText = targetField.value?.trim().orEmpty()
        if (targetText.isBlank()) {
            return Result.failure(IllegalArgumentException("Please select a target ${if (mode == ManualMuxMode.BATCH) "folder" else "file"}."))
        }
        val targetFile = File(targetText)
        val donorText = donorField.value?.trim().orEmpty()
        val donorFile = donorText.takeIf { it.isNotBlank() }?.let { File(it) }
        val inPlace = inPlaceCheckbox.value == true
        val padding = episodePaddingField.value ?: 2
        if (padding < 2) {
            return Result.failure(IllegalArgumentException("Episode padding must be at least 2."))
        }
        val ignoreSeason = mode == ManualMuxMode.BATCH && ignoreSeasonCheckbox.value == true
        val targetSeason = if (mode == ManualMuxMode.BATCH && !ignoreSeason) targetSeasonField.value else null
        if (targetSeason != null && targetSeason < 0) {
            return Result.failure(IllegalArgumentException("Target season override must be 0 or greater."))
        }
        val donorSeason = if (mode == ManualMuxMode.BATCH && donorFile != null && !ignoreSeason) donorSeasonField.value else null
        if (donorSeason != null && donorSeason < 0) {
            return Result.failure(IllegalArgumentException("Donor season override must be 0 or greater."))
        }

        val optionsState = optionsForm.current()
        val outDir = if (inPlace) null else outDirField.value?.trim()?.takeIf { it.isNotBlank() }?.let { File(it) }
        val outName = if (inPlace) null else outNameField.value?.trim()?.takeIf { it.isNotBlank() }
        val explicitOut = if (mode == ManualMuxMode.SINGLE && !inPlace) {
            explicitOutputField.value?.trim()?.takeIf { it.isNotBlank() }?.let { File(it) }
        } else {
            null
        }
        if (!inPlace && outDir == null && explicitOut == null) {
            return Result.failure(IllegalArgumentException("Please select an output directory (or enable In-place metadata edit)."))
        }

        return Result.success(
            ManualMuxRequest(
                mode = mode,
                targetPath = targetFile,
                donorPath = donorFile,
                outDir = outDir,
                outName = outName,
                outputFile = explicitOut,
                mkvTitle = mkvTitleField.value?.trim()?.takeIf { it.isNotBlank() },
                showName = showNameField.value?.trim()?.takeIf { it.isNotBlank() },
                episode = if (mode == ManualMuxMode.SINGLE) episodeField.value?.trim()?.takeIf { it.isNotBlank() } else null,
                episodePadding = padding,
                inPlace = inPlace,
                overwrite = overwriteCheckbox.value == true && !inPlace,
                donorSeason = donorSeason,
                targetSeason = targetSeason,
                ignoreSeason = ignoreSeason,
                episodeOffset = if (mode == ManualMuxMode.BATCH && donorFile != null) (episodeOffsetField.value ?: 0) else 0,
                skipUnmatched = mode == ManualMuxMode.BATCH && skipUnmatchedCheckbox.value == true,
                supplementalInfo = optionsState.supplementalInfo.trim().takeIf { it.isNotBlank() },
                donorSupplementalInfo = if (donorFile != null) optionsState.donorSupplementalInfo.trim().takeIf { it.isNotBlank() } else null,
                treatEnmAsEnglish = optionsState.treatEnmAsEnglish,
                processing = optionsForm.effectiveProcessing(),
                episodeSyncOverrides = if (mode == ManualMuxMode.BATCH && donorFile != null) episodeSyncOverrides.toMap() else emptyMap(),
            )
        )
    }

    private fun swapTargetAndDonor() {
        val currentTarget = targetField.value.orEmpty()
        val currentDonor = donorField.value.orEmpty()
        targetField.value = currentDonor
        donorField.value = currentTarget
    }

    private fun applyStandardMergePreset() {
        inPlaceCheckbox.value = false
        val current = optionsForm.current().processing
        optionsForm.applyProcessingPreset(
            current.copy(
                keepVideoOfPrevious = false,
                keepAudioOfPrevious = false,
                fillAudioOfPrevious = true,
                keepBetterAudio = false,
                removeNewSubs = false,
                keepSubsOfPrevious = false,
                keepSubsMissingLanguages = true,
                keepNonEnglish = false,
                preferPreviousSubLanguages = "",
                removeUnnecessary = true,
                restyleSubs = true,
                fixTagging = true,
                normalizeTrackNames = true,
            )
        )
    }

    private fun applySingleCleanupPreset() {
        inPlaceCheckbox.value = false
        val current = optionsForm.current().processing
        optionsForm.applyProcessingPreset(
            current.copy(
                keepVideoOfPrevious = false,
                keepAudioOfPrevious = false,
                fillAudioOfPrevious = false,
                keepBetterAudio = false,
                removeNewSubs = false,
                keepSubsOfPrevious = false,
                keepSubsMissingLanguages = false,
                keepNonEnglish = false,
                preferPreviousSubLanguages = "",
                manualAudioSync = 0,
                manualSubSync = 0,
                autoSync = false,
                removeUnnecessary = true,
                restyleSubs = true,
                fixTagging = true,
                normalizeTrackNames = true,
            )
        )
    }

    private fun applyInPlaceMetadataPreset() {
        if (!donorField.value.isNullOrBlank()) {
            topNotification("Clear the donor field first to use In-Place Metadata Fix.")
            return
        }
        inPlaceCheckbox.value = true
        val current = optionsForm.current().processing
        optionsForm.applyProcessingPreset(
            current.copy(
                keepVideoOfPrevious = false,
                keepAudioOfPrevious = false,
                fillAudioOfPrevious = false,
                keepBetterAudio = false,
                removeNewSubs = false,
                keepSubsOfPrevious = false,
                keepSubsMissingLanguages = false,
                keepNonEnglish = false,
                preferPreviousSubLanguages = "",
                manualAudioSync = 0,
                manualSubSync = 0,
                autoSync = false,
                removeUnnecessary = false,
                restyleSubs = false,
                fixTagging = true,
                normalizeTrackNames = true,
            )
        )
    }

    private fun resetOptionsPreset() {
        inPlaceCheckbox.value = false
        val current = optionsForm.current().processing
        optionsForm.applyProcessingPreset(
            ProcessingOptions(
                removeUnnecessary = false,
                fixTagging = false,
                audioLanguages = current.audioLanguages,
                subLanguages = current.subLanguages,
                restyleLanguages = current.restyleLanguages,
            ),
            treatEnmAsEnglish = true,
        )
    }

    private fun updateModeControls() {
        val isBatch = mode == ManualMuxMode.BATCH
        targetField.label = if (isBatch) "Target Folder" else "Target File"
        targetField.placeholder = if (isBatch) "/var/Anime/Show" else "/var/Anime/Show/Episode 01.mkv"
        donorField.label = if (isBatch) "Donor Folder (Optional)" else "Donor File (Optional)"
        inspectTargetButton.isVisible = !isBatch
        inspectDonorButton.isVisible = !isBatch
        batchOptionsRow.isVisible = isBatch
        singleOptionsRow.isVisible = !isBatch
    }

    private fun syncDonorAvailability() {
        val hasDonor = !donorField.value.isNullOrBlank()
        optionsForm.setHasDonor(hasDonor)
        syncSeasonControls()
        episodeOffsetField.isEnabled = hasDonor
        if (hasDonor && inPlaceCheckbox.value) {
            inPlaceCheckbox.value = false
        }
        inPlaceCheckbox.isEnabled = !hasDonor
        updateOutputControls()
    }

    private fun syncSeasonControls() {
        val hasDonor = !donorField.value.isNullOrBlank()
        val ignoreSeason = ignoreSeasonCheckbox.value == true
        targetSeasonField.isEnabled = !ignoreSeason
        donorSeasonField.isEnabled = hasDonor && !ignoreSeason
    }

    private fun updateOutputControls() {
        val inPlace = inPlaceCheckbox.value == true
        outDirField.isEnabled = !inPlace
        outDirBrowseButton.isEnabled = !inPlace
        outNameField.isEnabled = !inPlace
        explicitOutputField.isEnabled = !inPlace
        overwriteCheckbox.isEnabled = !inPlace
    }

    private fun suggestDefaultOutDir(targetPath: String?) {
        if (inPlaceCheckbox.value || targetPath.isNullOrBlank()) return
        val currentOut = outDirField.value?.trim().orEmpty()
        if (currentOut.isNotBlank() && currentOut != lastSuggestedOutDir) return
        val file = File(targetPath.trim())
        val baseDir = if (mode == ManualMuxMode.BATCH) file else file.parentFile
        if (baseDir != null) {
            val suggested = File(baseDir, "premux").absolutePath
            lastSuggestedOutDir = suggested
            outDirField.value = suggested
        }
    }

    private fun markPreviewStale() {
        if (lastDryRunResult != null) {
            previewFresh = false
            previewStatusBadge.text = "Inputs changed — re-run Preview to refresh"
        }
    }

    private fun refreshActionButtons() {
        val busy = (activeDryRunJob?.isActive == true) || MuxJobManager.isRunning()
        previewButton.isEnabled = !busy
        startMuxButton.isEnabled = !busy
        cancelButton.isVisible = busy
    }

    private fun runDryRun() {
        val request = buildRequest().getOrElse {
            topNotification(it.message ?: "Invalid inputs")
            return
        }
        val scope = viewScope ?: return
        previewFresh = false
        previewDetails.isOpened = true
        previewStatusBadge.text = "Running dry-run preview..."
        previewPanel.showLoading()

        activeDryRunJob = scope.launch {
            try {
                val result = dryRunManualMux(request) { event ->
                    ui.ifPresent { activeUi ->
                        activeUi.access {
                            if (activeDryRunJob?.isActive != true) return@access
                            previewPanel.updateLoadingProgress(event)
                            val total = event.total ?: 0
                            val index = event.index ?: 0
                            when (event.event) {
                                "preflight_start" -> if (total > 1) {
                                    previewStatusBadge.text = "Dry-run: 0 / $total"
                                }

                                "preflight_episode_start" -> if (total > 1 && index > 0) {
                                    val ep = event.episode?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                                    previewStatusBadge.text = "Dry-run: analyzing $index / $total$ep..."
                                }

                                "preflight_episode_done" -> if (total > 1 && index > 0) {
                                    val ep = event.episode?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                                    previewStatusBadge.text = "Dry-run: $index / $total$ep"
                                }
                            }
                        }
                    }
                }
                lastDryRunResult = result
                val singleSyncRejected = result is ManualMuxDryRunResult.SingleSuccess && result.plan.sync?.status == "rejected"
                previewFresh = (result is ManualMuxDryRunResult.SingleSuccess && !singleSyncRejected) ||
                    result is ManualMuxDryRunResult.BatchSuccess
                previewStatusBadge.text = when {
                    singleSyncRejected -> "Auto-sync rejected — review or switch to manual sync"
                    result is ManualMuxDryRunResult.SingleSuccess -> "Preview up to date (1 file)"
                    result is ManualMuxDryRunResult.BatchSuccess -> "Preview up to date (${result.preflight.matches.size} match(es))"
                    result is ManualMuxDryRunResult.ValidationFailure -> "Preview found issues (${result.code})"
                    else -> "Preview failed"
                }
                previewPanel.showResult(result, episodeSyncOverrides.toMap())
            } catch (_: CancellationException) {
                previewStatusBadge.text = "Preview cancelled"
                previewPanel.showIdle()
            } finally {
                activeDryRunJob = null
                refreshActionButtons()
            }
        }
        refreshActionButtons()
    }

    private fun startMuxExecution() {
        val request = buildRequest().getOrElse {
            topNotification(it.message ?: "Invalid inputs")
            return
        }
        val plannedEpisodes = when (val preview = lastDryRunResult.takeIf { previewFresh }) {
            is ManualMuxDryRunResult.BatchSuccess -> preview.preflight.plans.map { plan ->
                EpisodeRunState(
                    episode = plan.episode ?: File(plan.target).name,
                    target = plan.target,
                    output = plan.output,
                    status = EpisodeRunStatus.PENDING,
                )
            }

            is ManualMuxDryRunResult.SingleSuccess -> listOf(
                EpisodeRunState(
                    episode = preview.plan.episode ?: File(preview.plan.target).name,
                    target = preview.plan.target,
                    output = preview.plan.output,
                    status = EpisodeRunStatus.PENDING,
                )
            )

            else -> emptyList()
        }

        MuxJobManager.startJob(request, plannedEpisodes)
            .onSuccess {
                previewDetails.isOpened = false
            }
            .onFailure {
                topNotification(it.message ?: "Could not start mux job.")
            }
    }

    private fun cancelRunningOperation() {
        val dryRun = activeDryRunJob
        if (dryRun != null && dryRun.isActive) {
            dryRun.cancel()
            topNotification("Cancelling dry run...")
            return
        }
        if (MuxJobManager.cancelCurrentJob()) {
            topNotification("Cancelling mux job...")
        }
    }

    private fun openImportOutputs() {
        val files = lastJobOutputs.map(::File).filter(File::isFile).toSet()
        if (files.isEmpty()) {
            topNotification("No output files found on disk to import.")
            return
        }
        val linkedMedia = associatedMedia
        if (linkedMedia != null) {
            ImportDialog(linkedMedia, files).open()
        } else {
            MediaChooseDialog("") { chosen ->
                if (chosen != null) {
                    ImportDialog(chosen, files).open()
                }
            }.open()
        }
    }

    private fun openFileManager() {
        val candidatePath = targetField.value?.trim()?.takeIf { it.isNotBlank() }?.let { File(it).parentFile?.absolutePath ?: it }
            ?: outDirField.value?.trim()?.takeIf { it.isNotBlank() }?.let { File(it).parentFile?.absolutePath ?: it }
            ?: lastJobOutputs.firstOrNull()?.let { File(it).parentFile?.absolutePath }
        if (candidatePath != null) {
            UI.getCurrent().navigate("files", QueryParameters.of("path", candidatePath))
        } else {
            UI.getCurrent().navigate("files")
        }
    }

    internal fun renderJobSnapshot(snap: MuxJobSnapshot) {
        executionSection.isVisible = true
        lastJobOutputs = snap.outputs
        importOutputsButton.isVisible = snap.status == MuxJobStatus.COMPLETED && snap.outputs.isNotEmpty()
        importOutputsButton.text = associatedMedia?.let { "Import Outputs to ${it.name}" } ?: "Import Outputs..."
        openFilesAfterMuxButton.isVisible = snap.status == MuxJobStatus.COMPLETED

        val jobOrStatusChanged = lastRenderedJobId != snap.id || lastRenderedStatus != snap.status
        if (jobOrStatusChanged && snap.status == MuxJobStatus.RUNNING) {
            previewDetails.isOpened = false
        }
        lastRenderedJobId = snap.id

        if (lastRenderedStatus != snap.status) {
            lastRenderedStatus = snap.status
            jobStatusBadge.text = snap.status.name
            jobStatusBadge.removeThemeVariants(
                BadgeVariant.PRIMARY,
                BadgeVariant.SUCCESS,
                BadgeVariant.ERROR,
                BadgeVariant.CONTRAST,
            )
            jobStatusBadge.addThemeVariants(
                when (snap.status) {
                    MuxJobStatus.RUNNING -> BadgeVariant.PRIMARY
                    MuxJobStatus.COMPLETED -> BadgeVariant.SUCCESS
                    MuxJobStatus.FAILED, MuxJobStatus.CANCELLED -> BadgeVariant.ERROR
                }
            )
        }

        val progressText = buildString {
            append("${snap.targetLabel} — ${snap.completed}/${snap.total}")
            if (!snap.currentEpisode.isNullOrBlank()) append(" (running ${snap.currentEpisode})")
            if (!snap.errorMessage.isNullOrBlank()) append(" — ${snap.errorMessage}")
        }
        jobProgressLabel.text = progressText

        if (snap.status == MuxJobStatus.RUNNING && snap.total <= 0) {
            jobProgressBar.isIndeterminate = true
        } else {
            jobProgressBar.isIndeterminate = false
            jobProgressBar.value = if (snap.total > 0) (snap.completed.toDouble() / snap.total).coerceIn(0.0, 1.0) else 0.0
        }

        if (lastRenderedEpisodes != snap.episodes) {
            lastRenderedEpisodes = snap.episodes
            episodeProgressGrid.isVisible = snap.episodes.isNotEmpty()
            episodeProgressGrid.setItems(snap.episodes)
        }

        val metaParts = buildList {
            if (snap.outputs.isNotEmpty()) add("Outputs: ${snap.outputs.size}")
            if (snap.skipped.isNotEmpty()) add("Skipped: ${snap.skipped.size}")
            if (!snap.logFile.isNullOrBlank()) add("Log: ${snap.logFile}")
        }
        jobMetaLabel.text = metaParts.joinToString(" | ")

        if (lastRenderedLogCount != snap.logs.size || snap.status != MuxJobStatus.RUNNING) {
            lastRenderedLogCount = snap.logs.size
            jobLogArea.value = snap.logs.joinToString("\n")
        }
        refreshActionButtons()
    }

    private fun openInspectDialog(path: String?) {
        if (path.isNullOrBlank()) {
            topNotification("Select a file first.")
            return
        }
        val file = File(path.trim())
        if (!file.isFile) {
            topNotification("File not found: ${file.absolutePath}")
            return
        }
        val scope = viewScope ?: return
        lateinit var body: VerticalLayout
        val dialog = Dialog().apply {
            setSizeFull()
            maxWidth = "850px"
            maxHeight = "650px"
            body = verticalLayout {
                setSizeFull()
                h3("Inspect: ${file.name}")
                horizontalLayout(false) {
                    progressBar {
                        isIndeterminate = true
                        width = "180px"
                    }
                    span("Inspecting media tracks...")
                }
            }
        }
        dialog.open()
        val inspectJob = scope.launch {
            val inspection = withContext(Dispatchers.IO) { runCatching { file.inspectMedia() } }
            if (!dialog.isOpened) return@launch
            body.removeAll()
            body.h3("Inspect: ${file.name}")
            if (inspection.isFailure) {
                body.span("Could not inspect file: ${inspection.exceptionOrNull()?.message}")
            } else {
                body.textArea {
                    setSizeFull()
                    isReadOnly = true
                    style.set("font-family", "monospace")
                    value = inspection.getOrThrow()
                }
            }
        }
        dialog.addDetachListener { inspectJob.cancel() }
    }

    private fun resolveEpisodeOverrideKey(plan: MuxPlanDto): String? {
        val preflight = when (val result = lastDryRunResult) {
            is ManualMuxDryRunResult.BatchSuccess -> result.preflight
            is ManualMuxDryRunResult.ValidationFailure -> result.preflight
            else -> null
        }
        val fromMatch = preflight?.matches?.firstOrNull { it.target == plan.target }?.episode?.label
        return (fromMatch ?: plan.episode)?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun removeEpisodeSyncOverride(episodeKey: String) {
        if (episodeSyncOverrides.remove(episodeKey) != null) {
            topNotification("Removed sync override for Ep $episodeKey — refreshing preview...")
            runDryRun()
        }
    }

    private fun clearEpisodeSyncOverrides() {
        if (episodeSyncOverrides.isNotEmpty()) {
            episodeSyncOverrides.clear()
            topNotification("Cleared all per-episode sync overrides — refreshing preview...")
            runDryRun()
        }
    }

    private fun openMuxPreviewDialog(plan: MuxPlanDto) {
        val state = optionsForm.current()
        val hasDonor = !plan.donor.isNullOrBlank()
        val epKey = if (mode == ManualMuxMode.BATCH && hasDonor) resolveEpisodeOverrideKey(plan) else null
        MuxPreviewDialog(
            plan = plan,
            processing = state.processing,
            treatEnmAsEnglish = state.treatEnmAsEnglish,
            supplementalInfo = state.supplementalInfo.trim().ifBlank { null },
            donorSupplementalInfo = state.donorSupplementalInfo.trim().ifBlank { null },
            episodeLabel = epKey,
            existingOverride = epKey?.let { episodeSyncOverrides[it] },
            onApplyEpisodeSync = if (epKey != null) {
                { audioMs, subMs ->
                    episodeSyncOverrides[epKey] = EpisodeSyncOverride(audioMs, subMs)
                    topNotification(
                        "Saved sync override for Ep $epKey (audio=${"%+d".format(audioMs)}ms, sub=${"%+d".format(subMs)}ms) — refreshing preview..."
                    )
                    runDryRun()
                }
            } else {
                null
            },
            onApplyManualSync = if (hasDonor) {
                { audioMs, subMs ->
                    episodeSyncOverrides.clear()
                    optionsForm.applyManualSync(audioMs, subMs)
                    topNotification("Applied manual sync to all episodes (audio=${"%+d".format(audioMs)}ms, sub=${"%+d".format(subMs)}ms).")
                }
            } else {
                null
            },
        ).open()
    }
}
