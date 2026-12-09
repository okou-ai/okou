# syntax=docker/dockerfile:1
FROM node:22-bookworm-slim

ARG CLAUDE_CODE_VERSION="2.1.339"
ARG CODEX_CLI_VERSION="0.174.0"
ARG AGY_VERSION="1.5.26"
ARG AGY_BUILD="5842117080252416"

RUN apt-get update \
  && apt-get install -y --no-install-recommends ca-certificates curl jq git \
  && rm -rf /var/lib/apt/lists/*

# Official Claude Code CLI binary (verified via official SHA-256 manifest)
RUN set -euo pipefail \
  && ARCH="$(dpkg --print-architecture)" \
  && case "$ARCH" in \
       amd64) PLATFORM="linux-x64" ;; \
       arm64) PLATFORM="linux-arm64" ;; \
       *) echo "Unsupported architecture: $ARCH" >&2; exit 1 ;; \
     esac \
  && BASE="https://downloads.claude.ai/claude-code-releases" \
  && curl -fsSL "${BASE}/${CLAUDE_CODE_VERSION}/${PLATFORM}/claude" -o /usr/local/bin/claude \
  && CHECKSUM="$(curl -fsSL "${BASE}/${CLAUDE_CODE_VERSION}/manifest.json" | jq -r ".platforms[\"${PLATFORM}\"].checksum")" \
  && echo "${CHECKSUM}  /usr/local/bin/claude" | sha256sum -c - \
  && chmod 0755 /usr/local/bin/claude

# Official Antigravity CLI binary (verified via pinned SHA-512 digest)
RUN set -euo pipefail \
  && case "$(dpkg --print-architecture)" in \
       amd64) \
         asset="linux-x64/cli_linux_x64.tar.gz" \
         digest="329e6075826b130477140cc53d19c51dc92336d417283902d33414a0bef4e3fbc9c504c93d8c3174ed5e2449d9378edffefbaeaca0c0a1c40a4b2fb74fb7fe81" \
         ;; \
       arm64) \
         asset="linux-arm/cli_linux_arm64.tar.gz" \
         digest="e4c21ab9f2d4e201f987eac13a57a984874d5ac5baea8f8aed7a976bd218f1a691c6cb6ac67aa9316f1653c4da83bc1df2d44748d00b4748cfe507ee5f0c7f4a" \
         ;; \
       *) echo "Unsupported Antigravity CLI architecture" >&2; exit 1 ;; \
     esac \
  && work_dir="$(mktemp -d)" \
  && cd "$work_dir" \
  && curl -fsSL "https://storage.googleapis.com/antigravity-public/antigravity-cli/${AGY_VERSION}-${AGY_BUILD}/${asset}" -o agy.tar.gz \
  && echo "${digest}  agy.tar.gz" | sha512sum -c - \
  && tar -xzf agy.tar.gz antigravity \
  && install -m 0755 antigravity /usr/local/bin/agy \
  && test "$(AGY_CLI_DISABLE_AUTO_UPDATE=true /usr/local/bin/agy --version)" = "$AGY_VERSION" \
  && cd / \
  && rm -rf "$work_dir"

# Official OpenAI Codex CLI
RUN npm install -g "@openai/codex@${CODEX_CLI_VERSION}" && npm cache clean --force

WORKDIR /app
COPY container/probe-runner.mjs /app/probe-runner.mjs
COPY container/server.mjs /app/server.mjs

USER node
EXPOSE 8080
ENV PORT=8080
CMD ["node", "/app/server.mjs"]
