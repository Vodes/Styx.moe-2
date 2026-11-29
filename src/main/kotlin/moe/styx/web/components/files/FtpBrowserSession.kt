package moe.styx.web.components.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.styx.common.config.UnifiedConfig
import moe.styx.downloader.ftp.FTPClient
import moe.styx.downloader.ftp.FtpRemoteEntry
import moe.styx.downloader.ftp.normalizeFtpPath
import java.io.IOException

data class FtpSessionInfo(
    val host: String,
    val port: Int,
    val defaultWorkdir: String,
    val currentRoot: String,
)

private val ftpTeardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

class FtpBrowserSession(
    private val connectionStringProvider: () -> String = { UnifiedConfig.current.dlConfig.defaultFTPConnectionString },
    private val clientFactory: (String) -> FTPClient = { FTPClient.fromConnectionString(it) },
) {
    private val mutex = Mutex()

    @Volatile
    private var client: FTPClient? = null

    @Volatile
    private var sessionInfo: FtpSessionInfo? = null

    fun configuredConnectionString(): String = runCatching { connectionStringProvider().trim() }.getOrDefault("")

    fun isConfigured(): Boolean = configuredConnectionString().isNotBlank()

    fun info(): FtpSessionInfo? = sessionInfo

    fun isConnected(): Boolean = client?.isConnected() == true

    suspend fun connect(): Result<FtpSessionInfo> = mutex.withLock {
        connectLocked()
    }

    suspend fun listEntries(remoteDir: String): List<FtpRemoteEntry> = mutex.withLock {
        val normalized = normalizeFtpPath(remoteDir)
        var active = client
        if (active == null || !active.isConnected()) {
            connectLocked().getOrThrow()
            active = client ?: throw IOException("FTP client is not connected.")
        }
        try {
            withContext(Dispatchers.IO) { active.listEntries(normalized) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (firstError: Exception) {
            // Retry once with a fresh connection in case the server dropped an idle control socket
            connectLocked().getOrElse { throw firstError }
            val reconnected = client ?: throw firstError
            withContext(Dispatchers.IO) { reconnected.listEntries(normalized) }
        }
    }

    suspend fun disconnect() = mutex.withLock {
        disconnectLocked()
    }

    /** Disconnects off the UI thread (safe to call from Vaadin onDetach after viewScope is cancelled). */
    fun disconnectAsync() {
        ftpTeardownScope.launch {
            disconnect()
        }
    }

    private suspend fun connectLocked(): Result<FtpSessionInfo> {
        val connStr = configuredConnectionString()
        if (connStr.isBlank()) {
            return Result.failure(IllegalStateException("Default FTP connection string is not configured in Downloader-Config."))
        }
        disconnectLocked()
        return try {
            val info = withContext(Dispatchers.IO) {
                val fresh = clientFactory(connStr)
                val connected = fresh.connect()
                    ?: throw IOException("Could not connect or log in to FTP server ${fresh.host}:${fresh.port}.")
                val workdir = runCatching { connected.printWorkingDirectory() }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let(::normalizeFtpPath)
                    ?: fresh.defaultWorkdir?.takeIf { it.isNotBlank() }?.let(::normalizeFtpPath)
                    ?: "/"
                val createdInfo = FtpSessionInfo(
                    host = fresh.host,
                    port = fresh.port,
                    defaultWorkdir = workdir,
                    currentRoot = workdir,
                )
                client = connected
                sessionInfo = createdInfo
                createdInfo
            }
            Result.success(info)
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Throwable) {
            Result.failure(ex)
        }
    }

    private suspend fun disconnectLocked() {
        val existing = client
        client = null
        sessionInfo = null
        if (existing != null) {
            withContext(Dispatchers.IO) {
                existing.safeDisconnect()
            }
        }
    }
}

fun FtpRemoteEntry.toFileNode(): FileNode = FileNode(
    id = path,
    name = name,
    isDirectory = isDirectory,
    size = size,
    lastModifiedMillis = lastModifiedMillis,
    localFile = null,
)

class FtpFileNodeSource(
    rootPath: String,
) : FileNodeSource {
    private val normalizedRoot = normalizeFtpPath(rootPath)

    override val rootNode: FileNode = FileNode(
        id = normalizedRoot,
        name = normalizedRoot,
        isDirectory = true,
        size = 0L,
        lastModifiedMillis = null,
        localFile = null,
    )

    override fun listChildren(parent: FileNode): List<FileNode> = emptyList()
}
