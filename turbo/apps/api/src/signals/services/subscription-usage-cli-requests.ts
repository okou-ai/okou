// Keep CLI versions aligned with crates/runner/scripts/build-template.sh.
// Wire parity against the shipped CLI binaries is verified by
// turbo/apps/api/src/signals/routes/__tests__/subscription-usage-cli-parity.cli-parity.test.ts.
const CODEX_CLI_VERSION = "0.180.0";
const CODEX_CLI_USER_AGENT = `codex_cli_rs/${CODEX_CLI_VERSION} (Ubuntu 24.4.0; x86_64) unknown (codex_cli_rs; ${CODEX_CLI_VERSION})`;

const CLAUDE_CODE_CLI_VERSION = "2.1.358";
const CLAUDE_CODE_PROFILE_USER_AGENT = `claude-code/${CLAUDE_CODE_CLI_VERSION}`;

export const CODEX_RESET_CREDITS_CONSUME_URL =
  "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume";

export const CLAUDE_CODE_PROFILE_URL =
  "https://api.anthropic.com/api/oauth/profile";

export function codexCliHeaders(args: {
  readonly accessToken: string;
  readonly accountId: string;
}): Record<string, string> {
  return {
    accept: "*/*",
    authorization: `Bearer ${args.accessToken}`,
    "chatgpt-account-id": args.accountId,
    "content-type": "application/json",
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
