package moe.styx.web.components.mux

import com.github.mvysny.dynatest.DynaTest
import com.github.mvysny.kaributesting.v10.MockVaadin
import com.github.mvysny.kaributesting.v10._getFormattedRow
import com.github.mvysny.kaributesting.v10._size
import com.github.mvysny.kaributools.Badge
import com.vaadin.flow.component.Component
import com.vaadin.flow.component.button.Button
import com.vaadin.flow.component.checkbox.Checkbox
import com.vaadin.flow.component.details.Details
import com.vaadin.flow.component.grid.Grid
import com.vaadin.flow.component.progressbar.ProgressBar
import com.vaadin.flow.component.radiobutton.RadioButtonGroup
import com.vaadin.flow.component.textfield.IntegerField
import com.vaadin.flow.component.textfield.TextField
import com.vaadin.flow.server.StreamResourceRegistry
import com.vaadin.flow.server.VaadinSession
import moe.styx.common.data.Media
import moe.styx.common.data.ProcessingOptions
import moe.styx.downloader.muxing.AttachmentPlanDto
import moe.styx.downloader.muxing.BatchMatchDto
import moe.styx.downloader.muxing.BatchPreflightDto
import moe.styx.downloader.muxing.EpisodeKeyDto
import moe.styx.downloader.muxing.EpisodeSyncOverride
import moe.styx.downloader.muxing.ManualMuxDryRunResult
import moe.styx.downloader.muxing.ManualMuxMode
import moe.styx.downloader.muxing.MuxPlanDto
import moe.styx.downloader.muxing.MuxPreviewDto
import moe.styx.downloader.muxing.MuxPreviewRunResult
import moe.styx.downloader.muxing.MuxProgressEvent
import moe.styx.downloader.muxing.SyncPlanDto
import moe.styx.downloader.muxing.TrackPlanDto
import java.io.File
import java.net.URI

