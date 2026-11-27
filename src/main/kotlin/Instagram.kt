import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

// Two token kinds:
//  IGAA… = Instagram API with Instagram Login (graph.instagram.com, no Facebook Page)
//  EAA…  = Instagram API with Facebook Login (graph.facebook.com, Instagram linked to a Facebook Page)
private const val IG_API = "https://graph.instagram.com/v27.0"
private const val FB_API = "https://graph.facebook.com/v27.0"
const val MAX_ATTEMPTS = 3
/** Upload tries per posting attempt (a fresh container each time), see [Instagram.postReel]. */
const val UPLOAD_TRIES = 2
const val APPROVED_MARKER = "APPROVED"

private val igJson = Json { ignoreUnknownKeys = true; prettyPrint = true }

/** Persisted token: [seed] is the IG_ACCESS_TOKEN it came from, so pasting a new token in vod.env takes over. */
@Serializable data class IgToken(val seed: String, val token: String, val refreshedAt: Long)

/** One entry per clip file in posted.json */
@Serializable data class PostRecord(
    val mediaId: String? = null,
    val permalink: String? = null,
    val postedAt: String? = null,
    val attempts: Int = 0,
    val lastError: String? = null,
    /** What was done to get it accepted ("re-encoded" or "muted"); null = posted as rendered. */
    val audio: String? = null,
)

