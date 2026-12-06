package moe.styx.web.components.mux

import com.github.mvysny.karibudsl.v10.*
import com.vaadin.flow.component.AttachEvent
import com.vaadin.flow.component.DetachEvent
import com.vaadin.flow.component.button.Button
import com.vaadin.flow.component.button.ButtonVariant
import com.vaadin.flow.component.combobox.ComboBox
import com.vaadin.flow.component.dialog.Dialog
import com.vaadin.flow.component.html.Div
import com.vaadin.flow.component.html.Span
import com.vaadin.flow.component.orderedlayout.FlexComponent
import com.vaadin.flow.component.orderedlayout.VerticalLayout
import com.vaadin.flow.component.textfield.IntegerField
import com.vaadin.flow.dom.Element
import com.vaadin.flow.server.streams.DownloadEvent
import com.vaadin.flow.server.streams.DownloadHandler
import com.vaadin.flow.theme.lumo.LumoUtility
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import moe.styx.common.data.ProcessingOptions
import moe.styx.downloader.muxing.EpisodeSyncOverride
import moe.styx.downloader.muxing.MuxPlanDto
import moe.styx.downloader.muxing.MuxPreviewRequest
import moe.styx.downloader.muxing.MuxPreviewRunResult
import moe.styx.downloader.muxing.TrackPlanDto
import moe.styx.downloader.muxing.renderMuxPreview
import moe.styx.web.vaadin
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.min
import kotlin.math.roundToInt

private data class PreviewTrackChoice(
    val planIndex: Int?,
    val track: TrackPlanDto?,
    val label: String,
)

