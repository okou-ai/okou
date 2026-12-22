/** Canonical Auto identity for new selections and captured decisions. */
export const AUTO_SELECTED_MODEL = "auto";

/** Selected Auto aliases only; absence and runtime presets are not selections. */
export function isAutoSelectedModel(model: string | null | undefined): boolean {
  return model === AUTO_SELECTED_MODEL || model === AUTO_RUN_MODEL;
}

/** Keep personal effort preferences; retired Auto replacement keys are not models. */
export function explicitModelSettings<T>(
  settings: Readonly<Record<string, T>>,
): Record<string, T> {
  return Object.fromEntries(
    Object.entries(settings).filter(([model]) => {
      return (
        !isAutoSelectedModel(model) &&
        model !== "okou-1.0-pro" &&
        model !== "okou-1.0-max" &&
        !model.startsWith("@preset/")
      );
    }),
  );
}

/** Compare selectable choices across the nullable and explicit Auto protocols. */
export function sameSelectedModel(
  left: string | null | undefined,
  right: string | null | undefined,
): boolean {
  return (
    left === right ||
    ((left === null || isAutoSelectedModel(left)) &&
      (right === null || isAutoSelectedModel(right)))
  );
}

/** Legacy captured Auto ID/catalog metadata. Retire only under #38114's gates. */
export const AUTO_RUN_MODEL = "okou-1.0";
export const AUTO_RUN_PROVIDER = "openrouter-codex";
/** The `built_in_model_keys.vendor` of the managed OpenRouter key Auto runs on. */
export const AUTO_RUN_KEY_VENDOR = "openrouter";
/**
 * The managed OpenRouter key for platform-paid Official Workflow automation
 * Runs. Its own provider budget cannot exhaust the key serving members' Runs.
 */
export const PROACTIVE_RUN_KEY_VENDOR = "openrouter-proactive";
/** Every managed key vendor that serves Auto through OpenRouter. */
export const AUTO_RUN_KEY_VENDORS = [
  AUTO_RUN_KEY_VENDOR,
  PROACTIVE_RUN_KEY_VENDOR,
] as const;

export function isAutoRunKeyVendor(vendor: string): boolean {
  return AUTO_RUN_KEY_VENDORS.some((candidate) => {
    return candidate === vendor;
  });
}
export const AUTO_RUN_UPSTREAM_MODEL = "@preset/okou-1-0";
export const AUTO_RUN_PRICING_PROVIDER = "okou-1.0";
/** Platform proactive runs use this OpenRouter preset for both execution and zero-credit pricing. */
export const PROACTIVE_RUN_UPSTREAM_MODEL = "@preset/okou-proactive";

/** Canonical captured Auto bills its runtime; old captures keep their original key. */
export function autoRunBillingProvider(
  selectedModel: string,
  runtimeModel: string,
): string {
  return selectedModel === AUTO_SELECTED_MODEL
    ? runtimeModel
    : AUTO_RUN_PRICING_PROVIDER;
}
/** Operator presets stay on the same managed Auto vendor and capability class. */
export function isAutoRunPreset(
  value: string | null | undefined,
): value is string {
  return (
    typeof value === "string" &&
    value.startsWith("@preset/") &&
    value.length > "@preset/".length &&
    // active_agent_runs.model_runtime_model must retain the complete immutable identity.
    value.length <= 255
  );
}
/** Retained legacy Auto captures keep the original Luna billing boundary. */
export const AUTO_RUN_LONG_CONTEXT_MIN_TOTAL_INPUT_TOKENS = 272001;

/** New canonical Auto uses the approved Haiku tariff, including Luna fallback. */
export function autoRunPricingLongContextMinTotalInputTokens(
  selectedModel: string,
): number {
  return selectedModel === AUTO_SELECTED_MODEL
    ? 100001
    : AUTO_RUN_LONG_CONTEXT_MIN_TOTAL_INPUT_TOKENS;
}
