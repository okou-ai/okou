/**
 * Synthetic placeholder token values injected into sandboxes and replaced by
 * the egress firewall with real credentials. Shared with Rust bindings so the
 * runner/guest and API agree on exact placeholder markers.
 */
export const MODEL_PROVIDER_ENV_PLACEHOLDERS = {
  // Claude's setup-token format uses 93 characters followed by AA.
  CLAUDE_CODE_OAUTH_TOKEN: `sk-ant-oat01-${"OkouModelProviderClaudeCodeOauthToken".padEnd(93, "0")}AA`,
  // The OpenRouter route uses an opaque API-key value in Codex and Pi.
  OPENAI_API_KEY: "OkouModelProviderOpenRouterCodexOpenaiApiKey",
  // Pi forwards this opaque value. The native Codex Guest uses it as the
  // signature of its synthetic access JWT.
  CHATGPT_ACCESS_TOKEN: "chatgpt-token-OkouModelProviderCodexOauthAccessToken",
  CHATGPT_ACCOUNT_ID: "ws_OkouModelProviderCodexOauthAccountId",
  CHATGPT_REFRESH_TOKEN: "rt_OkouModelProviderCodexOauthRefreshToken",
  // The Guest writes this marker into agy's login file for firewall matching.
  ANTIGRAVITY_ACCESS_TOKEN: "okou-antigravity-local-access-placeholder",
  GROK_ACCESS_TOKEN: "OkouModelProviderGrokAccessToken",
} as const;
