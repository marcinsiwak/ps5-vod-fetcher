import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

// ---------- Posting queues ----------
// Each platform has its own queue, schedule and per-folder state, with the same rules: one post per posting time,
// VODs oldest first, a VOD's clips best score first; a newer VOD waits until the older one is done. Clips scoring
// below NEVER_EXPIRE_SCORE that weren't posted within POST_MAX_AGE_DAYS of the stream are skipped.

const val NEVER_EXPIRE_SCORE = 7
val POST_GAP: Duration = Duration.ofMinutes(5)

/** Where clips go. Each one keeps its own state file and done-marker in every clips folder. */
enum class Platform(
    val label: String,
    /** per clip: posted / attempts (see [PostRecord]) */
    val stateFile: String,
    /** written when the folder has nothing left for this platform; the folder then leaves its queue */
    val doneFile: String,
    /** what one post is called in messages */
    val noun: String,
    val timesVar: String,
    /** CLI flag for `queue post` / `queue clear` */
    val flag: String,
    /** which clips of a folder go here: [KIND_REEL] or [KIND_STORY] (see [ClipOut.kind]) */
    val kind: String = KIND_REEL,
    val defaultTimes: String = "12:00,17:00,21:00",
) {
    INSTAGRAM("Instagram", "posted.json", "POSTED.txt", "Reel", "POST_TIMES", "--ig"),
    TIKTOK("TikTok", "tiktok.json", "TIKTOK_DONE.txt", "draft", "TIKTOK_TIMES", "--tiktok"),
    STORY("Instagram Story", "stories.json", "STORIES_DONE.txt", "Story", "STORY_TIMES", "--story",
        KIND_STORY, "10:00,15:00,19:30"),
    FACEBOOK("Facebook", "fb_posted.json", "FB_DONE.txt", "Reel", "FB_TIMES", "--fb", KIND_REEL, "12:30,17:30,21:30"),
}

/** What happened to one post attempt. PAUSED = an account-side problem: not the clip's fault, stop for now. */
enum class PostResult { POSTED, FAILED, PAUSED }

/** Something that can post clips to a [Platform]. */
interface Poster {
    val platform: Platform
    /** Throws if the token / account can't post right now (checked before a clip uses up an attempt). */
    fun ready()
    /** Posts one clip and records it in the folder's state file. */
    fun postClip(dir: File, c: ClipOut): PostResult
}

data class PostConfig(
    val times: List<LocalTime>,
    val zone: ZoneId,
    val maxAgeDays: Long,
    /** false = only folders with an APPROVED file join the queue */
    val autoPost: Boolean,
) {
    /** The first posting time strictly after [t], or null when the platform's times are off. */
    fun nextSlotAfter(t: ZonedDateTime): ZonedDateTime? {
        val local = t.withZoneSameInstant(zone)
        return (0L..1L).flatMap { d -> times.map { ZonedDateTime.of(local.toLocalDate().plusDays(d), it, zone) } }
            .firstOrNull { it.isAfter(local) }
    }

    companion object {
        fun fromEnv(p: Platform = Platform.INSTAGRAM) = PostConfig(
            times = parseTimes(p.timesVar, System.getenv(p.timesVar)?.takeIf { it.isNotBlank() } ?: p.defaultTimes),
            zone = ZoneId.of(System.getenv("RUN_TZ")?.takeIf { it.isNotBlank() } ?: "Europe/Warsaw"),
            maxAgeDays = System.getenv("POST_MAX_AGE_DAYS")?.takeIf { it.isNotBlank() }?.toLong() ?: 7,
            autoPost = System.getenv("AUTO_POST")?.lowercase() != "false",
        )

        /** "12:00,17:00,21:00" (also "9:30") → sorted times; "off" → none. */
        private fun parseTimes(name: String, s: String): List<LocalTime> {
            if (s.trim().equals("off", ignoreCase = true)) return emptyList()
            return s.split(",").map { it.trim() }.filter { it.isNotEmpty() }.map {
                val (h, m) = (it.split(":") + "0").map { p -> p.trim().toIntOrNull() ?: error("$name: bad time '$it'") }
                LocalTime.of(h, m)
            }.distinct().sorted()
        }
    }
}