class Instagram(private val envToken: String, private val tokenFile: File) {
    companion object {
        fun fromEnv(): Instagram? = System.getenv("IG_ACCESS_TOKEN")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            Instagram(it, File(System.getenv("IG_TOKEN_FILE") ?: "./ig_token.json"))
        }
    }

    private val fb = !envToken.startsWith("IG") // IGAA… = Instagram Login; EAA…/EAB… = Facebook Login
    private val api = if (fb) FB_API else IG_API
    // Facebook tokens can only be renewed with the app's id + secret (optional; else extend it by hand every 60 days)
    private val fbAppId = System.getenv("FB_APP_ID")?.trim()?.takeIf { it.isNotEmpty() }
    private val fbAppSecret = System.getenv("FB_APP_SECRET")?.trim()?.takeIf { it.isNotEmpty() }

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()
    // Video bytes go over HTTP/1.1: rupload.facebook.com intermittently answers ProcessingFailedError to large HTTP/2 bodies
    private val uploadHttp = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(30)).build()
    private var account: Pair<String, String>? = null // user_id, username

    // ---------- token (long-lived = 60 days; refreshed weekly so it never lapses) ----------
    private fun token(): String {
        val stored = tokenFile.takeIf { it.exists() }
            ?.let { runCatching { igJson.decodeFromString<IgToken>(it.readText()) }.getOrNull() }
        var t = if (stored == null || stored.seed != envToken) {
            IgToken(envToken, envToken, System.currentTimeMillis()).also(::save)
        } else stored

        val canRefresh = !fb || (fbAppId != null && fbAppSecret != null)
        if (canRefresh && System.currentTimeMillis() - t.refreshedAt > Duration.ofDays(7).toMillis()) {
            try {
                val r = if (fb) getJson("$FB_API/oauth/access_token?grant_type=fb_exchange_token&client_id=${enc(fbAppId!!)}" +
                    "&client_secret=${enc(fbAppSecret!!)}&fb_exchange_token=${enc(t.token)}")
                else getJson("https://graph.instagram.com/refresh_access_token?grant_type=ig_refresh_token&access_token=${enc(t.token)}")
                t = t.copy(token = r.str("access_token"), refreshedAt = System.currentTimeMillis())
                save(t)
                log("Instagram: access token refreshed (valid another 60 days)")
            } catch (e: Exception) {
                log("Instagram: token refresh failed, will retry next time: ${e.message}")
            }
        }
        return t.token
    }

    private fun save(t: IgToken) {
        tokenFile.absoluteFile.parentFile?.mkdirs()
        tokenFile.writeText(igJson.encodeToString(t))
    }

    /** The professional account the token belongs to. Also a cheap "is the token OK?" check. */
    fun account(): Pair<String, String> = account ?: (if (fb) fbAccount() else
        getJson("$IG_API/me?fields=user_id,username&access_token=${enc(token())}").let { it.str("user_id") to it.str("username") })
        .also { account = it }

    /**
     * Facebook Login: either a system-user token (Facebook Login for Business, "Instagram API (Unified Login)")
     * that has the Instagram account assigned directly, or a user token that reaches it through a linked Page.
     */
    private fun fbAccount(): Pair<String, String> {
        val tok = enc(token())
        val assigned = getJson("$FB_API/me/assigned_instagram_accounts?access_token=$tok")["data"]?.jsonArray
            ?.firstOrNull()?.jsonObject?.str("id")
        if (assigned != null) return assigned to getJson("$FB_API/$assigned?fields=username&access_token=$tok").str("username")

        val pages = getJson("$FB_API/me/accounts?fields=name,instagram_business_account%7Bid,username%7D&access_token=$tok")["data"]
            ?.jsonArray ?: JsonArray(emptyList())
        val ig = pages.firstNotNullOfOrNull { it.jsonObject["instagram_business_account"]?.jsonObject }
            ?: error("This Facebook token has no Instagram account assigned and sees ${pages.size} Page(s) with none linked. " +
                "Use a Facebook Login for Business token with your Instagram account selected (README → Instagram)")
        return ig.str("id") to ig.str("username")
    }

    /** How many API posts the account used in the last 24 h and its limit (`ig-check`). */
    fun publishingLimit(): String {
        val (igId, _) = account()
        val r = getJson("$api/$igId/content_publishing_limit?fields=config,quota_usage&access_token=${enc(token())}")
        val d = r["data"]?.jsonArray?.firstOrNull()?.jsonObject ?: return r.toString()
        val total = d["config"]?.jsonObject?.get("quota_total")?.jsonPrimitive?.content ?: "?"
        return "${d["quota_usage"]?.jsonPrimitive?.content ?: "?"} of $total posts used in the last 24 h"
    }

    // ---------- publish one Reel from a local file ----------
    /** A video file to try, and what was done to its sound (null = the clip as rendered). */
    private class Variant(val file: File, val audio: String?, val temp: Boolean)

    /** Instagram refused this file (upload 4xx, or processing ERROR): try the next variant. */
    private class Rejected(msg: String) : IllegalStateException(msg)

    /**
     * Uploads straight from disk (resumable upload, no public URL needed) and publishes.
     * If Instagram refuses the clip, it tries a re-encoded copy (fixes format problems), then a muted one
     * (game music Instagram won't take). Returns media id, permalink and what was done (null = nothing).
     */
    fun postReel(video: File, caption: String): Triple<String, String?, String?> {
        val tok = token()
        val (igId, _) = account()
        var containerId: String? = null
        var audio: String? = null
        var lastError = ""
        for (make in variants(video)) {
            val v = try { make() } catch (e: Exception) { log("Instagram: ${e.message}"); continue }
            try {
                if (v.audio != null) log("Instagram: trying ${video.name} ${v.audio}…")
                val id = upload(v.file, caption, tok, igId, if (v.audio == null) UPLOAD_TRIES else 1)
                waitProcessed(id, tok)
                containerId = id
                audio = v.audio
                break
            } catch (e: Rejected) {
                lastError = e.message ?: "rejected"
                log("Instagram: $lastError")
            } finally {
                if (v.temp) v.file.delete()
            }
        }
        checkNotNull(containerId) { "Instagram refused every version: $lastError" }

        val mediaId = postForm("$api/$igId/media_publish", mapOf("creation_id" to containerId, "access_token" to tok)).str("id")
        val permalink = runCatching {
            getJson("$api/$mediaId?fields=permalink&access_token=${enc(tok)}")["permalink"]?.jsonPrimitive?.content
        }.getOrNull()
        return Triple(mediaId, permalink, audio)
    }

    /** The versions of [video] to try, made lazily (each one only when the previous was refused). */
    private fun variants(video: File): List<() -> Variant> = listOf(
        { Variant(video, null, temp = false) },
        { Variant(reencode(video), "re-encoded", temp = true) },
        { Variant(muted(video), "muted", temp = true) },
    )

    private fun waitProcessed(containerId: String, tok: String) {
        val deadline = Instant.now().plus(Duration.ofMinutes(10))
        while (true) {
            val s = getJson("$api/$containerId?fields=status_code,status&access_token=${enc(tok)}")
            when (val code = s["status_code"]?.jsonPrimitive?.content) {
                "FINISHED" -> return
                "ERROR", "EXPIRED" -> throw Rejected("Instagram rejected the video ($code): ${s["status"]?.jsonPrimitive?.content}")
                else -> check(Instant.now().isBefore(deadline)) { "processing timed out (last status: $code)" }
            }
            Thread.sleep(15_000)
        }
    }

    /**
     * `ig-test`: uploads [video] and waits for Instagram to process it, but does NOT publish
     * (the unpublished container expires by itself). [variant]: "" as is, "safe" or "mute".
     */
    fun testUpload(video: File, variant: String) {
        val tok = token()
        val (igId, _) = account()
        val file = when (variant) {
            "" -> video
            "safe" -> reencode(video)
            "mute" -> muted(video)
            else -> error("unknown variant '$variant'")
        }
        try {
            log("Instagram test: uploading ${video.name}${if (variant.isEmpty()) "" else " ($variant)"}, ${file.length() / 1024} KB, not publishing…")
            val id = upload(file, "test", tok, igId, 1)
            log("Instagram test: upload OK, waiting for processing…")
            waitProcessed(id, tok)
            log("Instagram test: OK, Instagram accepted it (not published)")
        } finally {
            if (file != video) file.delete()
        }
    }

    // ---------- fallback versions (temp files, the caller deletes them) ----------
    /** Instagram's safest Reel settings: 30 fps, lower bitrate, H.264 level 4.1, stereo AAC. */
    private fun reencode(video: File) = ffmpegTo("ig-safe-", "re-encoding", "-i", video.path,
        "-vf", "scale=1080:1920:force_original_aspect_ratio=decrease,pad=1080:1920:(ow-iw)/2:(oh-ih)/2,fps=30,format=yuv420p",
        "-c:v", "libx264", "-profile:v", "high", "-level", "4.1", "-preset", "veryfast", "-crf", "23",
        "-maxrate", "6M", "-bufsize", "12M", "-g", "60",
        "-c:a", "aac", "-b:a", "128k", "-ar", "48000", "-ac", "2")

    private fun muted(video: File) = ffmpegTo("ig-mute-", "removing the sound", "-i", video.path, "-c:v", "copy", "-an")

    private fun ffmpegTo(prefix: String, what: String, vararg args: String): File {
        val out = File.createTempFile(prefix, ".mp4")
        val p = ProcessBuilder(listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y") + args +
            listOf("-movflags", "+faststart", out.path)).redirectErrorStream(true).start()
        val output = p.inputStream.bufferedReader().readText()
        if (p.waitFor() != 0 || out.length() == 0L) {
            out.delete()
            error("$what failed: ${output.take(300)}")
        }
        return out
    }

    /** Creates a Reel container and uploads [video] into it, up to [tries] times. Returns the container id. */
    private fun upload(video: File, caption: String, tok: String, igId: String, tries: Int): String {
        var containerId = ""
        for (attempt in 1..tries) {
            val container = postForm(
                "$api/$igId/media",
                mapOf(
                    "media_type" to "REELS",
                    "upload_type" to "resumable",
                    "caption" to caption,
                    "share_to_feed" to "true",
                    "access_token" to tok,
                ),
            )
            containerId = container.str("id")
            val uploadUri = container["uri"]?.jsonPrimitive?.content
                ?: "https://rupload.facebook.com/ig-api-upload/v27.0/$containerId"

            val up = try {
                uploadHttp.send(
                    HttpRequest.newBuilder(URI(uploadUri))
                        .timeout(Duration.ofMinutes(10))
                        .header("Authorization", "OAuth $tok")
                        .header("offset", "0")
                        .header("file_size", video.length().toString())
                        .header("Content-Type", "application/octet-stream")
                        .POST(HttpRequest.BodyPublishers.ofFile(video.toPath()))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                ).let { it.statusCode() to it.body() }
            } catch (e: java.io.IOException) {
                0 to (e.message ?: e.javaClass.simpleName)
            }
            if (up.first == 200) break
            val msg = "upload failed (${up.first}): ${up.second}"
            if (attempt == tries) {
                // 4xx = Instagram refused this file (try another version); else network/server trouble (try later)
                if (up.first in 400..499) throw Rejected(msg) else error(msg)
            }
            log("Instagram: $msg — new try in ${attempt * 30}s ($attempt/$tries)")
            Thread.sleep(attempt * 30_000L)
        }
        return containerId
    }

    /**
     * Posts one clip and records the result in posted.json (a failure counts as an attempt).
     * Waits until [POST_GAP] has passed since the previous Reel, also across processes (see [PostGap]).
     */
    fun postClip(dir: File, c: ClipOut): Boolean {
        PostGap.waitTurn()
        val posted = readPosted(dir).toMutableMap()
        val rec = posted[c.file] ?: PostRecord()
        log("Instagram: posting ${dir.name}/${c.file} (score ${c.score}/10)…")
        try {
            val (mediaId, link, audio) = postReel(File(dir, c.file), caption(c))
            posted[c.file] = rec.copy(mediaId = mediaId, permalink = link, postedAt = Instant.now().toString(),
                attempts = rec.attempts + 1, lastError = null, audio = audio)
            log("Instagram: posted ${c.file}${audio?.let { " ($it)" } ?: ""} → ${link ?: mediaId}")
            return true
        } catch (e: Exception) {
            val r = rec.copy(attempts = rec.attempts + 1, lastError = e.message)
            posted[c.file] = r
            log("Instagram: failed ${c.file} (attempt ${r.attempts}/$MAX_ATTEMPTS): ${e.message}" +
                if (r.attempts >= MAX_ATTEMPTS) " — giving up on this clip" else " — retrying at the next posting time")
            return false
        } finally {
            PostGap.markPosted()
            writePosted(dir, posted)
        }
    }

    /**
     * Manual posting: the folder's next unposted clip (best score first), or all of them with [all]
     * (5 minutes apart). Ignores expiry and the attempt limit, since you asked for it explicitly.
     */
    fun postFolder(dir: File, all: Boolean) {
        account() // token problems throw here, before any clip burns an attempt
        val todo = unposted(dir)
        if (todo.isEmpty()) return log("Instagram: nothing left to post in ${dir.name}")
        (if (all) todo else todo.take(1)).forEach { postClip(dir, it) }
        val left = unposted(dir).size
        log("Instagram: ${dir.name}: $left clip(s) left" + if (left > 0 && !all) " (run again for the next one, or add --all)" else "")
    }

    // ---------- http helpers ----------
    private fun getJson(url: String): JsonObject = parse(
        http.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofMinutes(1)).GET().build(), HttpResponse.BodyHandlers.ofString()),
    )

    private fun postForm(url: String, form: Map<String, String>): JsonObject = parse(
        http.send(
            HttpRequest.newBuilder(URI(url)).timeout(Duration.ofMinutes(2))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        ),
    )

    private fun parse(res: HttpResponse<String>): JsonObject {
        val body = runCatching { igJson.parseToJsonElement(res.body()).jsonObject }.getOrNull()
        check(res.statusCode() == 200 && body != null) { "Instagram API ${res.statusCode()}: ${res.body().take(500)}" }
        return body!!
    }

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content ?: error("Instagram API: no '$key' in $this")
    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)
}