class ManualMuxOverviewTest : DynaTest({
    beforeEach { MockVaadin.setup() }
    afterEach { MockVaadin.tearDown() }

    test("mode switching updates labels, visibility, and built requests") {
        val overview = ManualMuxOverview()
        val components = overview.allComponents()

        val modeSelector = components.filterIsInstance<RadioButtonGroup<ManualMuxMode>>().single()
        val textFields = components.filterIsInstance<TextField>()
        val integerFields = components.filterIsInstance<IntegerField>()
        val checkboxes = components.filterIsInstance<Checkbox>()

        val targetField = textFields.single { it.label == "Target Folder" }
        val donorField = textFields.single { it.label == "Donor Folder (Optional)" }
        val donorSeasonField = integerFields.single { it.label == "Donor Season Override" }
        val episodeOffsetField = integerFields.single { it.label == "Episode Offset" }
        val skipUnmatchedCheckbox = checkboxes.single { it.label == "Skip unmatched targets" }
        val episodeField = textFields.single { it.label == "Episode Override" }
        val explicitOutputField = textFields.single { it.label == "Explicit Output File (-o, Optional)" }

        // Initial BATCH state
        check(modeSelector.value == ManualMuxMode.BATCH)
        check(donorSeasonField.isEffectivelyVisible())
        check(episodeOffsetField.isEffectivelyVisible())
        check(skipUnmatchedCheckbox.isEffectivelyVisible())
        check(!episodeField.isEffectivelyVisible())
        check(!explicitOutputField.isEffectivelyVisible())

        // Populate batch inputs and verify buildRequest()
        targetField.value = "/media/Show/Target"
        donorField.value = "/media/Show/Donor"
        donorSeasonField.value = 2
        episodeOffsetField.value = -12
        skipUnmatchedCheckbox.value = true
        episodeField.value = "99"
        explicitOutputField.value = "/media/Show/ignored.mkv"

        val batchReq = overview.buildRequest().getOrThrow()
        check(batchReq.mode == ManualMuxMode.BATCH)
        check(batchReq.targetPath == File("/media/Show/Target"))
        check(batchReq.donorPath == File("/media/Show/Donor"))
        check(batchReq.donorSeason == 2)
        check(batchReq.episodeOffset == -12)
        check(batchReq.skipUnmatched)
        check(batchReq.episode == null)
        check(batchReq.outputFile == null)

        // Switch to SINGLE mode
        modeSelector.value = ManualMuxMode.SINGLE
        check(targetField.label == "Target File")
        check(donorField.label == "Donor File (Optional)")
        check(!donorSeasonField.isEffectivelyVisible())
        check(!episodeOffsetField.isEffectivelyVisible())
        check(!skipUnmatchedCheckbox.isEffectivelyVisible())
        check(episodeField.isEffectivelyVisible())
        check(explicitOutputField.isEffectivelyVisible())

        targetField.value = "/media/Show/Episode 01.mkv"
        donorField.value = ""
        episodeField.value = "01"
        explicitOutputField.value = "/media/Show/out/Episode 01.mkv"

        val singleReq = overview.buildRequest().getOrThrow()
        check(singleReq.mode == ManualMuxMode.SINGLE)
        check(singleReq.targetPath == File("/media/Show/Episode 01.mkv"))
        check(singleReq.donorPath == null)
        check(singleReq.episode == "01")
        check(singleReq.outputFile == File("/media/Show/out/Episode 01.mkv"))
        check(singleReq.donorSeason == null)
        check(singleReq.episodeOffset == 0)
        check(!singleReq.skipUnmatched)
    }

    test("donor-only options are disabled and stripped without a donor while audio policies remain exclusive") {
        val form = MuxOptionsForm {}
        val components = form.allComponents()
        val checkboxes = components.filterIsInstance<Checkbox>().associateBy { it.label }
        val integerFields = components.filterIsInstance<IntegerField>().associateBy { it.label }
        val textFields = components.filterIsInstance<TextField>().associateBy { it.label }

        val donorCheckboxLabels = listOf(
            "Keep Video",
            "Keep all donor audio",
            "Fill missing audio languages",
            "Keep all donor subs",
            "Keep missing-language subs",
            "Keep non-english subs",
        )
        val audioSyncField = integerFields.getValue("Audio Sync (ms)")
        val subSyncField = integerFields.getValue("Sub Sync (ms)")
        val preferDonorSubsField = textFields.getValue("Prefer donor sub languages")
        val donorSupplementalField = textFields.getValue("Donor supplemental info")
        val chooseBetterAudio = checkboxes.getValue("Choose better Audio")
        val discardTargetSubs = checkboxes.getValue("Discard target subs")

        // Without donor, donor-only controls start disabled while target transforms stay enabled
        check(donorCheckboxLabels.all { !checkboxes.getValue(it).isEnabled })
        check(!audioSyncField.isEnabled)
        check(!subSyncField.isEnabled)
        check(!preferDonorSubsField.isEnabled)
        check(!donorSupplementalField.isEnabled)
        check(chooseBetterAudio.isEnabled)
        check(discardTargetSubs.isEnabled)

        // Enable donor and verify mutual exclusion of audio policies
        form.setHasDonor(true)
        check(donorCheckboxLabels.all { checkboxes.getValue(it).isEnabled })
        check(audioSyncField.isEnabled && subSyncField.isEnabled && preferDonorSubsField.isEnabled && donorSupplementalField.isEnabled)

        val keepAllAudio = checkboxes.getValue("Keep all donor audio")
        val fillMissingAudio = checkboxes.getValue("Fill missing audio languages")
        keepAllAudio.value = true
        check(keepAllAudio.value && !fillMissingAudio.value)
        fillMissingAudio.value = true
        check(!keepAllAudio.value && fillMissingAudio.value)
        keepAllAudio.value = true
        check(keepAllAudio.value && !fillMissingAudio.value)

        // Toggle remaining donor-only options and target-side options
        checkboxes.getValue("Keep Video").value = true
        checkboxes.getValue("Keep all donor subs").value = true
        checkboxes.getValue("Keep missing-language subs").value = true
        checkboxes.getValue("Keep non-english subs").value = true
        preferDonorSubsField.value = "de"
        audioSyncField.value = 150
        subSyncField.value = -50
        chooseBetterAudio.value = true
        discardTargetSubs.value = true

        val withDonor = form.effectiveProcessing()
        check(withDonor.keepVideoOfPrevious)
        check(withDonor.keepAudioOfPrevious && !withDonor.fillAudioOfPrevious)
        check(withDonor.keepSubsOfPrevious && withDonor.keepSubsMissingLanguages && withDonor.keepNonEnglish)
        check(withDonor.preferPreviousSubLanguages == "de")
        check(withDonor.manualAudioSync == 150L && withDonor.manualSubSync == -50L)
        check(withDonor.keepBetterAudio && withDonor.removeNewSubs)

        // Removing donor disables donor-only controls and strips donor-only flags from effectiveProcessing()
        form.setHasDonor(false)
        check(donorCheckboxLabels.all { !checkboxes.getValue(it).isEnabled })
        check(!audioSyncField.isEnabled && !subSyncField.isEnabled && !preferDonorSubsField.isEnabled && !donorSupplementalField.isEnabled)
        check(chooseBetterAudio.isEnabled && discardTargetSubs.isEnabled)

        val withoutDonor = form.effectiveProcessing()
        check(!withoutDonor.keepVideoOfPrevious)
        check(!withoutDonor.keepAudioOfPrevious)
        check(!withoutDonor.fillAudioOfPrevious)
        check(!withoutDonor.keepSubsOfPrevious)
        check(!withoutDonor.keepSubsMissingLanguages)
        check(!withoutDonor.keepNonEnglish)
        check(withoutDonor.preferPreviousSubLanguages == "")
        check(withoutDonor.manualAudioSync == 0L)
        check(withoutDonor.manualSubSync == 0L)
        check(withoutDonor.keepBetterAudio)
        check(withoutDonor.removeNewSubs)
    }

    test("in-place edit couples with output controls and donor availability") {
        val overview = ManualMuxOverview()
        val components = overview.allComponents()
        val textFields = components.filterIsInstance<TextField>()
        val checkboxes = components.filterIsInstance<Checkbox>().associateBy { it.label }

        val targetField = textFields.single { it.label == "Target Folder" }
        val donorField = textFields.single { it.label == "Donor Folder (Optional)" }
        val outDirField = textFields.single { it.label == "Output Directory" }
        val outNameField = textFields.single { it.label == "Output Name Template" }
        val explicitOutputField = textFields.single { it.label == "Explicit Output File (-o, Optional)" }
        val inPlaceCheckbox = checkboxes.getValue("In-place metadata edit")
        val overwriteCheckbox = checkboxes.getValue("Overwrite existing outputs")

        targetField.value = "/media/Show"
        overwriteCheckbox.value = true

        // Enabling in-place disables output controls and clears them from the built request
        inPlaceCheckbox.value = true
        check(!outDirField.isEnabled)
        check(!outNameField.isEnabled)
        check(!explicitOutputField.isEnabled)
        check(!overwriteCheckbox.isEnabled)

        val inPlaceReq = overview.buildRequest().getOrThrow()
        check(inPlaceReq.inPlace)
        check(inPlaceReq.outDir == null)
        check(inPlaceReq.outName == null)
        check(inPlaceReq.outputFile == null)
        check(!inPlaceReq.overwrite)

        // Setting a donor disables & unchecks in-place and re-enables output controls
        donorField.value = "/media/Donor"
        check(!inPlaceCheckbox.value)
        check(!inPlaceCheckbox.isEnabled)
        check(outDirField.isEnabled)
        check(outNameField.isEnabled)
        check(explicitOutputField.isEnabled)
        check(overwriteCheckbox.isEnabled)

        // Clearing donor re-enables in-place checkbox
        donorField.value = ""
        check(inPlaceCheckbox.isEnabled)
    }

    test("preview panel renders SingleSuccess with badges, track diffs, dropped tracks, attachments, and warnings") {
        val panel = MuxPreviewPanel()
        val plan = MuxPlanDto(
            mode = "remux",
            target = "/media/Show/ep01.mkv",
            donor = "/media/Donor/ep01.mkv",
            output = "/media/Show/premux/Show - 01.mkv",
            willOverwrite = true,
            mkvTitle = "Show - 01",
            chapterSource = "target",
            episode = "01",
            tracks = listOf(
                TrackPlanDto(
                    source = "target",
                    sourceFile = "/media/Show/ep01.mkv",
                    kind = "audio",
                    index = 1,
                    mkvmergeId = 1,
                    relativeIndex = 0,
                    codec = "FLAC",
                    channels = "2.0",
                    originalLanguage = "jpn",
                    finalLanguage = "ja",
                    originalTitle = "Japanese",
                    finalTitle = "Japanese 2.0",
                    originalDefault = false,
                    finalDefault = true,
                    originalForced = false,
                    finalForced = false,
                    originalHearingImpaired = false,
                    finalHearingImpaired = false,
                    syncMs = 100,
                ),
                TrackPlanDto(
                    source = "donor",
                    sourceFile = "/media/Donor/ep01.mkv",
                    kind = "subtitle",
                    index = 2,
                    mkvmergeId = 2,
                    relativeIndex = 0,
                    codec = "ASS",
                    originalLanguage = "eng",
                    finalLanguage = "en",
                    originalTitle = null,
                    finalTitle = "English (Signs)",
                    originalDefault = true,
                    finalDefault = false,
                    originalForced = false,
                    finalForced = true,
                    originalHearingImpaired = false,
                    finalHearingImpaired = true,
                    willRestyle = true,
                ),
            ),
            droppedTracks = listOf(
                TrackPlanDto(
                    source = "target",
                    sourceFile = "/media/Show/ep01.mkv",
                    kind = "subtitle",
                    index = 3,
                    mkvmergeId = 3,
                    relativeIndex = 1,
                    codec = "ASS",
                    originalLanguage = "spa",
                    finalLanguage = "es",
                    originalTitle = "Spanish",
                    finalTitle = "Spanish",
                    originalDefault = false,
                    finalDefault = false,
                    originalForced = false,
                    finalForced = false,
                    originalHearingImpaired = false,
                    finalHearingImpaired = false,
                ),
            ),
            attachments = listOf(
                AttachmentPlanDto("target", "/media/Show/ep01.mkv", keepContainerAttachments = true, containerAttachmentCount = 4),
                AttachmentPlanDto("donor", "/media/Donor/ep01.mkv", keepContainerAttachments = false, containerAttachmentCount = 2),
            ),
            warnings = listOf("Font fallback used for Signs"),
        )

        panel.showResult(ManualMuxDryRunResult.SingleSuccess(plan))

        val components = panel.allComponents()
        val badges = components.filterIsInstance<Badge>().map { it.text }
        check("Dry Run OK" in badges)
        check("Remux" in badges)
        check("Will Overwrite" in badges)
        check("1 warning(s)" in badges)

        val texts = components.map { it.element.text }
        check(texts.any { it.contains("Attachments: target: 4 attachments (keep) | donor: 2 attachments (drop)") })
        check(texts.any { it == "Warning: Font fallback used for Signs" })
        check(texts.any { it == "Kept Tracks (2)" })

        val grids = components.filterIsInstance<Grid<*>>()
        check(grids.size == 2)
        val keptGrid = grids[0]
        check(keptGrid._size() == 2)

        val audioRow = keptGrid._getFormattedRow(0)
        check("jpn -> ja" in audioRow)
        check("Japanese -> Japanese 2.0" in audioRow)
        check("+D" in audioRow)
        check("+100ms" in audioRow)

        val subRow = keptGrid._getFormattedRow(1)
        check("eng -> en" in subRow)
        check("(none) -> English (Signs)" in subRow)
        check("-D, +F, +HI" in subRow)
        check("Yes" in subRow)

        val droppedDetails = components.filterIsInstance<Details>().single { it.summaryText == "Dropped Tracks (1)" }
        val droppedGrid = droppedDetails.allComponents().filterIsInstance<Grid<*>>().single()
        check(droppedGrid._size() == 1)
        check("Spanish" in droppedGrid._getFormattedRow(0))
    }

    test("preview panel renders BatchSuccess summary badges, plan grid, and auto-selects first match") {
        val panel = MuxPreviewPanel()
        val plan1 = samplePlan(episode = "01", target = "/media/Show/ep01.mkv", output = "/media/Show/premux/Show - 01.mkv")
        val plan2 = samplePlan(episode = "02", target = "/media/Show/ep02.mkv", output = "/media/Show/premux/Show - 02.mkv", willOverwrite = true)
        val preflight = BatchPreflightDto(
            matches = listOf(
                BatchMatchDto(EpisodeKeyDto(1, label = "01"), plan1.target, plan1.donor),
                BatchMatchDto(EpisodeKeyDto(2, label = "02"), plan2.target, plan2.donor),
            ),
            skipped = listOf("/media/Show/NCOP.mkv"),
            unusedDonors = listOf("/media/Donor/ep03.mkv"),
            plans = listOf(plan1, plan2),
        )

        panel.showResult(ManualMuxDryRunResult.BatchSuccess(preflight))

        val components = panel.allComponents()
        val badges = components.filterIsInstance<Badge>().map { it.text }
        check("Dry Run OK" in badges)
        check("2 match(es)" in badges)
        check("1 overwrite(s)" in badges)
        check("1 skipped" in badges)
        check("1 unused donor(s)" in badges)

        @Suppress("UNCHECKED_CAST")
        val batchGrid = components.filterIsInstance<Grid<*>>().first() as Grid<MuxPlanDto>
        check(batchGrid._size() == 2)
        check(batchGrid.selectedItems == setOf(plan1))

        val texts = panel.allComponents().map { it.element.text }
        check(texts.any { it == "Episode Plan: Show - 01.mkv" })

        // Selecting the second match updates the rendered episode track plan
        batchGrid.select(plan2)
        val updatedTexts = panel.allComponents().map { it.element.text }
        check(updatedTexts.any { it == "Episode Plan: Show - 02.mkv" })
    }

    test("preview panel renders ValidationFailure with diagnostics and available batch plans") {
        val panel = MuxPreviewPanel()
        val plan1 = samplePlan(episode = "01", target = "/media/Show/ep01.mkv", output = "/media/Show/premux/Show - 01.mkv")
        val preflight = BatchPreflightDto(
            matches = listOf(BatchMatchDto(EpisodeKeyDto(1, label = "01"), plan1.target, plan1.donor)),
            unmatchedTargets = listOf("/media/Show/ep05.mkv"),
            outputCollisions = listOf("/media/Show/premux/Show - 01.mkv"),
            plans = listOf(plan1),
        )

        panel.showResult(
            ManualMuxDryRunResult.ValidationFailure(
                code = "OUTPUT_COLLISION",
                message = "One or more outputs already exist.",
                preflight = preflight,
            )
        )

        val components = panel.allComponents()
        val badges = components.filterIsInstance<Badge>().map { it.text }
        check("OUTPUT_COLLISION" in badges)

        val texts = components.map { it.element.text }
        check(texts.any { it == "One or more outputs already exist." })

        val detailsBySummary = components.filterIsInstance<Details>().associateBy { it.summaryText }
        val collisions = detailsBySummary.getValue("Output Collisions (1)")
        val unmatched = detailsBySummary.getValue("Unmatched Targets (1)")
        check(collisions.isOpened)
        check(unmatched.isOpened)
        check(collisions.allComponents().any { it.element.text == "/media/Show/premux/Show - 01.mkv" })
        check(unmatched.allComponents().any { it.element.text == "/media/Show/ep05.mkv" })

        val batchGrid = components.filterIsInstance<Grid<*>>().first()
        check(batchGrid._size() == 1)
        check(texts.any { it == "Episode Plan: Show - 01.mkv" })
    }

    test("presets, target/donor swap, and associated media pre-fill work cleanly") {
        val media = Media(
            GUID = "guid-1",
            name = "Frieren",
            nameJP = "Sousou no Frieren",
            nameEN = "Frieren: Beyond Journey's End",
            synopsisEN = "",
            synopsisDE = "",
            thumbID = "",
        )
        val overview = ManualMuxOverview(initialMedia = media)
        val components = overview.allComponents()
        val textFields = components.filterIsInstance<TextField>().associateBy { it.label }
        val buttons = components.filterIsInstance<Button>().associateBy { it.text }

        check(textFields.getValue("Show Name Override").value == "Frieren: Beyond Journey's End")

        textFields.getValue("Target Folder").value = "/media/A"
        textFields.getValue("Donor Folder (Optional)").value = "/media/B"
        buttons.getValue("Swap Target / Donor").click()
        check(textFields.getValue("Target Folder").value == "/media/B")
        check(textFields.getValue("Donor Folder (Optional)").value == "/media/A")

        buttons.getValue("Standard Merge").click()
        val merged = overview.buildRequest().getOrThrow()
        check(merged.processing.fillAudioOfPrevious)
        check(merged.processing.keepSubsMissingLanguages)
        check(merged.processing.restyleSubs)
        check(merged.processing.fixTagging)
        check(merged.processing.normalizeTrackNames)

        textFields.getValue("Donor Folder (Optional)").value = ""
        buttons.getValue("In-Place Metadata Fix").click()
        val inPlace = overview.buildRequest().getOrThrow()
        check(inPlace.inPlace)
        check(inPlace.processing.fixTagging && inPlace.processing.normalizeTrackNames)
        check(!inPlace.processing.restyleSubs && !inPlace.processing.removeUnnecessary)

        buttons.getValue("Reset Options").click()
        val reset = overview.buildRequest().getOrThrow()
        check(!reset.inPlace && !reset.processing.fixTagging && !reset.processing.normalizeTrackNames)
    }

    test("dry-run preview is collapsible and auto-collapses when execution starts") {
        val overview = ManualMuxOverview()
        val previewDetails = overview.allComponents()
            .filterIsInstance<Details>()
            .single { it.summary?.element?.text == "Dry-Run Preview" }

        check(previewDetails.isOpened)
        check(previewDetails.allComponents().any { it is MuxPreviewPanel })

        val job1Start = MuxJobSnapshot(
            id = "job-1",
            mode = ManualMuxMode.BATCH,
            targetLabel = "Show",
            status = MuxJobStatus.RUNNING,
            total = 2,
            completed = 0,
        )
        overview.renderJobSnapshot(job1Start)
        check(!previewDetails.isOpened)

        // Manually re-opening while the same job progresses should not snap it closed again
        previewDetails.isOpened = true
        overview.renderJobSnapshot(job1Start.copy(completed = 1, currentEpisode = "02"))
        check(previewDetails.isOpened)

        // Starting a new job collapses it again
        overview.renderJobSnapshot(job1Start.copy(id = "job-2", completed = 0, currentEpisode = "01"))
        check(!previewDetails.isOpened)
    }

    test("auto-sync toggle is mutually exclusive with manual sync fields and preview panel renders sync diagnostics") {
        val form = MuxOptionsForm(onChange = {})
        val checkboxes = form.allComponents().filterIsInstance<Checkbox>().associateBy { it.label }
        val integerFields = form.allComponents().filterIsInstance<IntegerField>().associateBy { it.label }
        val autoSyncField = checkboxes.getValue("Auto-Sync (Known Offsets)")
        val audioSyncField = integerFields.getValue("Audio Sync (ms)")
        val subSyncField = integerFields.getValue("Sub Sync (ms)")

        form.setHasDonor(false)
        check(!autoSyncField.isEnabled && !audioSyncField.isEnabled && !subSyncField.isEnabled)

        form.setHasDonor(true)
        check(autoSyncField.isEnabled && audioSyncField.isEnabled && subSyncField.isEnabled)
        audioSyncField.value = 150
        subSyncField.value = -50
        autoSyncField.value = true
        check(form.current().processing.autoSync)
        check(form.current().processing.manualAudioSync == 0L && form.current().processing.manualSubSync == 0L)
        check(!audioSyncField.isEnabled && !subSyncField.isEnabled)

        // Clearing donor strips autoSync from effectiveProcessing() even if it was previously toggled on.
        form.setHasDonor(false)
        check(!form.effectiveProcessing().autoSync)
        form.setHasDonor(true)

        form.applyManualSync(-1001, -1001)
        check(!form.current().processing.autoSync)
        check(form.current().processing.manualAudioSync == -1001L && form.current().processing.manualSubSync == -1001L)
        check(audioSyncField.isEnabled && subSyncField.isEnabled)

        var previewTriggeredFor: MuxPlanDto? = null
        val panel = MuxPreviewPanel(onPreviewPlan = { previewTriggeredFor = it })
        val syncedPlan = samplePlan(
            episode = "01",
            target = "/media/Show/ep01.mkv",
            output = "/media/Show/premux/Show - 01.mkv",
        ).copy(
            sync = SyncPlanDto(
                mode = "auto",
                status = "matched",
                syncedSource = "donor",
                referenceAudioIndex = 1,
                referenceAudioLanguage = "ja",
                syncedAudioIndex = 3,
                syncedAudioLanguage = "ja",
                measuredMs = -5064.0,
                measuredFrames = -121.42,
                standardScore = 17.59,
                nearestKnownFrames = -122,
                nearestKnownLabel = "Crunchyroll Amazon intro",
                deviationFrames = 0.58,
                appliedFrames = -122,
                appliedAudioMs = -5088,
                appliedSubMs = -5088,
            ),
        )
        panel.showResult(ManualMuxDryRunResult.SingleSuccess(syncedPlan))
        val previewBtn = panel.allComponents().filterIsInstance<Button>().single { it.text == "Preview Output" }
        previewBtn.click()
        check(previewTriggeredFor == syncedPlan)
        check(panel.allComponents().any { it.element.text.contains("Crunchyroll Amazon intro") })

        // Preview Output is also available for single-file plans without a donor.
        val singleFilePlan = samplePlan("01", "/media/Show/ep01.mkv", "/media/Show/premux/Show - 01.mkv").copy(donor = null)
        panel.showResult(ManualMuxDryRunResult.SingleSuccess(singleFilePlan))
        check(panel.allComponents().filterIsInstance<Button>().any { it.text == "Preview Output" })

        val rejectedPreflight = BatchPreflightDto(
            syncFailures = listOf("/media/Show/ep02.mkv"),
            plans = listOf(
                samplePlan("02", "/media/Show/ep02.mkv", "/media/Show/premux/Show - 02.mkv").copy(
                    sync = SyncPlanDto(
                        mode = "auto",
                        status = "rejected",
                        syncedSource = "donor",
                        measuredMs = 2784.0,
                        measuredFrames = 66.75,
                        standardScore = 24.0,
                        nearestKnownFrames = 72,
                        nearestKnownLabel = "3-second intro / lead-in",
                        deviationFrames = 5.25,
                        reason = "deviation 5.25 frames exceeds tolerance 1.00",
                    ),
                ),
            ),
        )
        panel.showResult(ManualMuxDryRunResult.ValidationFailure("BatchValidationError", "auto-sync rejected", rejectedPreflight))
        check(panel.allComponents().filterIsInstance<Details>().any { it.summaryText == "Auto-Sync Failures (1)" })
    }

    test("preview dialog binds video DownloadHandler to non-inert video element and parses HTTP byte ranges") {
        check(parseByteRange("bytes=0-99", 1000L) == 0L..99L)
        check(parseByteRange("bytes=500-", 1000L) == 500L..999L)
        check(parseByteRange("bytes=-200", 1000L) == 800L..999L)
        check(parseByteRange("bytes=0-9999", 1000L) == 0L..999L)
        check(parseByteRange("bytes=1000-", 1000L) == null)
        check(parseByteRange("bytes=200-100", 1000L) == null)
        check(parseByteRange("items=0-10", 1000L) == null)

        val plan = samplePlan("01", "/media/Show/ep01.mkv", "/media/Show/premux/Show - 01.mkv")
        val dialog = MuxPreviewDialog(plan = plan, processing = ProcessingOptions())
        dialog.open()
        MockVaadin.clientRoundtrip()
        check(dialog.isAttached)

        val tempMp4 = File.createTempFile("mux-preview-test-", ".mp4").apply { writeBytes(ByteArray(128)) }
        try {
            val videoTrack = TrackPlanDto(
                source = "target",
                sourceFile = plan.target,
                kind = "video",
                index = 0,
                mkvmergeId = 0,
                relativeIndex = 0,
                codec = "hevc",
                originalLanguage = "ja",
                finalLanguage = "ja",
                originalDefault = true,
                finalDefault = true,
                originalForced = false,
                finalForced = false,
                originalHearingImpaired = false,
                finalHearingImpaired = false,
            )
            val audioTrack = videoTrack.copy(kind = "audio", index = 1, mkvmergeId = 1, codec = "opus")
            dialog.showPreviewVideo(
                MuxPreviewRunResult.Success(
                    preview = MuxPreviewDto(
                        output = tempMp4.absolutePath,
                        target = plan.target,
                        donor = plan.donor,
                        startSeconds = 120.0,
                        durationSeconds = 15.0,
                        video = videoTrack,
                        audio = audioTrack,
                        audioSyncMs = 0,
                        subSyncMs = 0,
                        burnedSubtitles = false,
                        restyledSubtitles = false,
                    ),
                    outputFile = tempMp4,
                )
            )

            fun findVideo(el: com.vaadin.flow.dom.Element): com.vaadin.flow.dom.Element? {
                if (el.isTextNode) return null
                if (el.tag == "video") return el
                for (i in 0 until el.childCount) {
                    findVideo(el.getChild(i))?.let { return it }
                }
                return null
            }

            val videoEl = requireNotNull(dialog.allComponents().firstNotNullOfOrNull { findVideo(it.element) })
            val src = requireNotNull(videoEl.getAttribute("src"))
            check(src.startsWith("VAADIN/dynamic/resource/") && src.endsWith(".mp4"))

            val registered = VaadinSession.getCurrent().resourceRegistry.getResource(URI(src)).orElseThrow()
            check(registered is StreamResourceRegistry.ElementStreamResource)
            val ownerNode = registered.owner.node
            check(registered.owner == videoEl)
            check(ownerNode.isAttached && ownerNode.isVisible && !ownerNode.isInert)
        } finally {
            dialog.close()
            tempMp4.delete()
        }
    }

    test("preview panel updates loading progress bar and label on preflight events") {
        val panel = MuxPreviewPanel()
        panel.showLoading()
        val bar = panel.allComponents().filterIsInstance<ProgressBar>().single()
        check(bar.isIndeterminate)

        panel.updateLoadingProgress(MuxProgressEvent(event = "preflight_start", total = 4))
        check(!bar.isIndeterminate && bar.value == 0.0)
        check(panel.allComponents().any { it.element.text.contains("Planning 0 / 4") })

        panel.updateLoadingProgress(MuxProgressEvent(event = "preflight_episode_start", index = 2, total = 4, episode = "02"))
        check(!bar.isIndeterminate && bar.value == 0.25)
        check(panel.allComponents().any { it.element.text.contains("Analyzing episode 2 / 4 (02)") })

        panel.updateLoadingProgress(
            MuxProgressEvent(event = "preflight_episode_done", index = 2, total = 4, episode = "02", syncStatus = "matched")
        )
        check(!bar.isIndeterminate && bar.value == 0.5)
        check(panel.allComponents().any { it.element.text.contains("Planned 2 / 4 (02 · sync: matched)") })
    }

    test("preview panel and dialog support per-episode sync overrides in batch mode") {
        var previewed: MuxPlanDto? = null
        var removedKey: String? = null
        val panel = MuxPreviewPanel(
            onPreviewPlan = { previewed = it },
            onRemoveOverride = { removedKey = it },
        )
        val okPlan = samplePlan("01", "/media/Show/ep01.mkv", "/media/Show/premux/Show - 01.mkv")
        val rejectedPlan = samplePlan("04", "/media/Show/ep04.mkv", "/media/Show/premux/Show - 04.mkv").copy(
            sync = SyncPlanDto(
                mode = "auto",
                status = "rejected",
                syncedSource = "donor",
                measuredMs = -1128.0,
                measuredFrames = -27.05,
                standardScore = 30.3,
                reason = "deviation exceeds tolerance",
            ),
        )
        val failedPreflight = BatchPreflightDto(
            matches = listOf(
                BatchMatchDto(EpisodeKeyDto(1, label = "01"), okPlan.target, okPlan.donor),
                BatchMatchDto(EpisodeKeyDto(4, label = "04"), rejectedPlan.target, rejectedPlan.donor),
            ),
            syncFailures = listOf(rejectedPlan.target),
            plans = listOf(okPlan, rejectedPlan),
        )

        panel.showResult(ManualMuxDryRunResult.ValidationFailure("BatchValidationError", "auto-sync rejected", failedPreflight))
        // Auto-selects the rejected episode and exposes a direct Preview Ep 04 button in Auto-Sync Failures.
        check(panel.allComponents().any { it.element.text == "Episode Plan: Show - 04.mkv" })
        panel.allComponents().filterIsInstance<Button>().single { it.text == "Preview Ep 04" }.click()
        check(previewed == rejectedPlan)

        // Dialog in batch mode offers "Apply to Ep 04" pre-filled with measuredMs (-1128) and "Apply to All Episodes".
        var appliedEp: Pair<Int, Int>? = null
        val dialog = MuxPreviewDialog(
            plan = rejectedPlan,
            processing = ProcessingOptions(autoSync = true),
            episodeLabel = "04",
            onApplyEpisodeSync = { a, s -> appliedEp = a to s },
            onApplyManualSync = { _, _ -> },
        )
        dialog.open()
        MockVaadin.clientRoundtrip()
        val applyEpBtn = dialog.allComponents().filterIsInstance<Button>().single { it.text == "Apply to Ep 04" }
        check(dialog.allComponents().filterIsInstance<Button>().any { it.text == "Apply to All Episodes" })
        applyEpBtn.click()
        check(appliedEp == (-1128 to -1128))

        // After override is applied, panel renders override chip bar and Sync column override label.
        val resolvedPreflight = failedPreflight.copy(
            syncFailures = emptyList(),
            plans = listOf(
                okPlan,
                rejectedPlan.copy(
                    sync = SyncPlanDto(mode = "manual", status = "manual", syncedSource = "donor", appliedAudioMs = -1128, appliedSubMs = -1128),
                ),
            ),
        )
        val overrides = mapOf("04" to EpisodeSyncOverride(-1128, -1128))
        panel.showResult(ManualMuxDryRunResult.BatchSuccess(resolvedPreflight), overrides)
        val grid = panel.allComponents().filterIsInstance<Grid<*>>().first()
        check("Override (-1128ms)" in grid._getFormattedRow(1))
        val removeChip = panel.allComponents().filterIsInstance<Button>().single { it.text == "Ep 04: -1128ms ×" }
        removeChip.click()
        check(removedKey == "04")
    }
})

private fun samplePlan(
    episode: String,
    target: String,
    output: String,
    willOverwrite: Boolean = false,
): MuxPlanDto = MuxPlanDto(
    mode = "remux",
    target = target,
    donor = "/media/Donor/ep$episode.mkv",
    output = output,
    willOverwrite = willOverwrite,
    chapterSource = "target",
    episode = episode,
    tracks = listOf(
        TrackPlanDto(
            source = "target",
            sourceFile = target,
            kind = "video",
            index = 0,
            mkvmergeId = 0,
            relativeIndex = 0,
            codec = "HEVC",
            originalLanguage = "und",
            finalLanguage = "und",
            originalDefault = true,
            finalDefault = true,
            originalForced = false,
            finalForced = false,
            originalHearingImpaired = false,
            finalHearingImpaired = false,
        )
    ),
)

private fun Component.allComponents(): List<Component> =
    listOf(this) + children.toList().flatMap { it.allComponents() }

private fun Component.isEffectivelyVisible(): Boolean {
    var current: Component? = this
    while (current != null) {
        if (!current.isVisible) return false
        current = current.parent.orElse(null)
    }
    return true
}