// ---------- clips folder state ----------
private val stateJson = Json { ignoreUnknownKeys = true; prettyPrint = true }

fun readClips(dir: File): List<ClipOut> = stateJson.decodeFromString(File(dir, "clips.json").readText())

/** The folder's clips that go to [p]: Reels for Instagram / TikTok, the s01_… Stories for Instagram Stories. */
fun clipsFor(dir: File, p: Platform): List<ClipOut> = readClips(dir).filter { it.kind == p.kind }

fun readPosted(dir: File, p: Platform = Platform.INSTAGRAM): Map<String, PostRecord> =
    File(dir, p.stateFile).takeIf { it.exists() }
        ?.let { stateJson.decodeFromString<Map<String, PostRecord>>(it.readText()) } ?: emptyMap()

fun writePosted(dir: File, posted: Map<String, PostRecord>, p: Platform = Platform.INSTAGRAM) =
    File(dir, p.stateFile).writeText(stateJson.encodeToString(posted))

/** Clips not posted to [p] yet whose .mp4 still exists (deleted = rejected), best score first. */
fun unposted(dir: File, p: Platform = Platform.INSTAGRAM): List<ClipOut> {
    val posted = readPosted(dir, p)
    return clipsFor(dir, p).filter { File(dir, it.file).exists() && posted[it.file]?.mediaId == null }
        .sortedWith(compareByDescending<ClipOut> { it.score }.thenBy { it.startSec })
}

fun attempts(dir: File, c: ClipOut, p: Platform = Platform.INSTAGRAM) = readPosted(dir, p)[c.file]?.attempts ?: 0
fun gaveUp(dir: File, c: ClipOut, p: Platform = Platform.INSTAGRAM) = attempts(dir, c, p) >= MAX_ATTEMPTS

/**
 * Records one attempt at posting [c] to [p] (success when [mediaId] is set) and returns the new record.
 * Tells you on Telegram when the clip just used up its last attempt.
 */
fun recordAttempt(dir: File, c: ClipOut, p: Platform, mediaId: String? = null, permalink: String? = null,
                  error: String? = null, audio: String? = null): PostRecord {
    val posted = readPosted(dir, p).toMutableMap()
    val rec = posted[c.file] ?: PostRecord()
    val r = if (mediaId != null) rec.copy(mediaId = mediaId, permalink = permalink, postedAt = Instant.now().toString(),
        attempts = rec.attempts + 1, lastError = null, audio = audio)
    else rec.copy(attempts = rec.attempts + 1, lastError = error)
    posted[c.file] = r
    writePosted(dir, posted, p)
    if (mediaId == null) {
        log("${p.label}: failed ${c.file} (attempt ${r.attempts}/$MAX_ATTEMPTS): $error" +
            if (r.attempts >= MAX_ATTEMPTS) " — giving up on this clip" else " — retrying at the next posting time")
        if (r.attempts >= MAX_ATTEMPTS) Telegram.notify("❌ <b>${p.label}</b>: gave up on <code>${Telegram.esc("${dir.name}/${c.file}")}</code> " +
            "after $MAX_ATTEMPTS failed attempts.\n${Telegram.esc(error ?: "")}")
    }
    return r
}

data class QueueItem(val dir: File, val clip: ClipOut, val streamDate: LocalDate) {
    /** When this clip stops being posted automatically, or null if it never expires. */
    fun expiresAt(pc: PostConfig): ZonedDateTime? =
        if (clip.score >= NEVER_EXPIRE_SCORE || pc.maxAgeDays <= 0) null
        else streamDate.plusDays(pc.maxAgeDays + 1).atStartOfDay(pc.zone)
}

