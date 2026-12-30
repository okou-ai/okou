/**
 * Canonical IDs for the member's built-in image generation model setting.
 */
import { enum as zEnum } from "zod";

export const QWEN_IMAGE_3 = "alibaba/qwen-image-3/text-to-image";
export const QWEN_IMAGE_35 = "alibaba/qwen-image-3.5";

export const EXPANDED_IMAGE_MODELS = [
  "recraft/recraft-v4.1-vector",
  "bytedance-seed/seedream-5-5",
  "krea/krea-2-large",
  "google/gemini-nano-banana-2.1",
  "google/gemini-nano-banana-3",
  "black-forest-labs/flux-3-1-image",
  "openai/gpt-image-2.6-sunburst",
] as const;

export type ExpandedImageModel = (typeof EXPANDED_IMAGE_MODELS)[number];

export function isExpandedImageModel(
  model: string,
): model is ExpandedImageModel {
  return EXPANDED_IMAGE_MODELS.some((id) => {
    return id === model;
  });
}

const LEGACY_IMAGE_MODEL_IDS = [
  "gpt-image-2",
  "gpt-image-2.5-flare",
  "gpt-image-2.5-sunburst",
  "fal-ai/flux-pro/v1.1",
  "fal-ai/flux-pro/v1.1-ultra",
  "fal-ai/flux-2-pro",
  QWEN_IMAGE_3,
  "ideogram/v4",
  "fal-ai/bytedance/seedream/v4/text-to-image",
  "fal-ai/nano-banana-2",
  "google/nano-banana-2-lite",
] as const;

export const IMAGE_MODEL_IDS = [
  ...LEGACY_IMAGE_MODEL_IDS,
  QWEN_IMAGE_35,
  ...EXPANDED_IMAGE_MODELS,
] as const;

export type ImageModelId = (typeof IMAGE_MODEL_IDS)[number];
export const imageModelIdSchema = zEnum(IMAGE_MODEL_IDS);

const IMAGE_MODEL_ID_SET: ReadonlySet<string> = new Set(IMAGE_MODEL_IDS);

/** Includes models pinned to existing runs and historical usage records. */
export function isImageModelId(
  model: string | null | undefined,
): model is ImageModelId {
  return typeof model === "string" && IMAGE_MODEL_ID_SET.has(model);
}

/** Old clients and stored preferences can still name the previous models.
 * Resolve them only for new selections. Existing runs keep their pinned ID.
 */
const IMAGE_MODEL_REPLACEMENTS: ReadonlyMap<ImageModelId, ImageModelId> =
  new Map([
    ["gpt-image-2", "openai/gpt-image-2.6-sunburst"],
    ["gpt-image-2.5-flare", "openai/gpt-image-2.6-sunburst"],
    ["gpt-image-2.5-sunburst", "openai/gpt-image-2.6-sunburst"],
    ["fal-ai/nano-banana-2", "google/gemini-nano-banana-3"],
    ["google/nano-banana-2-lite", "google/gemini-nano-banana-3"],
    ["google/gemini-nano-banana-2.1", "google/gemini-nano-banana-3"],
  ]);

export function currentImageModelId(
  model: string | null | undefined,
): ImageModelId | null {
  return isImageModelId(model)
    ? (IMAGE_MODEL_REPLACEMENTS.get(model) ?? model)
    : null;
}

/** Resolve the rollout only for new work. Stored jobs and usage keep their model. */
export function isQwenImageModel(model: string | null | undefined) {
  return model === QWEN_IMAGE_3 || model === QWEN_IMAGE_35;
}

export function qwenImageModel(enabled: boolean) {
  return enabled ? QWEN_IMAGE_35 : QWEN_IMAGE_3;
}

/** Qwen has one preference across rollouts. Only executions pin the version. */
export function imageModelPreferenceId(model: ImageModelId) {
  return model === QWEN_IMAGE_35 ? QWEN_IMAGE_3 : model;
}

/** Keep the preference field readable by installed native clients. */
export const imageModelPreferenceFields = {
  selectedImageModel: zEnum(LEGACY_IMAGE_MODEL_IDS).nullable(),
  selectedExpandedImageModel: zEnum(EXPANDED_IMAGE_MODELS).optional(),
} as const;

export function imageModelPreferenceFieldsFor(
  model: string | null | undefined,
) {
  const current = currentImageModelId(model);
  const selected = current && imageModelPreferenceId(current);
  return selected !== null && isExpandedImageModel(selected)
    ? { selectedImageModel: null, selectedExpandedImageModel: selected }
    : { selectedImageModel: selected, selectedExpandedImageModel: undefined };
}

interface ImageModelConfig {
  /** Short, user-facing model identifier. */
  readonly alias: string;
  /** Human-facing name for pickers. */
  readonly label: string;
  /** The model developer. */
  readonly vendor: string;
}