/** Reel caption: one short reaction line, then max 5 hashtags (Instagram's limit). Edit them in clips.json. */
fun caption(c: ClipOut) = listOf(c.caption, cleanHashtags(c.hashtags).joinToString(" ") { "#$it" })
    .map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n").take(2200)

// ---------- clips folder state ----------
fun readClips(dir: File): List<ClipOut> = igJson.decodeFromString(File(dir, "clips.json").readText())

fun readPosted(dir: File): Map<String, PostRecord> = File(dir, "posted.json").takeIf { it.exists() }
    ?.let { igJson.decodeFromString<Map<String, PostRecord>>(it.readText()) } ?: emptyMap()

fun writePosted(dir: File, posted: Map<String, PostRecord>) =
    File(dir, "posted.json").writeText(igJson.encodeToString(posted))

/** Clips not posted yet whose .mp4 still exists (deleted = rejected), best score first. */
fun unposted(dir: File): List<ClipOut> {
    val posted = readPosted(dir)
    return readClips(dir).filter { File(dir, it.file).exists() && posted[it.file]?.mediaId == null }
        .sortedWith(compareByDescending<ClipOut> { it.score }.thenBy { it.startSec })
}

fun attempts(dir: File, c: ClipOut) = readPosted(dir)[c.file]?.attempts ?: 0
fun gaveUp(dir: File, c: ClipOut) = attempts(dir, c) >= MAX_ATTEMPTS
