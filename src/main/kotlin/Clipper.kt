import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

// ---------- Config ----------
fun clipsDir() = File(System.getenv("CLIPS_DIR") ?: "./clips")
fun clipFolder(video: File) = File(clipsDir(), video.nameWithoutExtension.take(100))

/**
 * VODs that were clipped already (one file name per line). Kept next to processed.txt in /data, so it survives
 * a recreated container and a cleaned-up clips folder: the service never clips the same VOD twice.
 */
object ClippedLog {
    private val file = File(System.getenv("CLIPPED_FILE") ?: "./clipped.txt")
    private val names: MutableSet<String> by lazy {
        file.takeIf { it.exists() }?.readLines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toMutableSet()
            ?: mutableSetOf()
    }

    operator fun contains(video: File) = video.nameWithoutExtension in names

    fun add(video: File) {
        if (names.add(video.nameWithoutExtension)) {
            file.absoluteFile.parentFile?.mkdirs()
            file.appendText("${video.nameWithoutExtension}\n")
        }
    }
}

/** [base] if it's unused, else base_2, base_3, … (a folder counts as used once it has clips or a note) */
fun nextFreeFolder(base: File): File = generateSequence(1) { it + 1 }
    .map { n -> if (n == 1) base else File(base.parentFile, "${base.name}_$n") }
    .first { !File(it, "clips.json").exists() && !File(it, MANUAL_NOTE).exists() }

data class ClipConfig(
    val outDir: File = clipsDir(),
    // Claude Code CLI model alias or full name: haiku (default, lightest on your plan's usage limits), sonnet, opus
    val model: String = System.getenv("CLIP_MODEL") ?: "haiku",
    val maxClips: Int = System.getenv("MAX_CLIPS")?.toInt() ?: 8,
    // "blur" = whole 16:9 frame centred on a blurred fill (keeps HUD/context), "crop" = centre crop to 9:16
    // "auto" (default) = Claude picks per clip: "crop" for vertical, "blur" for keeping the horizontal frame
    val style: String = System.getenv("CLIP_STYLE")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "auto",
    // Horizontal ("blur") clips: zoom into the 16:9 frame, cutting its sides. 1.0 = whole frame,
    // 1.33 (default) = middle 75% of the width, ~3.16 = as tight as the vertical crop.
    val zoom: Double = (System.getenv("CLIP_ZOOM")?.trim()?.toDoubleOrNull() ?: 1.33).coerceIn(1.0, 3.0),
    // seconds between sampled frames; lower = finer detection, more usage
    val frameInterval: Int = System.getenv("CLIP_FRAME_INTERVAL")?.toInt() ?: 4,
    // the Claude Code CLI binary
    val claudeBin: String = System.getenv("CLAUDE_BIN") ?: "claude",
    // Instagram Stories: separate short moments per VOD (0 = make none)
    val storyMax: Int = System.getenv("STORY_MAX")?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 4,
    // speed of the instant replay of a Story's peak (0.5 = half speed)
    val replaySpeed: Double = (System.getenv("STORY_REPLAY_SPEED")?.trim()?.toDoubleOrNull() ?: 0.5).coerceIn(0.25, 1.0),
    // the "RATE IT 1-10" question over a Story's last seconds
    val storyPrompt: Boolean = System.getenv("STORY_PROMPT")?.trim()?.lowercase() != "off",
) {
    companion object {
        /** On when the `claude` CLI is installed (and CLIP_ENABLED isn't false). Login is checked per VOD (preflight). */
        fun fromEnv(): ClipConfig? {
            if (System.getenv("CLIP_ENABLED")?.lowercase() == "false") return null
            return ClipConfig().takeIf { claudeInstalled(it.claudeBin) }
        }

        private fun claudeInstalled(bin: String) = try {
            ProcessBuilder(bin, "--version").redirectErrorStream(true).start().run {
                inputStream.readAllBytes(); waitFor(30, TimeUnit.SECONDS) && exitValue() == 0
            }
        } catch (e: Exception) { false }
    }
}

// ---------- Structured output schema (Claude fills this in) ----------
@Serializable data class ClipIdea(
    val startSec: Long,
    val endSec: Long,
    /** gameplay | stunt | funny | unexpected */
    val category: String,
    /** 1-10, how likely this does well as a short */
    val score: Long,
    val title: String,
    val caption: String,
    val keywords: List<String>,
    val reason: String,
    /** Game shown in the clip, e.g. "Gran Turismo 7" ("" if unsure) */
    val game: String = "",
    /** true if any part of the clip is a cutscene / cinematic; such clips are dropped */
    val cutscene: Boolean = false,
    /** vertical = centre crop to full-screen 9:16, horizontal = whole 16:9 frame on a blurred background */
    val framing: String = "horizontal",
)
/** A short Instagram Story moment: separate footage from the Reel clips, with a slow-mo replay of [peakSec]. */
@Serializable data class StoryIdea(
    val startSec: Long,
    val endSec: Long,
    /** the payoff second, replayed in slow motion */
    val peakSec: Long,
    val category: String,
    val score: Long,
    val title: String,
    /** question shown over the last seconds, e.g. "RATE IT 1-10" */
    val prompt: String,
    val reason: String,
    val game: String = "",
    val cutscene: Boolean = false,
    val framing: String = "horizontal",
)
@Serializable data class ClipIdeas(val clips: List<ClipIdea>, val stories: List<StoryIdea> = emptyList())

/** JSON Schema for `claude --json-schema`; the CLI returns a matching object in `structured_output`. */
private val CLIP_SCHEMA = """
{"type":"object","additionalProperties":false,"required":["clips","stories"],"properties":{"clips":{"type":"array","items":{
"type":"object","additionalProperties":false,
"required":["startSec","endSec","category","score","title","caption","keywords","reason","game","cutscene","framing"],
"properties":{
"startSec":{"type":"integer"},"endSec":{"type":"integer"},
"category":{"type":"string","enum":["gameplay","stunt","funny","unexpected"]},
"score":{"type":"integer","minimum":1,"maximum":10},
"title":{"type":"string"},"caption":{"type":"string"},
"keywords":{"type":"array","maxItems":20,"items":{"type":"string"}},"reason":{"type":"string"},
"game":{"type":"string"},"cutscene":{"type":"boolean"},
"framing":{"type":"string","enum":["vertical","horizontal"]}}}},
"stories":{"type":"array","items":{
"type":"object","additionalProperties":false,
"required":["startSec","endSec","peakSec","category","score","title","prompt","reason","game","cutscene","framing"],
"properties":{
"startSec":{"type":"integer"},"endSec":{"type":"integer"},"peakSec":{"type":"integer"},
"category":{"type":"string","enum":["gameplay","stunt","funny","unexpected"]},
"score":{"type":"integer","minimum":1,"maximum":10},
"title":{"type":"string"},"prompt":{"type":"string"},"reason":{"type":"string"},
"game":{"type":"string"},"cutscene":{"type":"boolean"},
"framing":{"type":"string","enum":["vertical","horizontal"]}}}}}}
""".trimIndent().replace("\n", "")

