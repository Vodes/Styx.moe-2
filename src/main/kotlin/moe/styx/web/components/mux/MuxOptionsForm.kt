package moe.styx.web.components.mux

import com.github.mvysny.karibudsl.v10.*
import com.vaadin.flow.component.checkbox.Checkbox
import com.vaadin.flow.component.html.Span
import com.vaadin.flow.component.orderedlayout.FlexComponent
import com.vaadin.flow.component.textfield.IntegerField
import com.vaadin.flow.component.textfield.TextField
import com.vaadin.flow.data.value.ValueChangeMode
import com.vaadin.flow.theme.lumo.LumoUtility
import moe.styx.common.data.ProcessingOptions

data class MuxOptionsState(
    val processing: ProcessingOptions = ProcessingOptions(removeUnnecessary = false, fixTagging = false),
    val treatEnmAsEnglish: Boolean = true,
    val supplementalInfo: String = "",
    val donorSupplementalInfo: String = "",
)

class MuxOptionsForm(
    initial: MuxOptionsState = MuxOptionsState(),
    private val onChange: (MuxOptionsState) -> Unit,
) : KComposite() {
    private var state: MuxOptionsState = run {
        val base = if (initial.processing.keepAudioOfPrevious) {
            initial.processing.copy(fillAudioOfPrevious = false)
        } else {
            initial.processing
        }
        val normalized = if (base.autoSync) base.copy(manualAudioSync = 0, manualSubSync = 0) else base
        initial.copy(processing = normalized)
    }

    private var hasDonor: Boolean = false
    private var suppressEvents: Boolean = false

    private lateinit var donorHint: Span
    private lateinit var keepVideoField: Checkbox
    private lateinit var keepAudioField: Checkbox
    private lateinit var fillAudioField: Checkbox
    private lateinit var bestAudioField: Checkbox
    private lateinit var discardTargetSubsField: Checkbox
    private lateinit var keepSubsField: Checkbox
    private lateinit var keepMissingSubsField: Checkbox
    private lateinit var keepNonEnglishField: Checkbox
    private lateinit var preferDonorSubsField: TextField
    private lateinit var removeUnnecessaryField: Checkbox
    private lateinit var restyleSubsField: Checkbox
    private lateinit var fixTaggingField: Checkbox
    private lateinit var normalizeTrackNamesField: Checkbox
    private lateinit var treatEnmField: Checkbox
    private lateinit var autoSyncField: Checkbox
    private lateinit var audioSyncField: IntegerField
    private lateinit var subSyncField: IntegerField
    private lateinit var donorSupplementalField: TextField

    fun current(): MuxOptionsState = state

    private fun refreshSyncFieldStates() {
        val manualEnabled = hasDonor && !state.processing.autoSync
        audioSyncField.isEnabled = manualEnabled
        subSyncField.isEnabled = manualEnabled
    }

    fun applyManualSync(audioMs: Int, subMs: Int) {
        state = state.copy(
            processing = state.processing.copy(
                autoSync = false,
                manualAudioSync = audioMs.toLong(),
                manualSubSync = subMs.toLong(),
            ),
        )
        suppressEvents = true
        try {
            autoSyncField.value = false
            audioSyncField.value = audioMs
            subSyncField.value = subMs
            refreshSyncFieldStates()
        } finally {
            suppressEvents = false
        }
        onChange(state)
    }

    fun setHasDonor(enabled: Boolean) {
        hasDonor = enabled
        donorHint.text = if (enabled) {
            "Donor selected — donor track and sync options are active."
        } else {
            "No donor selected — donor track and sync options are disabled."
        }
        val donorControls = listOf(
            keepVideoField,
            keepAudioField,
            fillAudioField,
            keepSubsField,
            keepMissingSubsField,
            keepNonEnglishField,
            preferDonorSubsField,
            autoSyncField,
            donorSupplementalField,
        )
        donorControls.forEach { it.isEnabled = enabled }
        refreshSyncFieldStates()
    }

    fun applyProcessingPreset(preset: ProcessingOptions, treatEnmAsEnglish: Boolean = state.treatEnmAsEnglish) {
        val base = if (preset.keepAudioOfPrevious) preset.copy(fillAudioOfPrevious = false) else preset
        val normalized = if (base.autoSync) base.copy(manualAudioSync = 0, manualSubSync = 0) else base
        state = state.copy(processing = normalized, treatEnmAsEnglish = treatEnmAsEnglish)
        suppressEvents = true
        try {
            keepVideoField.value = normalized.keepVideoOfPrevious
            keepAudioField.value = normalized.keepAudioOfPrevious
            fillAudioField.value = normalized.fillAudioOfPrevious
            bestAudioField.value = normalized.keepBetterAudio
            discardTargetSubsField.value = normalized.removeNewSubs
            keepSubsField.value = normalized.keepSubsOfPrevious
            keepMissingSubsField.value = normalized.keepSubsMissingLanguages
            keepNonEnglishField.value = normalized.keepNonEnglish
            preferDonorSubsField.value = normalized.preferPreviousSubLanguages
            removeUnnecessaryField.value = normalized.removeUnnecessary
            restyleSubsField.value = normalized.restyleSubs
            fixTaggingField.value = normalized.fixTagging
            normalizeTrackNamesField.value = normalized.normalizeTrackNames
            treatEnmField.value = treatEnmAsEnglish
            autoSyncField.value = normalized.autoSync
            audioSyncField.value = normalized.manualAudioSync.toInt()
            subSyncField.value = normalized.manualSubSync.toInt()
            refreshSyncFieldStates()
        } finally {
            suppressEvents = false
        }
        onChange(state)
    }

    private fun update(transform: (MuxOptionsState) -> MuxOptionsState) {
        if (suppressEvents) return
        state = transform(state)
        onChange(state)
    }

    private fun updateProcessing(transform: (ProcessingOptions) -> ProcessingOptions) {
        update { it.copy(processing = transform(it.processing)) }
    }

    val root = ui {
        val current = state
        val options = current.processing

        verticalLayout(false) {
            setWidthFull()
            addClassNames(LumoUtility.Gap.MEDIUM)

            flexLayout {
                setWidthFull()
                addClassNames(LumoUtility.Gap.LARGE, "flex-container")
                style.set("flex-wrap", "wrap")

                verticalLayout(false) {
                    minWidth = "300px"
                    style.set("flex", "1 1 320px")
                    addClassNames(
                        LumoUtility.Padding.MEDIUM,
                        LumoUtility.Border.ALL,
                        LumoUtility.BorderColor.CONTRAST_20,
                        LumoUtility.BorderRadius.MEDIUM
                    )

                    h4("Donor Policies")
                    donorHint = span("No donor selected — donor track and sync options are disabled.") {
                        addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY)
                    }

                    keepVideoField = checkBox("Keep Video") {
                        value = options.keepVideoOfPrevious
                        setTooltipText("Use donor video instead of target video")
                        addValueChangeListener { updateProcessing { p -> p.copy(keepVideoOfPrevious = it.value) } }
                    }
                    keepAudioField = checkBox("Keep all donor audio") {
                        value = options.keepAudioOfPrevious
                        setTooltipText("Append every audio track from the donor file")
                        addValueChangeListener {
                            if (suppressEvents) return@addValueChangeListener
                            updateProcessing { p ->
                                p.copy(
                                    keepAudioOfPrevious = it.value,
                                    fillAudioOfPrevious = if (it.value) false else p.fillAudioOfPrevious,
                                )
                            }
                            if (it.value) fillAudioField.value = false
                        }
                    }
                    fillAudioField = checkBox("Fill missing audio languages") {
                        value = options.fillAudioOfPrevious && !options.keepAudioOfPrevious
                        setTooltipText("Add missing donor audio languages and their matching signs/forced/CC/SDH subtitles")
                        addValueChangeListener {
                            if (suppressEvents) return@addValueChangeListener
                            updateProcessing { p ->
                                p.copy(
                                    fillAudioOfPrevious = it.value,
                                    keepAudioOfPrevious = if (it.value) false else p.keepAudioOfPrevious,
                                )
                            }
                            if (it.value) keepAudioField.value = false
                        }
                    }
                    keepSubsField = checkBox("Keep all donor subs") {
                        value = options.keepSubsOfPrevious
                        addValueChangeListener { updateProcessing { p -> p.copy(keepSubsOfPrevious = it.value) } }
                    }
                    keepMissingSubsField = checkBox("Keep missing-language subs") {
                        value = options.keepSubsMissingLanguages
                        addValueChangeListener { updateProcessing { p -> p.copy(keepSubsMissingLanguages = it.value) } }
                    }
                    keepNonEnglishField = checkBox("Keep non-english subs") {
                        value = options.keepNonEnglish
                        addValueChangeListener { updateProcessing { p -> p.copy(keepNonEnglish = it.value) } }
                    }
                    preferDonorSubsField = textField("Prefer donor sub languages") {
                        value = options.preferPreviousSubLanguages
                        placeholder = "e.g. de"
                        valueChangeMode = ValueChangeMode.LAZY
                        setTooltipText("Comma-separated subtitle languages where donor full subtitles replace target ones if present")
                        addValueChangeListener { updateProcessing { p -> p.copy(preferPreviousSubLanguages = it.value) } }
                    }

                    autoSyncField = checkBox("Auto-Sync (Known Offsets)") {
                        value = options.autoSync
                        setTooltipText("Measure audio offset and snap only to known canonical frame shifts")
                        addValueChangeListener { event ->
                            if (suppressEvents) return@addValueChangeListener
                            val enabled = event.value
                            if (enabled) {
                                suppressEvents = true
                                try {
                                    audioSyncField.value = 0
                                    subSyncField.value = 0
                                } finally {
                                    suppressEvents = false
                                }
                            }
                            updateProcessing { p ->
                                p.copy(
                                    autoSync = enabled,
                                    manualAudioSync = if (enabled) 0 else p.manualAudioSync,
                                    manualSubSync = if (enabled) 0 else p.manualSubSync,
                                )
                            }
                            refreshSyncFieldStates()
                        }
                    }

                    horizontalLayout(false) {
                        setWidthFull()
                        defaultVerticalComponentAlignment = FlexComponent.Alignment.END
                        audioSyncField = integerField("Audio Sync (ms)") {
                            value = if (options.autoSync) 0 else options.manualAudioSync.toInt()
                            isStepButtonsVisible = true
                            step = 50
                            valueChangeMode = ValueChangeMode.LAZY
                            setTooltipText("Delay applied only to donor audio")
                            addValueChangeListener { updateProcessing { p -> p.copy(manualAudioSync = (it.value ?: 0).toLong()) } }
                        }
                        subSyncField = integerField("Sub Sync (ms)") {
                            value = if (options.autoSync) 0 else options.manualSubSync.toInt()
                            isStepButtonsVisible = true
                            step = 50
                            valueChangeMode = ValueChangeMode.LAZY
                            setTooltipText("Delay applied only to donor subtitles")
                            addValueChangeListener { updateProcessing { p -> p.copy(manualSubSync = (it.value ?: 0).toLong()) } }
                        }
                    }
                }

                verticalLayout(false) {
                    minWidth = "300px"
                    style.set("flex", "1 1 320px")
                    addClassNames(
                        LumoUtility.Padding.MEDIUM,
                        LumoUtility.Border.ALL,
                        LumoUtility.BorderColor.CONTRAST_20,
                        LumoUtility.BorderRadius.MEDIUM
                    )

                    h4("Filtering & Transforms")
                    bestAudioField = checkBox("Choose better Audio") {
                        value = options.keepBetterAudio
                        setTooltipText("Keep one best Japanese audio candidate (works with or without a donor)")
                        addValueChangeListener { updateProcessing { p -> p.copy(keepBetterAudio = it.value) } }
                    }
                    discardTargetSubsField = checkBox("Discard target subs") {
                        value = options.removeNewSubs
                        setTooltipText("Drop subtitle tracks from the target before donor subtitle policies run")
                        addValueChangeListener { updateProcessing { p -> p.copy(removeNewSubs = it.value) } }
                    }
                    removeUnnecessaryField = checkBox("Remove unnecessary subs/audio") {
                        value = options.removeUnnecessary
                        setTooltipText("Retain only configured audio and subtitle languages")
                        addValueChangeListener { updateProcessing { p -> p.copy(removeUnnecessary = it.value) } }
                    }
                    restyleSubsField = checkBox("Restyle subs") {
                        value = options.restyleSubs
                        setTooltipText("Restyle matching non-CC/SDH ASS subtitle tracks and collect fonts")
                        addValueChangeListener { updateProcessing { p -> p.copy(restyleSubs = it.value) } }
                    }
                    fixTaggingField = checkBox("Fix tagging") {
                        value = options.fixTagging
                        setTooltipText("Strip track/global tags, standardize BCP-47 languages, and set default/forced/HI flags")
                        addValueChangeListener { updateProcessing { p -> p.copy(fixTagging = it.value) } }
                    }
                    normalizeTrackNamesField = checkBox("Normalize track names") {
                        value = options.normalizeTrackNames
                        setTooltipText("Normalize audio and subtitle track titles with language, channels, role, and source")
                        addValueChangeListener { updateProcessing { p -> p.copy(normalizeTrackNames = it.value) } }
                    }
                    treatEnmField = checkBox("Treat enm (Honorifics) as English") {
                        value = current.treatEnmAsEnglish
                        setTooltipText("Treat Middle English (enm) subtitle tracks as English for selection, restyling, and naming")
                        addValueChangeListener { update { s -> s.copy(treatEnmAsEnglish = it.value) } }
                    }
                }
            }

            details("Languages & Source Hints") {
                setWidthFull()
                verticalLayout(false) {
                    setWidthFull()
                    horizontalLayout(false) {
                        setWidthFull()
                        style.set("flex-wrap", "wrap")
                        textField("Audio languages") {
                            value = options.audioLanguages
                            valueChangeMode = ValueChangeMode.LAZY
                            setTooltipText("Comma-separated audio languages kept when 'Remove unnecessary' is enabled")
                            addValueChangeListener { updateProcessing { p -> p.copy(audioLanguages = it.value) } }
                        }
                        textField("Sub languages") {
                            value = options.subLanguages
                            valueChangeMode = ValueChangeMode.LAZY
                            setTooltipText("Comma-separated full subtitle languages kept when 'Remove unnecessary' is enabled")
                            addValueChangeListener { updateProcessing { p -> p.copy(subLanguages = it.value) } }
                        }
                        textField("Restyle languages") {
                            value = options.restyleLanguages
                            valueChangeMode = ValueChangeMode.LAZY
                            setTooltipText("Comma-separated languages whose ASS subtitles will be restyled")
                            addValueChangeListener { updateProcessing { p -> p.copy(restyleLanguages = it.value) } }
                        }
                    }
                    horizontalLayout(false) {
                        setWidthFull()
                        style.set("flex-wrap", "wrap")
                        textField("Target supplemental info") {
                            width = "350px"
                            value = current.supplementalInfo
                            placeholder = "Optional fallback source text (e.g. parent folder name)"
                            valueChangeMode = ValueChangeMode.LAZY
                            addValueChangeListener { update { s -> s.copy(supplementalInfo = it.value) } }
                        }
                        donorSupplementalField = textField("Donor supplemental info") {
                            width = "350px"
                            value = current.donorSupplementalInfo
                            placeholder = "Optional fallback donor source text"
                            valueChangeMode = ValueChangeMode.LAZY
                            addValueChangeListener { update { s -> s.copy(donorSupplementalInfo = it.value) } }
                        }
                    }
                }
            }
        }
    }

    init {
        setHasDonor(false)
    }

    fun effectiveProcessing(): ProcessingOptions {
        val raw = state.processing
        if (hasDonor) return raw
        return raw.copy(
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
}
