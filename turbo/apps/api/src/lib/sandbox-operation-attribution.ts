import {
  isPersonalSubscriptionProviderType,
  type PersonalSubscriptionProviderType,
} from "@okouai/api-contracts/contracts/model-provider-types";

export interface SandboxOperationAttribution {
  readonly runId?: string;
  readonly framework?: string;
  readonly subscriptionProviderType?: PersonalSubscriptionProviderType;
  readonly runnerAuthType?: "user" | "official-runner";
}

export function runSandboxOperationAttribution(
  runId: string,
  run: {
    readonly framework: string | null;
    readonly launchSnapshot: { readonly framework: string } | null;
    readonly modelProvider: string | null;
  },
): SandboxOperationAttribution {
  const framework = run.launchSnapshot?.framework || run.framework || undefined;
  const subscriptionProviderType =
    run.modelProvider && isPersonalSubscriptionProviderType(run.modelProvider)
      ? run.modelProvider
      : undefined;
  return {
    runId,
    ...(framework !== undefined ? { framework } : {}),
    ...(subscriptionProviderType !== undefined
      ? { subscriptionProviderType }
      : {}),
  };
}

export function applySandboxOperationAttribution(
  dimensions: Record<string, string | number | boolean>,
  attribution: SandboxOperationAttribution,
): Record<string, string | number | boolean> {
  return {
    ...dimensions,
    ...(attribution.framework !== undefined
      ? { framework: attribution.framework }
      : {}),
    ...(attribution.subscriptionProviderType !== undefined
      ? { subscription_provider_type: attribution.subscriptionProviderType }
      : {}),
    ...(attribution.runnerAuthType !== undefined
      ? {
          runner_auth_type: attribution.runnerAuthType,
          source: "runner",
        }
      : {}),
  };
}