// What we write next to the rendered clips
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class ClipOut(
    val file: String, val startSec: Long, val endSec: Long, val category: String,
    val score: Long, val title: String, val caption: String,
    /** Search keywords, posted comma-separated after the caption (older clips.json files call them "hashtags") */
    @JsonNames("hashtags") val keywords: List<String> = emptyList(),
    val reason: String,
    val game: String = "",
    /** vertical (centre crop) or horizontal (whole frame on blurred background), as rendered */
    val framing: String = "",
    /** "reel" (Reels / TikTok / Facebook) or "story" (Instagram Story, s01_….mp4); older files have only reels */
    val kind: String = KIND_REEL,
    /** Stories: the second replayed in slow motion */
    val peakSec: Long? = null,
    /** Stories: the question burned in over the last seconds */
    val prompt: String = "",
) {
    val isStory get() = kind == KIND_STORY
}

const val KIND_REEL = "reel"
const val KIND_STORY = "story"
private const val STORY_MIN_LEN = 6L
private const val STORY_MAX_LEN = 15L
private const val STORY_MIN_SCORE = 4L
/** Seconds of footage around the peak that get replayed. */
private const val REPLAY_LEN = 3.0
/** The prompt is on screen for this many seconds at the end. */
private const val PROMPT_SECS = 2.2

private const val TILE = 3                 // 3x3 contact sheet
private const val SHEETS_PER_REQUEST = 20  // 20 sheets x 9 frames x 4s = 12 min of video per Claude CLI run
private const val MIN_LEN = 10L
private const val MAX_LEN = 90L

/** Caption + keyword rules, shared by clipping ([SYSTEM_PROMPT]) and `recaption` ([RECAPTION_PROMPT]). */
private val CAPTION_RULES = """
  The post description is the caption line, a blank line, then the keywords joined with ", ". No hashtags
  anywhere: TikTok and Instagram now rank short videos by search, reading the description like a search
  engine, so plain searchable words beat '#' tags. Write for the two things that make a clip go viral:
  people stop scrolling and comment (caption), and the clip shows up in search and on the right For You
  feeds (keywords).
  - caption: the hook. Max 100 characters (aim for under 70), no '#', at most two emoji (zero is fine).
    The first 3-5 words decide whether people keep watching, so lead with the tension, the twist or the
    punchline, never a slow setup. It must be readable in under 2 seconds and make people want to watch to
    the end, rewatch, or say something in the comments (disagree, rate, tag a friend, share their own
    fail). It must NOT just describe or retell what happens ("Red car jumps off a cliff in GTA V" is bad)
    and must not beg ("Follow for more!", "Like and share"). Don't name the game (the keywords do that).
    VARY THE STYLE: every caption in your answer must use a different style from this list, and don't
    reuse the same sentence pattern or opening word twice:
      - deadpan understatement: "Minor setback."
      - fake news headline: "BREAKING: local driver discovers brakes are optional"
      - POV: "POV: you said 'watch this' one second ago"
      - inner monologue / quote of the player: "me: I'll take it easy this lap. also me:"
      - roast of the player: "Bro drives like the controller is upside down"
      - hype / commentator: "OH HE DID NOT JUST THREAD THAT GAP 🔥"
      - relatable gamer moment: "When the game gives you one checkpoint in 40 minutes"
      - fake tutorial / life advice: "Step 1: commit. Step 2: there is no step 2."
      - personification (game, physics, NPC, car speaking): "The guardrail had other plans"
      - challenge / question to viewers: "Rate this landing 1-10"
      - mini story in two short sentences: "He had one job. He did a different job."
      - single word or two words with an emoji: "Unbothered. 😌"
  - keywords: 10-15 search phrases, lowercase, no '#', no commas inside a phrase, each 1-4 words, ordered
    by relevance (the first ones weigh most). Write what people actually type into TikTok / Instagram
    search, not tag mash-ups: "gran turismo 7" not "granturismo7". Include, in roughly this order:
      - the game: full name plus its common short name (e.g. gran turismo 7, gt7; gta 5, gta online)
      - the exact moment as a search phrase combining game + what happens (e.g. gt7 crash, gta 5 funny
        moments, elden ring boss fight, best save ever)
      - the moment type / mood (e.g. epic fail, insane jump, clutch play, funny glitch, satisfying drift)
      - genre / community (e.g. sim racing, racing games, open world, souls like)
      - platform and broad gaming discovery (e.g. ps5, playstation 5, ps5 gameplay, gaming clips, gamer)
    Every keyword must fit this clip (no unrelated trending words, no fyp / foryou / viral: they mean
    nothing without '#' and look like spam). Mix them up per clip: don't send the same list every time.
""".trim('\n')

/** `recaption`: new caption + keywords for clips that already exist, from what clips.json says about them. */
private val RECAPTION_PROMPT = """
You write the post text for short gameplay clips (TikTok / Instagram Reels) cut from a PlayStation 5 stream.
You can't see the clips: for each one you get its file name, game, category, a plain label, one sentence on
what happens, and its old caption. Write a NEW caption and new keywords for every clip listed, keeping each
file name exactly as given. The new caption must be clearly different from the old one (another style, other
words). Everything is in English.
$CAPTION_RULES
""".trimIndent()

