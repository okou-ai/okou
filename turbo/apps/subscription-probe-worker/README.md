# `@okouai/subscription-probe-worker`

Cloudflare Containers Worker that queries subscription usage and consumes Codex
reset credits exclusively through the official `agy`, `claude`, and `codex` CLI
binaries inside an isolated container image.

## Authentication

All `POST` requests require `Authorization: Bearer <SUBSCRIPTION_PROBE_SECRET>`,
where `SUBSCRIPTION_PROBE_SECRET` is a 32-byte HKDF-SHA256 subkey derived from
`SECRETS_ENCRYPTION_KEY` using info string `okou-subscription-probe-v1`.

## Endpoints

- `GET /healthz` — unauthenticated health probe.
- `POST /v1/probe/usage` — runs the official CLI for `antigravity`,
  `claude-code-oauth-token`, or `codex-oauth-token` using an ephemeral per-call
  `HOME` directory and short-lived `accessToken` (never real refresh tokens).
- `POST /v1/probe/codex-reset-credit/consume` — calls `codex app-server`
  `account/rateLimitResetCredit/consume` followed by `account/rateLimits/read`.
