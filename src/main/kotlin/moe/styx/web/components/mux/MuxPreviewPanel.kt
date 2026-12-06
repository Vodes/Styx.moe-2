package moe.styx.web.components.mux

import com.github.mvysny.karibudsl.v10.*
import com.github.mvysny.kaributools.Badge
import com.github.mvysny.kaributools.BadgeVariant
import com.vaadin.flow.component.button.ButtonVariant
import com.vaadin.flow.component.grid.Grid
import com.vaadin.flow.component.grid.GridVariant
import com.vaadin.flow.component.html.Span
import com.vaadin.flow.component.orderedlayout.FlexComponent
import com.vaadin.flow.component.orderedlayout.VerticalLayout
import com.vaadin.flow.component.progressbar.ProgressBar
import com.vaadin.flow.theme.lumo.LumoUtility
import moe.styx.downloader.muxing.BatchPreflightDto
import moe.styx.downloader.muxing.EpisodeSyncOverride
import moe.styx.downloader.muxing.ManualMuxDryRunResult
import moe.styx.downloader.muxing.MuxPlanDto
import moe.styx.downloader.muxing.MuxProgressEvent
import moe.styx.downloader.muxing.SyncPlanDto
import moe.styx.downloader.muxing.TrackPlanDto
import java.io.File

