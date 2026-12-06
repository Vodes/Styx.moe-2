package moe.styx.web.components.mux

import com.github.mvysny.karibudsl.v10.*
import com.github.mvysny.kaributools.Badge
import com.github.mvysny.kaributools.BadgeVariant
import com.vaadin.flow.component.button.ButtonVariant
import com.vaadin.flow.component.grid.Grid
import com.vaadin.flow.component.grid.GridVariant
import com.vaadin.flow.component.orderedlayout.FlexComponent
import com.vaadin.flow.component.orderedlayout.VerticalLayout
import com.vaadin.flow.theme.lumo.LumoUtility
import moe.styx.downloader.muxing.BatchPreflightDto
import moe.styx.downloader.muxing.ManualMuxDryRunResult
import moe.styx.downloader.muxing.MuxPlanDto
import moe.styx.downloader.muxing.SyncPlanDto
import moe.styx.downloader.muxing.TrackPlanDto
import java.io.File

class MuxPreviewPanel(
    private val onInspectFile: ((String) -> Unit)? = null,
    private val onPreviewPlan: ((MuxPlanDto) -> Unit)? = null,
) : KComposite() {
    private lateinit var contentLayout: VerticalLayout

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
            progressBar {
                isIndeterminate = true
                width = "220px"
            }
            span("Running dry-run preview (probing media files without writing to disk)...")
        }
    }

    fun showResult(result: ManualMuxDryRunResult) {
        contentLayout.removeAll()
        when (result) {
            is ManualMuxDryRunResult.Failure -> renderError("Dry-Run Failed", result.message, null, result.logs)
            is ManualMuxDryRunResult.ValidationFailure -> renderError(result.code, result.message, result.preflight, result.logs)
            is ManualMuxDryRunResult.SingleSuccess -> renderSinglePreview(result.plan, result.logs)
            is ManualMuxDryRunResult.BatchSuccess -> renderBatchPreview(result.preflight, result.logs)
        }
    }

    private fun renderError(title: String, message: String, preflight: BatchPreflightDto?, logs: List<String>) {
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
            if (preflight.plans.isNotEmpty()) {
                renderBatchPlans(preflight)
            }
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

    private fun renderBatchPreview(preflight: BatchPreflightDto, logs: List<String>) {
        val totalWarnings = preflight.plans.sumOf { it.warnings.size }
        val overwrites = preflight.plans.count { it.willOverwrite }
        contentLayout.horizontalLayout(false) {
            style.set("flex-wrap", "wrap")
            add(statusBadge("Dry Run OK", BadgeVariant.SUCCESS))
            add(statusBadge("${preflight.matches.size} match(es)", BadgeVariant.CONTRAST))
            if (overwrites > 0) add(statusBadge("$overwrites overwrite(s)", BadgeVariant.ERROR))
            if (preflight.skipped.isNotEmpty()) add(statusBadge("${preflight.skipped.size} skipped", BadgeVariant.CONTRAST))
            if (preflight.unusedDonors.isNotEmpty()) add(statusBadge("${preflight.unusedDonors.size} unused donor(s)", BadgeVariant.CONTRAST))
            if (totalWarnings > 0) add(statusBadge("$totalWarnings warning(s)", BadgeVariant.CONTRAST))
        }
        renderPreflightDiagnostics(preflight)
        renderBatchPlans(preflight)
        renderLogsIfPresent(logs)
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
        issueBlock(
            "Auto-Sync Failures",
            preflight.syncFailures,
            hint = "Measured offset did not safely match a known canonical shift. Use Preview Output to verify and apply a manual offset.",
            isError = true,
        )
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

    private fun renderBatchPlans(preflight: BatchPreflightDto) {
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

            addColumn { it.episode ?: "" }.setHeader("Ep").setAutoWidth(true).setFlexGrow(0)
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
            addColumn { plan -> formatSyncSummary(plan.sync) }
                .setHeader("Sync").setAutoWidth(true).setFlexGrow(0)
            addColumn { if (it.warnings.isEmpty()) "-" else "${it.warnings.size}" }
                .setHeader("Warn").setAutoWidth(true).setFlexGrow(0)

            addSelectionListener { event ->
                val selected = event.firstSelectedItem.orElse(null)
                if (selected != null) {
                    renderPlanDetails(detailHost, selected)
                }
            }
        }

        contentLayout.add(detailHost)
        preflight.plans.firstOrNull()?.let { grid.select(it) }
    }

    private fun renderPlanDetails(host: VerticalLayout, plan: MuxPlanDto) {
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
