/**
 * Canonical IDs for the member's built-in image generation model setting.
 */
import { enum as zEnum } from "zod";

export const OPENROUTER_IMAGE_MODELS = [
  "recraft/recraft-v4.1-vector",
  "bytedance-seed/seedream-5-5",
  "krea/krea-2-large",
  "google/gemini-nano-banana-2.1",
  "black-forest-labs/flux-3-1-image",
  "openai/gpt-image-2.6-sunburst",
] as const;

export type OpenRouterImageModel = (typeof OPENROUTER_IMAGE_MODELS)[number];

export function isOpenRouterImageModel(
  model: string,
): model is OpenRouterImageModel {
  return OPENROUTER_IMAGE_MODELS.some((id) => {
    return id === model;
  });
}

export const IMAGE_MODEL_IDS = [
  ...OPENROUTER_IMAGE_MODELS,
  "gpt-image-2",
  "gpt-image-2.5-flare",
  "gpt-image-2.5-sunburst",
  "fal-ai/flux-pro/v1.1",
  "fal-ai/flux-pro/v1.1-ultra",
  "fal-ai/flux-2-pro",
  "alibaba/qwen-image-3/text-to-image",
  "ideogram/v4",
  "fal-ai/bytedance/seedream/v4/text-to-image",
  "fal-ai/nano-banana-2",
  "google/nano-banana-2-lite",
] as const;

export type ImageModelId = (typeof IMAGE_MODEL_IDS)[number];

const IMAGE_MODEL_ID_SET: ReadonlySet<string> = new Set(IMAGE_MODEL_IDS);

/** Returns whether a stored value still names a selectable image model. */
export function isImageModelId(
  model: string | null | undefined,
): model is ImageModelId {
  return typeof model === "string" && IMAGE_MODEL_ID_SET.has(model);
}

/** A canonical selectable image model id on the wire. */
export const imageModelIdSchema = zEnum(IMAGE_MODEL_IDS);

interface ImageModelConfig {
  /** Short, user-facing model identifier. */
  readonly alias: string;
  /** Human-facing name for pickers. */
  readonly label: string;
}

export const IMAGE_MODEL_CONFIGS = {
  "recraft/recraft-v4.1-vector": {
    alias: "recraft-v4.1-vector",
    label: "Recraft V4.1 Vector",
  },
  "bytedance-seed/seedream-5-5": {
    alias: "seedream-5.5",
    label: "Seedream 5.5",
  },
  "krea/krea-2-large": { alias: "krea-2-large", label: "Krea 2 Large" },
  "google/gemini-nano-banana-2.1": {
    alias: "nano-banana-2.1",
    label: "Nano Banana 2.1",
  },
  "black-forest-labs/flux-3-1-image": {
    alias: "flux-3.1-image",
    label: "FLUX 3.1 Image",
  },
  "openai/gpt-image-2.6-sunburst": {
    alias: "gpt-image-2.6-sunburst",
    label: "GPT Image 2.6 Sunburst",
  },
  "gpt-image-2": {
    alias: "gpt-image-2",
    label: "GPT Image 2",
  },
  "gpt-image-2.5-flare": {
    alias: "gpt-image-2.5-flare",
    label: "GPT Image 2.5 Flare",
  },
  "gpt-image-2.5-sunburst": {
    alias: "gpt-image-2.5-sunburst",
    label: "GPT Image 2.5 Sunburst",
  },
  "fal-ai/flux-pro/v1.1": {
    alias: "flux-pro-1.1",
    label: "Flux Pro v1.1",
  },
  "fal-ai/flux-pro/v1.1-ultra": {
    alias: "flux-pro-1.1-ultra",
    label: "Flux Pro v1.1 Ultra",
  },
  "fal-ai/flux-2-pro": {
    alias: "flux-2-pro",
    label: "FLUX.2 Pro",
  },
  "alibaba/qwen-image-3/text-to-image": {
    alias: "qwen-image-3",
    label: "Qwen Image 3",
  },
  "ideogram/v4": {
    alias: "ideogram-4",
    label: "Ideogram 4",
  },
  "fal-ai/bytedance/seedream/v4/text-to-image": {
    alias: "seedream4",
    label: "Seedream 4",
  },
  "fal-ai/nano-banana-2": {
    alias: "nano-banana-2",
    label: "Nano Banana 2",
  },
  "google/nano-banana-2-lite": {
    alias: "nano-banana-2-lite",
    label: "Nano Banana 2 Lite",
  },
} as const satisfies Record<ImageModelId, ImageModelConfig>;

/**
 * Catalog models offered by the user-facing picker, in display order. The
 * picker presents the current entry for each family rather than every catalog
 * entry: Seedream 4 and both Flux 1.1 variants are deliberately absent.
 * Stored member settings that name them remain supported.
 * Nano Banana 2 Lite is the exception: it is offered beside Nano Banana 2
 * because it is the cheaper way to reach the same family.
 */
export const PUBLIC_IMAGE_MODELS = [
  "gpt-image-2",
  "gpt-image-2.5-flare",
  "gpt-image-2.5-sunburst",
  "fal-ai/nano-banana-2",
  "google/nano-banana-2-lite",
  "fal-ai/flux-2-pro",
  "ideogram/v4",
  "alibaba/qwen-image-3/text-to-image",
] as const satisfies readonly ImageModelId[];

/** Global fallback when no more specific image model default exists. */
export const DEFAULT_IMAGE_MODEL = "gpt-image-2" satisfies ImageModelId;
