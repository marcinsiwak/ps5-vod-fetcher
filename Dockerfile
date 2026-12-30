# ---------- build ----------
FROM --platform=$BUILDPLATFORM eclipse-temurin:17-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN sed -i "s/\r$//" gradlew && chmod +x gradlew && ./gradlew --no-daemon dependencies --quiet
COPY src src
RUN ./gradlew --no-daemon installDist

# ---------- runtime ----------
FROM eclipse-temurin:17-jre

# ffmpeg for merging, python for yt-dlp, deno as yt-dlp's JS runtime for YouTube
RUN apt-get update \
 && apt-get install -y --no-install-recommends ffmpeg python3 python3-venv ca-certificates \
 && rm -rf /var/lib/apt/lists/*
COPY --from=denoland/deno:bin-2.5.6 /deno /usr/local/bin/deno

# yt-dlp[default] pulls in yt-dlp-ejs (YouTube JS challenge solver).
# --pre = nightly: YouTube changes often, stable releases lag behind ("n challenge solving failed").
RUN python3 -m venv /opt/yt-dlp \
 && /opt/yt-dlp/bin/pip install --no-cache-dir -U --pre "yt-dlp[default]"
ENV PATH="/opt/yt-dlp/bin:${PATH}"

# Claude Code CLI for AI clipping (uses your Claude subscription via CLAUDE_CODE_OAUTH_TOKEN, no API key)
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/* \
 && curl -fsSL https://claude.ai/install.sh | bash \
 && cp -L /root/.local/bin/claude /usr/local/bin/claude && rm -rf /root/.local/share/claude \
 && claude --version
ENV DISABLE_AUTOUPDATER=1

# Bold condensed font for the text burned into Instagram Stories (OFL licence)
RUN mkdir -p /app/fonts \
 && curl -fsSL -o /app/fonts/Anton-Regular.ttf https://github.com/google/fonts/raw/main/ofl/anton/Anton-Regular.ttf

COPY --from=build /src/build/install/ps5-vod-fetcher /app

ENV DOWNLOAD_DIR=/data/vods \
    CLIPS_DIR=/data/clips \
    IG_TOKEN_FILE=/data/ig_token.json \
    TIKTOK_TOKEN_FILE=/data/tiktok_token.json \
    YT_TOKEN_FILE=/data/yt_token.json \
    STATE_FILE=/data/processed.txt \
    CLIPPED_FILE=/data/clipped.txt
VOLUME /data

ENTRYPOINT ["/app/bin/ps5-vod-fetcher"]
