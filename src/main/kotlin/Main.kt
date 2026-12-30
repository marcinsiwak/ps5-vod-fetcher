import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

// ---------- Config (env vars) ----------
data class Config(
    val clientId: String = env("YT_CLIENT_ID"),
    val clientSecret: String = env("YT_CLIENT_SECRET"),
    val downloadDir: File = File(System.getenv("DOWNLOAD_DIR") ?: "./vods"),
    val stateFile: File = File(System.getenv("STATE_FILE") ?: "./processed.txt"),
    val pollSeconds: Long = System.getenv("POLL_SECONDS")?.toLong() ?: 300,
    // Run the whole cycle (fetch → download → clip → post) once a day at this local time.
    // RUN_AT=off (or empty) falls back to polling every POLL_SECONDS.
    val runAt: LocalTime? = (System.getenv("RUN_AT") ?: "04:00").trim()
        .takeUnless { it.isEmpty() || it.equals("off", ignoreCase = true) }?.let(LocalTime::parse),
    val runZone: ZoneId = ZoneId.of(System.getenv("RUN_TZ")?.takeIf { it.isNotBlank() } ?: "Europe/Warsaw"),
    // Only grab streams that ended within this window (avoids downloading your whole history on first run).
    // Daily mode defaults to 48 h so a VOD that wasn't ready yet still gets picked up the next day.
    val lookbackHours: Long = System.getenv("LOOKBACK_HOURS")?.toLong() ?: if (runAt != null) 48 else 24,
    // Optional: Netscape cookies file, needed only if your broadcasts are PRIVATE (unlisted works without)
    val cookiesFile: String? = System.getenv("YT_COOKIES_FILE"),
    // Optional: command run after a successful download, file path appended as last arg (e.g. upload to S3)
    val postDownloadCmd: String? = System.getenv("POST_DOWNLOAD_CMD"),
    // Delete downloaded VODs this many days after download (0 = keep forever). Clips are kept.
    val vodRetentionDays: Long = System.getenv("VOD_RETENTION_DAYS")?.takeIf { it.isNotBlank() }?.toLong() ?: 7,
)

fun env(name: String) = System.getenv(name) ?: error("Missing env var $name")

// ---------- API models ----------
private val json = Json { ignoreUnknownKeys = true }

@Serializable data class TokenResponse(val access_token: String, val expires_in: Long, val refresh_token: String? = null)
@Serializable data class BroadcastList(val items: List<Broadcast> = emptyList())
@Serializable data class Broadcast(val id: String, val snippet: Snippet)
@Serializable data class Snippet(val title: String, val actualEndTime: String? = null)