private val RECAPTION_SCHEMA = """
{"type":"object","additionalProperties":false,"required":["captions"],"properties":{"captions":{"type":"array","items":{
"type":"object","additionalProperties":false,"required":["file","caption","keywords"],
"properties":{"file":{"type":"string"},"caption":{"type":"string"},
"keywords":{"type":"array","maxItems":20,"items":{"type":"string"}}}}}}}
""".trimIndent().replace("\n", "")

@Serializable private data class NewCaption(val file: String, val caption: String, val keywords: List<String>)
@Serializable private data class NewCaptions(val captions: List<NewCaption>)

private val SYSTEM_PROMPT = """
You are a short-form video editor cutting a PlayStation 5 gameplay stream (a YouTube VOD) into
TikTok / Instagram Reels / YouTube Shorts clips.

You get contact sheets: JPG files in the current directory, each a 3x3 grid of frames sampled at a
fixed interval, read left-to-right, top-to-bottom; the prompt lists each file and its cells' timestamps.
Open every listed sheet with the Read tool before answering (read several at once). You also get
the loudest audio moments (a spike usually means an explosion, crash, scream, laugh or hype moment).

Find the moments worth posting:
- gameplay: impressive skill, clutch play, big win, satisfying sequence
- stunt: jumps, crashes, near-misses, physics chaos, flashy movement
- funny: glitches, fails, ragdolls, absurd situations
- unexpected: surprises, jump scares, sudden twists, rare events

Rules:
- Each clip must be self-contained and $MIN_LEN-60 seconds long (up to $MAX_LEN only if the moment really needs it).
  Start 2-4 seconds before the action so viewers get context, end right after the payoff.
- Timestamps are in seconds from the start of the video. Frames are sparse, so infer the action
  between frames and use the audio spikes to place start/end precisely.
- Skip menus, loading screens, pause screens, idle walking/driving, and anything repetitive.
- NO CUTSCENES. Clips must be 100% player-controlled gameplay. Cutscenes / cinematics usually show
  black letterbox bars, no HUD (no minimap, health, ammo, speedometer, button prompts), subtitles with
  dialogue, scripted camera angles, or a "skip" prompt. Start the clip after a cutscene ends and end it
  before the next one starts. If a moment can't be separated from a cutscene, set cutscene=true
  (it will be dropped). Replays and photo modes count as cutscenes too.
- Score honestly (1-10). Most footage is not clip-worthy; returning zero clips for a dull section is correct.
- game: the game's name if you can tell from the HUD, title cards or visuals, else "".
- Everything is in English. The caption + keywords are posted as the TikTok / Instagram Reel description:
  - title: plain label of the moment, for file names and review notes only (not posted). Max 60 characters,
    e.g. "Muscle car launches off the cliff".
$CAPTION_RULES
- reason: one sentence on what happens in the clip.
- framing: how the 16:9 gameplay should fill the vertical 9:16 Reel.
  - vertical: crop the centre third to a full-screen vertical video. Choose it when the action stays in the
    middle of the screen for the whole clip (third-person character or car centred, close-up fights) and
    nothing that matters happens at the sides.
  - horizontal: keep the whole 16:9 frame, shown on a blurred background. Choose it when the action moves
    across the screen, things come in from the sides, it's a wide shot (big jumps, crashes seen from afar),
    or the HUD at the edges (minimap, timer, score, position) matters for the moment.
  When unsure, choose horizontal: nothing important gets cut off.
""".trimIndent()

/** Story rules appended to [SYSTEM_PROMPT]; with STORY_MAX=0 Claude is told to return none. */
private fun storyRules(storyMax: Int) = if (storyMax <= 0) "\nAlways return an empty \"stories\" list." else """

Also find Instagram STORY moments ("stories" list). These are SEPARATE from the clips: a story must not
overlap any clip you return, nor another story. A story is a single beat, not a sequence: the hit, the
fail, the save, the reaction. Followers watch stories and tap through fast, so it must land at once.
- $STORY_MIN_LEN-$STORY_MAX_LEN seconds. Start 1-2 seconds before the action, end on the payoff. No slow setup.
- peakSec: the exact second of the payoff (impact, landing, fail, kill). It is replayed in slow motion
  right after the story, so pick the most satisfying second to see again. It must be inside startSec-endSec.
- score 1-10 like clips; a story can be smaller than a clip-worthy moment (fun, satisfying, a near-miss)
  but still worth watching twice. Same rules as clips: no cutscenes, menus, loading or idle footage.
- prompt: a question for followers to answer by replying, shown in big letters over the last seconds:
  "RATE IT 1-10", "SKILL OR LUCK?", "WOULD YOU TRY THIS?", "WHAT WENT WRONG?". Max 24 characters,
  UPPERCASE, only letters, digits, spaces and ? ! - (no emoji, no symbols, no arrows). Make it fit this
  moment, and use a different question for each story.
- title, reason, game, category, framing, cutscene: as for clips.
- Return at most ${storyMax * 2} stories per section, best first; zero is fine if nothing fits.
""".trimEnd()

class Clipper(private val cfg: ClipConfig) {
    private val json = Json { ignoreUnknownKeys = true }
    private val prettyJson = Json { prettyPrint = true }

