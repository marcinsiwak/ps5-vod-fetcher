import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.RandomAccessFile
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

// TikTok Content Posting API, "upload to inbox" mode (scope video.upload): the clip lands in the TikTok app's
// inbox as a draft and you finish it there (caption, sound, publish). The API takes no caption in this mode,
// so the caption goes to Telegram. Works without TikTok's audit (a sandbox app with yourself as target user).
private const val TT_API = "https://open.tiktokapis.com/v2"
private const val TT_SCOPES = "user.info.basic,video.upload"

private val ttJson = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

/** Where TikTok keeps its state: next to the token file (/data in Docker). */
private fun ttStateDir(): File = File(System.getenv("TIKTOK_TOKEN_FILE") ?: "./tiktok_token.json").absoluteFile.parentFile

@Serializable data class TikTokToken(
    val accessToken: String,
    val accessExpiresAt: Long,
    val refreshToken: String,
    val refreshExpiresAt: Long,
    val openId: String = "",
    val scope: String = "",
    /** last Telegram warning that the login is about to expire */
    val warnedAt: Long = 0,
)

/** A login started by `tiktok-login`, waiting for the pasted redirect URL. */
@Serializable private data class PendingLogin(val verifier: String, val state: String, val redirectUri: String)

/** TikTok can't take posts from this account right now (too many drafts, token, rate limit): not the clip's fault. */
class TikTokAccountProblem(msg: String, val code: String) : IllegalStateException(msg)

/** TikTok refused this file (format, duration, frame rate, size): try the re-encoded copy. */
private class TikTokRejected(msg: String) : IllegalStateException(msg)

private class TikTokApiError(val code: String, msg: String) : IllegalStateException(msg)

/** Init / status error codes that are about the account, not the clip: posting pauses, no attempt is used up. */
private val ACCOUNT_CODES = setOf(
    "spam_risk_too_many_pending_share", "spam_risk_too_many_posts", "spam_risk_user_banned_from_posting",
    "rate_limit_exceeded", "access_token_invalid", "scope_not_authorized", "auth_removed",
)

/** Status fail reasons that mean "this file": worth one try with a re-encoded copy. */
private val FILE_REASONS = setOf(
    "file_format_check_failed", "duration_check_failed", "frame_rate_check_failed", "picture_size_check_failed",
)

class TikTok(private val clientKey: String, private val clientSecret: String, private val tokenFile: File) : Poster {
    companion object {
        fun fromEnv(): TikTok? {
            val key = System.getenv("TIKTOK_CLIENT_KEY")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val secret = System.getenv("TIKTOK_CLIENT_SECRET")?.trim()?.takeIf { it.isNotEmpty() }
                ?: error("TIKTOK_CLIENT_KEY is set but TIKTOK_CLIENT_SECRET is empty")
            return TikTok(key, secret, File(System.getenv("TIKTOK_TOKEN_FILE") ?: "./tiktok_token.json"))
        }
    }

