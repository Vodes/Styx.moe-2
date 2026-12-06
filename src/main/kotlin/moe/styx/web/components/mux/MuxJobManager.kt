package moe.styx.web.components.mux

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import moe.styx.downloader.muxing.ManualMuxMode
import moe.styx.downloader.muxing.ManualMuxRequest
import moe.styx.downloader.muxing.ManualMuxRunResult
import moe.styx.downloader.muxing.MuxProgressEvent
import moe.styx.downloader.muxing.runManualMux
import java.util.UUID

enum class MuxJobStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

enum class EpisodeRunStatus {
    PENDING,
    RUNNING,
    DONE,
    FAILED,
}

data class EpisodeRunState(
    val episode: String,
    val target: String,
    val output: String? = null,
    val status: EpisodeRunStatus = EpisodeRunStatus.PENDING,
    val error: String? = null,
)

data class MuxJobSnapshot(
    val id: String,
    val mode: ManualMuxMode,
    val targetLabel: String,
    val status: MuxJobStatus,
    val total: Int,
    val completed: Int,
    val currentEpisode: String? = null,
    val episodes: List<EpisodeRunState> = emptyList(),
    val outputs: List<String> = emptyList(),
    val skipped: List<String> = emptyList(),
    val errorMessage: String? = null,
    val logFile: String? = null,
    val logs: List<String> = emptyList(),
)

private const val MAX_LOG_LINES = 500

object MuxJobManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startLock = Any()
    private val _state = MutableStateFlow<MuxJobSnapshot?>(null)
    val state: StateFlow<MuxJobSnapshot?> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    fun isRunning(): Boolean = _state.value?.status == MuxJobStatus.RUNNING

    fun cancelCurrentJob(): Boolean {
        val job = activeJob ?: return false
        if (!job.isActive) return false
        job.cancel()
        return true
    }

    fun startJob(
        request: ManualMuxRequest,
        plannedEpisodes: List<EpisodeRunState> = emptyList(),
        runner: suspend (
            ManualMuxRequest,
            (MuxProgressEvent) -> Unit,
            (String) -> Unit,
        ) -> ManualMuxRunResult = { req, onProgress, onLog ->
            runManualMux(req, onProgress = onProgress, onLog = onLog)
        },
    ): Result<MuxJobSnapshot> {
        val initial = synchronized(startLock) {
            if (_state.value?.status == MuxJobStatus.RUNNING) {
                return Result.failure(IllegalStateException("A manual mux job is already running."))
            }
            val initialTotal = when {
                plannedEpisodes.isNotEmpty() -> plannedEpisodes.size
                request.mode == ManualMuxMode.SINGLE -> 1
                else -> 0
            }
            val jobSnapshot = MuxJobSnapshot(
                id = UUID.randomUUID().toString(),
                mode = request.mode,
                targetLabel = request.targetPath.name.ifBlank { request.targetPath.absolutePath },
                status = MuxJobStatus.RUNNING,
                total = initialTotal,
                completed = 0,
                episodes = plannedEpisodes,
            )
            _state.value = jobSnapshot
            activeJob = scope.launch {
                val result = try {
                    runner(
                        request,
                        { event -> handleProgress(jobSnapshot.id, event) },
                        { line -> appendLog(jobSnapshot.id, line) },
                    )
                } catch (_: kotlinx.coroutines.CancellationException) {
                    ManualMuxRunResult.Cancelled(emptyList())
                } catch (error: Throwable) {
                    ManualMuxRunResult.Failure(message = error.message ?: error::class.simpleName ?: "Unexpected mux error")
                }
                finishJob(jobSnapshot.id, result)
            }
            jobSnapshot
        }
        return Result.success(initial)
    }

    private fun handleProgress(jobId: String, event: MuxProgressEvent) {
        _state.update { current ->
            if (current == null || current.id != jobId) return@update current
            when (event.event) {
                "preflight_start" -> current.copy(
                    total = event.total ?: current.total,
                    currentEpisode = "preflight",
                )

                "preflight_episode_start" -> {
                    val label = event.episode ?: "#${event.index ?: 1}"
                    val total = event.total ?: current.total
                    val suffix = if (total > 1 && event.index != null) " (${event.index}/$total)" else ""
                    current.copy(
                        total = maxOf(current.total, total),
                        currentEpisode = "preflight $label$suffix",
                    )
                }

                "preflight_episode_done" -> current.copy(
                    total = maxOf(current.total, event.total ?: 0),
                )

                "batch_start" -> current.copy(
                    total = event.total ?: current.total,
                    currentEpisode = null,
                )

                "episode_start" -> {
                    val label = event.episode ?: "#${event.index ?: 1}"
                    val updatedEpisodes = updateEpisodeList(current.episodes, label, event.target, event.output, EpisodeRunStatus.RUNNING)
                    current.copy(
                        total = event.total ?: maxOf(current.total, updatedEpisodes.size),
                        currentEpisode = label,
                        episodes = updatedEpisodes,
                    )
                }

                "episode_done" -> {
                    val label = event.episode ?: current.currentEpisode ?: "#${event.index ?: 1}"
                    val updatedEpisodes = updateEpisodeList(current.episodes, label, event.target, event.output, EpisodeRunStatus.DONE)
                    val outputs = if (!event.output.isNullOrBlank() && event.output !in current.outputs) {
                        current.outputs + event.output!!
                    } else {
                        current.outputs
                    }
                    current.copy(
                        total = event.total ?: maxOf(current.total, updatedEpisodes.size),
                        completed = updatedEpisodes.count { it.status == EpisodeRunStatus.DONE },
                        episodes = updatedEpisodes,
                        outputs = outputs,
                    )
                }

                "episode_error" -> {
                    val label = event.episode ?: current.currentEpisode ?: "#${event.index ?: 1}"
                    val updatedEpisodes = updateEpisodeList(
                        current.episodes,
                        label,
                        event.target,
                        event.output,
                        EpisodeRunStatus.FAILED,
                        event.error,
                    )
                    current.copy(
                        episodes = updatedEpisodes,
                        errorMessage = event.error ?: current.errorMessage,
                    )
                }

                "batch_done" -> current.copy(
                    completed = event.total ?: current.total,
                    currentEpisode = null,
                    outputs = event.outputs.ifEmpty { current.outputs },
                )

                else -> current
            }
        }
    }

    private fun updateEpisodeList(
        existing: List<EpisodeRunState>,
        episode: String,
        target: String?,
        output: String?,
        status: EpisodeRunStatus,
        error: String? = null,
    ): List<EpisodeRunState> {
        val index = existing.indexOfFirst { (target != null && it.target == target) || it.episode == episode }
        if (index >= 0) {
            return existing.toMutableList().apply {
                val prev = this[index]
                this[index] = prev.copy(output = output ?: prev.output, status = status, error = error)
            }
        }
        return existing + EpisodeRunState(episode = episode, target = target ?: "", output = output, status = status, error = error)
    }

    private fun appendLog(jobId: String, line: String) {
        _state.update { current ->
            if (current == null || current.id != jobId) return@update current
            current.copy(logs = (current.logs + line).takeLast(MAX_LOG_LINES))
        }
    }

    private fun finishJob(jobId: String, result: ManualMuxRunResult) {
        activeJob = null
        _state.update { current ->
            if (current == null || current.id != jobId) return@update current
            when (result) {
                is ManualMuxRunResult.Success -> current.copy(
                    status = MuxJobStatus.COMPLETED,
                    completed = maxOf(current.completed, result.outputs.size),
                    total = maxOf(current.total, result.outputs.size),
                    currentEpisode = null,
                    episodes = current.episodes.map { ep ->
                        if (ep.status == EpisodeRunStatus.PENDING ||
                            ep.status == EpisodeRunStatus.RUNNING
                        ) ep.copy(status = EpisodeRunStatus.DONE) else ep
                    },
                    outputs = result.outputs.map { it.absolutePath },
                    skipped = result.skipped.map { it.absolutePath },
                    logFile = result.logFile?.absolutePath,
                    logs = result.logs.takeLast(MAX_LOG_LINES).ifEmpty { current.logs },
                )

                is ManualMuxRunResult.Cancelled -> current.copy(
                    status = MuxJobStatus.CANCELLED,
                    currentEpisode = null,
                    episodes = current.episodes.map { ep ->
                        if (ep.status == EpisodeRunStatus.RUNNING) ep.copy(status = EpisodeRunStatus.FAILED, error = "Cancelled") else ep
                    },
                    outputs = result.completedOutputs.map { it.absolutePath }.ifEmpty { current.outputs },
                    errorMessage = "Cancelled by user.",
                    logFile = result.logFile?.absolutePath,
                    logs = result.logs.takeLast(MAX_LOG_LINES).ifEmpty { current.logs },
                )

                is ManualMuxRunResult.Failure -> current.copy(
                    status = MuxJobStatus.FAILED,
                    currentEpisode = null,
                    episodes = current.episodes.map { ep ->
                        if (ep.status ==
                            EpisodeRunStatus.RUNNING
                        ) ep.copy(status = EpisodeRunStatus.FAILED, error = ep.error ?: result.message) else ep
                    },
                    errorMessage = result.message,
                    logFile = result.logFile?.absolutePath,
                    logs = result.logs.takeLast(MAX_LOG_LINES).ifEmpty { current.logs },
                )
            }
        }
    }
}