    /**
     * Analyse [video] and render the best moments as vertical clips. Returns the output folder.
     * If Claude can't be used (CLI not logged in) a CUT_MANUALLY.txt note is left instead and the VOD
     * is not retried automatically.
     * [newRun] (the manual `clip` command) never skips and never overwrites: if the VOD was clipped before,
     * this run goes to the next free folder (name_2, name_3, …) so earlier clips are kept.
     */
    fun process(video: File, newRun: Boolean = false): File? {
        val base = clipFolder(video)
        val outDir = if (newRun) nextFreeFolder(base) else base
        if (!newRun) {
            if (video in ClippedLog) return outDir // clipped before (maybe in an earlier container)
            if (File(outDir, "clips.json").exists()) {
                log("Clips already exist for ${video.name}, skipping")
                ClippedLog.add(video) // VODs clipped before this log existed
                return outDir
            }
            if (File(outDir, MANUAL_NOTE).exists()) return null
        }

        try {
            preflight() // fail fast (and cheaply) before the heavy ffmpeg work
        } catch (e: ClipBlocked) {
            writeManualNote(video, e.message!!, e.fix, outDir)
            return null
        }

        val work = File(outDir, ".work").apply { deleteRecursively(); mkdirs() }
        try {
            val duration = probeDuration(video)
            log("Clipper: ${video.name} (${fmt(duration.toLong())}) — scanning audio + frames…")
            val loudness = loudnessPerSecond(video)
            val sheets = contactSheets(video, work)
            log("Clipper: ${sheets.size} contact sheets, asking ${cfg.model}…")

            val answers = sheets.chunked(SHEETS_PER_REQUEST).withIndex().map { (i, chunk) ->
                val firstSheet = i * SHEETS_PER_REQUEST
                askClaude(chunk, firstSheet, loudness, duration)
            }
            val ideas = answers.flatMap { it.clips }
            val (picked, extra) = pick(ideas, duration)
            val stories = pickStories(answers.flatMap { it.stories }, picked, duration)
            log("Clipper: ${ideas.size} candidates → rendering ${picked.size}, ${extra.size} more worth checking" +
                if (cfg.storyMax > 0) "; ${stories.size} stories" else "")

            val out = picked.mapIndexedNotNull { n, c ->
                val name = "%02d_%s_%s.mp4".format(n + 1, c.category, slug(c.title))
                if (render(video, File(outDir, name), c)) {
                    ClipOut(name, c.startSec, c.endSec, c.category, c.score, c.title, c.caption, cleanKeywords(c.keywords), c.reason, c.game,
                        framing = if (renderStyle(c.framing) == "crop") "vertical" else "horizontal")
                } else null
            }
            val storyOut = stories.mapIndexedNotNull { n, s ->
                val c = ClipOut("s%02d_%s.mp4".format(n + 1, slug(s.title)), s.startSec, s.endSec, s.category, s.score, s.title,
                    caption = "", reason = s.reason, game = s.game,
                    framing = if (renderStyle(s.framing) == "crop") "vertical" else "horizontal",
                    kind = KIND_STORY, peakSec = s.peakSec, prompt = cleanPrompt(s.prompt))
                c.takeIf { renderStory(video, File(outDir, c.file), it) }
            }
            val all = out + storyOut
            File(outDir, "clips.json").writeText(prettyJson.encodeToString(all))
            ClippedLog.add(video)
            writeCaptionsMd(outDir, all)
            writeWorthChecking(File(outDir, WORTH_CHECKING), video, extra)
            log("Clipper: saved ${out.size} clips" + (if (storyOut.isNotEmpty()) " + ${storyOut.size} stories" else "") +
                " to ${outDir.path}" + if (extra.isNotEmpty()) " (+${extra.size} more moments listed in $WORTH_CHECKING)" else "")
            return outDir
        } catch (e: ClipBlocked) { // e.g. credit ran out mid-VOD
            writeManualNote(video, e.message!!, e.fix, outDir)
            return null
        } finally {
            work.deleteRecursively()
        }
    }

    // ---------- 1. audio loudness (RMS dB per second) ----------
    private fun loudnessPerSecond(video: File): DoubleArray {
        val lines = runCapture(
            "ffmpeg", "-hide_banner", "-nostats", "-i", video.path, "-vn",
            "-af", "aresample=8000,asetnsamples=8000,astats=metadata=1:reset=1," +
                "ametadata=print:key=lavfi.astats.Overall.RMS_level:file=-",
            "-f", "null", "-",
        )
        return lines.filter { it.startsWith("lavfi.astats.Overall.RMS_level=") }
            .map { it.substringAfter('=').toDoubleOrNull()?.takeIf { v -> v.isFinite() } ?: -90.0 }
            .toDoubleArray()
    }

    /** Loudest seconds in [from, to), well above the stream's median level, at least 5s apart. */
    private fun peaks(loud: DoubleArray, from: Long, to: Long): List<Pair<Long, Double>> {
        if (loud.isEmpty()) return emptyList()
        val median = loud.sorted()[loud.size / 2]
        val range = (from.coerceAtLeast(0)..<min(to, loud.size.toLong())).toList()
        val result = mutableListOf<Pair<Long, Double>>()
        for (s in range.sortedByDescending { loud[it.toInt()] }) {
            val db = loud[s.toInt()]
            if (db < median + 8 || result.size >= 15) break
            if (result.none { kotlin.math.abs(it.first - s) < 5 }) result += s to db - median
        }
        return result.sortedBy { it.first }
    }

    // ---------- 2. contact sheets (keyframes only → fast even on a Pi) ----------
    private fun contactSheets(video: File, work: File): List<File> {
        runChecked(
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-skip_frame", "nokey", "-i", video.path, "-an",
            "-vf", "fps=1/${cfg.frameInterval},scale=480:270:force_original_aspect_ratio=decrease," +
                "pad=480:270:(ow-iw)/2:(oh-ih)/2,tile=${TILE}x$TILE",
            "-q:v", "5", File(work, "sheet_%04d.jpg").path,
        )
        return work.listFiles { f -> f.name.startsWith("sheet_") }!!.sortedBy { it.name }
    }

    // ---------- 3. ask Claude (Claude Code CLI on your subscription, no API key) ----------
    private fun askClaude(sheets: List<File>, firstSheet: Int, loud: DoubleArray, duration: Double): ClipIdeas {
        val perSheet = (TILE * TILE * cfg.frameInterval).toLong()
        val from = firstSheet * perSheet
        val to = min(duration.toLong(), (firstSheet + sheets.size) * perSheet)

        val peakText = peaks(loud, from, to).joinToString("\n") { (s, d) -> "- ${s}s (${fmt(s)}): +%.0f dB".format(d) }
        val prompt = buildString {
            append("Section ${fmt(from)}–${fmt(to)} of a ${fmt(duration.toLong())} video (${from}s–${to}s).\n")
            append("Loudest audio moments (dB above the stream's median):\n${peakText.ifEmpty { "- none stand out" }}\n\n")
            append("Contact sheets (read every one):\n")
            sheets.forEachIndexed { i, sheet ->
                val base = (firstSheet + i) * perSheet
                val times = (0 until TILE * TILE).map { base + it * cfg.frameInterval }
                append("- ${sheet.name} (sheet ${firstSheet + i + 1}), cells at: ${times.joinToString(", ") { "${it}s" }}\n")
            }
            // Each section is its own Claude run: nudge each one toward different caption styles
            append("\nFor captions, prefer these styles in this section (in this order): ${CAPTION_STYLES.shuffled().take(4).joinToString(", ")}.")
            append("\nList the clip-worthy moments in this section.")
        }

        // Other errors propagate: process() then writes nothing and the VOD is retried on the next poll
        val res = callClaude(
            "section ${fmt(from)}–${fmt(to)}", sheets.first().parentFile, prompt,
            "--tools", "Read", "--allowedTools", "Read", "--json-schema", CLIP_SCHEMA,
            "--system-prompt-file", File(sheets.first().parentFile, "system-prompt.txt")
                .apply { writeText(SYSTEM_PROMPT + storyRules(cfg.storyMax)) }.path,
        )
        val structured = res["structured_output"] as? JsonObject
        if (structured == null) {
            log("Clipper: no structured answer for section ${fmt(from)}–${fmt(to)}, skipping " +
                "(${res["result"]?.jsonPrimitive?.contentOrNull?.take(200)})")
            return ClipIdeas(emptyList())
        }
        val ideas = json.decodeFromJsonElement<ClipIdeas>(structured)
        log("Clipper: section ${fmt(from)}–${fmt(to)} → ${ideas.clips.size} candidates" +
            if (cfg.storyMax > 0) ", ${ideas.stories.size} story moments" else "")
        return ideas
    }