    override val platform = Platform.TIKTOK
    private val gap = PostGap(Platform.TIKTOK)
    private val redirectUri = System.getenv("TIKTOK_REDIRECT_URI")?.trim()?.takeIf { it.isNotEmpty() }
        ?: "http://127.0.0.1:8723/callback/"
    private val pendingFile get() = File(ttStateDir(), "tiktok_login.json")

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()
    private val uploadHttp = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(30)).build()

    // ---------- login (OAuth with PKCE, Desktop app, redirect to 127.0.0.1) ----------
    /** Step 1 of `tiktok-login`: the URL to open in a browser. Remembers the PKCE verifier for step 2. */
    fun loginUrl(): String {
        val verifier = randomString(64)
        val state = randomString(24)
        pendingFile.apply { parentFile?.mkdirs() }.writeText(ttJson.encodeToString(PendingLogin(verifier, state, redirectUri)))
        // TikTok's desktop docs: the challenge is the HEX-encoded SHA-256 of the verifier (not base64url as in RFC 7636)
        val challenge = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "https://www.tiktok.com/v2/auth/authorize/?client_key=${enc(clientKey)}&scope=${enc(TT_SCOPES)}" +
            "&response_type=code&redirect_uri=${enc(redirectUri)}&state=${enc(state)}" +
            "&code_challenge=$challenge&code_challenge_method=S256"
    }

    /** Step 2: [pasted] is the URL the browser ended up on (it shows "can't connect"; only the address matters). */
    fun finishLogin(pasted: String) {
        val pending = pendingFile.takeIf { it.exists() }?.let { ttJson.decodeFromString<PendingLogin>(it.readText()) }
            ?: error("No login in progress: run tiktok-login first (without the URL)")
        val q = pasted.trim().substringAfter('?', "").substringBefore('#').split("&").filter { "=" in it }
            .associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8) }
        q["error"]?.let { error("TikTok said: $it ${q["error_description"] ?: ""}") }
        val code = q["code"] ?: error("No ?code= in that URL. Paste the whole address from the browser bar.")
        check(q["state"] == pending.state) { "That URL is from a different login attempt (state mismatch). Run tiktok-login again." }
        val t = tokenRequest(mapOf(
            "client_key" to clientKey, "client_secret" to clientSecret, "code" to code,
            "grant_type" to "authorization_code", "redirect_uri" to pending.redirectUri, "code_verifier" to pending.verifier,
        ), previous = null)
        pendingFile.delete()
        check("video.upload" in t.scope.split(",")) { "Logged in, but without the video.upload scope (got '${t.scope}'). " +
            "Add the Content Posting API to your TikTok app and log in again." }
        TikTokSkip.names() // first enable: clips that exist now never go to TikTok
        TikTokPause.resume(quiet = true)
    }

    // ---------- token (access 24 h or less, refreshed automatically; the refresh token rotates on every refresh) ----------
    private fun stored(): TikTokToken = tokenFile.takeIf { it.exists() }
        ?.let { runCatching { ttJson.decodeFromString<TikTokToken>(it.readText()) }.getOrNull() }
        ?: throw TikTokAccountProblem("not logged in to TikTok: run tiktok-login", "not_logged_in")

    private fun token(): String {
        val t = stored()
        if (System.currentTimeMillis() < t.accessExpiresAt - 5 * 60_000) return t.accessToken
        if (System.currentTimeMillis() >= t.refreshExpiresAt)
            throw TikTokAccountProblem("the TikTok login expired: run tiktok-login", "login_expired")
        return try {
            tokenRequest(mapOf("client_key" to clientKey, "client_secret" to clientSecret,
                "grant_type" to "refresh_token", "refresh_token" to t.refreshToken), previous = t).accessToken
        } catch (e: TikTokApiError) {
            throw TikTokAccountProblem("TikTok token refresh failed (${e.message}): run tiktok-login", "refresh_failed")
        }
    }

    private fun tokenRequest(form: Map<String, String>, previous: TikTokToken?): TikTokToken {
        val res = http.send(
            HttpRequest.newBuilder(URI("$TT_API/oauth/token/")).timeout(Duration.ofMinutes(1))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        val o = runCatching { ttJson.parseToJsonElement(res.body()).jsonObject }.getOrNull()
        val access = o?.get("access_token")?.jsonPrimitive?.content
        if (res.statusCode() != 200 || access == null) throw TikTokApiError(
            o?.get("error")?.jsonPrimitive?.content ?: "http_${res.statusCode()}",
            "TikTok token endpoint ${res.statusCode()}: ${res.body().take(300)}",
        )
        val now = System.currentTimeMillis()
        val t = TikTokToken(
            accessToken = access,
            accessExpiresAt = now + (o["expires_in"]?.jsonPrimitive?.longOrNull ?: 7200) * 1000,
            refreshToken = o.str("refresh_token"),
            refreshExpiresAt = now + (o["refresh_expires_in"]?.jsonPrimitive?.longOrNull ?: 15_552_000) * 1000,
            openId = o["open_id"]?.jsonPrimitive?.content ?: previous?.openId.orEmpty(),
            scope = o["scope"]?.jsonPrimitive?.content ?: previous?.scope.orEmpty(),
            warnedAt = previous?.warnedAt ?: 0,
        )
        save(t)
        return t
    }

    private fun save(t: TikTokToken) {
        tokenFile.absoluteFile.parentFile?.mkdirs()
        tokenFile.writeText(ttJson.encodeToString(t))
    }

    /** Days until you have to run tiktok-login again. */
    fun loginDaysLeft(): Long = Duration.ofMillis(stored().refreshExpiresAt - System.currentTimeMillis()).toDays()

    /** The account's display name (also a cheap "is the token OK?" check). */
    fun displayName(): String = getJson("$TT_API/user/info/?fields=open_id,display_name", token())
        .let { it["user"]?.jsonObject?.get("display_name")?.jsonPrimitive?.content ?: "?" }

    /** Token check before posting. Warns on Telegram (once a week) when the login expires within 30 days. */
    override fun ready() {
        token()
        val t = stored()
        val days = loginDaysLeft()
        if (days < 30 && System.currentTimeMillis() - t.warnedAt > Duration.ofDays(7).toMillis()) {
            Telegram.notify("⏳ <b>TikTok</b> login expires in $days day(s). Run <code>tiktok-login</code> again to keep drafts coming.")
            save(t.copy(warnedAt = System.currentTimeMillis()))
        }
    }

    // ---------- posting ----------
    /**
     * Sends one clip to your TikTok inbox as a draft and records it in tiktok.json, then sends its caption
     * to Telegram. An account-side problem (too many unpublished drafts, token, rate limit) pauses TikTok
     * without using up one of the clip's attempts.
     */
    override fun postClip(dir: File, c: ClipOut): PostResult {
        gap.waitTurn()
        log("TikTok: sending ${dir.name}/${c.file} (score ${c.score}/10) to your inbox…")
        try {
            val (publishId, audio) = sendToInbox(File(dir, c.file))
            recordAttempt(dir, c, platform, mediaId = publishId, audio = audio)
            log("TikTok: draft ready: ${c.file}${audio?.let { " ($it)" } ?: ""} → finish it in the TikTok app")
            TikTokPause.resume()
            // Only the caption, so the whole message can be copied straight into TikTok
            Telegram.notify(Telegram.esc(caption(c, MAX_STORED_HASHTAGS)))
            return PostResult.POSTED
        } catch (e: TikTokAccountProblem) {
            log("TikTok: paused, ${e.message} (${c.file} stays first in line, no attempt used)")
            TikTokPause.pause(e)
            return PostResult.PAUSED
        } catch (e: Exception) {
            recordAttempt(dir, c, platform, error = e.message)
            return PostResult.FAILED
        } finally {
            gap.markPosted()
        }
    }

    /** Tries the clip as rendered, then a re-encoded copy if TikTok refuses the file. Returns publish id + what was done. */
    private fun sendToInbox(video: File): Pair<String, String?> {
        var lastError = ""
        for ((label, make) in listOf<Pair<String?, () -> File>>(null to { video }, "re-encoded" to { reencode(video) })) {
            val f = try { make() } catch (e: Exception) { log("TikTok: ${e.message}"); continue }
            try {
                if (label != null) log("TikTok: trying ${video.name} $label…")
                val id = uploadDraft(f, token())
                waitInbox(id)
                return id to label
            } catch (e: TikTokRejected) {
                lastError = e.message ?: "rejected"
                log("TikTok: $lastError")
            } finally {
                if (f != video) f.delete()
            }
        }
        error("TikTok refused every version: $lastError")
    }

    /** `tiktok-test`: a real draft in your inbox (delete it there), but nothing recorded and no Telegram message. */
    fun testUpload(video: File, safe: Boolean) {
        val f = if (safe) reencode(video) else video
        try {
            log("TikTok test: uploading ${video.name}${if (safe) " (re-encoded)" else ""}, ${f.length() / 1024} KB…")
            val id = uploadDraft(f, token())
            log("TikTok test: upload OK, waiting for TikTok to process it…")
            waitInbox(id)
            log("TikTok test: OK, the draft is in your TikTok inbox (delete it there)")
        } finally {
            if (f != video) f.delete()
        }
    }

    /**
     * Creates an inbox upload and sends the file. Up to 64 MB goes in one piece; bigger files in 10 MB chunks,
     * the last chunk taking the remainder (TikTok's media transfer rules). Returns the publish id.
     */
    private fun uploadDraft(video: File, tok: String): String {
        val size = video.length()
        val chunk = if (size <= 64_000_000) size else 10_000_000L
        val count = if (size <= 64_000_000) 1 else size / chunk
        val data = postJson("$TT_API/post/publish/inbox/video/init/", tok, buildJsonObject {
            putJsonObject("source_info") {
                put("source", "FILE_UPLOAD")
                put("video_size", size)
                put("chunk_size", chunk)
                put("total_chunk_count", count)
            }
        })
        val publishId = data.str("publish_id")
        val uploadUrl = data.str("upload_url")
        val type = when (video.extension.lowercase()) { "mov" -> "video/quicktime"; "webm" -> "video/webm"; else -> "video/mp4" }

        for (i in 0 until count) {
            val first = i * chunk
            val last = if (i == count - 1) size - 1 else first + chunk - 1
            val body = if (count == 1L) HttpRequest.BodyPublishers.ofFile(video.toPath())
                else HttpRequest.BodyPublishers.ofByteArray(readRange(video, first, last - first + 1))
            var tries = 0
            while (true) {
                tries++
                val (status, text) = try {
                    uploadHttp.send(
                        HttpRequest.newBuilder(URI(uploadUrl)).timeout(Duration.ofMinutes(10))
                            .header("Content-Type", type)
                            .header("Content-Range", "bytes $first-$last/$size")
                            .PUT(body).build(),
                        HttpResponse.BodyHandlers.ofString(),
                    ).let { it.statusCode() to it.body() }
                } catch (e: java.io.IOException) {
                    0 to (e.message ?: e.javaClass.simpleName)
                }
                if (status == 201 || status == 206) break
                // 5xx / network: retry this chunk; 4xx: our request or an expired upload URL, nothing a retry fixes
                if (status in 400..499 || tries >= 3) error("TikTok upload failed at chunk ${i + 1}/$count ($status): ${text.take(300)}")
                log("TikTok: chunk ${i + 1}/$count failed ($status), retrying in ${tries * 20}s")
                Thread.sleep(tries * 20_000L)
            }
        }
        return publishId
    }

    private fun readRange(f: File, from: Long, len: Long): ByteArray = RandomAccessFile(f, "r").use { raf ->
        ByteArray(len.toInt()).also { raf.seek(from); raf.readFully(it) }
    }

    /**
     * Waits until TikTok has put the draft in your inbox. TikTok often leaves inbox uploads at PROCESSING_UPLOAD
     * even after the draft has arrived, so once the file is uploaded only FAILED counts as a failure: if no final
     * status comes within a few minutes the draft is assumed delivered (retrying would just send duplicates).
     */
    private fun waitInbox(publishId: String) {
        val deadline = Instant.now().plus(Duration.ofMinutes(5))
        while (true) {
            val s = postJson("$TT_API/post/publish/status/fetch/", token(), buildJsonObject { put("publish_id", publishId) })
            when (val status = s["status"]?.jsonPrimitive?.content) {
                "SEND_TO_USER_INBOX", "PUBLISH_COMPLETE" -> return
                "FAILED" -> {
                    val reason = s["fail_reason"]?.jsonPrimitive?.content ?: "unknown"
                    when (reason) {
                        in ACCOUNT_CODES -> throw TikTokAccountProblem(describe(reason), reason)
                        in FILE_REASONS -> throw TikTokRejected("TikTok rejected the video: $reason")
                        else -> error("TikTok processing failed: $reason")
                    }
                }
                else -> if (!Instant.now().isBefore(deadline)) {
                    log("TikTok: still $status after 5 min; the upload went through, assuming the draft is in your inbox")
                    return
                }
            }
            Thread.sleep(10_000)
        }
    }

    // ---------- http helpers ----------
    /** TikTok v2 answers {"data": …, "error": {"code": "ok" | "<code>", "message", "log_id"}}. Returns data. */
    private fun unwrap(res: HttpResponse<String>): JsonObject {
        val o = runCatching { ttJson.parseToJsonElement(res.body()).jsonObject }.getOrNull()
            ?: error("TikTok API ${res.statusCode()}: ${res.body().take(300)}")
        val err = o["error"]?.jsonObject
        val code = err?.get("code")?.jsonPrimitive?.content ?: "ok"
        if (code != "ok" || res.statusCode() !in 200..299) {
            val msg = "TikTok API ${res.statusCode()} $code: ${err?.get("message")?.jsonPrimitive?.content.orEmpty()}"
            if (code in ACCOUNT_CODES) throw TikTokAccountProblem(describe(code), code)
            throw TikTokApiError(code, msg)
        }
        return o["data"]?.jsonObject ?: JsonObject(emptyMap())
    }

    private fun postJson(url: String, tok: String, body: JsonObject): JsonObject = unwrap(http.send(
        HttpRequest.newBuilder(URI(url)).timeout(Duration.ofMinutes(1))
            .header("Authorization", "Bearer $tok")
            .header("Content-Type", "application/json; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
        HttpResponse.BodyHandlers.ofString(),
    ))

    private fun getJson(url: String, tok: String): JsonObject = unwrap(http.send(
        HttpRequest.newBuilder(URI(url)).timeout(Duration.ofMinutes(1)).header("Authorization", "Bearer $tok").GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    ))

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content ?: error("TikTok API: no '$key' in $this")
    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)
    private fun randomString(n: Int): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        val rnd = SecureRandom()
        return (1..n).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
    }
}

