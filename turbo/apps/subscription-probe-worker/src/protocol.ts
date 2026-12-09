import { discriminatedUnion, literal, object, string } from "zod";

export const probeUsageRequestSchema = discriminatedUnion("provider", [
  object({
    provider: literal("antigravity"),
    accessToken: string().trim().min(1),
  }),
  object({
    provider: literal("claude-code-oauth-token"),
    accessToken: string().trim().min(1),
  }),
  object({
    provider: literal("codex-oauth-token"),
    accessToken: string().trim().min(1),
    accountId: string().trim().min(1),
    idToken: string().trim().min(1).nullable().optional(),
  }),
]);

export const probeCodexResetCreditConsumeRequestSchema = object({
  accessToken: string().trim().min(1),
  accountId: string().trim().min(1),
  idToken: string().trim().min(1).nullable().optional(),
  idempotencyKey: string().trim().min(1).max(255),
});
