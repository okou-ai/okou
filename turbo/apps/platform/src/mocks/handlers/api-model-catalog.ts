import {
  modelCatalogContract,
  type ModelCatalogResponse,
} from "@okouai/api-contracts/contracts/model-catalog";
import {
  AUTO_RUN_MODEL,
  AUTO_RUN_PROVIDER,
  AUTO_RUN_UPSTREAM_MODEL,
} from "@okouai/core/auto-run-model";
import { mockApi } from "../msw-contract.ts";

type MockCatalogModel = ModelCatalogResponse["models"][number];
type MockCatalogRoute = ModelCatalogResponse["routes"][number];

const CLAUDE_EFFORTS = ["low", "medium", "high", "extra", "max", "ultracode"];
const GPT_EFFORTS = ["low", "medium", "high", "xhigh", "max", "ultra"];
const GPT_LUNA_EFFORTS = ["low", "medium", "high", "xhigh"];
// Mirrors the seeded production catalog rows, including retired models and
// their single-hop replacements. DeepSeek V4.1 Flash backs memory maintenance
// and is never offered as a foreground route.
const MODEL_ROWS: readonly (readonly [
  model: string,
  displayName: string,
  sortOrder: number,
  replacedBy: string | null,
])[] = [
  ["okou-1.0", "Okou", 10, null],
  ["claude-fable-5-1", "Claude Fable 5.1", 20, null],
  ["claude-fable-5", "Claude Fable 5", 30, "claude-fable-5-1"],
  ["claude-opus-5-5", "Claude Opus 5.5", 40, null],
  ["claude-opus-5", "Claude Opus 5", 50, null],
  ["claude-opus-4-8", "Claude Opus 4.8", 60, "claude-opus-5-5"],
  ["claude-sonnet-5-5", "Claude Sonnet 5.5", 70, null],
  ["claude-sonnet-5", "Claude Sonnet 5", 80, null],
  ["claude-sonnet-4-6", "Claude Sonnet 4.6", 90, "claude-sonnet-5-5"],
  ["gpt-6-astra", "GPT 6 Astra", 100, null],
  ["gpt-6.1-sol", "GPT 6.1 Sol", 110, null],
  ["gpt-6-sol", "GPT 6 Sol", 120, null],
  ["gpt-6-luna", "GPT 6 Luna", 130, null],
  ["gpt-5.6-sol", "GPT 5.6 Sol", 140, null],
  ["gpt-5.6-luna", "GPT 5.6 Luna", 150, null],
  ["gpt-5.5", "GPT 5.5", 160, "gpt-6-luna"],
  ["deepseek-v4.1-flash", "DeepSeek V4.1 Flash", 170, null],
  ["deepseek-v4-pro", "DeepSeek V4 Pro", 180, "gpt-6-luna"],
  ["deepseek-v4-flash", "DeepSeek V4 Flash", 190, null],
  ["gpt-5.6-terra", "GPT 5.6 Terra", 200, "gpt-6-luna"],
  ["okou-1.0-pro", "Okou 1.0 Pro", 210, "okou-1.0"],
  ["okou-1.0-max", "Okou 1.0 Max", 220, "okou-1.0"],
];

interface MockSubscriptionProfile {
  efforts: readonly string[];
  defaultEffort: string | null;
  serviceTiers: readonly string[];
  subscription: "claude-code-oauth-token" | "codex-oauth-token";
}

/** The personal subscription route of a model; null without one. */
function subscriptionProfileFor(model: string): MockSubscriptionProfile | null {
  if (model.startsWith("claude-")) {
    return {
      efforts: CLAUDE_EFFORTS,
      defaultEffort: model.startsWith("claude-fable") ? "max" : "high",
      serviceTiers: [],
      subscription: "claude-code-oauth-token",
    };
  }
  if (!model.startsWith("gpt-")) {
    return null;
  }
  const luna = model.includes("luna");
  return {
    efforts: luna
      ? GPT_LUNA_EFFORTS
      : model === "gpt-5.5"
        ? [...GPT_LUNA_EFFORTS, "max"]
        : GPT_EFFORTS,
    defaultEffort: luna ? "xhigh" : "max",
    serviceTiers: ["priority"],
    subscription: "codex-oauth-token",
  };
}

const AUTO_ROUTE: MockCatalogRoute = {
  model: AUTO_RUN_MODEL,
  providerType: "built-in",
  concreteProviderType: AUTO_RUN_PROVIDER,
  subscriptionType: null,
  upstreamModel: AUTO_RUN_UPSTREAM_MODEL,
  enabled: true,
  priority: 0,
  serviceTiers: [],
  defaultServiceTier: null,
  efforts: [],
  defaultEffort: null,
};