/** What an account-side TikTok code means for you. */
private fun describe(code: String) = when (code) {
    "spam_risk_too_many_pending_share" -> "too many unpublished drafts (TikTok allows 5 pending in 24 h). Publish or delete some in the TikTok app"
    "spam_risk_too_many_posts" -> "too many posts through the API in the last 24 h. Wait a day"
    "spam_risk_user_banned_from_posting" -> "TikTok says this account is banned from posting"
    "rate_limit_exceeded" -> "TikTok rate limit hit. It will try again at the next posting time"
    "access_token_invalid", "auth_removed" -> "the TikTok login is no longer valid: run tiktok-login"
    "scope_not_authorized" -> "the TikTok login lacks the video.upload permission: run tiktok-login"
    else -> code
}

/**
 * TikTok paused because of the account (see [TikTokAccountProblem]): one Telegram message when it starts,
 * one when the next draft goes through. Kept in a file so manual runs and the service agree.
 */
object TikTokPause {
    private val file get() = File(ttStateDir(), "tiktok_paused.txt")

    fun reason(): String? = file.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }

    fun pause(e: TikTokAccountProblem) {
        if (reason() != null) return
        runCatching { file.apply { parentFile?.mkdirs() }.writeText(e.message ?: e.code) }
        Telegram.notify("⏸ <b>TikTok paused</b>: ${Telegram.esc(e.message ?: e.code)}.\n" +
            "No clip loses an attempt; it tries again at each posting time and tells you when it's going again.")
    }

    fun resume(quiet: Boolean = false) {
        if (reason() == null) return
        file.delete()
        if (!quiet) Telegram.notify("▶ <b>TikTok resumed</b>: drafts are going through again.")
    }
}

/**
 * Clips folders that existed when TikTok was switched on never join the TikTok queue (they'd flood it with
 * old clips). The list is written once, the first time it's needed; remove a line to put that folder back,
 * or post single clips with `tiktok post <folder>`.
 */
object TikTokSkip {
    private val file get() = File(ttStateDir(), "tiktok_skip.txt")

    fun names(): Set<String> {
        if (!file.exists()) {
            val existing = clipsDir().listFiles { f -> f.isDirectory && File(f, "clips.json").exists() }
                ?.map { it.name }?.sorted().orEmpty()
            file.apply { parentFile?.mkdirs() }.writeText(existing.joinToString("") { "$it\n" })
            log("TikTok: first start: ${existing.size} existing clips folder(s) won't go to TikTok (list in ${file.path})")
        }
        return file.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }
}