export const IMAGE_MODEL_CONFIGS = {
  "recraft/recraft-v4.1-vector": {
    alias: "recraft-v4.1-vector",
    label: "Recraft V4.1 Vector",
    vendor: "Recraft",
  },
  "bytedance-seed/seedream-5-5": {
    alias: "seedream-5.5",
    label: "Seedream 5.5",
    vendor: "ByteDance",
  },
  "krea/krea-2-large": {
    alias: "krea-2-large",
    label: "Krea 2 Large",
    vendor: "Krea",
  },
  "google/gemini-nano-banana-2.1": {
    alias: "nano-banana-2.1",
    label: "Nano Banana 2.1",
    vendor: "Google",
  },
  "google/gemini-nano-banana-3": {
    alias: "nano-banana-3",
    label: "Nano Banana 3",
    vendor: "Google",
  },
  "black-forest-labs/flux-3-1-image": {
    alias: "flux-3.1-image",
    label: "FLUX 3.1 Image",
    vendor: "Black Forest Labs",
  },
  "openai/gpt-image-2.6-sunburst": {
    alias: "gpt-image-2.6-sunburst",
    label: "GPT Image 2.6 Sunburst",
    vendor: "OpenAI",
  },
  "gpt-image-2": {
    alias: "gpt-image-2",
    label: "GPT Image 2",
    vendor: "OpenAI",
  },
  "gpt-image-2.5-flare": {
    alias: "gpt-image-2.5-flare",
    label: "GPT Image 2.5 Flare",
    vendor: "OpenAI",
  },
  "gpt-image-2.5-sunburst": {
    alias: "gpt-image-2.5-sunburst",
    label: "GPT Image 2.5 Sunburst",
    vendor: "OpenAI",
  },
  "fal-ai/flux-pro/v1.1": {
    alias: "flux-pro-1.1",
    label: "Flux Pro v1.1",
    vendor: "Black Forest Labs",
  },
  "fal-ai/flux-pro/v1.1-ultra": {
    alias: "flux-pro-1.1-ultra",
    label: "Flux Pro v1.1 Ultra",
    vendor: "Black Forest Labs",
  },
  "fal-ai/flux-2-pro": {
    alias: "flux-2-pro",
    label: "FLUX.2 Pro",
    vendor: "Black Forest Labs",
  },
  [QWEN_IMAGE_35]: {
    alias: "qwen-image-3.5",
    label: "Qwen Image 3.5",
    vendor: "Alibaba",
  },
  [QWEN_IMAGE_3]: {
    alias: "qwen-image-3",
    label: "Qwen Image 3",
    vendor: "Alibaba",
  },
  "ideogram/v4": {
    alias: "ideogram-4",
    label: "Ideogram 4",
    vendor: "Ideogram",
  },
  "fal-ai/bytedance/seedream/v4/text-to-image": {
    alias: "seedream4",
    label: "Seedream 4",
    vendor: "ByteDance",
  },
  "fal-ai/nano-banana-2": {
    alias: "nano-banana-2",
    label: "Nano Banana 2",
    vendor: "Google",
  },
  "google/nano-banana-2-lite": {
    alias: "nano-banana-2-lite",
    label: "Nano Banana 2 Lite",
    vendor: "Google",
  },
} as const satisfies Record<ImageModelId, ImageModelConfig>;

/** Base candidates before applying the picker visibility and vendor order. */
export const PUBLIC_IMAGE_MODELS = [
  "fal-ai/flux-2-pro",
  "ideogram/v4",
  QWEN_IMAGE_3,
] as const satisfies readonly ImageModelId[];

export const PICKER_VENDORS = [
  "OpenAI",
  "Google",
  "ByteDance",
  "Recraft",
  "Alibaba",
  "Black Forest Labs",
] as const;

const REPLACED_PICKER_MODELS: ReadonlySet<ImageModelId> = new Set([
  ...IMAGE_MODEL_REPLACEMENTS.keys(),
  "fal-ai/flux-2-pro",
  "fal-ai/bytedance/seedream/v4/text-to-image",
]);

/** Options shared by the Web picker and generated native catalogs. */
export function imageModelPickerOptions(
  current: ImageModelId | null,
  qwen35 = false,
) {
  const models: readonly ImageModelId[] = [
    ...PUBLIC_IMAGE_MODELS,
    QWEN_IMAGE_35,
    ...EXPANDED_IMAGE_MODELS,
  ];
  const withCurrent =
    current && !models.includes(current) ? [...models, current] : models;
  return PICKER_VENDORS.flatMap((vendor) => {
    return withCurrent
      .filter((model) => {
        return (
          IMAGE_MODEL_CONFIGS[model].vendor === vendor &&
          (!isQwenImageModel(model) || model === qwenImageModel(qwen35)) &&
          !REPLACED_PICKER_MODELS.has(model)
        );
      })
      .map((value) => {
        return { value, label: IMAGE_MODEL_CONFIGS[value].label, vendor };
      });
  });
}

/** Global fallback when no more specific image model default exists. */
export const DEFAULT_IMAGE_MODEL =
  "google/gemini-nano-banana-3" satisfies ImageModelId;
