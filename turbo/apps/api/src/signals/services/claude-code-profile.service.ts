import { accept } from "@okouai/connectors/accept";
import { boolean, object, string, type infer as zInfer } from "zod";
import {
  CLAUDE_CODE_PROFILE_URL,
  claudeCodeProfileHeaders,
} from "./subscription-usage-cli-requests";

const profileResponseSchema = object({
  account: object({
    uuid: string().nullable().optional(),
    email: string().nullable().optional(),
    display_name: string().nullable().optional(),
    full_name: string().nullable().optional(),
    has_claude_max: boolean().nullable().optional(),
    has_claude_pro: boolean().nullable().optional(),
  })
    .passthrough()
    .nullable()
    .optional(),
  organization: object({
    uuid: string().nullable().optional(),
    name: string().nullable().optional(),
    organization_name: string().nullable().optional(),
    organization_type: string().nullable().optional(),
    rate_limit_tier: string().nullable().optional(),
  })
    .passthrough()
    .nullable()
    .optional(),
}).passthrough();

type ProfileResponse = zInfer<typeof profileResponseSchema>;

function nonEmptyString(value: string | null | undefined): string | null {
  const trimmed = value?.trim();
  return trimmed && trimmed.length > 0 ? trimmed : null;
}

function normalizePlanType(value: string): string {
  return value.replace(/^claude_/, "").replaceAll("_", " ");
}

// Anthropic renamed Max 5x to Max and Max 20x to Ultra, but the profile API
// still reports both as `claude_max` and only the rate-limit tier tells them
// apart.
function maxPlanType(rateLimitTier: string | null): string {
  return rateLimitTier?.endsWith("20x") ? "ultra" : "max";
}

function planTypeFromProfile(profile: ProfileResponse): string | null {
  const organizationType = nonEmptyString(
    profile.organization?.organization_type,
  );
  const rateLimitTier = nonEmptyString(profile.organization?.rate_limit_tier);

  if (organizationType === "claude_max") {
    return maxPlanType(rateLimitTier);
  }
  if (organizationType) {
    return normalizePlanType(organizationType);
  }
  if (profile.account?.has_claude_max) {
    return maxPlanType(rateLimitTier);
  }
  if (profile.account?.has_claude_pro) {
    return "pro";
  }
  return null;
}

function workspaceNameFromProfile(profile: ProfileResponse): string | null {
  return (
    nonEmptyString(profile.organization?.name) ??
    nonEmptyString(profile.organization?.organization_name) ??
    nonEmptyString(profile.account?.display_name) ??
    nonEmptyString(profile.account?.full_name)
  );
}

export async function fetchClaudeCodeProfileMetadata(
  args: { readonly accessToken: string },
  signal: AbortSignal,
) {
  const response = await accept(
    fetch(CLAUDE_CODE_PROFILE_URL, {
      headers: claudeCodeProfileHeaders(args.accessToken),
      signal,
    }),
    [200],
  );
  const parsed = profileResponseSchema.safeParse(await response.json());
  if (!parsed.success) {
    throw new Error("Claude Code profile response shape unrecognized");
  }
  return {
    externalAccountId:
      parsed.data.account?.uuid && parsed.data.organization?.uuid
        ? `${parsed.data.account.uuid}:${parsed.data.organization.uuid}`
        : null,
    accountEmail:
      nonEmptyString(parsed.data.account?.email)?.toLowerCase() ?? null,
    workspaceName: workspaceNameFromProfile(parsed.data),
    planType: planTypeFromProfile(parsed.data),
  };
}
