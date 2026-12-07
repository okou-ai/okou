import { isPersonalSubscriptionProviderType } from "@okouai/api-contracts/contracts/model-provider-types";

export type SandboxOperationAttribution =
  | { readonly runnerAuthType: "user" | "official-runner" }
  | {
      readonly launchFramework: string | null;
      readonly framework: string | null;
      readonly modelProvider: string | null;
    };

export function sandboxOperationSourceDimensions(
  attribution: SandboxOperationAttribution,
): Record<string, string> {
  if ("runnerAuthType" in attribution) {
    return { source: "runner", runner_auth_type: attribution.runnerAuthType };
  }
  const framework = attribution.launchFramework ?? attribution.framework;
  return {
    source: "sandbox",
    ...(framework !== null ? { framework } : {}),
    ...(isPersonalSubscriptionProviderType(attribution.modelProvider)
      ? { subscription_provider_type: attribution.modelProvider }
      : {}),
  };
}