class MuxPreviewPanel(
    private val onInspectFile: ((String) -> Unit)? = null,
    private val onPreviewPlan: ((MuxPlanDto) -> Unit)? = null,
    private val onRemoveOverride: ((String) -> Unit)? = null,
    private val onClearOverrides: (() -> Unit)? = null,
) : KComposite() {
    private lateinit var contentLayout: VerticalLayout
    private var loadingBar: ProgressBar? = null
    private var loadingStatus: Span? = null

    val root = ui {
        verticalLayout(false) {
            setWidthFull()
            addClassNames(LumoUtility.Gap.MEDIUM)
        }.also { contentLayout = it }
    }

    private fun statusBadge(text: String, variant: BadgeVariant): Badge = Badge(text).apply {
        addThemeVariants(variant)
    }

    init {
        showIdle()
    }

    fun showIdle() {
        loadingBar = null
        loadingStatus = null
        contentLayout.removeAll()
        contentLayout.span(
            "Configure inputs and options above, then click Preview (Dry Run) to inspect matches, outputs, and exact track changes without modifying any files."
        ) {
            addClassNames(LumoUtility.TextColor.SECONDARY)
        }
    }

    fun showLoading() {
        contentLayout.removeAll()
        contentLayout.horizontalLayout(false) {
            defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
            loadingBar = progressBar {
                isIndeterminate = true
                width = "220px"
            }
            loadingStatus = span("Running dry-run preview (probing media files without writing to disk)...")
        }
    }

    fun updateLoadingProgress(event: MuxProgressEvent) {
        val bar = loadingBar ?: return
        val status = loadingStatus ?: return
        val total = event.total ?: 0
        val index = event.index ?: 0
        val epLabel = event.episode?.takeIf { it.isNotBlank() } ?: if (index > 0) "#$index" else "file"

        when (event.event) {
            "preflight_start" -> {
                if (total > 1) {
                    bar.isIndeterminate = false
                    bar.value = 0.0
                    status.text = "Planning 0 / $total episodes (probing & sync)..."
                } else {
                    bar.isIndeterminate = true
                    status.text = "Planning preview (probing & sync)..."
                }
            }

            "preflight_episode_start" -> {
                if (total > 1 && index > 0) {
                    bar.isIndeterminate = false
                    bar.value = ((index - 1).toDouble() / total).coerceIn(0.0, 1.0)
                    status.text = "Analyzing episode $index / $total ($epLabel)..."
                } else {
                    bar.isIndeterminate = true
                    status.text = "Analyzing $epLabel (probing & sync)..."
                }
            }

            "preflight_episode_done" -> {
                val syncTag = event.syncStatus?.takeIf { it.isNotBlank() }?.let { " · sync: $it" } ?: ""
                if (total > 0 && index > 0) {
                    bar.isIndeterminate = false
                    bar.value = (index.toDouble() / total).coerceIn(0.0, 1.0)
                    status.text = if (total > 1) {
                        "Planned $index / $total ($epLabel$syncTag)"
                    } else {
                        "Planned $epLabel$syncTag"
                    }
                } else {
                    status.text = "Planned $epLabel$syncTag"
                }
            }
        }
    }

    fun showResult(result: ManualMuxDryRunResult, activeOverrides: Map<String, EpisodeSyncOverride> = emptyMap()) {
        loadingBar = null
        loadingStatus = null
        contentLayout.removeAll()
        when (result) {
            is ManualMuxDryRunResult.Failure -> renderError("Dry-Run Failed", result.message, null, result.logs, activeOverrides)
            is ManualMuxDryRunResult.ValidationFailure -> renderError(result.code, result.message, result.preflight, result.logs, activeOverrides)
            is ManualMuxDryRunResult.SingleSuccess -> renderSinglePreview(result.plan, result.logs)
            is ManualMuxDryRunResult.BatchSuccess -> renderBatchPreview(result.preflight, result.logs, activeOverrides)
        }
    }

    private fun renderError(
        title: String,
        message: String,
        preflight: BatchPreflightDto?,
        logs: List<String>,
        activeOverrides: Map<String, EpisodeSyncOverride>,
    ) {
        contentLayout.verticalLayout(false) {
            setWidthFull()
            addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Border.ALL, LumoUtility.BorderColor.ERROR, LumoUtility.BorderRadius.MEDIUM)
            horizontalLayout(false) {
                add(statusBadge(title, BadgeVariant.ERROR))
                span(message)
            }
        }
        if (preflight != null) {
            renderPreflightDiagnostics(preflight)
            renderOverrideBar(activeOverrides)
            if (preflight.plans.isNotEmpty()) {
                renderBatchPlans(preflight, activeOverrides)
            }
        } else {
            renderOverrideBar(activeOverrides)
        }
        renderLogsIfPresent(logs)
    }

    private fun renderSinglePreview(plan: MuxPlanDto, logs: List<String>) {
        val syncRejected = plan.sync?.status == "rejected"
        contentLayout.horizontalLayout(false) {
            style.set("flex-wrap", "wrap")
            if (syncRejected) {
                add(statusBadge("Auto-Sync Rejected", BadgeVariant.ERROR))
            } else {
                add(statusBadge("Dry Run OK", BadgeVariant.SUCCESS))
            }
            add(statusBadge(if (plan.mode == "in_place") "In-Place Edit" else "Remux", BadgeVariant.CONTRAST))
            if (plan.willOverwrite) add(statusBadge("Will Overwrite", BadgeVariant.ERROR))
            if (plan.sync?.status == "matched") {
                add(statusBadge("Sync: ${formatSyncSummary(plan.sync)}", BadgeVariant.SUCCESS))
            }
            if (plan.warnings.isNotEmpty()) add(statusBadge("${plan.warnings.size} warning(s)", BadgeVariant.CONTRAST))
        }
        val detailHost = VerticalLayout().apply {
            setWidthFull()
            isPadding = false
        }
        contentLayout.add(detailHost)
        renderPlanDetails(detailHost, plan)
        renderLogsIfPresent(logs)
    }

    private fun renderBatchPreview(
        preflight: BatchPreflightDto,
        logs: List<String>,
        activeOverrides: Map<String, EpisodeSyncOverride>,
    ) {
        val totalWarnings = preflight.plans.sumOf { it.warnings.size }
        val overwrites = preflight.plans.count { it.willOverwrite }
        contentLayout.horizontalLayout(false) {
            style.set("flex-wrap", "wrap")
            add(statusBadge("Dry Run OK", BadgeVariant.SUCCESS))
            add(statusBadge("${preflight.matches.size} match(es)", BadgeVariant.CONTRAST))
            if (activeOverrides.isNotEmpty()) {
                add(statusBadge("${activeOverrides.size} sync override(s)", BadgeVariant.PRIMARY))
            }
            if (overwrites > 0) add(statusBadge("$overwrites overwrite(s)", BadgeVariant.ERROR))
            if (preflight.skipped.isNotEmpty()) add(statusBadge("${preflight.skipped.size} skipped", BadgeVariant.CONTRAST))
            if (preflight.unusedDonors.isNotEmpty()) add(statusBadge("${preflight.unusedDonors.size} unused donor(s)", BadgeVariant.CONTRAST))
            if (totalWarnings > 0) add(statusBadge("$totalWarnings warning(s)", BadgeVariant.CONTRAST))
        }
        renderPreflightDiagnostics(preflight)
        renderOverrideBar(activeOverrides)
        renderBatchPlans(preflight, activeOverrides)
        renderLogsIfPresent(logs)
    }

    private fun formatOverrideSummary(override: EpisodeSyncOverride): String =
        if (override.audioMs == override.subMs) {
            "${"%+d".format(override.audioMs)}ms"
        } else {
            "A:${"%+d".format(override.audioMs)}ms / S:${"%+d".format(override.subMs)}ms"
        }

    private fun renderOverrideBar(activeOverrides: Map<String, EpisodeSyncOverride>) {
        if (activeOverrides.isEmpty()) return
        contentLayout.horizontalLayout(false) {
            setWidthFull()
            defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
            style.set("flex-wrap", "wrap")
            addClassNames(LumoUtility.Padding.SMALL, LumoUtility.Border.ALL, LumoUtility.BorderColor.PRIMARY_50, LumoUtility.BorderRadius.SMALL)
            span("Per-Episode Sync Overrides:") {
                addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.FontWeight.SEMIBOLD)
            }
            activeOverrides.toSortedMap().forEach { (ep, override) ->
                button("Ep $ep: ${formatOverrideSummary(override)} ×") {
                    addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_CONTRAST)
                    isEnabled = onRemoveOverride != null
                    onClick { onRemoveOverride?.invoke(ep) }
                }
            }
            if (onClearOverrides != null && activeOverrides.size > 1) {
                button("Clear All") {
                    addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR)
                    onClick { onClearOverrides.invoke() }
                }
            }
        }
    }

    private fun renderPreflightDiagnostics(preflight: BatchPreflightDto) {
        fun issueBlock(title: String, items: List<String>, hint: String? = null, isError: Boolean = true) {
            if (items.isEmpty()) return
            contentLayout.details("$title (${items.size})") {
                isOpened = isError
                setWidthFull()
                verticalLayout(false) {
                    setWidthFull()
                    if (hint != null) {
                        span(hint) {
                            addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
                        }
                    }
                    items.forEach { item ->
                        span(item) { addClassNames(LumoUtility.FontSize.SMALL) }
                    }
                }
            }
        }

        issueBlock(
            "Output Collisions",
            preflight.outputCollisions,
            hint = "Enable Overwrite, adjust Output Dir / Name template, or use In-Place for metadata-only edits.",
            isError = true,
        )
        if (preflight.syncFailures.isNotEmpty()) {
            val planByTarget = preflight.plans.associateBy { it.target }
            val labelByTarget = preflight.matches.associate { it.target to it.episode.label }
            contentLayout.details("Auto-Sync Failures (${preflight.syncFailures.size})") {
                isOpened = true
                setWidthFull()
                verticalLayout(false) {
                    setWidthFull()
                    span(
                        "Measured offset did not safely match a known canonical shift. Preview a failed episode to verify and apply a per-episode sync override."
                    ) {
                        addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
                    }
                    preflight.syncFailures.forEach { targetPath ->
                        val failedPlan = planByTarget[targetPath]
                        val epLabel = labelByTarget[targetPath] ?: failedPlan?.episode ?: File(targetPath).name
                        horizontalLayout(false) {
                            defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                            style.set("flex-wrap", "wrap")
                            val measuredPart = failedPlan?.sync?.measuredFrames?.let { " (${"%+.2f".format(it)}f)" }.orEmpty()
                            span("Ep $epLabel — ${File(targetPath).name}$measuredPart") {
                                addClassNames(LumoUtility.FontSize.SMALL)
                            }
                            if (failedPlan != null && onPreviewPlan != null) {
                                button("Preview Ep $epLabel") {
                                    addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY)
                                    onClick { onPreviewPlan.invoke(failedPlan) }
                                }
                            }
                        }
                    }
                }
            }
        }
        issueBlock(
            "Unmatched Targets",
            preflight.unmatchedTargets,
            hint = "Enable 'Ignore season', adjust Target/Donor Season or Episode Offset, or enable 'Skip unmatched targets'.",
            isError = preflight.skipped.isEmpty(),
        )
        issueBlock(
            "Parse Failures",
            preflight.parseFailures,
            hint = "These files did not yield a single episode number (e.g. NCOP, PV, or multi-episode range).",
            isError = preflight.skipped.isEmpty(),
        )
        if (preflight.ambiguousTargets.isNotEmpty()) {
            issueBlock(
                "Ambiguous Target Episodes",
                preflight.ambiguousTargets.entries.map { (ep, files) -> "$ep: ${files.joinToString { File(it).name }}" },
                isError = true,
            )
        }
        if (preflight.ambiguousDonors.isNotEmpty()) {
            issueBlock(
                "Ambiguous Donor Episodes",
                preflight.ambiguousDonors.entries.map { (ep, files) -> "$ep: ${files.joinToString { File(it).name }}" },
                isError = true,
            )
        }
        issueBlock("Skipped Files", preflight.skipped, isError = false)
        issueBlock("Unused Donors", preflight.unusedDonors, isError = false)
    }

    private fun renderBatchPlans(
        preflight: BatchPreflightDto,
        activeOverrides: Map<String, EpisodeSyncOverride>,
    ) {
        val labelByTarget = preflight.matches.associate { it.target to it.episode.label }
        fun episodeKeyFor(plan: MuxPlanDto): String? =
            (labelByTarget[plan.target] ?: plan.episode)?.trim()?.takeIf { it.isNotBlank() }

        val detailHost = VerticalLayout().apply {
            setWidthFull()
            isPadding = false
        }

        val grid = contentLayout.grid<MuxPlanDto> {
            setWidthFull()
            height = "${minOf(380, maxOf(140, preflight.plans.size * 44 + 60))}px"
            addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES, GridVariant.LUMO_COLUMN_BORDERS)
            setSelectionMode(Grid.SelectionMode.SINGLE)
            setItems(preflight.plans)

            addColumn { episodeKeyFor(it) ?: "" }.setHeader("Ep").setAutoWidth(true).setFlexGrow(0)
            addColumn { File(it.target).name }.setHeader("Target").setFlexGrow(2)
            addColumn { it.donor?.let { d -> File(d).name } ?: "-" }.setHeader("Donor").setFlexGrow(2)
            addColumn { File(it.output).name }.setHeader("Output").setFlexGrow(2)
            addColumn { if (it.mode == "in_place") "In-Place" else if (it.willOverwrite) "Remux (Overwrite)" else "Remux" }
                .setHeader("Mode").setAutoWidth(true).setFlexGrow(0)
            addColumn { plan ->
                val v = plan.tracks.count { it.kind == "video" }
                val a = plan.tracks.count { it.kind == "audio" }
                val s = plan.tracks.count { it.kind == "subtitle" }
                val r = plan.tracks.count { it.willRestyle }
                val restylePart = if (r > 0) " · ${r}R" else ""
                "${v}V/${a}A/${s}S$restylePart"
            }.setHeader("Tracks").setAutoWidth(true).setFlexGrow(0)
            addColumn { plan ->
                val override = episodeKeyFor(plan)?.let { activeOverrides[it] }
                if (override != null) {
                    "Override (${formatOverrideSummary(override)})"
                } else {
                    formatSyncSummary(plan.sync)
                }
            }.setHeader("Sync").setAutoWidth(true).setFlexGrow(0)
            addColumn { if (it.warnings.isEmpty()) "-" else "${it.warnings.size}" }
                .setHeader("Warn").setAutoWidth(true).setFlexGrow(0)

            addSelectionListener { event ->
                val selected = event.firstSelectedItem.orElse(null)
                if (selected != null) {
                    val key = episodeKeyFor(selected)
                    renderPlanDetails(detailHost, selected, overrideKey = key?.takeIf { it in activeOverrides })
                }
            }
        }

        contentLayout.add(detailHost)
        val initialSelection = preflight.plans.firstOrNull { it.sync?.status == "rejected" } ?: preflight.plans.firstOrNull()
        initialSelection?.let { grid.select(it) }
    }

    private fun renderPlanDetails(host: VerticalLayout, plan: MuxPlanDto, overrideKey: String? = null) {
        host.removeAll()
        host.verticalLayout(false) {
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
                defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                style.set("flex-wrap", "wrap")
                h4("Episode Plan: ${File(plan.output).name}")
                if (onInspectFile != null) {
                    button("Inspect Target") {
                        addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY)
                        onClick { onInspectFile.invoke(plan.target) }
                    }
                    if (plan.donor != null) {
                        button("Inspect Donor") {
                            addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY)
                            onClick { onInspectFile.invoke(plan.donor!!) }
                        }
                    }
                }
                if (onPreviewPlan != null) {
                    button("Preview Output") {
                        addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY)
                        onClick { onPreviewPlan.invoke(plan) }
                    }
                }
                if (overrideKey != null && onRemoveOverride != null) {
                    button("Clear Override") {
                        addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR)
                        onClick { onRemoveOverride.invoke(overrideKey) }
                    }
                }
            }
            span("Target: ${plan.target}") { addClassNames(LumoUtility.FontSize.SMALL) }
            if (plan.donor != null) {
                span("Donor: ${plan.donor}") { addClassNames(LumoUtility.FontSize.SMALL) }
            }
            span("Output: ${plan.output}" + if (plan.willOverwrite) " (will overwrite existing file)" else "") {
                addClassNames(LumoUtility.FontSize.SMALL)
            }
            if (!plan.mkvTitle.isNullOrBlank()) {
                span("MKV Title: ${plan.mkvTitle}") { addClassNames(LumoUtility.FontSize.SMALL) }
            }
            val attachmentSummary = plan.attachments.joinToString(" | ") { att ->
                val action = if (att.keepContainerAttachments) "keep" else "drop"
                "${att.source}: ${att.containerAttachmentCount} attachments ($action)"
            }
            if (attachmentSummary.isNotBlank()) {
                span("Attachments: $attachmentSummary") { addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY) }
            }

            plan.sync?.let { sync ->
                renderSyncDiagnostics(this, sync)
            }

            if (plan.warnings.isNotEmpty()) {
                verticalLayout(false) {
                    setWidthFull()
                    addClassNames(LumoUtility.Padding.SMALL, LumoUtility.Border.ALL, LumoUtility.BorderColor.WARNING, LumoUtility.BorderRadius.SMALL)
                    plan.warnings.forEach { warning ->
                        span("Warning: $warning") { addClassNames(LumoUtility.FontSize.SMALL) }
                    }
                }
            }

            h5("Kept Tracks (${plan.tracks.size})")
            add(buildTrackGrid(plan.tracks, showDiffs = true))

            if (plan.droppedTracks.isNotEmpty()) {
                details("Dropped Tracks (${plan.droppedTracks.size})") {
                    setWidthFull()
                    add(buildTrackGrid(plan.droppedTracks, showDiffs = false))
                }
            }
        }
    }

    private fun buildTrackGrid(tracks: List<TrackPlanDto>, showDiffs: Boolean): Grid<TrackPlanDto> =
        Grid<TrackPlanDto>().apply {
            setWidthFull()
            isAllRowsVisible = true
            addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES, GridVariant.LUMO_COLUMN_BORDERS)
            selectionMode = Grid.SelectionMode.NONE
            setItems(tracks)

            addColumn { it.source }.setHeader("Source").setAutoWidth(true).setFlexGrow(0)
            addColumn { it.kind }.setHeader("Type").setAutoWidth(true).setFlexGrow(0)
            addColumn { track ->
                if (track.channels != null) "${track.codec} ${track.channels}" else track.codec
            }.setHeader("Codec").setAutoWidth(true).setFlexGrow(0)
            addColumn { track ->
                if (showDiffs && track.originalLanguage != track.finalLanguage) {
                    "${track.originalLanguage} -> ${track.finalLanguage}"
                } else {
                    track.finalLanguage
                }
            }.setHeader("Language").setAutoWidth(true).setFlexGrow(0)
            addColumn { track ->
                val orig = track.originalTitle.orEmpty()
                val fin = track.finalTitle.orEmpty()
                if (showDiffs && orig != fin) {
                    "${orig.ifBlank { "(none)" }} -> ${fin.ifBlank { "(none)" }}"
                } else {
                    fin.ifBlank { "-" }
                }
            }.setHeader("Title").setFlexGrow(2)
            addColumn { track -> formatFlags(track, showDiffs) }.setHeader("Flags").setAutoWidth(true).setFlexGrow(0)
            if (showDiffs) {
                addColumn { track ->
                    when {
                        track.syncMs != 0 -> "${if (track.syncMs > 0) "+" else ""}${track.syncMs}ms"
                        else -> "-"
                    }
                }.setHeader("Sync").setAutoWidth(true).setFlexGrow(0)
                addColumn { track ->
                    when {
                        track.willRestyle -> "Yes"
                        track.restyleSkippedReason != null -> "Skipped (${track.restyleSkippedReason})"
                        else -> "-"
                    }
                }.setHeader("Restyle").setAutoWidth(true).setFlexGrow(0)
            }
        }

    private fun formatFlags(track: TrackPlanDto, showDiffs: Boolean): String {
        val parts = mutableListOf<String>()
        fun addFlag(label: String, orig: Boolean, fin: Boolean) {
            when {
                showDiffs && !orig && fin -> parts.add("+$label")
                showDiffs && orig && !fin -> parts.add("-$label")
                fin -> parts.add(label)
            }
        }
        addFlag("D", track.originalDefault, track.finalDefault)
        addFlag("F", track.originalForced, track.finalForced)
        addFlag("HI", track.originalHearingImpaired, track.finalHearingImpaired)
        return parts.joinToString(", ").ifBlank { "-" }
    }

    private fun formatSyncSummary(sync: SyncPlanDto?): String {
        if (sync == null) return "-"
        return when (sync.status) {
            "matched" -> {
                val frames = sync.appliedFrames ?: 0
                if (frames == 0) {
                    "In Sync (0f)"
                } else {
                    val ms = if (sync.appliedAudioMs != 0) sync.appliedAudioMs else sync.appliedSubMs
                    "${"%+d".format(frames)}f (${"%+d".format(ms)}ms)"
                }
            }

            "rejected" -> {
                val measured = sync.measuredFrames?.let { " (${"%+.2f".format(it)}f)" }.orEmpty()
                "Rejected$measured"
            }

            "skipped" -> "Skipped"

            else -> "A:${"%+d".format(sync.appliedAudioMs)}ms / S:${"%+d".format(sync.appliedSubMs)}ms"
        }
    }

    private fun renderSyncDiagnostics(host: VerticalLayout, sync: SyncPlanDto) {
        val borderClass = when (sync.status) {
            "rejected" -> LumoUtility.BorderColor.ERROR
            "matched" -> LumoUtility.BorderColor.SUCCESS
            else -> LumoUtility.BorderColor.CONTRAST_20
        }
        val badgeVariant = when (sync.status) {
            "rejected" -> BadgeVariant.ERROR
            "matched" -> BadgeVariant.SUCCESS
            else -> BadgeVariant.CONTRAST
        }
        host.verticalLayout(false) {
            setWidthFull()
            addClassNames(LumoUtility.Padding.SMALL, LumoUtility.Border.ALL, borderClass, LumoUtility.BorderRadius.SMALL)
            horizontalLayout(false) {
                defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                style.set("flex-wrap", "wrap")
                add(statusBadge("Sync: ${sync.mode} (${sync.status})", badgeVariant))
                span("Target: ${sync.syncedSource} · ${formatSyncSummary(sync)}") {
                    addClassNames(LumoUtility.FontSize.SMALL)
                }
            }
            if (sync.referenceAudioIndex != null && sync.syncedAudioIndex != null) {
                val refSource = if (sync.syncedSource == "target") "donor" else "target"
                span(
                    "Compared: $refSource audio #${sync.referenceAudioIndex} (${sync.referenceAudioLanguage ?: "und"})" +
                        " <-> ${sync.syncedSource} audio #${sync.syncedAudioIndex} (${sync.syncedAudioLanguage ?: "und"})"
                ) {
                    addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY)
                }
            }
            if (sync.measuredMs != null || sync.standardScore != null || sync.nearestKnownFrames != null) {
                val details = buildList {
                    sync.measuredMs?.let { ms ->
                        val framesPart = sync.measuredFrames?.let { " (${"%+.2f".format(it)}f)" }.orEmpty()
                        add("Measured: ${"%+.1f".format(ms)} ms$framesPart")
                    }
                    sync.standardScore?.let { add("Score: ${"%.2f".format(it)}") }
                    sync.nearestKnownFrames?.let { f ->
                        val label = sync.nearestKnownLabel?.let { " ($it)" }.orEmpty()
                        add("Nearest: ${"%+d".format(f)}f$label")
                    }
                    sync.deviationFrames?.let { add("Deviation: ${"%.2f".format(it)}f") }
                }
                span(details.joinToString(" · ")) {
                    addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY)
                }
            }
            if (!sync.reason.isNullOrBlank()) {
                span("Reason: ${sync.reason}") {
                    addClassNames(LumoUtility.FontSize.SMALL)
                }
            }
        }
    }

    private fun renderLogsIfPresent(logs: List<String>) {
        if (logs.isEmpty()) return
        contentLayout.details("Dry-Run Diagnostics (${logs.size} line(s))") {
            setWidthFull()
            textArea {
                setWidthFull()
                maxHeight = "220px"
                isReadOnly = true
                value = logs.joinToString("\n")
            }
        }
    }
}
