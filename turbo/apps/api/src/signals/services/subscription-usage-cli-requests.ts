import type { V2ModelProvider } from "@okouai/api-contracts/contracts/models";
import {
  getFrameworkDisplayName,
  SANDBOX_CLI_VERSIONS,
} from "@okouai/core/frameworks";

// Model discovery tests check these versions against the sandbox image in build-template.sh.
export const SUBSCRIPTION_CLIS = {
  codex: {
    name: getFrameworkDisplayName("codex"),
    version: SANDBOX_CLI_VERSIONS.codex,
  },
  claude: {
    name: getFrameworkDisplayName("claude-code"),
    version: SANDBOX_CLI_VERSIONS["claude-code"],
  },
  antigravity: {
    name: getFrameworkDisplayName("antigravity"),
    version: SANDBOX_CLI_VERSIONS.antigravity,
  },
  grok: {
    name: getFrameworkDisplayName("grok"),
    version: SANDBOX_CLI_VERSIONS.grok,
  },
} satisfies Record<
  Exclude<V2ModelProvider, "built-in">,
  { name: string; version: string }
>;

const CODEX_CLI_VERSION = SUBSCRIPTION_CLIS.codex.version;
const CODEX_CLI_USER_AGENT = `codex_cli_rs/${CODEX_CLI_VERSION} (Ubuntu 24.4.0; x86_64) unknown (codex_cli_rs; ${CODEX_CLI_VERSION})`;

const CLAUDE_CODE_PROFILE_USER_AGENT = `claude-code/${SUBSCRIPTION_CLIS.claude.version}`;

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
