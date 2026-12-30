import kotlinx.serialization.json.Json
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

private const val GRAPH = "https://graph.facebook.com/v27.0"

/** What a Page token needs to publish Reels (checked by `fb-check`). */
private val FB_SCOPES = listOf("pages_show_list", "pages_read_engagement", "pages_manage_posts", "publish_video")

/**
 * Facebook Reels on your Page, with the same clips and text as the Instagram Reels (own queue: FB_TIMES).
 * Uses IG_ACCESS_TOKEN, which must be a Facebook-login token (EAA…, e.g. a system user's) that also has your
 * Page as an asset: the Page's own token comes from it. On only when FB_PAGE_ID is set.
 */
class Facebook(private val ig: Instagram, val pageId: String) : Poster {
    override val platform = Platform.FACEBOOK
    private val gap = PostGap(Platform.FACEBOOK)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()
    // Video bytes over HTTP/1.1, as for Instagram: rupload answers large HTTP/2 bodies badly at times
    private val uploadHttp = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(30)).build()

    companion object {
        fun fromEnv(): Facebook? {
            val page = System.getenv("FB_PAGE_ID")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return Instagram.fromEnv()?.let { Facebook(it, page) }
        }
    }

    /** False for an IGAA… (Instagram-login) token, which can't reach Facebook at all. */
    val usableToken get() = ig.facebookLogin

    override fun ready() { page() }

    /** The Page's name and its own access token, through the EAA… token. */
    fun page(): Pair<String, String> {
        check(ig.facebookLogin) {
            "Facebook Reels need a Facebook-login token (EAA…) in IG_ACCESS_TOKEN; this one is an Instagram-login (IGAA…) token (README → Facebook)"
        }
        val tok = ig.accessToken()
        val direct = runCatching { getJson("$GRAPH/$pageId?fields=name,access_token&access_token=${enc(tok)}") }.getOrNull()
        direct?.get("access_token")?.jsonPrimitive?.content?.let { return direct.str("name") to it }
        val pages = getJson("$GRAPH/me/accounts?fields=id,name,access_token&limit=100&access_token=${enc(tok)}")["data"]?.jsonArray
        val p = pages?.map { it.jsonObject }?.firstOrNull { it["id"]?.jsonPrimitive?.content == pageId }
            ?: error("The token can't manage Page $pageId (it sees ${pages?.size ?: 0} Page(s)). Add the Page to the system user " +
                "with Create content + Manage page, give the token ${FB_SCOPES.joinToString(", ")}, generate it again and " +
                "paste it into IG_ACCESS_TOKEN (README → Facebook)")
        return p.str("name") to p.str("access_token")
    }

    /** `fb-check`: Page name, and which of the needed permissions the token lacks. */
    fun check(): List<String> {
        val (name, _) = page()
        val lines = mutableListOf("Facebook Page OK: $name (id $pageId)")
        val granted = runCatching {
            getJson("$GRAPH/me/permissions?access_token=${enc(ig.accessToken())}")["data"]?.jsonArray?.map { it.jsonObject }
                ?.filter { it["status"]?.jsonPrimitive?.content == "granted" }?.map { it.str("permission") }?.toSet()
        }.getOrNull()
        lines += when {
            granted == null -> "Permissions: can't read them (fine for some system-user tokens; the first post will tell)"
            FB_SCOPES.all { it in granted } -> "Permissions OK: ${FB_SCOPES.joinToString(", ")}"
            else -> "⚠ Missing permissions: ${FB_SCOPES.filter { it !in granted }.joinToString(", ")} — add them and generate the token again"
        }
        return lines
    }

    /** Facebook refused this file (upload 4xx or processing error): try the next version. */
    private class Rejected(msg: String) : IllegalStateException(msg)

    /**
     * Publishes [video] as a Reel on the Page: start an upload session, send the bytes, finish with
     * video_state=PUBLISHED, then wait until it's published. If Facebook refuses the file, tries a re-encoded
     * copy, then a muted one, like Instagram. Returns video id, link and what was done to the sound (null = nothing).
     */
    fun postReel(video: File, caption: String): Triple<String, String?, String?> {
        val (_, pageTok) = page()
        var lastError = ""
        val variants: List<Pair<String?, () -> File>> = listOf(null to { video }, "re-encoded" to { reencode(video) }, "muted" to { muted(video) })
        for ((audio, make) in variants) {
            val file = try { make() } catch (e: Exception) { log("Facebook: ${e.message}"); continue }
            try {
                if (audio != null) log("Facebook: trying ${video.name} $audio…")
                val id = upload(file, caption, pageTok)
                return Triple(id, permalink(id, pageTok), audio)
            } catch (e: Rejected) {
                lastError = e.message ?: "rejected"
                log("Facebook: $lastError")
            } finally {
                if (file != video) file.delete()
            }
        }
        error("Facebook refused every version: $lastError")
    }

    private fun upload(video: File, caption: String, pageTok: String): String {
        val start = postForm("$GRAPH/$pageId/video_reels", mapOf("upload_phase" to "start", "access_token" to pageTok))
        val videoId = start.str("video_id")
        val uploadUrl = start["upload_url"]?.jsonPrimitive?.content ?: "https://rupload.facebook.com/video-upload/v27.0/$videoId"

        val (code, body) = try {
            uploadHttp.send(
                HttpRequest.newBuilder(URI(uploadUrl)).timeout(Duration.ofMinutes(10))
                    .header("Authorization", "OAuth $pageTok")
                    .header("offset", "0")
                    .header("file_size", video.length().toString())
                    .POST(HttpRequest.BodyPublishers.ofFile(video.toPath())).build(),
                HttpResponse.BodyHandlers.ofString(),
            ).let { it.statusCode() to it.body() }
        } catch (e: java.io.IOException) {
            0 to (e.message ?: e.javaClass.simpleName)
        }
        if (code != 200) {
            val msg = "upload failed ($code): ${body.take(300)}"
            if (code in 400..499) throw Rejected(msg) else error(msg) // 4xx = this file; else network/server: next posting time
        }

        val done = postForm("$GRAPH/$pageId/video_reels", mapOf(
            "upload_phase" to "finish", "video_id" to videoId, "video_state" to "PUBLISHED",
            "description" to caption, "access_token" to pageTok,
        ))
        check(done["success"]?.jsonPrimitive?.content != "false") { "Facebook didn't accept the Reel: $done" }
        waitPublished(videoId, pageTok)
        return videoId
    }

    /**
     * Waits until the Reel is published. A processing error is the file's fault (next version). If it's still
     * processing after 20 minutes it's counted as posted anyway: retrying could put it on the Page twice.
     */
    private fun waitPublished(videoId: String, pageTok: String) {
        val deadline = Instant.now().plus(Duration.ofMinutes(20))
        while (true) {
            val st = getJson("$GRAPH/$videoId?fields=status&access_token=${enc(pageTok)}")["status"]?.jsonObject
            val phases = listOf("uploading_phase", "processing_phase", "publishing_phase").associateWith { st?.get(it)?.jsonObject }
            phases.entries.firstOrNull { it.value?.get("status")?.jsonPrimitive?.content == "error" }?.let { (name, ph) ->
                throw Rejected("Facebook rejected the video ($name): ${ph?.get("errors") ?: ph}")
            }
            if (st?.get("video_status")?.jsonPrimitive?.content == "error") throw Rejected("Facebook rejected the video: $st")
            if (phases["publishing_phase"]?.get("status")?.jsonPrimitive?.content == "complete") return
            if (!Instant.now().isBefore(deadline)) {
                log("Facebook: $videoId still processing after 20 minutes (${st}); counting it as posted so it isn't uploaded twice")
                return
            }
            Thread.sleep(15_000)
        }
    }

    private fun permalink(videoId: String, pageTok: String): String? = runCatching {
        getJson("$GRAPH/$videoId?fields=permalink_url&access_token=${enc(pageTok)}")["permalink_url"]?.jsonPrimitive?.content
            ?.let { if (it.startsWith("http")) it else "https://www.facebook.com$it" }
    }.getOrNull()

    /** Posts one clip and records it in fb_posted.json (a failure counts as an attempt). */
    override fun postClip(dir: File, c: ClipOut): PostResult {
        gap.waitTurn()
        log("Facebook: posting ${dir.name}/${c.file} (score ${c.score}/10)…")
        try {
            val (id, link, audio) = postReel(File(dir, c.file), caption(c))
            recordAttempt(dir, c, platform, mediaId = id, permalink = link, audio = audio)
            log("Facebook: posted ${c.file}${audio?.let { " ($it)" } ?: ""} → ${link ?: id}")
            if (audio != null) Telegram.notify("🔇 <b>Facebook</b> took <code>${Telegram.esc("${dir.name}/${c.file}")}</code> " +
                "only <b>$audio</b>.\n${Telegram.esc(link ?: id)}")
            return PostResult.POSTED
        } catch (e: Exception) {
            recordAttempt(dir, c, platform, error = e.message)
            return PostResult.FAILED
        } finally {
            gap.markPosted()
        }
    }

    // ---------- http helpers ----------
    private val fbJson = Json { ignoreUnknownKeys = true }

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
        val body = runCatching { fbJson.parseToJsonElement(res.body()).jsonObject }.getOrNull()
        check(res.statusCode() == 200 && body != null) { "Facebook API ${res.statusCode()}: ${res.body().take(500)}" }
        return body!!
    }

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content ?: error("Facebook API: no '$key' in $this")
    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)
}

/**
 * Clips folders that existed when Facebook was switched on never join its queue (no flood of old clips).
 * Written once, the first time it's needed; remove a line to put that folder back, or use `fb post <folder>`.
 */
object FacebookSkip {
    private val file get() = File(File(System.getenv("IG_TOKEN_FILE") ?: "./ig_token.json").absoluteFile.parentFile, "fb_skip.txt")

    fun names(): Set<String> {
        if (!file.exists()) {
            val existing = clipsDir().listFiles { f -> f.isDirectory && File(f, "clips.json").exists() }
                ?.map { it.name }?.sorted().orEmpty()
            file.apply { parentFile?.mkdirs() }.writeText(existing.joinToString("") { "$it\n" })
            log("Facebook: first start: ${existing.size} existing clips folder(s) won't go to Facebook (list in ${file.path})")
        }
        return file.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }
}