function subscriptionRouteFor(
  model: string,
  replacedBy: string | null,
): MockCatalogRoute[] {
  const profile = subscriptionProfileFor(model);
  if (!profile || replacedBy !== null) {
    return [];
  }
  return [
    {
      model,
      providerType: profile.subscription,
      concreteProviderType: profile.subscription,
      subscriptionType: profile.subscription,
      upstreamModel: model,
      enabled: true,
      priority: 0,
      serviceTiers: [...profile.serviceTiers],
      defaultServiceTier: null,
      efforts: [...profile.efforts],
      defaultEffort: profile.defaultEffort,
    },
  ];
}

function resolveReplacement(model: string): string {
  const row = MODEL_ROWS.find(([candidate]) => {
    return candidate === model;
  });
  return row?.[3] ? resolveReplacement(row[3]) : model;
}

/** Seeded `run_model_catalog.built_in_on_restricted_plans` (migration 1300). */
const RESTRICTED_PLAN_BUILT_IN_MODELS: ReadonlySet<string> = new Set([
  "okou-1.0",
]);

/** The served Pi route class: Auto is the only Pi route (#54688). */
const PI_ROUTE_CLASS_BY_MODEL: Readonly<Record<string, "gpt-codex">> = {
  "okou-1.0": "gpt-codex",
};

function createMockModelCatalog(): ModelCatalogResponse {
  const models: MockCatalogModel[] = MODEL_ROWS.map(
    ([model, displayName, sortOrder, replacedBy]) => {
      return {
        model,
        displayName,
        sortOrder,
        replacedBy,
        resolvedModel: resolveReplacement(model),
        builtInOnRestrictedPlans: RESTRICTED_PLAN_BUILT_IN_MODELS.has(model),
        piRouteClass: PI_ROUTE_CLASS_BY_MODEL[model] ?? null,
      };
    },
  );
  return {
    systemDefaultModel: AUTO_RUN_MODEL,
    models,
    routes: [
      AUTO_ROUTE,
      ...MODEL_ROWS.flatMap((row) => {
        return subscriptionRouteFor(row[0], row[3]);
      }),
    ],
  };
}

const mockModelCatalog: ModelCatalogResponse = createMockModelCatalog();

export function getMockModelCatalog(): ModelCatalogResponse {
  return mockModelCatalog;
}

const MOCK_MODEL_SHORT_NAMES: Readonly<Record<string, string>> = {
  auto: "Okou",
  "okou-1.0": "Okou",
  "claude-fable-5-2": "Fable 5.2",
  "claude-fable-5-1": "Fable 5.1",
  "claude-fable-5": "Fable 5",
  "claude-opus-5-5": "Opus 5.5",
  "claude-opus-5": "Opus 5",
  "claude-opus-4-8": "Opus 4.8",
  "claude-sonnet-5-5": "Sonnet 5.5",
  "claude-sonnet-5": "Sonnet 5",
  "claude-haiku-5-5": "Haiku 5.5",
  "claude-sonnet-4-6": "Sonnet 4.6",
  "gpt-6.2-astra": "6.2 Astra",
  "gpt-6.2-sol": "6.2 Sol",
  "gpt-6-astra": "6 Astra",
  "gpt-6.1-sol": "6.1 Sol",
  "gpt-6.1-terra": "6.1 Terra",
  "gpt-6-sol": "6 Sol",
  "gpt-6-luna": "6 Luna",
  "gpt-5.6-sol": "5.6 Sol",
  "gpt-5.6-luna": "5.6 Luna",
  "gpt-5.5": "5.5",
  "deepseek-v4.1-flash": "V4.1 Flash",
  "deepseek-v4-pro": "V4 Pro",
  "deepseek-v4-flash": "V4 Flash",
  "gpt-5.6-terra": "5.6 Terra",
  "okou-1.0-pro": "Okou Pro",
  "okou-1.0-max": "Okou Max",
  "gemini-4-neon": "Neon",
  "gemini-4-carbon": "Carbon",
  "gemini-4-hydrogen": "Hydrogen",
};

export function mockModelShortName(model: string): string | undefined {
  return MOCK_MODEL_SHORT_NAMES[model];
}

export function mockCatalogHasModel(model: string | null | undefined) {
  return mockModelCatalog.models.some((entry) => {
    return entry.model === model;
  });
}

export const apiModelCatalogHandlers = [
  mockApi(modelCatalogContract.get, ({ respond }) => {
    return respond(200, mockModelCatalog);
  }),
];