    // ---------- 4. pick best non-overlapping ----------
    /**
     * Best non-overlapping clips scoring 5+: the top [ClipConfig.maxClips] get rendered, the rest
     * (worth posting but over the limit) are returned second, for the "worth checking" list.
     */
    private fun pick(ideas: List<ClipIdea>, duration: Double): Pair<List<ClipIdea>, List<ClipIdea>> {
        val good = mutableListOf<ClipIdea>()
        for (raw in ideas.sortedByDescending { it.score }) {
            if (raw.score < 5) break
            if (raw.cutscene) continue
            val start = raw.startSec.coerceIn(0, max(0, duration.toLong() - MIN_LEN))
            val end = raw.endSec.coerceIn(start + MIN_LEN, min(start + MAX_LEN, duration.toLong()))
            val c = raw.copy(startSec = start, endSec = end)
            if (good.none { it.startSec < c.endSec && c.startSec < it.endSec }) good += c
        }
        return good.take(cfg.maxClips).sortedBy { it.startSec } to good.drop(cfg.maxClips).sortedBy { it.startSec }
    }

    /**
     * Best Story moments scoring [STORY_MIN_SCORE]+, [STORY_MIN_LEN]-[STORY_MAX_LEN] s, overlapping neither a
     * rendered Reel clip ([reels]) nor each other; at most STORY_MAX, in stream order. Leftovers are dropped.
     */
    private fun pickStories(ideas: List<StoryIdea>, reels: List<ClipIdea>, duration: Double): List<StoryIdea> {
        if (cfg.storyMax <= 0) return emptyList()
        val total = duration.toLong()
        if (total < STORY_MIN_LEN) return emptyList()
        val good = mutableListOf<StoryIdea>()
        for (raw in ideas.sortedByDescending { it.score }) {
            if (raw.score < STORY_MIN_SCORE || good.size >= cfg.storyMax) break
            if (raw.cutscene) continue
            val start = raw.startSec.coerceIn(0, total - STORY_MIN_LEN)
            val end = raw.endSec.coerceIn(start + STORY_MIN_LEN, min(start + STORY_MAX_LEN, total))
            val s = raw.copy(startSec = start, endSec = end, peakSec = raw.peakSec.coerceIn(start, end))
            val overlaps = reels.any { it.startSec < s.endSec && s.startSec < it.endSec } ||
                good.any { it.startSec < s.endSec && s.startSec < it.endSec }
            if (!overlaps) good += s
        }
        return good.sortedBy { it.startSec }
    }

    /** Moments Claude rated worth posting that didn't make the MAX_CLIPS cut, with time ranges to cut by hand. */
    private fun writeWorthChecking(file: File, video: File, extra: List<ClipIdea>) {
        if (extra.isEmpty()) { file.delete(); return }
        file.writeText(buildString {
            append("# More moments worth checking — ${video.name}\n\n")
            append("Claude rated these worth a short too, but they didn't fit in MAX_CLIPS=${cfg.maxClips}.\n")
            append("Cut them yourself, or re-run with a higher limit: `clip --max N <video>`.\n\n")
            append("| Time range | Length | Score | Category | Title | What happens |\n|---|---|---|---|---|---|\n")
            extra.forEach {
                append("| ${fmt(it.startSec)}–${fmt(it.endSec)} | ${it.endSec - it.startSec}s | ${it.score}/10 | ${it.category} " +
                    "| ${it.title.replace("|", "/")} | ${it.reason.replace("|", "/")} |\n")
            }
        })
    }

    // ---------- 5. render vertical 1080x1920 ----------
    /** CLIP_STYLE=crop/blur forces one style; auto follows Claude's framing pick. */
    private fun renderStyle(framing: String) = when (cfg.style) {
        "crop", "blur" -> cfg.style
        else -> if (framing == "vertical") "crop" else "blur"
    }

    /** Width the 16:9 frame is scaled to before the middle 1080 px are kept (even, for H.264). */
    private fun zoomWidth() = (Math.round(1080 * cfg.zoom / 2) * 2).toInt()

    /**
     * `rezoom`: renders [dir]'s horizontal clips again from [video] with the current CLIP_ZOOM, keeping the same
     * moments, captions and file names. Vertical, already posted and deleted clips are left alone.
     * Returns how many were re-rendered.
     */
    fun rerender(dir: File, video: File): Int {
        val posted = readPosted(dir)
        var done = 0
        for (c in readClips(dir)) {
            val f = File(dir, c.file)
            if (c.isStory || c.framing == "vertical" || !f.exists()) continue // stories: see restory
            if (posted[c.file]?.mediaId != null) { log("  ${c.file}: already posted, left as is"); continue }
            val tmp = File(dir, "${f.nameWithoutExtension}.rezoom.tmp.mp4")
            val idea = ClipIdea(c.startSec, c.endSec, c.category, c.score, c.title, c.caption, c.keywords, c.reason, c.game)
            if (render(video, tmp, idea, style = "blur")) {
                java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                log("  ${c.file}: re-rendered (zoom ${cfg.zoom})")
                done++
            } else {
                tmp.delete()
            }
        }
        return done
    }

