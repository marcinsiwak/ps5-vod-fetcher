# PS5 → YouTube → VOD fetcher

Once a day at **4:00 Polish time** (`RUN_AT=04:00`, `RUN_TZ=Europe/Warsaw`) this service checks your YouTube channel for live streams that have finished, downloads each new VOD with `yt-dlp`, clips it and publishes the clips as Instagram Reels. Set `RUN_AT=off` to poll every `POLL_SECONDS` instead.

```
PS5 (Create → Broadcast → YouTube, Unlisted)
        │  stream ends
        ▼
YouTube saves VOD ──► this service polls liveBroadcasts.list(completed)
                              │ new one?
                              ▼
                       yt-dlp → ./vods/*.mp4 → (optional) POST_DOWNLOAD_CMD
```

## 1. PS5 + YouTube
1. Turn on live streaming for your YouTube channel (studio.youtube.com). The first time, it can take up to 24h to activate.
2. On the PS5, go to **Settings → Users and Accounts → Link with Other Services → YouTube**.
3. To play and record, press **Create → Broadcast → YouTube** and set the visibility to **Unlisted**. Unlisted VODs can be downloaded without cookies. If you choose **Private**, you'll need to set `YT_COOKIES_FILE`.

## 2. Google API credentials (one-time)
1. In console.cloud.google.com, create a project and enable **YouTube Data API v3**.
2. Configure the **OAuth consent screen** as External and add yourself as a test user.
   ⚠️ After that, set the publishing status to **In production**. An unverified app is fine for personal use. While the app stays in "Testing", refresh tokens **expire after 7 days**.
3. Go to **Credentials → Create OAuth client ID** and choose type **Web application**. Add `https://developers.google.com/oauthplayground` as an authorized redirect URI.
4. Get a refresh token from the OAuth Playground (developers.google.com/oauthplayground):
   - Click the ⚙️ icon, tick "Use your own OAuth credentials", and paste your client ID and secret.
   - Choose the scope `https://www.googleapis.com/auth/youtube.readonly`, then **Authorize** and **Exchange** the code for tokens.
   - Copy the **refresh token**.

