package moe.styx.web.components.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.styx.common.extension.readableSize
import moe.styx.downloader.ftp.DEFAULT_FTP_RATE_LIMIT_BYTES_PER_SEC
import moe.styx.downloader.ftp.FTPClient
import moe.styx.downloader.ftp.sanitizeRemoteEntryName
import java.io.File
import java.io.IOException
import java.util.UUID

enum class FileTransferKind {
    FTP_DOWNLOAD,
    LOCAL_COPY,
    LOCAL_MOVE,
    LOCAL_DELETE,
    LOCAL_CLEANUP,
}

enum class FileTransferStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

data class FileTransferSnapshot(
    val id: String,
    val kind: FileTransferKind,
    val title: String,
    val status: FileTransferStatus,
    val phase: String = "",
    val currentItem: String? = null,
    val completedFiles: Int = 0,
    val totalFiles: Int = 0,
    val bytesDone: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val destinationDir: String? = null,
    val primaryResultPath: String? = null,
    val errorMessage: String? = null,
    val logs: List<String> = emptyList(),
)

private const val MAX_TRANSFER_LOGS = 300

private data class PlannedFtpFile(
    val remotePath: String,
    val localTarget: File,
    val size: Long,
)

private class TransferRateTracker(private val minWindowMs: Long = 400L) {
    private var lastTimeMs: Long = System.currentTimeMillis()
    private var lastBytes: Long = 0L
    private var lastSpeedBps: Long = 0L

    fun sample(currentBytes: Long): Long? {
        val now = System.currentTimeMillis()
        val dt = now - lastTimeMs
        if (dt < minWindowMs) return null
        val bps = ((currentBytes - lastBytes) * 1000L) / dt
        lastTimeMs = now
        lastBytes = currentBytes
        lastSpeedBps = bps.coerceAtLeast(0L)
        return lastSpeedBps
    }

    fun currentOrSample(currentBytes: Long): Long = sample(currentBytes) ?: lastSpeedBps
}

object FileTransferJobManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startLock = Any()
    private val _state = MutableStateFlow<FileTransferSnapshot?>(null)
    val state: StateFlow<FileTransferSnapshot?> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    fun isRunning(): Boolean = _state.value?.status == FileTransferStatus.RUNNING

    fun cancelCurrentJob(): Boolean {
        val job = activeJob ?: return false
        if (!job.isActive) return false
        job.cancel()
        return true
    }

    fun clearFinished() {
        synchronized(startLock) {
            if (_state.value?.status != FileTransferStatus.RUNNING) {
                _state.value = null
            }
        }
    }

    fun startLocalCopy(
        allowedRoots: List<ManagedRoot>,
        sources: List<File>,
        destDir: File,
        overwrite: Boolean,
    ): Result<FileTransferSnapshot> = launchTransfer(
        kind = FileTransferKind.LOCAL_COPY,
        title = "Copy ${sources.size} item(s) to ${destDir.name.ifBlank { destDir.absolutePath }}",
        destinationDir = destDir.absolutePath,
    ) { jobId ->
        val rate = TransferRateTracker()
        val outcome = FileManagerOps.copyItems(
            allowedRoots = allowedRoots,
            sources = sources,
            destDir = destDir,
            overwrite = overwrite,
        ) { progress ->
            updateRunning(jobId) {
                it.copy(
                    phase = "Copying files...",
                    currentItem = progress.currentItem,
                    completedFiles = progress.completedFiles,
                    totalFiles = progress.totalFiles,
                    bytesDone = progress.bytesDone,
                    totalBytes = progress.totalBytes,
                    speedBytesPerSec = rate.currentOrSample(progress.bytesDone),
                )
            }
        }.getOrThrow()

        appendLog(jobId, "Copied ${outcome.completedFiles} file(s) (${outcome.bytesTransferred.readableSize()}) to ${destDir.absolutePath}")
        outcome.affectedPaths.firstOrNull()?.absolutePath ?: destDir.absolutePath
    }

    fun startLocalMove(
        allowedRoots: List<ManagedRoot>,
        sources: List<File>,
        destDir: File,
        overwrite: Boolean,
    ): Result<FileTransferSnapshot> = launchTransfer(
        kind = FileTransferKind.LOCAL_MOVE,
        title = "Move ${sources.size} item(s) to ${destDir.name.ifBlank { destDir.absolutePath }}",
        destinationDir = destDir.absolutePath,
    ) { jobId ->
        val rate = TransferRateTracker()
        val outcome = FileManagerOps.moveItems(
            allowedRoots = allowedRoots,
            sources = sources,
            destDir = destDir,
            overwrite = overwrite,
        ) { progress ->
            updateRunning(jobId) {
                it.copy(
                    phase = "Moving files...",
                    currentItem = progress.currentItem,
                    completedFiles = progress.completedFiles,
                    totalFiles = progress.totalFiles,
                    bytesDone = progress.bytesDone,
                    totalBytes = progress.totalBytes,
                    speedBytesPerSec = rate.currentOrSample(progress.bytesDone),
                )
            }
        }.getOrThrow()

        appendLog(jobId, "Moved ${outcome.completedFiles} file(s) (${outcome.bytesTransferred.readableSize()}) to ${destDir.absolutePath}")
        outcome.affectedPaths.firstOrNull()?.absolutePath ?: destDir.absolutePath
    }

    fun startLocalDelete(
        allowedRoots: List<ManagedRoot>,
        targets: List<File>,
    ): Result<FileTransferSnapshot> = launchTransfer(
        kind = FileTransferKind.LOCAL_DELETE,
        title = "Delete ${targets.size} item(s)",
        destinationDir = targets.firstOrNull()?.parentFile?.absolutePath,
    ) { jobId ->
        val outcome = FileManagerOps.deleteItems(
            allowedRoots = allowedRoots,
            targets = targets,
        ) { progress ->
            updateRunning(jobId) {
                it.copy(
                    phase = "Deleting...",
                    currentItem = progress.currentItem,
                    completedFiles = progress.completedFiles,
                    totalFiles = progress.totalFiles,
                    bytesDone = progress.bytesDone,
                    totalBytes = progress.totalBytes,
                )
            }
        }.getOrThrow()

        appendLog(jobId, "Deleted ${outcome.deletedEntries} item(s) (${outcome.freedBytes.readableSize()} freed)")
        targets.firstOrNull()?.parentFile?.absolutePath
    }

    fun startLocalCleanup(
        allowedRoots: List<ManagedRoot>,
        plan: CleanupPlan,
    ): Result<FileTransferSnapshot> = launchTransfer(
        kind = FileTransferKind.LOCAL_CLEANUP,
        title = "Clean Up ${plan.targetDir.name.ifBlank { plan.targetDir.absolutePath }}",
        destinationDir = plan.targetDir.absolutePath,
    ) { jobId ->
        val outcome = FolderCleanupOps.executeCleanupPlan(
            allowedRoots = allowedRoots,
            plan = plan,
            onProgress = { progress ->
                updateRunning(jobId) {
                    it.copy(
                        phase = "Cleaning up folder...",
                        currentItem = progress.currentItem,
                        completedFiles = progress.completedFiles,
                        totalFiles = progress.totalFiles,
                    )
                }
            },
            onLog = { line -> appendLog(jobId, line) },
        ).getOrThrow()

        val summary = buildList {
            if (outcome.deletedJunkFiles > 0) add("deleted ${outcome.deletedJunkFiles} junk file(s)")
            if (outcome.createdDirs > 0) add("created ${outcome.createdDirs} folder(s)")
            if (outcome.movedFiles > 0) add("moved ${outcome.movedFiles} file(s)")
            if (outcome.deletedEmptyDirs > 0) add("removed ${outcome.deletedEmptyDirs} empty folder(s)")
            if (outcome.skippedAtExecution > 0) add("skipped ${outcome.skippedAtExecution} item(s)")
        }.joinToString(", ").ifBlank { "no changes made" }

        appendLog(jobId, "Cleanup finished: $summary")
        plan.targetDir.absolutePath
    }

    fun startFtpDownload(
        connectionString: String,
        selectedNodes: List<FileNode>,
        destinationDir: File,
        allowedRoots: List<ManagedRoot>,
        skipExistingMatchingSize: Boolean = true,
        rateLimitMBps: Double = DEFAULT_FTP_RATE_LIMIT_BYTES_PER_SEC / 1_000_000.0,
        clientFactory: (String) -> FTPClient = { FTPClient.fromConnectionString(it) },
    ): Result<FileTransferSnapshot> {
        if (connectionString.isBlank()) {
            return Result.failure(IllegalStateException("Default FTP connection string is not configured."))
        }
        val dedupedNodes = deduplicateRemoteNodes(selectedNodes.filterNot { it.isPlaceholder })
        if (dedupedNodes.isEmpty()) {
            return Result.failure(IllegalArgumentException("Select at least one remote file or folder to download."))
        }
        runCatching {
            FileManagerOps.requireWithinRoots(allowedRoots, destinationDir)
            require(destinationDir.isDirectory) { "Destination folder does not exist: ${destinationDir.absolutePath}" }
        }.onFailure { return Result.failure(it) }

        val rateLimitBytesPerSec = if (rateLimitMBps > 0.0) rateLimitMBps * 1_000_000.0 else 0.0
        val label = if (dedupedNodes.size == 1) dedupedNodes.first().name else "${dedupedNodes.size} remote items"

        return launchTransfer(
            kind = FileTransferKind.FTP_DOWNLOAD,
            title = "FTP Download: $label -> ${destinationDir.name.ifBlank { destinationDir.absolutePath }}",
            destinationDir = destinationDir.absolutePath,
        ) { jobId ->
            updateRunning(jobId) { it.copy(phase = "Connecting to FTP server...") }
            val ftp = clientFactory(connectionString).connect()
                ?: throw IOException("Could not connect to FTP server.")

            try {
                updateRunning(jobId) { it.copy(phase = "Scanning remote selection...") }
                val plannedFiles = mutableListOf<PlannedFtpFile>()
                val plannedDirs = mutableListOf<File>()

                suspend fun walkRemote(node: FileNode, localTarget: File) {
                    currentCoroutineContext().ensureActive()
                    FileManagerOps.requireWithinRoots(allowedRoots, localTarget)
                    if (!node.isDirectory) {
                        plannedFiles.add(PlannedFtpFile(node.id, localTarget, node.size.coerceAtLeast(0L)))
                        return
                    }
                    plannedDirs.add(localTarget)
                    updateRunning(jobId) { it.copy(phase = "Scanning ${node.name}...") }
                    val children = ftp.listEntries(node.id)
                    for (child in children) {
                        currentCoroutineContext().ensureActive()
                        val safeName = sanitizeRemoteEntryName(child.name)
                            ?: throw IOException("Unsafe remote filename: ${child.name}")
                        walkRemote(child.toFileNode(), File(localTarget, safeName))
                    }
                }

                for (node in dedupedNodes) {
                    val safeName = sanitizeRemoteEntryName(node.name)
                        ?: throw IOException("Unsafe remote entry name: ${node.name}")
                    walkRemote(node, File(destinationDir, safeName))
                }

                plannedDirs.forEach { dir ->
                    FileManagerOps.requireWithinRoots(allowedRoots, dir)
                    if (!dir.exists()) dir.mkdirs()
                }

                val totalFiles = plannedFiles.size
                val totalBytes = plannedFiles.sumOf { it.size }
                appendLog(jobId, "Found $totalFiles file(s) (${totalBytes.readableSize()}) to download into ${destinationDir.absolutePath}")
                updateRunning(jobId) {
                    it.copy(
                        phase = if (totalFiles == 0) "Created empty folder(s)" else "Downloading...",
                        totalFiles = totalFiles,
                        totalBytes = totalBytes,
                    )
                }

                var completedFiles = 0
                var completedBytes = 0L
                val rate = TransferRateTracker()

                for (item in plannedFiles) {
                    currentCoroutineContext().ensureActive()
                    FileManagerOps.requireWithinRoots(allowedRoots, item.localTarget)

                    if (skipExistingMatchingSize &&
                        item.localTarget.isFile &&
                        item.size > 0L &&
                        item.localTarget.length() == item.size
                    ) {
                        completedFiles += 1
                        completedBytes += item.size
                        appendLog(jobId, "Skipped (already exists): ${item.localTarget.name}")
                        updateRunning(jobId) {
                            it.copy(
                                currentItem = item.localTarget.name,
                                completedFiles = completedFiles,
                                bytesDone = completedBytes,
                            )
                        }
                        continue
                    }

                    appendLog(jobId, "Downloading: ${item.localTarget.name} (${item.size.readableSize()})")
                    updateRunning(jobId) {
                        it.copy(
                            phase = "Downloading ${completedFiles + 1}/$totalFiles...",
                            currentItem = item.localTarget.name,
                        )
                    }

                    val downloaded = ftp.downloadFileWithProgress(
                        remotePath = item.remotePath,
                        target = item.localTarget,
                        expectedSize = item.size,
                        rateLimitBytesPerSec = rateLimitBytesPerSec,
                    ) { fileBytes ->
                        val overallBytes = completedBytes + fileBytes
                        rate.sample(overallBytes)?.let { speedBps ->
                            updateRunning(jobId) {
                                it.copy(
                                    currentItem = item.localTarget.name,
                                    bytesDone = overallBytes,
                                    speedBytesPerSec = speedBps,
                                )
                            }
                        }
                    }

                    completedFiles += 1
                    completedBytes += if (item.size > 0L) item.size else downloaded
                    updateRunning(jobId) {
                        it.copy(
                            completedFiles = completedFiles,
                            bytesDone = completedBytes,
                        )
                    }
                }

                appendLog(jobId, "FTP download finished: $completedFiles file(s) (${completedBytes.readableSize()})")
                if (dedupedNodes.size == 1) {
                    val safeName = sanitizeRemoteEntryName(dedupedNodes.first().name)
                    if (safeName != null) File(destinationDir, safeName).absolutePath else destinationDir.absolutePath
                } else {
                    destinationDir.absolutePath
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    ftp.safeDisconnect()
                }
            }
        }
    }

    private fun deduplicateRemoteNodes(nodes: List<FileNode>): List<FileNode> {
        val sorted = nodes.distinctBy { it.id }.sortedBy { it.id.count { c -> c == '/' } }
        val kept = mutableListOf<FileNode>()
        for (node in sorted) {
            val covered = kept.any { parent ->
                parent.isDirectory && (node.id == parent.id || node.id.startsWith("${parent.id.trimEnd('/')}/"))
            }
            if (!covered) kept.add(node)
        }
        return kept
    }

    private fun launchTransfer(
        kind: FileTransferKind,
        title: String,
        destinationDir: String?,
        block: suspend (jobId: String) -> String?,
    ): Result<FileTransferSnapshot> {
        val initial = synchronized(startLock) {
            if (_state.value?.status == FileTransferStatus.RUNNING) {
                return Result.failure(IllegalStateException("Another file transfer is already running."))
            }
            val jobId = UUID.randomUUID().toString()
            val snapshot = FileTransferSnapshot(
                id = jobId,
                kind = kind,
                title = title,
                status = FileTransferStatus.RUNNING,
                phase = "Starting...",
                destinationDir = destinationDir,
            )
            _state.value = snapshot
            activeJob = scope.launch {
                try {
                    val primaryResult = block(jobId)
                    _state.update { current ->
                        if (current == null || current.id != jobId) return@update current
                        current.copy(
                            status = FileTransferStatus.COMPLETED,
                            phase = "Completed",
                            currentItem = null,
                            speedBytesPerSec = 0L,
                            primaryResultPath = primaryResult,
                        )
                    }
                } catch (_: CancellationException) {
                    appendLog(jobId, "Cancelled by user.")
                    _state.update { current ->
                        if (current == null || current.id != jobId) return@update current
                        current.copy(
                            status = FileTransferStatus.CANCELLED,
                            phase = "Cancelled",
                            currentItem = null,
                            speedBytesPerSec = 0L,
                        )
                    }
                } catch (ex: Throwable) {
                    val message = ex.message ?: ex::class.simpleName ?: "Transfer failed"
                    appendLog(jobId, "Error: $message")
                    _state.update { current ->
                        if (current == null || current.id != jobId) return@update current
                        current.copy(
                            status = FileTransferStatus.FAILED,
                            phase = "Failed",
                            currentItem = null,
                            speedBytesPerSec = 0L,
                            errorMessage = message,
                        )
                    }
                }
            }
            snapshot
        }
        return Result.success(initial)
    }

    private fun updateRunning(jobId: String, transform: (FileTransferSnapshot) -> FileTransferSnapshot) {
        _state.update { current ->
            if (current == null || current.id != jobId || current.status != FileTransferStatus.RUNNING) {
                current
            } else {
                transform(current)
            }
        }
    }

    private fun appendLog(jobId: String, line: String) {
        _state.update { current ->
            if (current == null || current.id != jobId) return@update current
            val updated = if (current.logs.size >= MAX_TRANSFER_LOGS) {
                current.logs.drop(current.logs.size - MAX_TRANSFER_LOGS + 1) + line
            } else {
                current.logs + line
            }
            current.copy(logs = updated)
        }
    }
}
