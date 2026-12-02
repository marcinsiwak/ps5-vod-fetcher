import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64

// YouTube (Google OAuth) login. The refresh token lives in YT_TOKEN_FILE (written by `yt-login`), with
// YT_REFRESH_TOKEN from vod.env as a fallback. It's read again on every access-token refresh, so running
// `yt-login` inside the container fixes a running service without a restart.
private const val YT_SCOPE = "https://www.googleapis.com/auth/youtube.readonly"

private val ytJson = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

@Serializable data class YtStoredLogin(val refreshToken: String, val savedAt: String = Instant.now().toString())
@Serializable private data class YtPendingLogin(val verifier: String, val state: String, val redirectUri: String)

/** Google refused the refresh token (expired or revoked): only `yt-login` fixes this. */
class YouTubeLoginExpired(msg: String) : IllegalStateException(msg)

object YtAuth {
    val tokenFile get() = File(System.getenv("YT_TOKEN_FILE") ?: "./yt_token.json")
    private val pendingFile get() = File(tokenFile.absoluteFile.parentFile, "yt_login.json")
    private val redirectUri get() = System.getenv("YT_REDIRECT_URI")?.trim()?.takeIf { it.isNotEmpty() }
        ?: "http://127.0.0.1:8723/callback"

    /** Refresh tokens to try, best first: the one from `yt-login`, then YT_REFRESH_TOKEN. Each with where it came from. */
    fun candidates(): List<Pair<String, String>> = listOfNotNull(
        tokenFile.takeIf { it.exists() }
            ?.let { runCatching { ytJson.decodeFromString<YtStoredLogin>(it.readText()).refreshToken }.getOrNull() }
            ?.takeIf { it.isNotBlank() }?.let { it to tokenFile.path },
        System.getenv("YT_REFRESH_TOKEN")?.trim()?.takeIf { it.isNotEmpty() }?.let { it to "YT_REFRESH_TOKEN" },
    ).distinctBy { it.first }

    fun save(refreshToken: String) {
        tokenFile.absoluteFile.parentFile?.mkdirs()
        tokenFile.writeText(ytJson.encodeToString(YtStoredLogin(refreshToken)))
    }

    /** Step 1 of `yt-login`: the URL to open in a browser. Remembers the PKCE verifier for step 2. */
    fun loginUrl(clientId: String): String {
        val verifier = randomString(64)
        val state = randomString(24)
        pendingFile.apply { parentFile?.mkdirs() }.writeText(ytJson.encodeToString(YtPendingLogin(verifier, state, redirectUri)))
        val challenge = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        // access_type=offline + prompt=consent: Google only hands out a refresh token with both
        return "https://accounts.google.com/o/oauth2/v2/auth?client_id=${enc(clientId)}&redirect_uri=${enc(redirectUri)}" +
            "&response_type=code&scope=${enc(YT_SCOPE)}&access_type=offline&prompt=consent" +
            "&state=${enc(state)}&code_challenge=$challenge&code_challenge_method=S256"
    }

    /** Step 2: [pasted] is the URL the browser ended up on (it shows "can't connect"; only the address matters). */
    fun finishLogin(clientId: String, clientSecret: String, pasted: String) {
        val pending = pendingFile.takeIf { it.exists() }?.let { ytJson.decodeFromString<YtPendingLogin>(it.readText()) }
            ?: error("No login in progress: run yt-login first (without the URL)")
        val q = pasted.trim().substringAfter('?', "").substringBefore('#').split("&").filter { "=" in it }
            .associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8) }
        q["error"]?.let { error("Google said: $it") }
        val code = q["code"] ?: error("No ?code= in that URL. Paste the whole address from the browser bar.")
        check(q["state"] == pending.state) { "That URL is from a different login attempt (state mismatch). Run yt-login again." }

        val form = mapOf(
            "client_id" to clientId, "client_secret" to clientSecret, "code" to code,
            "grant_type" to "authorization_code", "redirect_uri" to pending.redirectUri, "code_verifier" to pending.verifier,
        ).entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
        val res = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build().send(
            HttpRequest.newBuilder(URI("https://oauth2.googleapis.com/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        check(res.statusCode() == 200) { "Google token exchange failed (${res.statusCode()}): ${res.body().take(300)}" }
        val refresh = ytJson.parseToJsonElement(res.body()).jsonObject["refresh_token"]?.jsonPrimitive?.content
            ?: error("Google sent no refresh token. Remove the app at myaccount.google.com/permissions and run yt-login again.")
        save(refresh)
        pendingFile.delete()
    }

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)
    private fun randomString(n: Int): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        val rnd = SecureRandom()
        return (1..n).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
    }
}
