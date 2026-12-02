package moe.styx.web.data

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.styx.common.config.UnifiedConfig
import moe.styx.common.http.httpClient
import moe.styx.downloader.utils.Log

@OptIn(ExperimentalSerializationApi::class)
val explicitNullJson = Json {
    explicitNulls = true
    encodeDefaults = true
}

@Serializable
data class DiscordContent(val content: String? = null, val embeds: List<DiscordEmbed> = emptyList())

@Serializable
data class DiscordEmbed(val title: String, val description: String, val thumbnail: DiscordThumbnail)

@Serializable
data class DiscordThumbnail(val url: String)

fun sendDiscordHookEmbed(title: String, description: String, imageURL: String): Result<Unit> = runBlocking {
    val webhookUrl = UnifiedConfig.current.discord.announcementWebhookURL().trim()
    if (webhookUrl.isBlank()) {
        return@runBlocking Result.failure(IllegalStateException("Discord announcement webhook URL is not configured."))
    }
    if (description.isBlank()) {
        return@runBlocking Result.failure(IllegalArgumentException("Discord notification description is empty."))
    }
    if (imageURL.isBlank()) {
        return@runBlocking Result.failure(IllegalArgumentException("Discord notification thumbnail URL is empty."))
    }

    runCatching {
        val content = DiscordContent(
            embeds = listOf(
                DiscordEmbed(
                    title,
                    description,
                    DiscordThumbnail(imageURL)
                )
            )
        )
        val response = httpClient.post(webhookUrl) {
            contentType(ContentType.Application.Json)
            setBody(explicitNullJson.encodeToString(content))
        }
        if (!response.status.isSuccess()) {
            val body = runCatching { response.bodyAsText().trim().take(300) }.getOrDefault("")
            val detail = if (body.isNotBlank()) "HTTP ${response.status.value}: $body" else "HTTP ${response.status.value}"
            Log.w("DiscordWebhook") { "Webhook post failed ($detail)" }
            error("Discord webhook returned $detail")
        }
    }.onFailure {
        Log.w("DiscordWebhook") { "Webhook post error: ${it.message ?: it::class.simpleName}" }
    }
}
