import { enum as zEnum } from "zod";

const publishedProviders = [
  "claude-code-oauth-token",
  "openrouter-codex",
  "codex-oauth-token",
  "antigravity",
] as const;

// Installed clients have a closed enum for account and run-model responses.
export const publishedModelProviderTypeSchema = zEnum([
  ...publishedProviders,
  "built-in",
]);
export const MODEL_PROVIDER_TYPE_IDS = [
  ...publishedProviders,
  "grok",
  "built-in",
] as const;

export type ModelProviderType = (typeof MODEL_PROVIDER_TYPE_IDS)[number];

export const modelProviderTypeSchema = zEnum(MODEL_PROVIDER_TYPE_IDS);
export type BuiltInModelProviderType = Extract<ModelProviderType, "built-in">;

export function isBuiltInModelProviderType(
  type: string | null | undefined,
): type is BuiltInModelProviderType {
  return type === "built-in";
}

export const PERSONAL_SUBSCRIPTION_PROVIDER_TYPES = [
  "claude-code-oauth-token",
  "codex-oauth-token",
  "antigravity",
  "grok",
] as const satisfies readonly ModelProviderType[];
export type PersonalSubscriptionProviderType =
  (typeof PERSONAL_SUBSCRIPTION_PROVIDER_TYPES)[number];

export function isPersonalSubscriptionProviderType(
  type: string | null | undefined,
): type is PersonalSubscriptionProviderType {
  return PERSONAL_SUBSCRIPTION_PROVIDER_TYPES.some((provider) => {
    return provider === type;
  });
}

export type ModelProviderFramework = "claude-code" | "codex" | "grok";
