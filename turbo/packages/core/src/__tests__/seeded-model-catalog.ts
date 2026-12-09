import type { PiCatalogSource } from "../pi-execution";

interface SeededRoute {
  readonly model: string;
  readonly providerType: string;
  readonly concreteProviderType: string;
  readonly subscriptionType: string | null;
  readonly upstreamModel: string;
  readonly enabled: boolean;
  readonly priority: number;
  readonly serviceTiers: readonly string[];
}

/**
 * Active rows of `run_model_catalog` and every `model_routes` row remaining
 * after memory route retirement (Auto on `openrouter-codex` plus personal
 * Claude Code and Codex subscriptions), so admission tests read
 * the same catalog data the API serves.
 */
export const SEEDED_MODEL_CATALOG: PiCatalogSource & {
  readonly routes: readonly SeededRoute[];
} = {
  models: [
    { model: "okou-1.0" },
    { model: "claude-fable-5-1" },
    { model: "claude-opus-5-5" },
    { model: "claude-opus-5" },
    { model: "claude-sonnet-5-5" },
    { model: "claude-sonnet-5" },
    { model: "gpt-6-astra" },
    { model: "gpt-6.1-sol" },
    { model: "gpt-6.1-terra" },
    { model: "gpt-6-sol" },
    { model: "gpt-6-luna" },
    { model: "gpt-5.6-sol" },
    { model: "gpt-5.6-luna" },
    { model: "deepseek-v4.1-flash" },
    { model: "deepseek-v4-flash" },
  ],
  routes: [
    {
      model: "claude-fable-5-1",
      providerType: "claude-code-oauth-token",
      concreteProviderType: "claude-code-oauth-token",
      subscriptionType: "claude-code-oauth-token",
      upstreamModel: "claude-fable-5-1",
      enabled: true,
      priority: 0,
      serviceTiers: [],
    },
    {
      model: "claude-opus-5-5",
      providerType: "claude-code-oauth-token",
      concreteProviderType: "claude-code-oauth-token",
      subscriptionType: "claude-code-oauth-token",
      upstreamModel: "claude-opus-5-5",
      enabled: true,
      priority: 0,
      serviceTiers: [],
    },
    {
      model: "claude-sonnet-5-5",
      providerType: "claude-code-oauth-token",
      concreteProviderType: "claude-code-oauth-token",
      subscriptionType: "claude-code-oauth-token",
      upstreamModel: "claude-sonnet-5-5",
      enabled: true,
      priority: 0,
      serviceTiers: [],
    },
    {
      model: "gpt-6-astra",
      providerType: "codex-oauth-token",
      concreteProviderType: "codex-oauth-token",
      subscriptionType: "codex-oauth-token",
      upstreamModel: "gpt-6-astra",
      enabled: true,
      priority: 0,
      serviceTiers: ["priority"],
    },
    {
      model: "gpt-6-luna",
      providerType: "codex-oauth-token",
      concreteProviderType: "codex-oauth-token",
      subscriptionType: "codex-oauth-token",
      upstreamModel: "gpt-6-luna",
      enabled: true,
      priority: 0,
      serviceTiers: ["priority"],
    },
    {
      model: "gpt-6-sol",
      providerType: "codex-oauth-token",
      concreteProviderType: "codex-oauth-token",
      subscriptionType: "codex-oauth-token",
      upstreamModel: "gpt-6-sol",
      enabled: true,
      priority: 0,
      serviceTiers: ["priority"],
    },
    {
      model: "gpt-6.1-sol",
      providerType: "codex-oauth-token",
      concreteProviderType: "codex-oauth-token",
      subscriptionType: "codex-oauth-token",
      upstreamModel: "gpt-6.1-sol",
      enabled: true,
      priority: 0,
      serviceTiers: ["priority"],
    },
    {
      model: "gpt-6.1-terra",
      providerType: "codex-oauth-token",
      concreteProviderType: "codex-oauth-token",
      subscriptionType: "codex-oauth-token",
      upstreamModel: "gpt-6.1-terra",
      enabled: true,
      priority: 0,
      serviceTiers: ["priority"],
    },
    {
      model: "okou-1.0",
      providerType: "built-in",
      concreteProviderType: "openrouter-codex",
      subscriptionType: null,
      upstreamModel: "@preset/okou-1-0",
      enabled: true,
      priority: 0,
      serviceTiers: [],
    },
  ],
};

/** Distinct provider types of a model's enabled seeded routes. */
export function seededProviderTypes(model: string): readonly string[] {
  return [
    ...new Set(
      SEEDED_MODEL_CATALOG.routes
        .filter((route) => {
          return route.enabled && route.model === model;
        })
        .map((route) => {
          return route.providerType;
        }),
    ),
  ];
}

/** Seeded catalog models with at least one enabled route, in catalog order. */
export const SEEDED_ROUTED_MODELS: readonly string[] =
  SEEDED_MODEL_CATALOG.models
    .map((entry) => {
      return entry.model;
    })
    .filter((model) => {
      return seededProviderTypes(model).length > 0;
    });