class MuxPreviewDialog(
    private val plan: MuxPlanDto,
    private val processing: ProcessingOptions,
    private val treatEnmAsEnglish: Boolean = true,
    private val supplementalInfo: String? = null,
    private val donorSupplementalInfo: String? = null,
    private val episodeLabel: String? = null,
    private val existingOverride: EpisodeSyncOverride? = null,
    private val onApplyEpisodeSync: ((audioMs: Int, subMs: Int) -> Unit)? = null,
    private val onApplyManualSync: ((audioMs: Int, subMs: Int) -> Unit)? = null,
) : Dialog() {
    private var scope: CoroutineScope? = null
    private var renderJob: Job? = null
    private var activePreviewFile: File? = null

    private lateinit var audioSelect: ComboBox<PreviewTrackChoice>
    private lateinit var subSelect: ComboBox<PreviewTrackChoice>
    private lateinit var startField: IntegerField
    private lateinit var durationField: IntegerField
    private var audioSyncField: IntegerField? = null
    private var subSyncField: IntegerField? = null
    private lateinit var renderButton: Button
    private lateinit var statusLabel: Span
    private lateinit var playerHost: VerticalLayout

    private val hasDonor: Boolean = !plan.donor.isNullOrBlank()

    init {
        val syncedSource = plan.sync?.syncedSource ?: if (plan.tracks.firstOrNull { it.kind == "video" }?.source == "donor") "target" else "donor"
        val audioTracks = plan.tracks.filter { it.kind == "audio" }
        val subTracks = plan.tracks.filter { it.kind == "subtitle" }

        val audioChoices = audioTracks.mapIndexed { idx, track ->
            PreviewTrackChoice(idx, track, formatTrackChoice(idx, track))
        }
        val defaultAudio = audioChoices.firstOrNull { hasDonor && it.track?.source == syncedSource }
            ?: audioChoices.firstOrNull()

        val noSubChoice = PreviewTrackChoice(null, null, "None (no subtitles)")
        val subChoices = listOf(noSubChoice) + subTracks.mapIndexed { idx, track ->
            PreviewTrackChoice(idx, track, formatTrackChoice(idx, track))
        }
        val defaultSub = subChoices.drop(1).firstOrNull { hasDonor && it.track?.source == syncedSource && !it.track.finalForced }
            ?: subChoices.drop(1).firstOrNull { hasDonor && it.track?.source == syncedSource }
            ?: subChoices.drop(1).firstOrNull { it.track?.finalForced == false }
            ?: subChoices.drop(1).firstOrNull()
            ?: noSubChoice

        val initialSync = plan.sync
        val initialAudioMs = when {
            existingOverride != null -> existingOverride.audioMs
            initialSync?.status == "matched" -> initialSync.appliedAudioMs
            initialSync?.status == "rejected" && initialSync.measuredMs != null -> initialSync.measuredMs!!.roundToInt()
            else -> initialSync?.appliedAudioMs ?: audioTracks.firstOrNull { it.syncMs != 0 }?.syncMs ?: 0
        }
        val initialSubMs = when {
            existingOverride != null -> existingOverride.subMs
            initialSync?.status == "matched" -> if (initialSync.appliedSubMs != 0) initialSync.appliedSubMs else initialAudioMs
            initialSync?.status == "rejected" && initialSync.measuredMs != null -> initialSync.measuredMs!!.roundToInt()
            else -> initialSync?.appliedSubMs ?: subTracks.firstOrNull { it.syncMs != 0 }?.syncMs ?: initialAudioMs
        }

        isModal = true
        isDraggable = true
        isResizable = true
        width = "min(960px, 95vw)"
        headerTitle = "Preview Output: ${File(plan.output).name}"

        verticalLayout(false) {
            setWidthFull()
            addClassNames(LumoUtility.Gap.SMALL)

            span("Target: ${plan.target}") { addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY) }
            if (hasDonor) {
                span("Donor: ${plan.donor}") { addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY) }
            }

            if (initialSync != null && initialSync.mode == "auto") {
                val summary = buildString {
                    append("Detected (${initialSync.status}): ")
                    initialSync.measuredMs?.let { append("${"%+.1f".format(it)} ms") }
                    initialSync.measuredFrames?.let { append(" (${"%+.2f".format(it)}f)") }
                    initialSync.standardScore?.let { append(" · score ${"%.2f".format(it)}") }
                    initialSync.nearestKnownFrames?.let { frames ->
                        append(" · nearest ${"%+d".format(frames)}f")
                        initialSync.nearestKnownLabel?.let { label -> append(" ($label)") }
                    }
                }
                span(summary) { addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY) }
            }

            horizontalLayout(false) {
                setWidthFull()
                defaultVerticalComponentAlignment = FlexComponent.Alignment.END
                style.set("flex-wrap", "wrap")

                audioSelect = comboBox<PreviewTrackChoice>("Audio Track") {
                    setItems(audioChoices)
                    setItemLabelGenerator { it.label }
                    value = defaultAudio
                    isAllowCustomValue = false
                    minWidth = "260px"
                    style.set("flex", "1 1 280px")
                }
                subSelect = comboBox<PreviewTrackChoice>("Subtitle Track (Burned)") {
                    setItems(subChoices)
                    setItemLabelGenerator { it.label }
                    value = defaultSub
                    isAllowCustomValue = false
                    minWidth = "260px"
                    style.set("flex", "1 1 280px")
                }
            }

            horizontalLayout(false) {
                setWidthFull()
                defaultVerticalComponentAlignment = FlexComponent.Alignment.END
                style.set("flex-wrap", "wrap")

                startField = integerField("Start (s)") {
                    value = 120
                    min = 0
                    step = 30
                    isStepButtonsVisible = true
                    width = "130px"
                }
                durationField = integerField("Duration (s)") {
                    value = 15
                    min = 5
                    max = 60
                    step = 5
                    isStepButtonsVisible = true
                    width = "130px"
                }
                if (hasDonor) {
                    audioSyncField = integerField("Audio Sync (ms)") {
                        value = initialAudioMs
                        step = 42
                        isStepButtonsVisible = true
                        width = "160px"
                    }
                    subSyncField = integerField("Sub Sync (ms)") {
                        value = initialSubMs
                        step = 42
                        isStepButtonsVisible = true
                        width = "160px"
                    }
                }
            }

            horizontalLayout(false) {
                defaultVerticalComponentAlignment = FlexComponent.Alignment.CENTER
                style.set("flex-wrap", "wrap")

                span("Jump:") { addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY) }
                listOf("0:30" to 30, "2:00" to 120, "5:00" to 300, "10:00" to 600).forEach { (label, secs) ->
                    button(label) {
                        addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY)
                        onClick { startField.value = secs }
                    }
                }
                renderButton = button("Render Preview") {
                    addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL)
                    isEnabled = audioChoices.isNotEmpty()
                    onClick { triggerRender() }
                }
                if (hasDonor && onApplyEpisodeSync != null && !episodeLabel.isNullOrBlank()) {
                    button("Apply to Ep $episodeLabel") {
                        addThemeVariants(ButtonVariant.LUMO_SUCCESS, ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL)
                        onClick {
                            onApplyEpisodeSync.invoke(audioSyncField?.value ?: 0, subSyncField?.value ?: 0)
                            close()
                        }
                    }
                    if (onApplyManualSync != null) {
                        button("Apply to All Episodes") {
                            addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL)
                            onClick {
                                onApplyManualSync.invoke(audioSyncField?.value ?: 0, subSyncField?.value ?: 0)
                                close()
                            }
                        }
                    }
                } else if (hasDonor && onApplyManualSync != null) {
                    button("Use as Manual Sync") {
                        addThemeVariants(ButtonVariant.LUMO_SUCCESS, ButtonVariant.LUMO_SMALL)
                        onClick {
                            onApplyManualSync.invoke(audioSyncField?.value ?: 0, subSyncField?.value ?: 0)
                            close()
                        }
                    }
                }
            }

            statusLabel = span("Choose tracks and start time, then click Render Preview.") {
                addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
            }

            playerHost = verticalLayout(false) {
                setWidthFull()
                isPadding = false
            }
        }

        footer.add(
            Button("Close") { close() },
        )
    }

    private fun formatTrackChoice(idx: Int, track: TrackPlanDto): String {
        val parts = mutableListOf<String>()
        parts.add("#$idx [${track.source}] ${track.finalLanguage} · ${track.codec}")
        if (!track.finalTitle.isNullOrBlank()) parts.add("'${track.finalTitle}'")
        val tags = buildList {
            if (track.finalForced) add("forced")
            if (track.willRestyle) add("restyle")
            if (track.syncMs != 0) add("sync=${"%+d".format(track.syncMs)}ms")
        }
        if (tags.isNotEmpty()) parts.add("[${tags.joinToString(", ")}]")
        return parts.joinToString(" ")
    }

    override fun onAttach(attachEvent: AttachEvent) {
        super.onAttach(attachEvent)
        scope = CoroutineScope(SupervisorJob() + vaadin(attachEvent.ui))
    }

    override fun onDetach(detachEvent: DetachEvent) {
        renderJob?.cancel()
        renderJob = null
        scope?.cancel()
        scope = null
        cleanupActivePreview()
        super.onDetach(detachEvent)
    }

    private fun cleanupActivePreview() {
        runCatching { activePreviewFile?.delete() }
        activePreviewFile = null
    }

    private fun triggerRender() {
        val currentScope = scope ?: return
        renderJob?.cancel()
        renderButton.isEnabled = false
        statusLabel.text = "Rendering preview clip via mkvmerge + ffmpeg..."
        playerHost.removeAll()
        playerHost.progressBar {
            isIndeterminate = true
            width = "240px"
        }

        val chosenAudio = audioSelect.value
        val chosenSub = subSelect.value
        val burnSubs = chosenSub?.planIndex != null
        val planKeepVideo = plan.tracks.firstOrNull { it.kind == "video" }?.source == "donor"
        val effectiveProcessing = if (hasDonor) {
            processing.copy(keepVideoOfPrevious = planKeepVideo)
        } else {
            processing.copy(
                keepVideoOfPrevious = false,
                keepAudioOfPrevious = false,
                fillAudioOfPrevious = false,
                keepSubsOfPrevious = false,
                keepSubsMissingLanguages = false,
                keepNonEnglish = false,
                preferPreviousSubLanguages = "",
                manualAudioSync = 0,
                manualSubSync = 0,
                autoSync = false,
            )
        }

        val request = MuxPreviewRequest(
            targetPath = File(plan.target),
            donorPath = plan.donor?.takeIf { it.isNotBlank() }?.let(::File),
            processing = effectiveProcessing,
            treatEnmAsEnglish = treatEnmAsEnglish,
            supplementalInfo = supplementalInfo,
            donorSupplementalInfo = donorSupplementalInfo,
            startSeconds = (startField.value ?: 120).coerceAtLeast(0).toDouble(),
            durationSeconds = (durationField.value ?: 15).coerceIn(5, 60).toDouble(),
            audioIndex = chosenAudio?.planIndex,
            subIndex = chosenSub?.planIndex,
            burnSubs = burnSubs,
            audioSyncOverride = if (hasDonor) (audioSyncField?.value ?: 0) else null,
            subSyncOverride = if (hasDonor && burnSubs) (subSyncField?.value ?: 0) else null,
        )

        lateinit var job: Job
        job = currentScope.launch {
            try {
                when (val result = renderMuxPreview(request)) {
                    is MuxPreviewRunResult.Success -> {
                        if (!isAttached || renderJob !== job) {
                            runCatching { result.outputFile.delete() }
                            return@launch
                        }
                        showPreviewVideo(result)
                    }

                    is MuxPreviewRunResult.Failure -> {
                        if (renderJob === job) {
                            statusLabel.text = "Preview failed: ${result.message}"
                            playerHost.removeAll()
                        }
                    }
                }
            } catch (_: CancellationException) {
                if (renderJob === job) {
                    statusLabel.text = "Preview cancelled."
                    playerHost.removeAll()
                }
            } finally {
                if (renderJob === job) {
                    renderButton.isEnabled = true
                    renderJob = null
                }
            }
        }
        renderJob = job
    }

    internal fun showPreviewVideo(result: MuxPreviewRunResult.Success) {
        if (!isAttached) {
            runCatching { result.outputFile.delete() }
            return
        }
        cleanupActivePreview()
        val file = result.outputFile
        activePreviewFile = file
        val previewName = "mux-preview-${System.currentTimeMillis()}.mp4"
        val handler = mp4RangeDownloadHandler(file, previewName).allowDisabled()

        val dto = result.preview
        val subText = if (dto.burnedSubtitles && dto.subtitle != null) {
            val restyleTag = if (dto.restyledSubtitles) ", restyled" else ""
            val syncTag = if (dto.subSyncMs != 0) " ${"%+d".format(dto.subSyncMs)}ms" else ""
            " · Sub [${dto.subtitle!!.source}] (${dto.subtitle!!.finalLanguage})$syncTag burned$restyleTag"
        } else {
            ""
        }
        val audioSyncTag = if (dto.audioSyncMs != 0) " ${"%+d".format(dto.audioSyncMs)}ms" else ""
        statusLabel.text =
            "Window ${"%.1f".format(dto.startSeconds)}s + ${"%.1f".format(dto.durationSeconds)}s · " +
            "Audio [${dto.audio.source}] (${dto.audio.finalLanguage})$audioSyncTag$subText"

        playerHost.removeAll()
        val videoElement = Element("video").apply {
            setAttribute("controls", true)
            setAttribute("autoplay", true)
            setAttribute("playsinline", true)
            // Bind directly to the <video> element inside the modal dialog so Vaadin's
            // inert-UI check doesn't reject the resource request with HTTP 403.
            setAttribute("src", handler)
            style.set("width", "100%")
            style.set("max-height", "58vh")
            style.set("background", "#000")
            style.set("border-radius", "6px")
        }
        val wrapper = Div().apply {
            setWidthFull()
            element.appendChild(videoElement)
        }
        playerHost.add(wrapper)
    }
}