    /**
     * `recaption`: asks Claude for a new caption + keywords for [clips] of [dir] (same moments, files and
     * scores), from the label / description stored in clips.json, then saves clips.json and captions.md.
     * Returns how many clips got new text.
     */
    fun recaption(dir: File, clips: List<ClipOut>): Int {
        if (clips.isEmpty()) return 0
        val prompt = buildString {
            append("Clips:\n")
            clips.forEach {
                append("- file: ${it.file}\n  game: ${it.game.ifEmpty { "unknown" }}\n  category: ${it.category}\n")
                append("  label: ${it.title}\n  what happens: ${it.reason}\n  old caption: ${it.caption}\n")
            }
            append("\nPrefer these caption styles (in this order): ${CAPTION_STYLES.shuffled().take(4).joinToString(", ")}.")
            append("\nWrite the new caption and keywords for every clip above.")
        }
        val promptFile = File(dir, ".recaption-prompt.txt").apply { writeText(RECAPTION_PROMPT) }
        val res = try {
            callClaude("recaption ${dir.name}", dir, prompt,
                "--tools", "", "--json-schema", RECAPTION_SCHEMA, "--system-prompt-file", promptFile.path)
        } finally {
            promptFile.delete()
        }
        val structured = res["structured_output"] as? JsonObject
            ?: error("Claude gave no structured answer (${res["result"]?.jsonPrimitive?.contentOrNull?.take(200)})")
        val wanted = clips.map { it.file }.toSet()
        val fresh = json.decodeFromJsonElement<NewCaptions>(structured).captions
            .filter { it.file in wanted && it.caption.isNotBlank() }.associateBy { it.file }

        val all = readClips(dir).map { c ->
            val n = fresh[c.file] ?: return@map c
            log("  ${c.file}: ${n.caption.trim()}")
            c.copy(caption = n.caption.trim(), keywords = cleanKeywords(n.keywords))
        }
        File(dir, "clips.json").writeText(prettyJson.encodeToString(all))
        writeCaptionsMd(dir, all)
        return fresh.size
    }

    /**
     * `restory`: renders [dir]'s Stories again from [video] with the current Story settings (replay speed, prompt,
     * zoom), same moments and file names. Posted and deleted Stories are left alone. Returns how many were re-rendered.
     */
    fun restory(dir: File, video: File): Int {
        val posted = readPosted(dir, Platform.STORY)
        var done = 0
        for (c in readClips(dir).filter { it.isStory }) {
            val f = File(dir, c.file)
            if (!f.exists()) continue
            if (posted[c.file]?.mediaId != null) { log("  ${c.file}: already posted, left as is"); continue }
            val tmp = File(dir, "${f.nameWithoutExtension}.restory.tmp.mp4")
            if (renderStory(video, tmp, c)) {
                java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                log("  ${c.file}: re-rendered")
                done++
            } else {
                tmp.delete()
            }
        }
        return done
    }

    /**
     * Filter chain from [inp] to [out] that fills 1080x1920: "crop" = centre crop, else the (zoomed) 16:9 frame
     * on a blurred copy of itself. [t] keeps the inner labels unique when one graph has several chains.
     */
    private fun framing(inp: String, out: String, style: String, t: String) = when (style) {
        "crop" -> "[$inp]scale=-2:1920,crop=1080:1920,setsar=1[$out]"
        else -> "[$inp]split[${t}a][${t}b];" +
            "[${t}a]scale=270:480:force_original_aspect_ratio=increase,crop=270:480,boxblur=8:2,scale=1080:1920[${t}bg];" +
            "[${t}b]scale=${zoomWidth()}:-2,crop=1080:ih[${t}fg];[${t}bg][${t}fg]overlay=(W-w)/2:(H-h)/2,setsar=1[$out]"
    }

    // Instagram limits: H.264 4:2:0, ≤25 Mbps video, stereo AAC ≤48 kHz / 128 kbps, moov atom first
    private val encodeArgs = listOf(
        "-c:v", "libx264", "-preset", "veryfast", "-crf", "21", "-maxrate", "20M", "-bufsize", "40M",
        "-pix_fmt", "yuv420p", "-fpsmax", "60",
        "-c:a", "aac", "-b:a", "128k", "-ar", "48000", "-ac", "2", "-movflags", "+faststart",
    )

    private fun render(video: File, out: File, c: ClipIdea, style: String = renderStyle(c.framing)): Boolean {
        val ok = run(
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
            "-ss", c.startSec.toString(), "-i", video.path, "-t", (c.endSec - c.startSec).toString(),
            "-filter_complex", framing("0:v", "v", style, "m"), "-map", "[v]", "-map", "0:a?",
            *encodeArgs.toTypedArray(), out.path,
        )
        if (!ok) log("Clipper: ffmpeg failed rendering ${out.name}")
        return ok
    }