// ---------- YouTube client ----------
class YouTube(private val cfg: Config) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build()
    private var token: String? = null
    private var tokenExpiry: Instant = Instant.EPOCH

    /** Set once the login-expired Telegram message went out, so polling doesn't repeat it. Cleared when it works again. */
    private var expiryNotified = false

    /** Where the working refresh token came from (yt_token.json or YT_REFRESH_TOKEN). */
    var tokenSource: String? = null
        private set

    /**
     * A fresh access token. Tries the `yt-login` token first, then YT_REFRESH_TOKEN; the token file is
     * re-read each time, so `yt-login` takes effect without a restart. If Google refuses all of them
     * (invalid_grant), throws [YouTubeLoginExpired] and tells you once on Telegram.
     */
    fun accessToken(): String {
        if (token != null && Instant.now().isBefore(tokenExpiry)) return token!!
        val candidates = YtAuth.candidates()
        if (candidates.isEmpty()) throw YouTubeLoginExpired("No YouTube login: run yt-login (or set YT_REFRESH_TOKEN)")
        var lastError = ""
        for ((refresh, source) in candidates) {
            val form = mapOf(
                "client_id" to cfg.clientId,
                "client_secret" to cfg.clientSecret,
                "refresh_token" to refresh,
                "grant_type" to "refresh_token",
            ).entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, Charsets.UTF_8)}" }

            val res = http.send(
                HttpRequest.newBuilder(URI("https://oauth2.googleapis.com/token"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            if (res.statusCode() == 200) {
                val t = json.decodeFromString<TokenResponse>(res.body())
                // Google rarely rotates the refresh token, but if it does, keep the new one
                t.refresh_token?.takeIf { it != refresh }?.let { YtAuth.save(it); log("YouTube: saved the new refresh token Google sent") }
                if (expiryNotified) Telegram.notify("✅ <b>YouTube</b> login works again.")
                expiryNotified = false
                tokenSource = source
                token = t.access_token
                tokenExpiry = Instant.now().plusSeconds(t.expires_in - 60)
                return t.access_token
            }
            // invalid_grant = this refresh token is dead: try the next one. Anything else (outage, bad client id) is not a login problem.
            if (!res.body().contains("invalid_grant")) error("Token refresh failed (${res.statusCode()}): ${res.body()}")
            lastError = "$source: ${res.body().replace(Regex("\\s+"), " ").take(200)}"
        }
        if (!expiryNotified) {
            expiryNotified = true
            Telegram.notify("🔑 <b>YouTube login expired or was revoked</b>, no new VODs will be downloaded.\n" +
                "Fix: <code>docker exec -it vod-fetcher /app/bin/ps5-vod-fetcher yt-login</code>\n" +
                "If this happens every ~7 days, set the Google OAuth consent screen to <b>In production</b>.")
        }
        throw YouTubeLoginExpired("YouTube login expired or was revoked ($lastError). Run yt-login to log in again " +
            "(and set the OAuth consent screen to \"In production\" if this happens every 7 days)")
    }

    /** Your own broadcasts that have ended. broadcastType=all catches both event + persistent (PS5) streams. */
    fun completedBroadcasts(): List<Broadcast> {
        val url = "https://www.googleapis.com/youtube/v3/liveBroadcasts" +
            "?part=snippet&broadcastStatus=completed&broadcastType=all&maxResults=25"
        val res = http.send(
            HttpRequest.newBuilder(URI(url)).header("Authorization", "Bearer ${accessToken()}").GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        check(res.statusCode() == 200) { "liveBroadcasts.list failed (${res.statusCode()}): ${res.body()}" }
        return json.decodeFromString<BroadcastList>(res.body()).items
    }
}

// ---------- Download ----------
fun download(cfg: Config, b: Broadcast): File? {
    cfg.downloadDir.mkdirs()
    val cmd = mutableListOf(
        "yt-dlp",
        "-f", "bv*+ba/b",
        "--merge-output-format", "mp4",
        "--no-progress",
        "--no-mtime", // file date = download date, used by clipPending and deleteOldVods
        "--print", "after_move:filepath",
        "-o", "${cfg.downloadDir.absolutePath}/%(upload_date)s_%(title).80B_%(id)s.%(ext)s",
    )
    cfg.cookiesFile?.let { cmd += listOf("--cookies", it) }
    cmd += "https://www.youtube.com/watch?v=${b.id}"

    val p = ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val out = p.inputStream.bufferedReader().readText().trim()
    return if (p.waitFor() == 0 && out.isNotEmpty()) File(out.lines().last()) else null
}

fun runPostCmd(cfg: Config, file: File) {
    val base = cfg.postDownloadCmd ?: return
    val p = ProcessBuilder(listOf("sh", "-c", "$base \"\$1\"", "sh", file.absolutePath)).inheritIO().start()
    if (p.waitFor() != 0) log("Post-download command failed for ${file.name}")
}

/** Deletes VODs (and leftover partial downloads) older than VOD_RETENTION_DAYS. processed.txt keeps them from being re-downloaded. */
fun deleteOldVods(cfg: Config) {
    if (cfg.vodRetentionDays <= 0) return
    val cutoff = System.currentTimeMillis() - cfg.vodRetentionDays * 86_400_000
    val videoExt = setOf("mp4", "mkv", "webm", "part", "ytdl")
    cfg.downloadDir.listFiles { f -> f.isFile && f.extension in videoExt && f.lastModified() < cutoff }?.forEach { f ->
        if (f.delete()) log("Deleted ${f.name} (older than ${cfg.vodRetentionDays} days)")
        else log("Could not delete ${f.name}")
    }
}

fun log(msg: String) = println("[${Instant.now()}] $msg")

// ---------- Clipping ----------
/** Clip every recent VOD that has no clips.json yet — new downloads plus earlier failures (retried each poll). */
fun clipPending(cfg: Config, clipper: Clipper?) {
    val cutoff = System.currentTimeMillis() - cfg.lookbackHours * 3_600_000
    val vods = cfg.downloadDir.listFiles { f -> f.extension == "mp4" && f.lastModified() > cutoff } ?: return
    for (vod in vods.sortedBy { it.lastModified() }) {
        if (clipper == null) { // no Claude CLI: just tell the user once per VOD
            if (!clipFolder(vod).exists()) writeManualNote(
                vod, "AI clipping is off (the Claude Code CLI is not installed, or CLIP_ENABLED=false).",
                "Install Claude Code (https://claude.com/claude-code), log in (or set CLAUDE_CODE_OAUTH_TOKEN) and restart",
            )
            continue
        }
        try {
            clipper.process(vod)
        } catch (e: Exception) {
            log("Clipper failed for ${vod.name}, will retry next poll: ${e.message}")
        }
    }
}

// ---------- Main loop ----------
fun main(args: Array<String>) {
    if (args.isEmpty()) return service()
    // Manual commands: print a clean error instead of a stack trace
    try {
        command(args)
    } catch (e: Exception) {
        log("Error: ${e.message}")
        kotlin.system.exitProcess(1)
    }
}

/** Pulls `--max N` out of [rest] (if present) into the clip config. */
fun clipConfigWithMax(rest: MutableList<String>): ClipConfig {
    var cfg = ClipConfig.fromEnv() ?: error("The Claude Code CLI (claude) is not installed, or CLIP_ENABLED=false")
    val i = rest.indexOf("--max")
    if (i >= 0) {
        val n = rest.getOrNull(i + 1)?.toIntOrNull()?.takeIf { it > 0 } ?: error("--max needs a number, e.g. --max 5")
        cfg = cfg.copy(maxClips = n)
        rest.subList(i, i + 2).clear()
    }
    return cfg
}

/** A VOD already downloaded to DOWNLOAD_DIR (file names end in _<video id>.mp4). */
/** The YouTube video id in [s]: a bare id, or a watch / youtu.be / live / shorts link. Null if [s] isn't one. */
fun videoId(s: String): String? {
    val id = "[A-Za-z0-9_-]{11}"
    Regex("^$id$").find(s)?.let { return it.value }
    return Regex("(?:[?&]v=|youtu\\.be/|/live/|/shorts/|/embed/)($id)").find(s)?.groupValues?.get(1)
}

/**
 * Resolves [which] (number from `list`, video id or YouTube link) and returns the downloaded VOD,
 * downloading it if needed. [force] deletes an existing copy and downloads it again.
 * The id goes into processed.txt, so the service won't download it a second time.
 */
fun fetchVod(cfg: Config, which: String, force: Boolean): File {
    val b = which.toIntOrNull()?.let { n ->
        val vods = YouTube(cfg).completedBroadcasts()
        vods.getOrNull(n - 1)?.also { log("VOD $n: '${it.snippet.title}' (${it.id})") }
            ?: error("No VOD number $n (there are ${vods.size}; see `list`)")
    } ?: videoId(which)?.let { Broadcast(it, Snippet(title = it)).also { b -> log("VOD ${b.id}") } }
        ?: error("'$which' is not a number from `list`, a video id or a YouTube link")

    downloadedVod(cfg, b)?.let { existing ->
        if (!force) return existing.also { log("Already downloaded: ${it.name} (add --force to download it again)") }
        log("--force: deleting ${existing.name} and downloading again")
        check(existing.delete()) { "Could not delete ${existing.absolutePath}" }
    }
    log("Downloading…")
    val file = download(cfg, b)
        ?: error("Download failed for ${b.id} (if the stream just ended, YouTube may still be processing it)")
    val processed = cfg.stateFile.takeIf { it.exists() }?.readLines()?.map { it.trim() }.orEmpty()
    if (b.id !in processed) cfg.stateFile.apply { absoluteFile.parentFile?.mkdirs() }.appendText("${b.id}\n")
    return file
}

/** The VOD a clips folder was made from: same name, or with a `_2`, `_3`… re-run suffix removed. */
fun vodForClipFolder(cfg: Config, dir: File): File? {
    val names = listOf(dir.name, dir.name.replace(Regex("_\\d+$"), "")).distinct()
    val vods = cfg.downloadDir.listFiles { f -> f.isFile && f.extension.lowercase() in setOf("mp4", "mkv", "webm") }.orEmpty()
    return names.firstNotNullOfOrNull { n -> vods.firstOrNull { it.nameWithoutExtension.take(100) == n } }
}

fun downloadedVod(cfg: Config, b: Broadcast): File? =
    cfg.downloadDir.listFiles { f -> f.extension == "mp4" && f.nameWithoutExtension.endsWith("_${b.id}") }?.firstOrNull()

fun command(args: Array<String>) {
    // Manual mode: ps5-vod-fetcher clip [--max N] <video.mp4> [more.mp4 ...]
    if (args.firstOrNull() == "clip") {
        val rest = args.drop(1).toMutableList()
        val clipper = Clipper(clipConfigWithMax(rest))
        if (rest.isEmpty()) error("Usage: clip [--max N] <video.mp4> [more.mp4 ...]")
        rest.forEach { clipper.process(File(it), newRun = true) }
        return
    }
    // Re-render horizontal clips with the current CLIP_ZOOM: ps5-vod-fetcher rezoom [clips folder...]
    // (no folder = every folder still in the posting queue)
    if (args.firstOrNull() == "rezoom") {
        val cfg = Config()
        val clipper = Clipper(ClipConfig())
        val dirs = args.drop(1).map { File(it) }.ifEmpty {
            clipsDir().listFiles { f -> f.isDirectory && File(f, "clips.json").exists() && !File(f, "POSTED.txt").exists() }
                ?.sortedBy { it.name }.orEmpty()
        }
        if (dirs.isEmpty()) return println("No clip folders to re-render (the posting queue is empty).")
        var total = 0
        for (dir in dirs) {
            if (!File(dir, "clips.json").exists()) { log("${dir.name}: no clips.json, skipped"); continue }
            val vod = vodForClipFolder(cfg, dir)
                ?: run { log("${dir.name}: the VOD is no longer in ${cfg.downloadDir.path} (deleted after VOD_RETENTION_DAYS?), skipped"); null }
                ?: continue
            log("${dir.name}: re-rendering from ${vod.name}…")
            total += clipper.rerender(dir, vod)
        }
        log("Done: $total clip(s) re-rendered with CLIP_ZOOM=${ClipConfig().zoom}")
        return
    }
    // Re-render Stories with the current Story settings (replay speed, prompt, zoom): ps5-vod-fetcher restory [clips folder...]
    // (no folder = every folder still in the Story queue). Same moments, no Claude call.
    if (args.firstOrNull() == "restory") {
        val cfg = Config()
        val clipper = Clipper(ClipConfig())
        val dirs = args.drop(1).map { File(it) }.ifEmpty {
            clipsDir().listFiles { f -> f.isDirectory && File(f, "clips.json").exists() && !File(f, Platform.STORY.doneFile).exists() }
                ?.sortedBy { it.name }.orEmpty()
        }
        var total = 0
        for (dir in dirs) {
            if (!File(dir, "clips.json").exists() || clipsFor(dir, Platform.STORY).isEmpty()) continue
            val vod = vodForClipFolder(cfg, dir)
                ?: run { log("${dir.name}: the VOD is no longer in ${cfg.downloadDir.path} (deleted after VOD_RETENTION_DAYS?), skipped"); null }
                ?: continue
            log("${dir.name}: re-rendering Stories from ${vod.name}…")
            total += clipper.restory(dir, vod)
        }
        log(if (total == 0) "No Stories re-rendered (none waiting, or their VODs are gone)" else "Done: $total Story(s) re-rendered")
        return
    }
    // New captions + keywords (current caption rules) for clips not posted yet: ps5-vod-fetcher recaption [clips folder...]
    // (no folder = every folder still in a posting queue). Moments, files and scores stay the same.
    if (args.firstOrNull() == "recaption") {
        val platforms = activePlatforms().filter { it.kind == KIND_REEL } // Stories have no caption
        val dirs = args.drop(1).map { File(it) }.ifEmpty {
            clipsDir().listFiles { f -> f.isDirectory && File(f, "clips.json").exists() && platforms.any { !File(f, it.doneFile).exists() } }
                ?.sortedBy { it.name }.orEmpty()
        }
        if (dirs.isEmpty()) return println("No clip folders to recaption (the posting queues are empty).")
        val clipper = Clipper(ClipConfig())
        var total = 0
        for (dir in dirs) {
            if (!File(dir, "clips.json").exists()) { log("${dir.name}: no clips.json, skipped"); continue }
            // clips still waiting for at least one platform (posted everywhere / deleted = left alone)
            val todo = readClips(dir).filter { c -> platforms.any { p -> unposted(dir, p).any { it.file == c.file } } }
            if (todo.isEmpty()) { log("${dir.name}: every clip is already posted, skipped"); continue }
            log("${dir.name}: writing new captions for ${todo.size} clip(s)…")
            try {
                total += clipper.recaption(dir, todo)
            } catch (e: ClipBlocked) {
                return log("Can't recaption: ${e.message} Fix: ${e.fix}")
            } catch (e: Exception) {
                log("${dir.name}: recaption failed, captions left as they were: ${e.message}")
            }
        }
        log("Done: $total clip(s) got new captions (see captions.md in each folder)")
        return
    }
    // Numbered list of your finished streams (newest first): ps5-vod-fetcher list
    if (args.firstOrNull() == "list") {
        val cfg = Config()
        val vods = YouTube(cfg).completedBroadcasts()
        if (vods.isEmpty()) return println("No finished streams found on your channel.")
        vods.forEachIndexed { n, b ->
            val ended = b.snippet.actualEndTime?.take(16)?.replace('T', ' ') ?: "?"
            val mark = if (downloadedVod(cfg, b) != null) "  [downloaded]" else ""
            println("%3d. %s  %s  (%s)%s".format(n + 1, ended, b.snippet.title, b.id, mark))
        }
        return
    }
    // Download one VOD: ps5-vod-fetcher download <number from list | video id | YouTube link> [--force]
    if (args.firstOrNull() == "download") {
        val rest = args.drop(1).toMutableList()
        val force = rest.remove("--force")
        val which = rest.singleOrNull() ?: error("Usage: download <number from list | video id | YouTube link> [--force]")
        val cfg = Config()
        val file = fetchVod(cfg, which, force)
        log("VOD file: ${file.absolutePath} (${file.length() / 1_048_576} MB)")
        return
    }
    // Download (if needed) and clip one VOD:
    // ps5-vod-fetcher clip-vod <number from list | video id | YouTube link> [--max N] [--force]
    // --force downloads it again even if it's already there.
    if (args.firstOrNull() == "clip-vod") {
        val rest = args.drop(1).toMutableList()
        val force = rest.remove("--force")
        val clipCfg = clipConfigWithMax(rest)
        val which = rest.singleOrNull()
            ?: error("Usage: clip-vod <number from list | video id | YouTube link> [--max N] [--force]")
        val cfg = Config()
        val file = fetchVod(cfg, which, force)
        val out = Clipper(clipCfg).process(file, newRun = true)
        log(if (out != null) "Done → ${out.absolutePath}" else "No clips made, see the note above")
        return
    }
    // Post now: ps5-vod-fetcher post <clips folder> [more folders ...] [--all]
    // Posts each folder's next clip (best first), or every remaining clip with --all (5 minutes apart).
    if (args.firstOrNull() == "post") {
        val all = "--all" in args
        val dirs = args.drop(1).filter { it != "--all" }
        if (dirs.isEmpty()) error("Usage: post <clips folder> [more folders ...] [--all]")
        val ig = Instagram.fromEnv() ?: error("Set IG_ACCESS_TOKEN to post to Instagram")
        val (_, username) = ig.account()
        log("Instagram: posting as @$username")
        dirs.forEach { postFolder(ig, File(it), all) }
        return
    }
    // What gets posted when (every platform): ps5-vod-fetcher queue
    // Drop everything waiting, post only new VODs from now on: ps5-vod-fetcher queue clear [--ig|--story|--tiktok]
    // Post the next N queued clips now instead of waiting for their time: ps5-vod-fetcher queue post [N|all] [--ig|--story|--tiktok]
    // Without a flag, clear/post act on Instagram Reels only (as before the other platforms existed).
    if (args.firstOrNull() == "queue") {
        val flags = Platform.entries.joinToString("|") { it.flag }
        val usage = "Usage: queue | queue clear [$flags] | queue post [N|all] [$flags]"
        val rest = args.drop(1).toMutableList()
        val p = Platform.entries.firstOrNull { rest.remove(it.flag) } ?: Platform.INSTAGRAM
        return when (rest.getOrNull(0)) {
            null -> printQueue(activePlatforms())
            "clear" -> clearQueue(p, PostConfig.fromEnv(p))
            "post" -> {
                val n = when (val a = rest.getOrNull(1)) {
                    null -> 1
                    "all" -> Int.MAX_VALUE
                    else -> a.toIntOrNull()?.takeIf { it > 0 } ?: error(usage)
                }
                postFromQueue(poster(p), PostConfig.fromEnv(p), n)
            }
            else -> error(usage)
        }
    }
    // Log in to YouTube again (when the refresh token expired / was revoked): ps5-vod-fetcher yt-login [pasted redirect URL]
    if (args.firstOrNull() == "yt-login") {
        val cfg = Config()
        val pasted = args.getOrNull(1) ?: run {
            println("1. Open this in a browser, pick your YouTube account and allow access:\n\n${YtAuth.loginUrl(cfg.clientId)}\n")
            println("2. The browser then shows \"can't connect\" (that's expected). Copy the WHOLE address from its address bar.")
            print("3. Paste it here and press Enter: ")
            System.out.flush()
            readlnOrNull()?.takeIf { it.isNotBlank() }
                ?: return println("\nNo input (run without -it?). Finish with: yt-login '<pasted URL>'")
        }
        YtAuth.finishLogin(cfg.clientId, cfg.clientSecret, pasted)
        val n = YouTube(cfg).completedBroadcasts().size
        log("YouTube: logged in, token saved to ${YtAuth.tokenFile.path} ($n finished stream(s) visible). " +
            "The running service picks it up on its next run.")
        return
    }
    // Check the YouTube login: ps5-vod-fetcher yt-check
    if (args.firstOrNull() == "yt-check") {
        val yt = YouTube(Config())
        val n = yt.completedBroadcasts().size
        log("YouTube login OK (token from ${yt.tokenSource}), $n finished stream(s) visible")
        return
    }
    // Log in to TikTok (once; again after ~180 days): ps5-vod-fetcher tiktok-login [pasted redirect URL]
    if (args.firstOrNull() == "tiktok-login") {
        val tt = TikTok.fromEnv() ?: error("Set TIKTOK_CLIENT_KEY and TIKTOK_CLIENT_SECRET first (README → TikTok)")
        val pasted = args.getOrNull(1) ?: run {
            println("1. Open this in a browser and allow access:\n\n${tt.loginUrl()}\n")
            println("2. The browser then shows \"can't connect\" (that's expected). Copy the WHOLE address from its address bar.")
            print("3. Paste it here and press Enter: ")
            System.out.flush()
            readlnOrNull()?.takeIf { it.isNotBlank() }
                ?: return println("\nNo input (run without -it?). Finish with: tiktok-login '<pasted URL>'")
        }
        tt.finishLogin(pasted)
        log("TikTok: logged in as ${tt.displayName()}; login valid for ${tt.loginDaysLeft()} days")
        return
    }
    // Check the TikTok login: ps5-vod-fetcher tiktok-check
    if (args.firstOrNull() == "tiktok-check") {
        val tt = TikTok.fromEnv() ?: error("Set TIKTOK_CLIENT_KEY and TIKTOK_CLIENT_SECRET first")
        log("TikTok login OK: ${tt.displayName()}; run tiktok-login again within ${tt.loginDaysLeft()} days")
        TikTokPause.reason()?.let { log("TikTok is PAUSED: $it") }
        return
    }
    // Real draft in your inbox, nothing recorded: ps5-vod-fetcher tiktok-test <video> [--safe]
    if (args.firstOrNull() == "tiktok-test") {
        val tt = TikTok.fromEnv() ?: error("Set TIKTOK_CLIENT_KEY and TIKTOK_CLIENT_SECRET first")
        val video = args.drop(1).firstOrNull { !it.startsWith("--") } ?: error("Usage: tiktok-test <video.mp4> [--safe]")
        try { tt.testUpload(File(video), "--safe" in args) } catch (e: Exception) { log("TikTok test: FAILED: ${e.message}") }
        return
    }
    // Send to your TikTok inbox now: ps5-vod-fetcher tiktok post <clips folder> [more folders ...] [--all]
    if (args.firstOrNull() == "tiktok") {
        if (args.getOrNull(1) != "post") error("Usage: tiktok post <clips folder> [more folders ...] [--all]")
        val all = "--all" in args
        val dirs = args.drop(2).filter { it != "--all" }
        if (dirs.isEmpty()) error("Usage: tiktok post <clips folder> [more folders ...] [--all]")
        val tt = poster(Platform.TIKTOK)
        dirs.forEach { postFolder(tt, File(it), all) }
        return
    }
    // Post Stories now: ps5-vod-fetcher story post <clips folder> [more folders ...] [--all]
    if (args.firstOrNull() == "story") {
        if (args.getOrNull(1) != "post") error("Usage: story post <clips folder> [more folders ...] [--all]")
        val all = "--all" in args
        val dirs = args.drop(2).filter { it != "--all" }
        if (dirs.isEmpty()) error("Usage: story post <clips folder> [more folders ...] [--all]")
        val st = poster(Platform.STORY)
        dirs.forEach { postFolder(st, File(it), all) }
        return
    }
    // Post to the Facebook Page now: ps5-vod-fetcher fb post <clips folder> [more folders ...] [--all]
    if (args.firstOrNull() == "fb") {
        if (args.getOrNull(1) != "post") error("Usage: fb post <clips folder> [more folders ...] [--all]")
        val all = "--all" in args
        val dirs = args.drop(2).filter { it != "--all" }
        if (dirs.isEmpty()) error("Usage: fb post <clips folder> [more folders ...] [--all]")
        val fb = poster(Platform.FACEBOOK)
        dirs.forEach { postFolder(fb, File(it), all) }
        return
    }
    // Check the Facebook Page access: ps5-vod-fetcher fb-check
    if (args.firstOrNull() == "fb-check") {
        val fb = Facebook.fromEnv() ?: error("Set FB_PAGE_ID (and an EAA… IG_ACCESS_TOKEN) first (README → Facebook)")
        fb.check().forEach(::log)
        return
    }
    // Upload a Story without publishing, to see what Instagram rejects: ps5-vod-fetcher story-test <video> [--safe|--mute]
    if (args.firstOrNull() == "story-test") {
        val ig = Instagram.fromEnv() ?: error("Set IG_ACCESS_TOKEN first")
        val video = args.drop(1).firstOrNull { !it.startsWith("--") } ?: error("Usage: story-test <video.mp4> [--safe|--mute]")
        val variant = when {
            "--mute" in args -> "mute"
            "--safe" in args -> "safe"
            else -> ""
        }
        try { ig.testUpload(File(video), variant, story = true) } catch (e: Exception) { log("Instagram test: FAILED: ${e.message}") }
        return
    }
    // Find your Telegram chat id / send a test message: ps5-vod-fetcher telegram-setup
    if (args.firstOrNull() == "telegram-setup") return Telegram.setup()
    // Check the Instagram token: ps5-vod-fetcher ig-check
    if (args.firstOrNull() == "ig-check") {
        val ig = Instagram.fromEnv() ?: error("Set IG_ACCESS_TOKEN first")
        val (id, username) = ig.account()
        log("Instagram token OK: @$username (account id $id)")
        log("Instagram publishing limit: " + runCatching { ig.publishingLimit() }.getOrElse { "can't read it: ${it.message}" })
        return
    }
    // Upload without publishing, to see what Instagram rejects: ps5-vod-fetcher ig-test <video> [--safe|--mute]
    if (args.firstOrNull() == "ig-test") {
        val ig = Instagram.fromEnv() ?: error("Set IG_ACCESS_TOKEN first")
        val video = args.drop(1).firstOrNull { !it.startsWith("--") } ?: error("Usage: ig-test <video.mp4> [--safe|--mute]")
        val variant = when {
            "--mute" in args -> "mute"
            "--safe" in args -> "safe"
            else -> ""
        }
        try { ig.testUpload(File(video), variant) } catch (e: Exception) { log("Instagram test: FAILED: ${e.message}") }
        return
    }
    error("Unknown command '${args.first()}'. Use: list | rezoom [clips folder...] | restory [clips folder...] | recaption [clips folder...] | download <n|id|link> [--force] | clip-vod <n|id|link> [--max N] [--force] | clip [--max N] <video...> | post <clips folder...> [--all] | story post <clips folder...> [--all] | queue [clear | post [N|all]] [--ig|--story|--fb|--tiktok] | yt-login | yt-check | ig-check | ig-test <video> [--safe|--mute] | story-test <video> [--safe|--mute] | fb post <clips folder...> [--all] | fb-check | tiktok-login | tiktok-check | tiktok-test <video> [--safe] | tiktok post <clips folder...> [--all] | telegram-setup")
}

/** The configured poster for [p], or an error saying what to set. */
fun poster(p: Platform): Poster = when (p) {
    Platform.INSTAGRAM -> Instagram.fromEnv() ?: error("Set IG_ACCESS_TOKEN first")
    Platform.TIKTOK -> TikTok.fromEnv() ?: error("Set TIKTOK_CLIENT_KEY and TIKTOK_CLIENT_SECRET first (README → TikTok)")
    Platform.STORY -> Instagram.fromEnv()?.stories() ?: error("Set IG_ACCESS_TOKEN first")
    Platform.FACEBOOK -> Facebook.fromEnv() ?: error("Set FB_PAGE_ID (and an EAA… IG_ACCESS_TOKEN) first (README → Facebook)")
}

/** Platforms that are set up, in the order `queue` shows them. Stories come with Instagram. */
fun activePlatforms(): List<Platform> = listOfNotNull(
    Platform.INSTAGRAM,
    Platform.STORY.takeIf { Instagram.fromEnv() != null },
    Platform.FACEBOOK.takeIf { Facebook.fromEnv() != null },
    Platform.TIKTOK.takeIf { TikTok.fromEnv() != null },
)

// ---------- Service: fetch + clip (daily or polling), post one Reel per posting time ----------
fun service() {
    val cfg = Config()
    val yt = YouTube(cfg)
    val clipper = ClipConfig.fromEnv()?.let { Clipper(it) }
    val processed = cfg.stateFile.takeIf { it.exists() }?.readLines()?.toMutableSet() ?: mutableSetOf()
    val pc = PostConfig.fromEnv()
    log(if (cfg.runAt != null) "Started. Fetching daily at ${cfg.runAt} ${cfg.runZone}, saving to ${cfg.downloadDir.absolutePath}"
        else "Started. Polling every ${cfg.pollSeconds}s, saving to ${cfg.downloadDir.absolutePath}")
    log(if (cfg.vodRetentionDays > 0) "VODs are deleted ${cfg.vodRetentionDays} days after download (VOD_RETENTION_DAYS=0 keeps them)"
        else "VODs are kept forever (VOD_RETENTION_DAYS=0)")
    log(if (clipper != null) "Auto-clipping ON (shorts → ${ClipConfig.fromEnv()!!.outDir.absolutePath})"
        else "Auto-clipping OFF (Claude Code CLI not installed, or CLIP_ENABLED=false)")
    val ig = Instagram.fromEnv()
    log(when {
        ig == null -> "Instagram posting OFF (set IG_ACCESS_TOKEN to enable)"
        pc.times.isEmpty() -> "Instagram: scheduled posting OFF (POST_TIMES=off), post by hand with `post <folder>`"
        else -> "Instagram: one Reel at ${pc.times.joinToString(", ")} ${pc.zone}, best clips first, oldest VOD first" +
            (if (pc.autoPost) "" else " (only folders with an $APPROVED_MARKER file)") + ". See the plan with `queue`."
    })
    val spc = PostConfig.fromEnv(Platform.STORY)
    log(when {
        ig == null -> "Instagram Stories OFF (come with IG_ACCESS_TOKEN)"
        spc.times.isEmpty() -> "Instagram Stories: scheduled posting OFF (STORY_TIMES=off), post by hand with `story post <folder>`"
        else -> "Instagram Stories: one Story at ${spc.times.joinToString(", ")} ${spc.zone}, from each VOD's s01_… story clips" +
            if (ClipConfig().storyMax <= 0) " (STORY_MAX=0: no new ones are made)" else ""
    })
    val fb = Facebook.fromEnv()?.takeIf { f ->
        f.usableToken.also { if (!it) log("⚠ Facebook OFF: FB_PAGE_ID is set, but IG_ACCESS_TOKEN is an Instagram-login (IGAA…) token; " +
            "Facebook Reels need a Facebook-login (EAA…) one (README → Facebook)") }
    }
    val fpc = PostConfig.fromEnv(Platform.FACEBOOK)
    if (fb != null) log(if (fpc.times.isEmpty()) "Facebook: scheduled posting OFF (FB_TIMES=off), post by hand with `fb post <folder>`"
        else "Facebook: one Reel on Page ${fb.pageId} at ${fpc.times.joinToString(", ")} ${fpc.zone}, same clips as Instagram")
    else if (System.getenv("FB_PAGE_ID").isNullOrBlank()) log("Facebook OFF (set FB_PAGE_ID to enable)")
    val tt = TikTok.fromEnv()
    val tpc = PostConfig.fromEnv(Platform.TIKTOK)
    log(when {
        tt == null -> "TikTok OFF (set TIKTOK_CLIENT_KEY / TIKTOK_CLIENT_SECRET and run tiktok-login to enable)"
        tpc.times.isEmpty() -> "TikTok: scheduled drafts OFF (TIKTOK_TIMES=off), send by hand with `tiktok post <folder>`"
        else -> "TikTok: one inbox draft at ${tpc.times.joinToString(", ")} ${tpc.zone}, caption to Telegram" +
            if (Telegram.enabled) "" else " (Telegram NOT set up: you won't get the captions)"
    })
    log(if (Telegram.enabled) "Telegram notifications ON" else "Telegram notifications OFF (set TELEGRAM_BOT_TOKEN + TELEGRAM_CHAT_ID)")
    try {
        yt.accessToken()
        log("YouTube login OK (token from ${yt.tokenSource})")
    } catch (e: Exception) {
        log("⚠ YouTube: ${e.message}")
    }

    /** One posting schedule per platform; lastCheck = when we last looked for a due posting time. */
    class Schedule(val poster: Poster, val pc: PostConfig, var lastCheck: ZonedDateTime)
    val schedules = listOfNotNull(
        ig?.takeIf { pc.times.isNotEmpty() }?.let { Schedule(it, pc, ZonedDateTime.now(pc.zone)) },
        ig?.takeIf { spc.times.isNotEmpty() }?.let { Schedule(it.stories(), spc, ZonedDateTime.now(spc.zone)) },
        fb?.takeIf { fpc.times.isNotEmpty() }?.let { Schedule(it, fpc, ZonedDateTime.now(fpc.zone)) },
        tt?.takeIf { tpc.times.isNotEmpty() }?.let { Schedule(it, tpc, ZonedDateTime.now(tpc.zone)) },
    )
    logQueue(Platform.INSTAGRAM, pc)
    if (ig != null) logQueue(Platform.STORY, spc)
    if (fb != null) logQueue(Platform.FACEBOOK, fpc)
    if (tt != null) logQueue(Platform.TIKTOK, tpc)

    var nextFetch = if (cfg.runAt != null) nextAt(cfg.runAt, cfg.runZone) else ZonedDateTime.now(cfg.runZone)
    while (true) {
        val slots = schedules.mapNotNull { s -> s.pc.nextSlotAfter(s.lastCheck)?.let { s to it } }
        val wake = (listOf(nextFetch) + slots.map { it.second }).minOrNull()!!
        val wait = Duration.between(ZonedDateTime.now(), wake)
        if (wait.toMinutes() >= 1) log("Next: " + (listOf("fetch ${nextFetch.withZoneSameInstant(cfg.runZone).toLocalDateTime()}") +
            slots.map { (s, t) -> "${s.poster.platform.label} ${t.toLocalDateTime()}" }).joinToString(", "))
        if (!wait.isNegative) Thread.sleep(wait.toMillis())

        if (!ZonedDateTime.now().isBefore(nextFetch)) {
            fetchAndClip(cfg, yt, clipper, processed)
            nextFetch = if (cfg.runAt != null) nextAt(cfg.runAt, cfg.runZone)
                else ZonedDateTime.now(cfg.runZone).plusSeconds(cfg.pollSeconds)
        }
        for (s in schedules) {
            // A posting time passed (maybe while clipping ran): post one clip. Missed times don't pile up.
            val now = ZonedDateTime.now(s.pc.zone)
            val due = s.pc.nextSlotAfter(s.lastCheck)?.let { !it.isAfter(now) } == true
            s.lastCheck = now
            if (due) try { postNext(s.poster, s.pc) } catch (e: Exception) { log("${s.poster.platform.label}: error: ${e.message}") }
        }
    }
}

/** Check YouTube for finished streams, download new ones, clip pending VODs, delete old VODs. */
fun fetchAndClip(cfg: Config, yt: YouTube, clipper: Clipper?, processed: MutableSet<String>) {
    if (cfg.runAt != null) log("Daily run starting")
    try {
        val cutoff = Instant.now().minus(Duration.ofHours(cfg.lookbackHours))
        val fresh = yt.completedBroadcasts().filter { b ->
            b.id !in processed &&
                b.snippet.actualEndTime?.let { Instant.parse(it).isAfter(cutoff) } == true
        }
        for (b in fresh) {
            log("New finished stream: '${b.snippet.title}' (${b.id}) — downloading…")
            val file = download(cfg, b)
            if (file != null) {
                log("Saved ${file.name}")
                runPostCmd(cfg, file)
                processed += b.id
                cfg.stateFile.appendText("${b.id}\n")
            } else {
                // VOD often needs a few minutes of processing after the stream ends — retry next poll
                log("Download not ready/failed for ${b.id}, will retry")
            }
        }
    } catch (e: Exception) {
        log("Error: ${e.message}")
    }
    clipPending(cfg, clipper)
    try { deleteOldVods(cfg) } catch (e: Exception) { log("Cleanup error: ${e.message}") }
}

/** The next [time] in [zone] after now (DST-aware). */
fun nextAt(time: LocalTime, zone: ZoneId): ZonedDateTime {
    val now = ZonedDateTime.now(zone)
    val today = now.with(time).withSecond(0).withNano(0)
    return if (today.isAfter(now)) today else now.plusDays(1).with(time).withSecond(0).withNano(0)
}