/** Stream date from the folder name (yt-dlp names start with the upload date, yyyyMMdd), else when it was clipped. */
fun streamDate(dir: File, zone: ZoneId): LocalDate =
    Regex("^(\\d{8})_").find(dir.name)?.groupValues?.get(1)
        ?.let { runCatching { LocalDate.parse(it, DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull() }
        ?: Instant.ofEpochMilli(File(dir, "clips.json").lastModified()).atZone(zone).toLocalDate()

/**
 * Everything waiting to be posted to [p], in posting order. With [finish], folders with nothing left
 * (all posted, given up, expired or deleted) get the platform's done-file and leave its queue for good.
 */
fun postQueue(p: Platform, pc: PostConfig, now: ZonedDateTime = ZonedDateTime.now(pc.zone), finish: Boolean = false): List<QueueItem> {
    val skip = when (p) {
        Platform.TIKTOK -> TikTokSkip.names()
        Platform.FACEBOOK -> FacebookSkip.names()
        else -> emptySet()
    }
    val dirs = clipsDir().listFiles { f ->
        f.isDirectory && File(f, "clips.json").exists() && !File(f, p.doneFile).exists() &&
            (pc.autoPost || File(f, APPROVED_MARKER).exists()) && f.name !in skip
    } ?: return emptyList()

    val queue = mutableListOf<QueueItem>()
    for (dir in dirs.sortedWith(compareBy<File>({ streamDate(it, pc.zone) }, { it.name }))) {
        try {
            val date = streamDate(dir, pc.zone)
            val items = unposted(dir, p).filter { !gaveUp(dir, it, p) }.map { QueueItem(dir, it, date) }
                .filter { it.expiresAt(pc)?.isAfter(now) ?: true }
            // a folder with nothing for this platform at all (e.g. no Stories: clipped before they existed) is just skipped
            if (items.isEmpty() && finish) { if (clipsFor(dir, p).isNotEmpty()) finishFolder(p, dir, pc, now) }
            else queue += items
        } catch (e: Exception) {
            log("Queue: skipping ${dir.name}: ${e.message}")
        }
    }
    return queue
}

/** Writes the platform's done-file: what happened to each clip. */
private fun finishFolder(p: Platform, dir: File, pc: PostConfig, now: ZonedDateTime, cleared: Boolean = false) {
    val posted = readPosted(dir, p)
    val date = streamDate(dir, pc.zone)
    val lines = clipsFor(dir, p).sortedByDescending { it.score }.map { c ->
        val rec = posted[c.file]
        val status = when {
            rec?.mediaId != null -> "posted ${rec.permalink ?: rec.mediaId}" + (rec.audio?.let { " ($it)" } ?: "")
            !File(dir, c.file).exists() -> "deleted, not posted"
            gaveUp(dir, c, p) -> "failed $MAX_ATTEMPTS times: ${rec?.lastError}"
            QueueItem(dir, c, date).expiresAt(pc)?.isAfter(now) == false -> "expired (score ${c.score} < $NEVER_EXPIRE_SCORE, older than ${pc.maxAgeDays} days)"
            cleared -> "cleared from the queue, not posted"
            else -> "not posted"
        }
        "${c.file} (${c.score}/10): $status"
    }
    File(dir, p.doneFile).writeText("${p.label} posting finished ${Instant.now()}\n\n" + lines.joinToString("\n") + "\n")
    log("${p.label}: done with ${dir.name}")
}

/**
 * `queue clear`: drops everything waiting for [p] now, so only VODs clipped from now on get posted there.
 * Each folder gets the done-file (delete it to put the folder back in the queue); posting a folder by hand still works.
 */
fun clearQueue(p: Platform, pc: PostConfig) {
    val now = ZonedDateTime.now(pc.zone)
    val byFolder = postQueue(p, pc, now).groupBy { it.dir }
    if (byFolder.isEmpty()) return println("The ${p.label} queue is already empty.")
    for ((dir, items) in byFolder) {
        finishFolder(p, dir, pc, now, cleared = true)
        println("Cleared ${items.size} clip(s) from ${dir.name}")
    }
    println("\nThe ${p.label} queue is empty: only VODs clipped from now on will be posted there.")
    println("To put a folder back: delete its ${p.doneFile}. To post one clip anyway: ${manualPostCmd(p)} <folder>.")
}

fun manualPostCmd(p: Platform) = when (p) {
    Platform.INSTAGRAM -> "post"
    Platform.TIKTOK -> "tiktok post"
    Platform.STORY -> "story post"
    Platform.FACEBOOK -> "fb post"
}

/** Posts the first clip in [poster]'s queue (one per posting time). */
fun postNext(poster: Poster, pc: PostConfig) {
    val p = poster.platform
    val next = postQueue(p, pc, finish = true).firstOrNull() ?: return log("${p.label}: posting time, but the queue is empty")
    if (!isReady(poster)) return
    poster.postClip(next.dir, next.clip)
    postQueue(p, pc, finish = true) // close the folder right away if that was its last clip
    logQueue(p, pc)
}

/**
 * Manual posting: the folder's next clip not yet on [poster]'s platform (best score first), or all of them with
 * [all] (5 minutes apart). Ignores the queue, expiry and the attempt limit, since you asked for it explicitly.
 */
fun postFolder(poster: Poster, dir: File, all: Boolean) {
    val p = poster.platform
    poster.ready() // token problems throw here, before any clip burns an attempt
    val todo = unposted(dir, p)
    if (todo.isEmpty()) return log("${p.label}: nothing left to post in ${dir.name}")
    for (c in if (all) todo else todo.take(1)) {
        if (poster.postClip(dir, c) == PostResult.PAUSED) break
    }
    val left = unposted(dir, p).size
    log("${p.label}: ${dir.name}: $left clip(s) left" + if (left > 0 && !all) " (run again for the next one, or add --all)" else "")
}

/** A bad token is not the clip's fault: check it first so no clip burns an attempt. Tells you on Telegram. */
fun isReady(poster: Poster): Boolean {
    val p = poster.platform
    return try {
        poster.ready()
        true
    } catch (e: Exception) {
        val fix = when (p) {
            Platform.TIKTOK -> "run tiktok-login"
            Platform.FACEBOOK -> "check IG_ACCESS_TOKEN / FB_PAGE_ID with fb-check"
            else -> "fix IG_ACCESS_TOKEN"
        }
        log("${p.label}: can't post, token problem ($fix): ${e.message}")
        TokenAlert.problem(p, "🔑 <b>${p.label}</b>: can't post, token problem ($fix).\n${Telegram.esc(e.message ?: "")}")
        false
    }
}

/**
 * `queue post [N|all]`: posts the next [n] clips in [poster]'s queue right now (5 minutes apart), without waiting
 * for the posting times. The schedule carries on as usual with whatever is left.
 */
fun postFromQueue(poster: Poster, pc: PostConfig, n: Int) {
    val p = poster.platform
    if (!isReady(poster)) return
    var done = 0
    while (done < n) {
        val next = postQueue(p, pc, finish = true).firstOrNull() ?: break
        val r = poster.postClip(next.dir, next.clip)
        postQueue(p, pc, finish = true) // close the folder right away if that was its last clip
        done++
        if (r == PostResult.PAUSED) break
    }
    log(if (done == 0) "${p.label} queue: nothing to post" else "${p.label} queue: done, $done ${p.noun}(s) attempted")
    logQueue(p, pc)
}

/** `queue` command: what will be posted when, per platform. Assumes every post succeeds. */
fun printQueue(platforms: List<Platform>) {
    platforms.forEachIndexed { i, p ->
        val pc = PostConfig.fromEnv(p)
        val now = ZonedDateTime.now(pc.zone)
        val q = postQueue(p, pc, now)
        if (i > 0) println()
        println("=== ${p.label} ===")
        println(if (pc.times.isEmpty()) "Scheduled posting is OFF (${p.timesVar}=off). Post by hand with: ${manualPostCmd(p)} <folder>"
            else "Posting at ${pc.times.joinToString(", ")} (${pc.zone}), one ${p.noun} each. " +
                "Clips under $NEVER_EXPIRE_SCORE/10 expire ${pc.maxAgeDays} days after the stream" +
                if (pc.maxAgeDays <= 0) " (never: POST_MAX_AGE_DAYS=0)" else ".")
        if (!pc.autoPost) println("AUTO_POST=false: only folders with an $APPROVED_MARKER file are queued.")
        if (p == Platform.TIKTOK) TikTokPause.reason()?.let { println("⏸ PAUSED: $it") }
        if (q.isEmpty()) println("\nThe queue is empty.")
        else { println(); queueLines(pc, q, now, captions = true).forEach(::println) }
    }
}

/** Logs [p]'s queue (service start, after each post). Never throws: it's only informational. */
fun logQueue(p: Platform, pc: PostConfig) {
    try {
        val now = ZonedDateTime.now(pc.zone)
        val q = postQueue(p, pc, now)
        if (q.isEmpty()) return log("${p.label} queue: empty")
        log("${p.label} queue: ${q.size} clip(s) waiting:\n" + queueLines(pc, q, now, captions = false).joinToString("\n"))
    } catch (e: Exception) {
        log("${p.label} queue: can't list it: ${e.message}")
    }
}

/** One line per clip with its planned posting time (simulated, assuming every post succeeds). */
private fun queueLines(pc: PostConfig, q: List<QueueItem>, now: ZonedDateTime, captions: Boolean): List<String> {
    val fmt = DateTimeFormatter.ofPattern("EEE dd.MM HH:mm", java.util.Locale.ENGLISH)
    val out = mutableListOf<String>()
    var from = now
    for (item in q) {
        val c = item.clip
        val slot = pc.nextSlotAfter(from)
        val exp = item.expiresAt(pc)
        val name = "${item.dir.name}/${c.file}"
        when {
            slot == null -> out += "  (manual)        ${c.score}/10  $name"
            exp != null && !exp.isAfter(slot) -> out += "  (expires ${exp.format(fmt)} before its turn)  ${c.score}/10  $name"
            else -> {
                out += "  ${slot.format(fmt)}  ${c.score}/10  $name" + (exp?.let { "  [expires ${it.format(fmt)}]" } ?: "")
                if (captions) out += "                   ${(if (c.isStory) c.prompt else c.caption).lines().firstOrNull().orEmpty().take(80)}"
                from = slot
            }
        }
    }
    return out
}

/**
 * At least [POST_GAP] between two posts to the same platform, also between the service and a manual run
 * (separate processes), via a timestamp file in the clips folder.
 */
class PostGap(private val p: Platform) {
    private val file get() = File(clipsDir(), if (p == Platform.INSTAGRAM) ".last_post" else ".last_post_${p.name.lowercase()}")

    fun waitTurn() {
        val last = runCatching { Instant.parse(file.readText().trim()) }.getOrNull() ?: return
        val wait = Duration.between(Instant.now(), last.plus(POST_GAP))
        if (wait.isNegative || wait.isZero) return
        log("${p.label}: waiting ${wait.toSeconds()}s (${POST_GAP.toMinutes()} minutes between ${p.noun}s)…")
        Thread.sleep(wait.toMillis())
    }

    fun markPosted() {
        runCatching { clipsDir().mkdirs(); file.writeText(Instant.now().toString()) }
    }
}

/**
 * Token-problem alerts on Telegram: one message per platform per day while the problem lasts,
 * not one per posting time. Kept in memory: a restart may repeat it once, which is fine.
 */
object TokenAlert {
    private val last = mutableMapOf<Platform, Instant>()

    fun problem(p: Platform, html: String) {
        val prev = last[p]
        if (prev != null && Duration.between(prev, Instant.now()) < Duration.ofDays(1)) return
        last[p] = Instant.now()
        Telegram.notify(html)
    }
}
