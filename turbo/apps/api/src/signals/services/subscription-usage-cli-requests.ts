// Keep CLI versions aligned with crates/runner/scripts/build-template.sh.
// Wire parity against the shipped CLI binaries is verified by
// turbo/apps/api/src/signals/routes/__tests__/subscription-usage-cli-parity.cli-parity.test.ts.
const CODEX_CLI_VERSION = "0.178.0";
const CODEX_CLI_USER_AGENT = `codex_cli_rs/${CODEX_CLI_VERSION} (Ubuntu 24.4.0; x86_64) unknown (codex_cli_rs; ${CODEX_CLI_VERSION})`;

const CLAUDE_CODE_CLI_VERSION = "2.1.351";
const CLAUDE_CODE_OAUTH_BETA = "oauth-2025-04-20";
const CLAUDE_CODE_PROFILE_USER_AGENT = `claude-code/${CLAUDE_CODE_CLI_VERSION}`;
const CLAUDE_CODE_USAGE_USER_AGENT = `claude-cli/${CLAUDE_CODE_CLI_VERSION} (external, sdk-cli)`;

const ANTIGRAVITY_CLI_VERSION = "1.5.31";
const ANTIGRAVITY_CLI_CL = "1044443475";
const ANTIGRAVITY_CLI_USER_AGENT = `antigravity/cli/${ANTIGRAVITY_CLI_VERSION} (aidev_client; os_type=linux; arch=amd64; cl=${ANTIGRAVITY_CLI_CL}; auth_method=consumer)`;

export const CODEX_USAGE_URL = "https://chatgpt.com/backend-api/wham/usage";
export const CODEX_RESET_CREDITS_URL =
  "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits";
export const CODEX_RESET_CREDITS_CONSUME_URL =
  "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume";

export const CLAUDE_CODE_PROFILE_URL =
  "https://api.anthropic.com/api/oauth/profile";
export const CLAUDE_CODE_USAGE_URL =
  "https://api.anthropic.com/api/oauth/usage";

export const ANTIGRAVITY_CLOUD_CODE_BASE_URL =
  "https://daily-cloudcode-pa.googleapis.com";

export function codexCliHeaders(args: {
  readonly accessToken: string;
  readonly accountId: string;
  readonly jsonBody?: boolean;
}): Record<string, string> {
  return {
    accept: "*/*",
    authorization: `Bearer ${args.accessToken}`,
    "chatgpt-account-id": args.accountId,
    ...(args.jsonBody ? { "content-type": "application/json" } : {}),
    "user-agent": CODEX_CLI_USER_AGENT,
  };
}

export function claudeCodeProfileHeaders(
  accessToken: string,
): Record<string, string> {
  return {
    accept: "application/json, text/plain, */*",
    authorization: `Bearer ${accessToken}`,
    "cache-control": "no-cache",
    "content-type": "application/json",
    "user-agent": CLAUDE_CODE_PROFILE_USER_AGENT,
  };
}

export function claudeCodeUsageHeaders(
  accessToken: string,
): Record<string, string> {
  return {
    accept: "application/json, text/plain, */*",
    "anthropic-beta": CLAUDE_CODE_OAUTH_BETA,
    authorization: `Bearer ${accessToken}`,
    "content-type": "application/json",
    "user-agent": CLAUDE_CODE_USAGE_USER_AGENT,
  };
}

export function antigravityCloudCodeHeaders(
  accessToken: string,
): Record<string, string> {
  return {
    authorization: `Bearer ${accessToken}`,
    "content-type": "application/json",
    "user-agent": ANTIGRAVITY_CLI_USER_AGENT,
  };
}