**When the token expires** (log: `YouTube login expired or was revoked` / `invalid_grant`, and a Telegram message if that's set up): run
```bash
docker exec -it vod-fetcher /app/bin/ps5-vod-fetcher yt-login
```
Open the printed link and allow access. The browser then lands on a `127.0.0.1` page that **can't load, which is expected**. Copy the whole address from the address bar and paste it into the command (without `-it`: `yt-login '<pasted address>'`). The new token goes to `state/yt_token.json`, is used before `YT_REFRESH_TOKEN`, and the running service picks it up without a restart. `yt-check` tests the login.
One-time setup for this: add `http://127.0.0.1:8723/callback` to your OAuth client's **Authorized redirect URIs** (or set `YT_REDIRECT_URI` to one you added).
If it expires about every 7 days, your consent screen is still in **Testing**: switch it to **In production** (step 2).

## 3. Run locally (optional)
Requirements: JDK 17+, `yt-dlp` with Deno, and `ffmpeg`.

```bash
export YT_CLIENT_ID=...
export YT_CLIENT_SECRET=...
export YT_REFRESH_TOKEN=...
export DOWNLOAD_DIR=/data/vods        # optional, default ./vods
export RUN_AT=04:00                   # optional: daily run time (default 04:00), or "off" to poll
export RUN_TZ=Europe/Warsaw           # optional: time zone for RUN_AT (default Europe/Warsaw)
export POLL_SECONDS=300               # optional: only used with RUN_AT=off
export LOOKBACK_HOURS=48              # optional: ignore older streams (default 48 daily / 24 polling)
export VOD_RETENTION_DAYS=7           # optional: delete VODs this many days after download (default 7, 0 = keep)
# export YT_COOKIES_FILE=cookies.txt  # only for Private broadcasts
# export POST_DOWNLOAD_CMD="rclone copy --"   # optional: file path is appended as the last arg

./gradlew run
```

### …or with Docker
```bash
docker build -t ps5-vod-fetcher .
docker run --rm --env-file vod.env -v "$PWD/vods:/data/vods" -v "$PWD/state:/data" ps5-vod-fetcher
```
The image bundles the JRE, `yt-dlp` (+ `yt-dlp-ejs`), Deno and `ffmpeg`. Inside the container, videos go to `/data/vods` and the state file to `/data/processed.txt`.

## 4. Raspberry Pi setup (one-time)
Use Raspberry Pi OS **64-bit** and save videos to a USB SSD/HDD rather than the SD card.

```bash
curl -fsSL https://get.docker.com | sh
sudo usermod -aG docker $USER        # log out & back in afterwards

mkdir -p ~/vod-fetcher && cd ~/vod-fetcher
# copy deploy/vod.env.example here as vod.env and fill in the secrets
nano vod.env
```
The deploy job copies `deploy/docker-compose.yml` into `~/vod-fetcher` and starts the container. Videos go to `/mnt/ssd/vods` by default; to change that, add `VODS_DIR=/your/path` to a `.env` file next to the compose file. State is kept in `~/vod-fetcher/state`: `processed.txt` (downloaded streams) and `clipped.txt` (clipped VODs), so a recreated container never downloads or clips the same VOD twice. Downloaded VODs are deleted after `VOD_RETENTION_DAYS` (default 7); clips are kept.

## 5. Push to Docker Hub & deploy
Build the image on your PC and push it to Docker Hub as `<user>/ps5-vod-fetcher:latest` and `:<commit-sha>`. The image is multi-arch (`linux/amd64` + `linux/arm64`), so it runs on both your PC and the Pi.
```powershell
docker login
./push.ps1 -User <dockerhub-user>            # or set $env:DOCKERHUB_USERNAME
./push.ps1 -User <dockerhub-user> -Deploy    # also make the Pi pull & restart (needs the gh CLI)
```
`-Deploy` triggers `.github/workflows/deploy.yml`, which runs **on your Pi** through a self-hosted runner and does `docker compose pull && docker compose up -d`. You can also start it from the Actions tab (Run workflow), entering the image name. Without the runner, run the same two compose commands on the Pi yourself, with `DOCKER_IMAGE=<user>/ps5-vod-fetcher` in `~/vod-fetcher/.env`.

If you want the image private, create the `ps5-vod-fetcher` repo on Docker Hub as private first, then run `docker login` on the Pi.

The runner on the Pi connects *out* to GitHub, so you don't need port forwarding or SSH exposed to the internet.

**Install the runner on the Pi:** in your repo, go to **Settings → Actions → Runners → New self-hosted runner → Linux / ARM64** and run the commands shown there. Then install it as a service (the runner user must be in the `docker` group):
```bash
cd ~/actions-runner
sudo ./svc.sh install $USER
sudo ./svc.sh start
```

⚠️ **Keep the repo private.** On a public repo, anyone could open a PR that runs code on your Pi.

## 6. AI shorts (TikTok / Reels / YouTube Shorts)
Using the **Claude Code CLI on your Claude subscription** (no API key), every downloaded VOD is cut into vertical 1080×1920 clips of the best moments: gameplay highlights, stunts, funny moments and unexpected events.

How it works (`src/main/kotlin/Clipper.kt`):
1. **Audio scan:** ffmpeg measures loudness every second, and spikes (explosions, crashes, shouting) are passed to Claude as hints.
2. **Contact sheets:** one keyframe every `CLIP_FRAME_INTERVAL` seconds (default 4), tiled 3×3, so each image covers 36 s of footage. Only keyframes are decoded, so this is fast on a Pi.
3. **Claude**, run as `claude -p` (`CLIP_MODEL=haiku` by default, or `sonnet`/`opus` for sharper picks), reads about 12 minutes of sheets per run with its Read tool and returns clip candidates as structured JSON: start/end, category, score from 1 to 10, game, title, caption and search keywords. Cutscenes, cinematics, replays and photo mode are never clipped (Claude flags clips that include one and they are dropped).
4. The best non-overlapping clips scoring 5 or more (up to `MAX_CLIPS`) are rendered with ffmpeg. With `CLIP_STYLE=auto` (default) Claude decides per clip: **vertical** (center crop to full-screen 9:16) when the action stays in the middle, or **horizontal** (the 16:9 frame on a blurred background, zoomed in a bit by `CLIP_ZOOM`, default 1.33 = the middle 75% of the width) when it spreads across the screen or the HUD matters. `CLIP_STYLE=crop` or `blur` forces one style for every clip. The choice is saved as `framing` in `clips.json`.

Output goes to `CLIPS_DIR/<vod name>/` (on the Pi: `/mnt/ssd/clips`, which you can change with `CLIPS_DIR=` in `.env`):
```
01_stunt_insane-barrel-roll-landing.mp4
02_funny-ragdoll-off-the-cliff.mp4
clips.json      # timestamps, scores, captions, keywords
captions.md     # ready to copy-paste when posting
worth_checking.md  # more moments rated worth a short that didn't fit in MAX_CLIPS: time ranges to check/cut yourself
```
`MAX_CLIPS` (default 8) is how many clips get rendered. The `clip` command also takes `--max N`.
If Claude has a temporary problem (usage limit reached, outage), nothing is written and the VOD is retried on the next poll. This applies to VODs downloaded within the last `LOOKBACK_HOURS`.

**CLI not logged in or not installed:** a tiny test request runs before any heavy work. If it fails for one of these reasons, the folder gets a `CUT_MANUALLY.txt` that says why and how to fix it, and the log shows a `⚠ NO SHORTS` line. That VOD isn't retried automatically, so you can cut it yourself (CapCut, DaVinci Resolve, or YouTube Studio → "Create Short"), or fix the problem and then run the `clip` command below, or delete the note.

**Your own video file** (Windows, local Docker):
```powershell
./clip.ps1 "vods\my gameplay.mp4"                    # → clips\my gameplay\
./clip.ps1 "vods\my gameplay.mp4" -Style crop        # → clips\my gameplay_2\  (earlier clips are kept)
```
Options: `-Style blur|crop`, `-MaxClips N`, `-Model opus`, `-FrameInterval N`, `-Out <folder>`, `-Build` (rebuild the image after code changes).
Running it again on the same video never overwrites anything. Each run saves to the next free folder (`_2`, `_3`, …), so you can compare settings.

**On your PC without Docker** (`local.ps1`): lists your finished streams, asks which one to clip and how many clips to make, downloads it to `vods\` if needed, and clips it to `clips\`. It reads `vod.env` and uses your `claude` login. On the first run it offers to install the missing tools with winget (JDK 17, ffmpeg, yt-dlp, deno).
```powershell
./local.ps1                      # pick from the list
./local.ps1 -Vod 2 -Max 5        # VOD number 2 from the list, at most 5 clips
./local.ps1 -Vod 1 -Model opus   # sharper picks
./local.ps1 -List                # just show the list
./local.ps1 -Vod 2 -DownloadOnly # just download it to vods\ (test the YouTube side)
```
The same commands work in the app itself: `list`, `download <n>` and `clip-vod <n> [--max N]`. Instead of a number from `list` you can give a video id or any YouTube link (also older or unlisted streams), and `--force` downloads the VOD again even if it is already there, e.g. `docker exec vod-fetcher /app/bin/ps5-vod-fetcher clip-vod https://youtu.be/VIDEO_ID --force`. The VOD is added to `processed.txt`, so the service won't download it again, and its clips join the posting queue.

**Run it by hand** on the Pi or in Docker:
```bash
docker run --rm --env-file vod.env -v "$PWD/vods:/data/vods" -v "$PWD/clips:/data/clips" \
  ps5-vod-fetcher clip --max 5 /data/vods/<file>.mp4
```

**Login (no API key):** the clipper calls the `claude` CLI that is built into the Docker image, and `ANTHROPIC_API_KEY` is never passed to it, so it always uses your Claude Pro/Max subscription. Run `claude setup-token` once on any PC, then put the token in `CLAUDE_CODE_OAUTH_TOKEN=` in `vod.env` (on the Pi too). If you run the app outside Docker, logging in with `claude` once is enough. Set `CLIP_ENABLED=false` to turn clipping off.
**Usage:** each 12-minute section is one `claude -p` run with about 20 images, so it counts against your plan's usage limits. Haiku uses the least.
**Pi speed:** rendering a clip takes about real time to 2× real time on a Pi 5 (`libx264 veryfast`), so 8 clips take a few minutes.

## 7. Highlight clips (no AI)
`highlights.ps1` finds the best moments in a VOD and cuts them into 16:9 clips. It runs yt-dlp + ffmpeg inside the Docker image, so you don't need them installed locally.
```powershell
./highlights.ps1 https://youtu.be/VIDEO_ID --list          # show candidate moments only
./highlights.ps1 https://youtu.be/VIDEO_ID                 # cut the top 8 x 30 s clips
./highlights.ps1 https://youtu.be/VIDEO_ID --pick 1,3      # cut only those (analysis is cached)
./highlights.ps1 https://youtu.be/VIDEO_ID --manual "1:23:10-1:23:45" --top 5 --length 45 --min-score 2
./highlights.ps1 .\vods\stream.mp4                   # local files work too
```
Each second of the VOD gets a score from several signals combined:
- **Audio:** loudness, and sudden loudness jumps relative to the previous ~30 s
- **Video:** motion, scene-cut density, and brightness flashes
- **YouTube (when available):** the *Most replayed* heatmap, live-chat activity from the stream replay, and timestamps viewers wrote in comments

For YouTube VODs, analysis uses a 360p copy that is deleted afterwards. Clips are then downloaded in full quality, fetching only their sections.

Output goes to `clips/<video-id>/`: the clips, plus `highlights.json` listing why each moment was picked.

## 8. Instagram Reels posting (automatic)
New clips go into a **posting queue**, and **one Reel is published at each posting time**: `POST_TIMES=12:00,17:00,21:00` by default (in `RUN_TZ`), so 3 Reels a day. Posting runs on its own schedule in both daily and polling mode. Instagram's API can't save drafts, so there is no draft step.

- **Order:** oldest VOD first; within a VOD, the highest-scoring clip first. A newer VOD's clips wait until the previous VOD is done.
- **Expiry:** clips scoring under 7/10 that weren't posted within `POST_MAX_AGE_DAYS` (default 7) of the stream are skipped. Clips scoring 7+ never expire. `POST_MAX_AGE_DAYS=0` turns expiry off.
- **Failures:** a failed upload uses up that posting time; the clip is retried at the next one, up to 3 times, then skipped.
- **Instagram refuses the clip** (`ProcessingFailedError`, usually game music it won't take): the same posting time tries a re-encoded copy, then posts it **muted**. The log and `POSTED.txt` say which version went up. The API can't add music from Instagram's library; for that, post the clip by hand from the app.
- **Spacing:** there are always at least 5 minutes between two Reels, including manual posts.
- **See the plan:** `docker exec vod-fetcher /app/bin/ps5-vod-fetcher queue` lists every queued clip with its posting time and expiry.
- **Skipping a clip:** delete its `.mp4`. To change the text, edit `caption` / `keywords` in `clips.json` before its turn.
- **Caption:** a short English hook line (max 100 characters, punchline first, made to stop the scroll and get comments) that relates to the clip without describing it, in a different style per clip (deadpan, fake headline, POV, roast, hype, …). Then, instead of hashtags, 10-15 search keywords separated by commas (`gran turismo 7, gt7, gt7 crash, epic fail, sim racing, ps5, …`): TikTok and Instagram rank short videos by search, so plain searchable phrases reach further than `#` tags. Both platforms get the same text. `title` is only used for file names and `captions.md`. Older `clips.json` files with `hashtags` still load (they are read as keywords).
- **New captions:** `docker exec vod-fetcher /app/bin/ps5-vod-fetcher recaption` has Claude write fresh captions + keywords for every clip still waiting in a queue (Instagram or TikTok), e.g. after the caption rules changed; `recaption /data/clips/<vod>` does just that folder. Posted clips keep their text; the new text lands in `clips.json` and `captions.md`.
- **Post right away:** `docker exec vod-fetcher /app/bin/ps5-vod-fetcher post /data/clips/<vod>` posts that folder's next clip (best first); add `--all` for all of them, 5 minutes apart. Manual posts don't use up a scheduled posting time. On the PC, `./post.ps1 "clips\<vod>"` posts all (asks first; `-Yes` skips the question).
- **Review first instead:** set `AUTO_POST=false` in `vod.env`. Then a folder joins the queue only once it has an `APPROVED` file (`touch /mnt/ssd/clips/<vod>/APPROVED`). Its place is still by stream date, and expiry still counts from the stream date.
- **Post from the queue now:** `docker exec vod-fetcher /app/bin/ps5-vod-fetcher queue post` posts the next queued clip right away; `queue post 3` the next three, `queue post all` everything (5 minutes apart).
- **Clear the queue:** `docker exec vod-fetcher /app/bin/ps5-vod-fetcher queue clear` drops every clip waiting now, so only VODs clipped from now on get posted. Cleared folders get `POSTED.txt`; delete it to put a folder back, or post single clips with `post <folder>`.
- **Turn scheduled posting off:** `POST_TIMES=off` (post by hand only).

When a folder is done, it gets `POSTED.txt` with what happened to each clip (posted link, deleted, expired, or failed). `posted.json` in each folder records the Reel links and attempts, so a clip is never posted twice. Uploads go straight from disk, so no public URL or port forwarding is needed.

**One-time setup** (Instagram professional account; no Facebook Page needed):
1. In the Instagram app, go to **Settings → Account type and tools** and switch to a **Creator** or **Business** account if you haven't already.
2. At developers.facebook.com, choose **My Apps → Create app**. Pick the use case for managing messaging and content on Instagram (the "Instagram API" product).
3. In the app, go to **Instagram → API setup with Instagram login**:
   - **Generate access tokens → Add account**, log in with your Instagram account and allow it. If an invite shows up instead, accept it in the Instagram app under **Settings → Apps and websites → Tester invites**, then try again.
   - Copy the generated **access token** into `IG_ACCESS_TOKEN=` in `vod.env`. It lasts 60 days, and the service refreshes it weekly so it doesn't expire. The current token is kept in `state/ig_token.json`.
4. Check it: `./post.ps1 -Check` should print `Instagram token OK: @yourname`.

While the app is in development mode, it can only post to accounts added to the app, which is all you need for your own account. No App Review is required for that, though Meta's docs aren't fully consistent on this.

**Alternative: a Facebook system-user token (starts with `EAA`/`EAB`, never expires).** This is the setup that works without a Page:
1. In your app, open **Facebook Login for Business → Configurations** and create one with the variation **"Instagram API (Unified Login)"**. Set the access token to **System-user access token**, add your **Instagram account** as a business asset, and include the permissions `instagram_basic` and `instagram_content_publish`.
2. Generate the token for that configuration and paste it into `IG_ACCESS_TOKEN=`.
3. Run `./post.ps1 -Check`. The app finds the account through `me/assigned_instagram_accounts`; a user token whose Instagram is linked to a Page also works. System-user tokens don't expire, so `FB_APP_ID` and `FB_APP_SECRET` aren't needed.

## 8a. Instagram Stories (automatic)
Besides the Reel clips, each VOD gets up to `STORY_MAX` (default 4) **Story clips**: `s01_<title>.mp4`, `s02_…` in the same folder. They come from the same Claude run (no extra usage), but they are **separate moments**: never overlapping a Reel clip, 6-15 s, scoring 4+/10 (a Story only has to be worth watching twice, not go viral).

**What a Story looks like** (made for people who tap through fast, with sound on):
1. The moment itself, framed like Reels (vertical crop or the whole frame on blur, Claude picks).
2. An **instant replay** of the payoff (`peakSec`): the 3 seconds around it again in slow motion (`STORY_REPLAY_SPEED`, default 0.5), with a `REPLAY x0.5` tag.
3. A **reply prompt** over the last ~2 s, in big letters: a question Claude writes for that moment ("RATE IT 1-10", "SKILL OR LUCK?"). Replies are what Instagram ranks Stories by, and the API can't add polls or question stickers. `STORY_PROMPT=off` leaves it out.

Text stays out of the areas Instagram covers (top: progress bar and name, bottom: reply bar). No emoji (ffmpeg can't draw them). The font is Anton (bundled in the Docker image); `STORY_FONT=/path/font.ttf` uses another, and outside Docker it falls back to Impact / Arial Bold / DejaVu Sans Bold.

- **Posting:** its own queue, one Story at each time in `STORY_TIMES` (default `10:00,15:00,19:30`, so they don't collide with the Reels), with the same rules as Reels: oldest VOD first, best Story first, expiry under 7/10, 3 attempts, re-encoded / muted fallback, 5 minutes apart. Stories have no caption (the API takes none). It uses `IG_ACCESS_TOKEN`; nothing else to set up.
- **State:** `stories.json` and `STORIES_DONE.txt` per folder. `captions.md` lists each Story with its prompt and slow-mo second.
- **Only VODs clipped from now on** get Stories; older folders are left alone.
- **Skipping one:** delete its `.mp4`. To change a prompt, edit `prompt` in `clips.json` and run `restory`.
- **Tweak the look:** change `STORY_REPLAY_SPEED` / `STORY_PROMPT` / `CLIP_ZOOM`, then `restory` renders the waiting Stories again (same moments, no Claude call; needs the VOD still on disk).
- **Commands:** `story post <folder> [--all]`, `queue post --story`, `queue clear --story`, `story-test <file>` (uploads without publishing).
- **Off:** `STORY_MAX=0` makes no new ones, `STORY_TIMES=off` stops posting them.

## 8a2. Facebook Reels (automatic)
The **same clips and the same text** as the Instagram Reels also go to your **Facebook Page** as Reels, from their **own queue**: one at each time in `FB_TIMES` (default `12:30,17:30,21:30`, half an hour after the Instagram ones). Same rules as Instagram: oldest VOD first, best clip first, expiry under 7/10, 3 attempts, re-encoded / muted fallback, 5 minutes apart.

- **State:** `fb_posted.json` and `FB_DONE.txt` per folder, separate from Instagram's, so a clip can be on Instagram and still waiting for Facebook.
- **Clips from before Facebook was set up are never posted there.** On first start every existing clips folder is listed in `state/fb_skip.txt`; remove a line to put a folder back, or post single clips with `fb post <folder>`.
- **Commands:** `fb post <folder> [--all]`, `queue post --fb`, `queue clear --fb`, `fb-check`.
- **Off:** leave `FB_PAGE_ID` empty. `FB_TIMES=off` = post by hand only.

**One-time setup** (it uses the same `IG_ACCESS_TOKEN`, which has to be a Facebook-login token, `EAA…`, see the "system-user token" alternative in section 8):
1. In **Meta Business Suite → Settings → Users → System users**, select the system user your token belongs to, **Assign assets → Pages**, pick your Page and allow **Content** (create content) and **Manage Page**.
2. Generate the token again for that system user, with `pages_show_list`, `pages_read_engagement`, `pages_manage_posts` and `publish_video` on top of the Instagram permissions (a token keeps the permissions it was generated with). Paste it into `IG_ACCESS_TOKEN=`.
3. Put your Page's id in `FB_PAGE_ID=` (Page → About → Page transparency, or the number in the Page's profile link) and restart.
4. `docker exec vod-fetcher /app/bin/ps5-vod-fetcher fb-check` should print `Facebook Page OK: <name>` and `Permissions OK`. Then check that Instagram still works with `ig-check`.

With an Instagram-login token (`IGAA…`) Facebook stays off and the log says why.

## 8b. TikTok drafts (semi-automatic)
TikTok has its **own queue**, with the same rules as Instagram: oldest VOD first, best clip first, expiry for clips under 7/10. At each time in `TIKTOK_TIMES` (default `12:00,17:00,21:00`) the next clip is sent **to your TikTok inbox as a draft**. You get a Telegram message containing only its description (caption + keywords), ready to copy. Open TikTok → Inbox, paste the caption, pick a sound and publish.

Why drafts and not automatic posting: TikTok's API only publishes *public* posts for apps that passed TikTok's audit, and it doesn't approve personal tools. Draft (inbox) upload works without the audit. In this mode TikTok's API takes no caption, so the caption is sent to Telegram for you to copy.

- **State:** each folder has `tiktok.json` (what went to TikTok) and `TIKTOK_DONE.txt` when it's finished. These are separate from Instagram's `posted.json` / `POSTED.txt`, so a clip can be on one platform and still waiting for the other.
- **Clips from before TikTok was set up are never sent.** On first start, every existing clips folder is listed in `state/tiktok_skip.txt`. Remove a line to put that folder back, or send single clips with `tiktok post <folder>`.
- **Too many drafts waiting:** TikTok allows at most 5 unpublished drafts per 24 h. When it says no, TikTok **pauses**: no clip loses an attempt, and you get one Telegram message, plus one more when it goes through again. A token problem or a rate limit pauses it the same way. While paused, clips under 7/10 can still expire.
- **TikTok refuses the file** (format, frame rate, size): it tries a re-encoded copy right away. Other failures count as attempts, 3 per clip, as on Instagram.

**One-time setup:**
1. At developers.tiktok.com, create an app with platform **Desktop**, then add the **Login Kit** and **Content Posting API** products. Under Login Kit, add the redirect URI `http://127.0.0.1:*/callback/`. Scopes: `user.info.basic`, `video.upload`. If the form insists on Terms of Service / Privacy Policy URLs, any URL works for a sandbox app.
2. Switch the app to **Sandbox** and add your TikTok account as a **target user**. Nothing has to be reviewed.
3. Copy the **Client key** and **Client secret** into `TIKTOK_CLIENT_KEY=` / `TIKTOK_CLIENT_SECRET=` in `vod.env` and restart the container.
4. Log in: `docker exec -it vod-fetcher /app/bin/ps5-vod-fetcher tiktok-login`. Open the printed link and allow access. The browser then lands on a `127.0.0.1` page that **can't load, which is expected**. Copy the whole address from the address bar and paste it into the command. Without `-it`, finish with `tiktok-login '<pasted address>'`.
5. Check: `tiktok-check` prints your TikTok name and how many days the login is good for (about 180). Telegram reminds you 30 days before it ends; then run `tiktok-login` again.

## 8c. Telegram notifications
A Telegram bot messages you when there's something to do: a TikTok draft's caption (the message is just the caption, so you can copy it whole), TikTok paused or resumed, the TikTok login expiring soon, a token problem on either platform, a clip that gave up after 3 attempts, `⚠ NO SHORTS`, and an Instagram Reel that only went up muted or re-encoded. Routine successes are not sent. If Telegram can't be reached, it only logs a line.

1. In Telegram, message **@BotFather** → `/newbot` and copy the token into `TELEGRAM_BOT_TOKEN=`.
2. Open your new bot and press **Start**.
3. Run `docker exec vod-fetcher /app/bin/ps5-vod-fetcher telegram-setup`. It prints your chat id: put it in `TELEGRAM_CHAT_ID=`, restart, and run `telegram-setup` again to get a test message.

## 9. Commands & settings
Run a command inside the running container (`vod-fetcher` with `deploy/docker-compose.yml`; use your own container name otherwise):
```bash
docker exec -it vod-fetcher /app/bin/ps5-vod-fetcher <command>
```

**Streams and VODs**

| Command | What it does |
|---|---|
| `list` | Numbered list of your finished YouTube streams, newest first. Already downloaded ones are marked `[downloaded]`. |
| `download <n\|id\|link>` | Downloads one VOD: a number from `list`, a video ID, or any YouTube link. Skips it if it's already downloaded. |
| `download <n\|id\|link> --force` | Deletes the existing copy and downloads it again. |
| `yt-login` | Logs in to YouTube again when the token expired or was revoked (run with `docker exec -it`). |
| `yt-check` | Checks the YouTube login and says which token is in use. |

**Clipping**

| Command | What it does |
|---|---|
| `clip-vod <n\|id\|link>` | Downloads the VOD if needed, then clips it. The clips go into the posting queue. |
| `clip-vod <n\|id\|link> --max N` | Same, but makes at most N clips (default `MAX_CLIPS`, 8). |
| `clip-vod <n\|id\|link> --force` | Downloads the VOD again first, even if it's already there. |
| `rezoom [clips folder…]` | Renders horizontal clips again with the current `CLIP_ZOOM`: same moments, captions and file names, no Claude call. With no folder, it does every folder still in the posting queue. Vertical, already posted and deleted clips are left alone. Needs the VOD still in `/data/vods` (kept `VOD_RETENTION_DAYS`). |
| `restory [clips folder…]` | Renders Stories again with the current Story settings (`STORY_REPLAY_SPEED`, `STORY_PROMPT`, `CLIP_ZOOM`), same moments and file names, no Claude call. With no folder, every folder still in the Story queue. Posted and deleted Stories are left alone. Needs the VOD still in `/data/vods`. |
| `recaption [clips folder…]` | Asks Claude for new captions + keywords (with the current caption rules) for clips not posted yet, from the label and description in `clips.json`: same moments, files and scores, no video work. With no folder, it does every folder still in a posting queue. Updates `clips.json` and `captions.md`. |
| `clip <file.mp4> [more.mp4…]` | Clips video files already on disk, e.g. `/data/vods/<name>.mp4`. `--max N` works here too. If a VOD was clipped before, the new clips go to `name_2`, `name_3` and so on, so earlier clips are kept. |

**Posting queue**

| Command | What it does |
|---|---|
| `queue` | Shows what will be posted when, for Instagram and (if set up) TikTok: posting time, score, clip, the caption line, and when each clip under 7/10 expires. |
| `queue clear` | Drops everything waiting for Instagram, so only VODs clipped from now on get posted. Each cleared folder gets `POSTED.txt`; delete that file to put the folder back. Add `--story`, `--fb` or `--tiktok` to clear that queue instead (`STORIES_DONE.txt` / `FB_DONE.txt` / `TIKTOK_DONE.txt`). |
| `queue post [N\|all]` | Posts the next clip in the Instagram queue right now (or the next N, or all of them), in queue order and 5 minutes apart. The schedule then continues with what's left. Add `--story` for Stories, `--fb` for Facebook or `--tiktok` to send TikTok drafts instead. |
| `story post <folder> [--all]` | Posts that folder's next Story (best first), or all of them. |
| `fb post <folder> [--all]` | Posts that folder's next clip as a Reel on your Facebook Page (best first), or all of them. |
| `fb-check` | Checks the Facebook Page access: Page name and missing permissions. |
| `story-test <file> [--safe\|--mute]` | Uploads a file as a Story and waits for Instagram to process it, without publishing. |

**Instagram**

| Command | What it does |
|---|---|
| `ig-check` | Checks the Instagram token, prints the account (`@name`) and how many of the 24-hour API posts are used. |
| `ig-test <file.mp4>` | Uploads a clip to Instagram **without publishing** to see if it's accepted. `--safe` tries a re-encoded copy, `--mute` without sound. |
| `post <clips folder>` | Posts that folder's next clip right away, best score first. It doesn't use up a scheduled slot. |
| `post <clips folder> --all` | Posts all remaining clips in the folder, 5 minutes apart. |

**TikTok & Telegram**

| Command | What it does |
|---|---|
| `tiktok-login` | Logs in to TikTok (run with `docker exec -it`). Needed once, then about every 180 days. |
| `tiktok-check` | Checks the TikTok login, prints your name, the days left, and whether TikTok is paused. |
| `tiktok-test <file.mp4>` | Sends a file to your TikTok inbox as a **real draft** (delete it there), without recording it or messaging Telegram. `--safe` tries the re-encoded copy. |
| `tiktok post <clips folder> [--all]` | Sends that folder's next clip (or all of them) to your TikTok inbox right away. It also works for folders in `tiktok_skip.txt`. |
| `telegram-setup` | Shows your Telegram chat id and sends a test message. |

**Without a command**, the app runs as the service, which is what the container does on its own. It checks YouTube daily at `RUN_AT` (or every `POLL_SECONDS` if `RUN_AT=off`), then downloads, clips and deletes old VODs. It also posts one Reel at each time in `POST_TIMES`.

**Long runs:** clipping takes a while, so you can run it in the background and follow the log:
```bash
docker exec -d vod-fetcher sh -c '/app/bin/ps5-vod-fetcher clip-vod 1 > /data/clip.log 2>&1'
docker exec vod-fetcher tail -f /data/clip.log
```

**Settings in `vod.env`**

| Setting | Default | Meaning |
|---|---|---|
| `POST_TIMES` | `12:00,17:00,21:00` | One Reel at each time; `off` means you post by hand only. |
| `TIKTOK_TIMES` | `12:00,17:00,21:00` | One TikTok draft at each time; `off` means you send by hand only. Keep it at 5 or fewer a day (TikTok's limit on drafts waiting). |
| `TIKTOK_CLIENT_KEY` / `TIKTOK_CLIENT_SECRET` | – | Your TikTok app; set both to turn TikTok on (then run `tiktok-login`). |
| `TELEGRAM_BOT_TOKEN` / `TELEGRAM_CHAT_ID` | – | Telegram notifications; see `telegram-setup`. |
| `POST_MAX_AGE_DAYS` | `7` | Clips under 7/10 expire this many days after the stream; `0` means never. |
| `AUTO_POST` | `true` | `false` means only folders with an `APPROVED` file join the queue. |
| `MAX_CLIPS` | `8` | Number of clips per VOD. |
| `CLIP_STYLE` | `auto` | `auto` lets Claude pick vertical or horizontal per clip; `crop` or `blur` forces one style. |
| `CLIP_ZOOM` | `1.33` | Zoom for horizontal clips: `1.0` shows the whole frame, `1.33` the middle 75% of the width (bigger picture, sides cut), up to `3.0`. Only affects newly rendered clips. |
| `CLIP_MODEL` | `haiku` | Claude model for clipping: `haiku`, `sonnet` or `opus`. |
| `CLIP_FRAME_INTERVAL` | `4` | Seconds between sampled frames; lower catches more (e.g. short cutscenes) but uses more of your Claude plan. |
| `CLIP_ENABLED` | `true` | `false` turns AI clipping off. |
| `VOD_RETENTION_DAYS` | `7` | Days to keep downloaded VODs; `0` keeps them. |
| `RUN_AT` / `RUN_TZ` | `04:00` / `Europe/Warsaw` | Daily fetch time and time zone (`RUN_AT=off` switches to polling). |
| `POLL_SECONDS` | `300` | How often to check YouTube when `RUN_AT=off`. |
| `LOOKBACK_HOURS` | `48` daily / `24` polling | The service only downloads streams that ended within this window. |

## Notes
- **Quota:** each check costs about 1 unit out of the default 10,000/day (daily mode: 1/day; polling every 5 minutes: about 288/day).
- **Retries:** YouTube needs some time to process a VOD after the stream ends. Failed downloads are retried on the next run and only marked as done in `processed.txt` once they succeed.
- **Quality:** the VOD is limited to what the PS5 broadcast at (Settings → Captures and Broadcasts → Broadcasts → Video quality).
- yt-dlp breaks now and then when YouTube changes something. Each `./push.ps1` installs the latest version into the image, so re-run it (with `-Deploy`) when downloads start failing.
- Logs: `docker logs -f vod-fetcher`