    /**
     * A Story: the moment, then its peak again in slow motion (STORY_REPLAY_SPEED) with a REPLAY tag, and the
     * reply prompt over the last [PROMPT_SECS] seconds (unless STORY_PROMPT=off). Text stays out of the zones
     * Instagram covers (top ~250 px: progress bar + name, bottom ~340 px: reply bar). 30 fps, so the replay
     * of 60 fps footage is real slow motion, not repeated frames.
     */
    fun renderStory(video: File, out: File, s: ClipOut): Boolean {
        val len = (s.endSec - s.startSec).toDouble()
        val replayLen = min(REPLAY_LEN, len)
        val peak = (s.peakSec ?: (s.startSec + s.endSec) / 2).toDouble()
        val replayStart = (peak - replayLen / 2).coerceIn(s.startSec.toDouble(), s.endSec - replayLen)
        val speed = cfg.replaySpeed
        val total = len + replayLen / speed
        val style = if (s.framing == "vertical") "crop" else "blur"

        val work = java.nio.file.Files.createTempDirectory("story-").toFile()
        try {
            // Text and font go in as files next to ffmpeg (relative names): nothing to escape in the filter graph
            val font = storyFont()?.also { it.copyTo(File(work, "font.ttf")) }
            if (font == null) log("Clipper: no font found for the Story text (set STORY_FONT), rendering ${out.name} without text")
            fun text(name: String, value: String, opts: String): String {
                File(work, name).writeText(value)
                return "drawtext=fontfile=font.ttf:textfile=$name:fontcolor=white:$opts"
            }
            val tag = if (font == null) "" else "," + text("tag.txt", "REPLAY  x${fmtSpeed(speed)}",
                "fontsize=58:x=64:y=290:box=1:boxcolor=0xE0245E@0.9:boxborderw=18")
            val atempo = if (speed >= 0.5) "atempo=$speed" else "atempo=0.5,atempo=${speed / 0.5}"

            val graph = mutableListOf(
                framing("0:v", "f0", style, "a"),
                "[f0]setpts=PTS-STARTPTS,fps=30,format=yuv420p[v0]",
                framing("1:v", "f1", style, "b"),
                "[f1]setpts=(PTS-STARTPTS)/$speed,fps=30,format=yuv420p$tag[v1]",
                "[0:a]asetpts=PTS-STARTPTS,aresample=48000[a0]",
                "[1:a]asetpts=PTS-STARTPTS,$atempo,aresample=48000[a1]",
                "[v0][a0][v1][a1]concat=n=2:v=1:a=1[cv][ca]",
            )
            val lines = if (cfg.storyPrompt && font != null) promptLines(s.prompt) else emptyList()
            if (lines.isEmpty()) graph += "[cv]null[ov]"
            else {
                // Bottom line ends 1520 px down (above the reply bar); fades in over 0.25 s
                val from = "%.2f".format(java.util.Locale.ROOT, total - PROMPT_SECS)
                val draws = lines.mapIndexed { i, line ->
                    val y = 1520 - (lines.size - i) * 146
                    text("prompt$i.txt", line, "fontsize=118:borderw=8:bordercolor=black:x=(w-text_w)/2:y=$y:" +
                        "box=1:boxcolor=black@0.5:boxborderw=22:enable='gte(t,$from)':alpha='min(1,(t-$from)/0.25)'")
                }
                graph += "[cv]${draws.joinToString(",")}[ov]"
            }

            val ok = runIn(work,
                "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                "-ss", s.startSec.toString(), "-t", "%.3f".format(java.util.Locale.ROOT, len), "-i", video.absolutePath,
                "-ss", "%.3f".format(java.util.Locale.ROOT, replayStart), "-t", "%.3f".format(java.util.Locale.ROOT, replayLen),
                "-i", video.absolutePath,
                "-filter_complex", graph.joinToString(";"), "-map", "[ov]", "-map", "[ca]",
                *encodeArgs.toTypedArray(), out.absolutePath,
            )
            if (!ok) log("Clipper: ffmpeg failed rendering story ${out.name}")
            return ok
        } finally {
            work.deleteRecursively()
        }
    }

    // ---------- Claude Code CLI ----------
    /** Tiny request: tells us the CLI isn't logged in before minutes of ffmpeg work. */
    private fun preflight() {
        callClaude("preflight", cfg.outDir.apply { mkdirs() }, "Reply with just: ok", "--tools", "", "--model", "haiku")
    }

    /**
     * Runs `claude -p` headless in [dir] (prompt on stdin) and returns the CLI's JSON result object.
     * ANTHROPIC_API_KEY is removed from its environment so the CLI uses your Claude subscription:
     * your `claude` login on a PC, or CLAUDE_CODE_OAUTH_TOKEN (from `claude setup-token`) in Docker / on the Pi.
     */
    private fun callClaude(what: String, dir: File, prompt: String, vararg extra: String): JsonObject {
        // a --model in [extra] overrides this one (last flag wins)
        val cmd = (listOf(cfg.claudeBin, "-p", "--output-format", "json", "--model", cfg.model, "--no-session-persistence") + extra)
            .map(::windowsArg)
        val pb = ProcessBuilder(cmd).directory(dir).redirectError(ProcessBuilder.Redirect.INHERIT)
        pb.environment().remove("ANTHROPIC_API_KEY")
        val p = try { pb.start() } catch (e: Exception) {
            throw ClipBlocked(
                "The Claude Code CLI ('${cfg.claudeBin}') could not be started.",
                "Install Claude Code (https://claude.com/claude-code) or set CLAUDE_BIN to its path",
            )
        }
        p.outputStream.bufferedWriter().use { it.write(prompt) }
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(20, TimeUnit.MINUTES)) { p.destroyForcibly(); error("claude timed out during $what") }

        val res = out.trim().lines().lastOrNull()?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
        val isError = res?.get("is_error")?.jsonPrimitive?.booleanOrNull ?: true
        if (res != null && !isError && p.exitValue() == 0) return res

        val msg = res?.get("result")?.jsonPrimitive?.contentOrNull ?: out.take(500).ifBlank { "exit code ${p.exitValue()}" }
        if (Regex("not logged in|/login|invalid api key|authenticat|oauth|\\b401\\b", RegexOption.IGNORE_CASE).containsMatchIn(msg)) {
            throw ClipBlocked(
                "The Claude Code CLI is not logged in ($msg).",
                "Run `claude setup-token` on any PC, put the token in CLAUDE_CODE_OAUTH_TOKEN in vod.env and restart " +
                    "(or just run `claude` once and log in, when clipping on your own PC)",
            )
        }
        // usage limit reached / outage: transient, the VOD is retried on the next poll
        throw IllegalStateException("Claude CLI error during $what: $msg")
    }

    // ---------- helpers ----------
    private fun probeDuration(video: File): Double =
        runCapture("ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", video.path)
            .firstOrNull()?.trim()?.toDoubleOrNull() ?: error("ffprobe could not read ${video.name}")
}

/**
 * On Windows, Java's ProcessBuilder doesn't escape double quotes inside arguments, so claude.exe would get
 * the JSON schema with its quotes stripped ("--json-schema is not valid JSON"). Quote + escape such args.
 */
private fun windowsArg(arg: String): String {
    if (!System.getProperty("os.name").startsWith("Windows") || arg.isEmpty()) return arg
    if (arg.none { it == '"' || it == ' ' || it == '\t' }) return arg
    val sb = StringBuilder("\"")
    var backslashes = 0
    for (ch in arg) {
        when (ch) {
            '\\' -> backslashes++
            '"' -> { sb.append("\\".repeat(backslashes * 2 + 1)).append('"'); backslashes = 0 }
            else -> { sb.append("\\".repeat(backslashes)).append(ch); backslashes = 0 }
        }
    }
    return sb.append("\\".repeat(backslashes * 2)).append('"').toString()
}