internal fun parseByteRange(rangeHeader: String?, totalLength: Long): LongRange? {
    if (rangeHeader == null || !rangeHeader.startsWith("bytes=") || totalLength <= 0L) return null
    val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
    val dash = spec.indexOf('-')
    if (dash < 0) return null
    val startPart = spec.substring(0, dash).trim()
    val endPart = spec.substring(dash + 1).trim()
    return if (startPart.isEmpty()) {
        val suffix = endPart.toLongOrNull() ?: return null
        if (suffix <= 0L) return null
        val start = (totalLength - suffix).coerceAtLeast(0L)
        start..(totalLength - 1L)
    } else {
        val start = startPart.toLongOrNull() ?: return null
        val end = if (endPart.isEmpty()) totalLength - 1L else (endPart.toLongOrNull() ?: return null)
        if (start < 0L || start >= totalLength || end < start) return null
        start..min(end, totalLength - 1L)
    }
}

private fun mp4RangeDownloadHandler(file: File, fileName: String): DownloadHandler = object : DownloadHandler {
    override fun getUrlPostfix(): String = fileName

    override fun handleDownloadRequest(event: DownloadEvent) {
        if (!file.isFile) {
            event.response.sendError(404, "Preview file unavailable")
            return
        }
        val totalLength = file.length()
        event.setContentType("video/mp4")
        event.inline(fileName)
        event.response.setHeader("Accept-Ranges", "bytes")
        event.response.setHeader("Cache-Control", "no-store")

        val rangeHeader = event.request.getHeader("Range")
        val byteRange = if (rangeHeader != null) {
            parseByteRange(rangeHeader, totalLength) ?: run {
                event.response.setHeader("Content-Range", "bytes */$totalLength")
                event.response.sendError(416, "Requested Range Not Satisfiable")
                return
            }
        } else {
            0L..(totalLength - 1L)
        }

        val length = if (totalLength == 0L) 0L else (byteRange.last - byteRange.first + 1L)
        if (rangeHeader != null) {
            event.response.setStatus(206)
            event.response.setHeader("Content-Range", "bytes ${byteRange.first}-${byteRange.last}/$totalLength")
        }
        event.setContentLength(length)
        if (length <= 0L) return

        try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(byteRange.first)
                val out = event.outputStream
                val buf = ByteArray(64 * 1024)
                var remaining = length
                while (remaining > 0L) {
                    val read = raf.read(buf, 0, min(buf.size.toLong(), remaining).toInt())
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    remaining -= read
                }
                out.flush()
            }
        } catch (_: IOException) {
            // Browser cancelled or re-requested a new byte range during playback/seeking.
        }
    }
}
