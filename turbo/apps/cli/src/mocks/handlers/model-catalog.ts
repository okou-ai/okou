import { http, HttpResponse } from "msw";
import type { ReasoningEffort } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import type {
  V2ModelItem,
  V2ModelsResponse,
} from "@okouai/api-contracts/contracts/models";

const CLAUDE_EFFORTS: ReasoningEffort[] = [
  "low",
  "medium",
  "high",
  "extra",
  "max",
  "ultracode",
];
const CODEX_EFFORTS: ReasoningEffort[] = [
  "low",
  "medium",
  "high",
  "xhigh",
  "max",
];

const FIXTURE_MODELS: V2ModelItem[] = [
  { id: "auto", name: "Okou", shortName: "Okou", provider: "built-in" },
  {
    id: "claude-fable-5-1",
    name: "Claude Fable 5.1",
    shortName: "Claude Fable 5.1",
    provider: "claude",
    efforts: CLAUDE_EFFORTS,
    defaultEffort: "max",
  },
  {
    id: "claude-opus-5-5",
    name: "Claude Opus 5.5",
    shortName: "Claude Opus 5.5",
    provider: "claude",
    efforts: CLAUDE_EFFORTS,
    defaultEffort: "medium",
  },
  {
    id: "claude-opus-5",
    name: "Claude Opus 5",
    shortName: "Claude Opus 5",
    provider: "claude",
    efforts: CLAUDE_EFFORTS,
    defaultEffort: "high",
  },
  {
    id: "claude-sonnet-5-5",
    name: "Claude Sonnet 5.5",
    shortName: "Claude Sonnet 5.5",
    provider: "claude",
    efforts: CLAUDE_EFFORTS,
    defaultEffort: "high",
  },
  {
    id: "claude-sonnet-5",
    name: "Claude Sonnet 5",
    shortName: "Claude Sonnet 5",
    provider: "claude",
    efforts: CLAUDE_EFFORTS,
    defaultEffort: "high",
  },
  {
    id: "gpt-6-sol",
    name: "GPT 6 Sol",
    shortName: "GPT 6 Sol",
    provider: "codex",
    efforts: [...CODEX_EFFORTS, "ultra"],
    defaultEffort: "max",
  },
  {
    id: "gpt-6-luna",
    name: "GPT 6 Luna",
    shortName: "GPT 6 Luna",
    provider: "codex",
    efforts: CODEX_EFFORTS,
    defaultEffort: "max",
  },
  {
    id: "gpt-5.6-sol",
    name: "GPT 5.6 Sol",
    shortName: "GPT 5.6 Sol",
    provider: "codex",
    efforts: [...CODEX_EFFORTS, "ultra"],
    defaultEffort: "max",
  },
  {
    id: "gpt-5.6-luna",
    name: "GPT 5.6 Luna",
    shortName: "GPT 5.6 Luna",
    provider: "codex",
    efforts: CODEX_EFFORTS,
    defaultEffort: "max",
  },
  {
    id: "deepseek-v4-flash",
    name: "DeepSeek V4 Flash",
    shortName: "DeepSeek V4 Flash",
    provider: "codex",
    efforts: ["low", "high", "xhigh", "max"],
    defaultEffort: "high",
  },
];

export const V2_MODELS_RESPONSE: V2ModelsResponse = {
  preference: {
    selectedModel: null,
    serviceTier: null,
    modelSettings: {},
    selectedImageModel: null,
  },
  models: FIXTURE_MODELS,
};

const API_ORIGINS = [
  "http://localhost:3000",
  "https://app.okou.ai",
  "https://www.okou.ai",
] as const;

export const modelCatalogHandlers = API_ORIGINS.map((origin) => {
  return http.get(`${origin}/api/v2/models`, () => {
    return HttpResponse.json(V2_MODELS_RESPONSE, { status: 200 });
  });
});