// ---------- "cut it yourself" fallback ----------
const val MANUAL_NOTE = "CUT_MANUALLY.txt"
const val WORTH_CHECKING = "worth_checking.md"

/** The AI can't run until the user fixes something (CLI missing / not logged in) — not worth retrying every poll. */
class ClipBlocked(reason: String, val fix: String) : Exception(reason)

/** Leave a note next to where the clips would be, and shout in the log. */
fun writeManualNote(video: File, reason: String, fix: String, folder: File = clipFolder(video)) {
    val dir = folder.apply { mkdirs() }
    File(dir, MANUAL_NOTE).writeText(
        """
        |No shorts were made automatically for this VOD — cut it yourself.
        |
        |VOD:    ${video.name}
        |Reason: $reason
        |
        |Cut it manually, e.g. in CapCut, DaVinci Resolve, or YouTube Studio → your video → "Create Short".
        |
        |To let the AI do it instead:
        |  1. $fix
        |  2. Run:  docker exec vod-fetcher /app/bin/ps5-vod-fetcher clip /data/vods/${video.name}
        |     (or delete this file — the next poll retries VODs from the last LOOKBACK_HOURS)
        |""".trimMargin(),
    )
    log("⚠ NO SHORTS for ${video.name}: $reason Cut it manually — details in ${File(dir, MANUAL_NOTE).path}")
    Telegram.notify("⚠ <b>No shorts</b> for <code>${Telegram.esc(video.name)}</code>\n${Telegram.esc(reason)}\nFix: ${Telegram.esc(fix)}")
}

/** captions.md: every clip's caption + keywords, for reading / copying by hand; Stories in their own section. */
private fun writeCaptionsMd(dir: File, clips: List<ClipOut>) {
    val (stories, reels) = clips.partition { it.isStory }
    val text = reels.joinToString("\n\n") {
        "## ${it.file}\n**${it.title}** (${it.category}, ${it.score}/10, ${fmt(it.startSec)}–${fmt(it.endSec)}, ${it.framing})\n\n" +
            "${it.caption}\n\n${it.keywords.joinToString(", ")}"
    } + if (stories.isEmpty()) "" else "\n\n# Instagram Stories\n\n" + stories.joinToString("\n\n") {
        "## ${it.file}\n**${it.title}** (${it.category}, ${it.score}/10, ${fmt(it.startSec)}–${fmt(it.endSec)}, " +
            "slow-mo at ${it.peakSec?.let(::fmt) ?: "?"}, ${it.framing})\n\nPrompt: ${it.prompt.ifEmpty { "(none)" }}\n\n${it.reason}"
    }
    File(dir, "captions.md").writeText(text + "\n")
}

/** A Story's reply prompt as it gets drawn: uppercase, only characters any bold font has, at most 28 long. */
fun cleanPrompt(s: String) = s.uppercase().replace(Regex("[^A-Z0-9 ?!'\\-]"), " ").replace(Regex("\\s+"), " ").trim().take(28).trim()

/** One line, or two balanced lines when it's longer than 14 characters (so it fits 1080 px at 118 px text). */
private fun promptLines(prompt: String): List<String> {
    val p = cleanPrompt(prompt)
    if (p.isEmpty()) return emptyList()
    if (p.length <= 14 || ' ' !in p) return listOf(p)
    val cut = p.indices.filter { p[it] == ' ' }.minBy { kotlin.math.abs(it - p.length / 2) }
    return listOf(p.substring(0, cut).trim(), p.substring(cut + 1).trim())
}

/** STORY_FONT, else Anton (Docker image), else a bold system font (DejaVu on Linux, Impact / Arial Bold on Windows). */
private fun storyFont(): File? = listOfNotNull(
    System.getenv("STORY_FONT")?.takeIf { it.isNotBlank() },
    "/app/fonts/Anton-Regular.ttf",
    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
    "C:/Windows/Fonts/impact.ttf",
    "C:/Windows/Fonts/arialbd.ttf",
).map(::File).firstOrNull { it.isFile }

private fun fmtSpeed(s: Double) = if (s == Math.floor(s)) "%.0f".format(s) else "%s".format(s).trimEnd('0')

private fun fmt(sec: Long) = if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, sec % 3600 / 60, sec % 60)
else "%d:%02d".format(sec / 60, sec % 60)

/** Strip '#' and punctuation, collapse spaces, lowercase, drop duplicates, keep at most [max]. */
fun cleanKeywords(words: List<String>, max: Int = MAX_KEYWORDS): List<String> = words
    .map { it.replace(Regex("""[^\p{L}\p{N}' -]"""), " ").replace(Regex("""\s+"""), " ").trim().lowercase() }
    .filter { it.isNotEmpty() }
    .distinct()
    .take(max)

/** Keywords kept in clips.json and posted (plain words, so Instagram's 5-hashtag limit doesn't apply). */
const val MAX_KEYWORDS = 20

/** Caption styles from the system prompt; each Claude run gets a different few to lean on. */
private val CAPTION_STYLES = listOf(
    "deadpan understatement", "fake news headline", "POV", "inner monologue / quote of the player",
    "roast of the player", "hype / commentator", "relatable gamer moment", "fake tutorial / life advice",
    "personification", "challenge / question to viewers", "mini story in two short sentences",
    "single word or two words with an emoji",
)

private fun slug(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifEmpty { "clip" }

private fun run(vararg cmd: String): Boolean =
    ProcessBuilder(*cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.INHERIT).start().waitFor() == 0

private fun runIn(dir: File, vararg cmd: String): Boolean =
    ProcessBuilder(*cmd).directory(dir).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.INHERIT).start().waitFor() == 0

private fun runChecked(vararg cmd: String) = check(run(*cmd)) { "${cmd[0]} failed" }

private fun runCapture(vararg cmd: String): List<String> {
    val p = ProcessBuilder(*cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val lines = p.inputStream.bufferedReader().readLines()
    check(p.waitFor() == 0) { "${cmd[0]} failed" }
    return lines
}
