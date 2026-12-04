import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Messages to your phone through a Telegram bot, for things you need to act on (a TikTok draft to finish,
 * a token problem, a clip that gave up…). Optional: without TELEGRAM_BOT_TOKEN + TELEGRAM_CHAT_ID it only logs.
 */
object Telegram {
    private val token get() = System.getenv("TELEGRAM_BOT_TOKEN")?.trim()?.takeIf { it.isNotEmpty() }
    private val chatId get() = System.getenv("TELEGRAM_CHAT_ID")?.trim()?.takeIf { it.isNotEmpty() }
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build()
    private val json = Json { ignoreUnknownKeys = true }

    val enabled get() = token != null && chatId != null

    /** Sends [html] (Telegram HTML: <b>, <code>, <pre>; escape text with [esc]). Retries network hiccups. Never throws. */
    fun notify(html: String) {
        if (!enabled) return
        for (attempt in 1..NOTIFY_TRIES) {
            try {
                send(chatId!!, html)
                return
            } catch (e: Exception) {
                if (attempt == NOTIFY_TRIES) log("Telegram: couldn't send a message after $NOTIFY_TRIES tries: ${e.message}")
                else Thread.sleep(attempt * 5_000L)
            }
        }
    }

    private const val NOTIFY_TRIES = 4

    private fun send(chat: String, html: String) {
        call("sendMessage", mapOf("chat_id" to chat, "text" to html.take(4096), "parse_mode" to "HTML",
            "disable_web_page_preview" to "true"))
    }

    /**
     * `telegram-setup`: lists the chats that wrote to the bot (send it /start first), so you can copy your
     * chat id into TELEGRAM_CHAT_ID. If that's set already, sends a test message.
     */
    fun setup() {
        token ?: error("Set TELEGRAM_BOT_TOKEN first (create a bot with @BotFather in Telegram)")
        val bot = call("getMe", emptyMap())["result"]?.jsonObject?.get("username")?.jsonPrimitive?.content
        println("Bot: @$bot")
        val chats = call("getUpdates", emptyMap())["result"]?.jsonArray.orEmpty().mapNotNull { u ->
            val chat = u.jsonObject["message"]?.jsonObject?.get("chat")?.jsonObject ?: return@mapNotNull null
            val id = chat["id"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val name = listOf("username", "first_name", "title").firstNotNullOfOrNull { chat[it]?.jsonPrimitive?.content }
            id to (name ?: "?")
        }.distinct()
        if (chats.isEmpty()) println("No messages yet: open @$bot in Telegram, press Start (or send any message), then run this again.")
        else chats.forEach { (id, name) -> println("Chat: $name → TELEGRAM_CHAT_ID=$id") }

        val chat = chatId ?: return println("Put the id in TELEGRAM_CHAT_ID= in vod.env, then run this again to send a test message.")
        send(chat, "✅ <b>ps5-vod-fetcher</b> can reach you here.")
        println("Test message sent to $chat.")
    }

    private fun call(method: String, form: Map<String, String>): JsonObject {
        val body = form.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, Charsets.UTF_8)}" }
        val res = http.send(
            HttpRequest.newBuilder(URI("https://api.telegram.org/bot$token/$method")).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        val obj = runCatching { json.parseToJsonElement(res.body()).jsonObject }.getOrNull()
        check(res.statusCode() == 200 && obj != null) { "Telegram API ${res.statusCode()}: ${res.body().take(300)}" }
        return obj!!
    }

    /** Escapes text for Telegram's HTML mode. */
    fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
