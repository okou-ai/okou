import { settle } from "../utils";
import { isStaticSvg } from "./static-svg";
import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { recordProviderUsageBatch$ } from "./provider-usage-publication.service";
import { Buffer } from "node:buffer";

import { command, computed, type Computed } from "ccstate";
import { usagePricing } from "@okouai/db/runtime/usage-pricing";
import {
  DEFAULT_IMAGE_MODEL,
  IMAGE_MODEL_ALIASES,
  resolveImageModel,
  type ImageModel as SelectableImageModel,
} from "@okouai/core/image-model-catalog";
import type { RunEstimateWorkload } from "@okouai/core/run-estimate";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import { and, eq, inArray } from "drizzle-orm";

import { files } from "@okouai/db/schema/file";
import { env } from "../../lib/env";
import { logger } from "../../lib/log";
import { redactPresignedUrls } from "../../lib/presigned-url-redaction";
import { db$, writeDb$ } from "../external/db";
import { checkBillableOperationCredits$ } from "./billable-operation-admission.service";
import { storeGeneratedArtifactObject$ } from "./artifact-storage.service";
import { upsertGeneratedImageArtifact$ } from "./artifact-catalog.service";
import { processUsageEventKeys$ } from "./credit-usage.service";
import { builtInGenerationUsageIdempotencyKey } from "./built-in-generation-usage-idempotency";

const FAL_IMAGE_QUEUE_URL_PREFIX = "https://queue.fal.run";
const FAL_BILLABLE_UNITS_HEADER = "x-fal-billable-units";
const IMAGE_IO_MAX_PROMPT_LENGTH = 32_000;
const IMAGE_IO_MIN_PIXELS = 655_360;
const IMAGE_IO_MAX_PIXELS = 8_294_400;
const IMAGE_IO_MAX_EDGE = 3840;
const IMAGE_IO_EDGE_MULTIPLE = 16;
const IMAGE_IO_MAX_ASPECT_RATIO = 3;
const NANO_BANANA_2_MODEL = "fal-ai/nano-banana-2";
const NANO_BANANA_2_LITE_MODEL = "google/nano-banana-2-lite";
const NANO_BANANA_3_MODEL = "google/gemini-nano-banana-3";
const NANO_BANANA_2_MAX_SOURCE_IMAGE_URLS = 14;
const FLUX_2_PRO_MODEL = "fal-ai/flux-2-pro";
const FLUX_2_PRO_MAX_SOURCE_IMAGE_URLS = 9;
const FLUX_2_PRO_MAX_PIXELS = 4_194_304;
const FLUX_2_PRO_MAX_EDGE = 2560;
const QWEN_IMAGE_3_MODEL = "alibaba/qwen-image-3/text-to-image";
const QWEN_IMAGE_3_MAX_SOURCE_IMAGE_URLS = 3;
const IDEOGRAM_4_MODEL = "ideogram/v4";
/**
 * fal prices Qwen Image 3 per generated image in two resolution tiers, split at
 * 2,250,000 output pixels: $0.04 at or below it, $0.075 above it.
 */
const QWEN_IMAGE_3_STANDARD_TIER_MAX_PIXELS = 2_250_000;
/** fal caps Qwen Image 3 output at 2048x2048 total pixels. */
const QWEN_IMAGE_3_MAX_PIXELS = 2048 * 2048;
/** Largest fal flexible-size preset, used when a request carries `auto`. */
const FAL_SIZE_PRESET_MAX_PIXELS = 1024 * 1024;

const USAGE_KIND = "image";
const FAL_OUTPUT_IMAGE_CATEGORY = "output_image";
const FAL_OUTPUT_MEGAPIXEL_CATEGORY = "output_megapixel";
const FAL_QUALITY_SIZE_IMAGE_PRICING_CATEGORIES = [
  "output_image.low.standard",
  "output_image.low.large",
  "output_image.medium.standard",
  "output_image.medium.large",
  "output_image.high.standard",
  "output_image.high.large",
] as const;
const FAL_PIXEL_TIER_IMAGE_PRICING_CATEGORIES = [
  "output_image.1k",
  "output_image.2k",
] as const;
const FLUX_2_PRO_PRICING_CATEGORIES = [
  "processed_megapixel.first",
  "processed_megapixel.additional",
] as const;
const IDEOGRAM_4_PRICING_CATEGORIES = [
  "output_megapixel.turbo",
  "output_megapixel.balanced",
  "output_megapixel.quality",
] as const;
const OPENAI_IMAGE_PRICING_CATEGORIES = [
  "tokens.input.text",
  "tokens.input.image",
  "tokens.output.image",
] as const;
const FAL_IMAGE_COST_CATEGORY = "fal.cost_microusd";
const IMAGE_PRICING_CATEGORIES = [
  FAL_OUTPUT_IMAGE_CATEGORY,
  FAL_OUTPUT_MEGAPIXEL_CATEGORY,
  ...FAL_QUALITY_SIZE_IMAGE_PRICING_CATEGORIES,
  ...FAL_PIXEL_TIER_IMAGE_PRICING_CATEGORIES,
  ...FLUX_2_PRO_PRICING_CATEGORIES,
  ...IDEOGRAM_4_PRICING_CATEGORIES,
  ...OPENAI_IMAGE_PRICING_CATEGORIES,
  FAL_IMAGE_COST_CATEGORY,
] as const;

const DEFAULT_IMAGE_SIZE = "1024x1024";
const DEFAULT_IMAGE_QUALITY = "medium";
const IMAGE_QUALITIES = ["low", "medium", "high", "auto"] as const;
const OPENAI_IMAGE_QUALITIES = [...IMAGE_QUALITIES, "xhigh", "max"] as const;
const IMAGE_BACKGROUNDS = ["auto", "opaque", "transparent"] as const;
const IMAGE_OUTPUT_FORMATS = ["png", "webp", "jpeg"] as const;
const IMAGE_ARTIFACT_FORMATS = [...IMAGE_OUTPUT_FORMATS, "svg"] as const;
const IMAGE_MODERATIONS = ["auto", "low"] as const;
const IMAGE_SAFETY_TOLERANCES = ["1", "2", "3", "4", "5", "6"] as const;
const IMAGE_INPUT_FIDELITIES = ["low", "high"] as const;
const MAX_SOURCE_IMAGE_URLS = 10;
const FAL_IMAGE_OUTPUT_FORMATS = ["png", "jpeg"] as const;
const FAL_IMAGE_ASPECT_RATIOS = [
  "21:9",
  "16:9",
  "4:3",
  "3:2",
  "1:1",
  "2:3",
  "3:4",
  "9:16",
  "9:21",
] as const;

const OPENAI_IMAGE_MODEL_CONFIG = {
  sourceImageInput: "image_urls",
  provider: "openai",
  sizeParameter: undefined,
  outputFormats: IMAGE_OUTPUT_FORMATS,
  pricingCategories: OPENAI_IMAGE_PRICING_CATEGORIES,
  billingMode: "tokens",
  supportsTransparentBackground: true,
  supportsOutputCompression: true,
  supportsModeration: true,
  supportsQuality: true,
  supportsBackground: true,
  usesOpenAiByok: false,
  supportsSeed: false,
  supportsSafetyTolerance: false,
  supportsEnhancePrompt: false,
  supportsMaskImage: true,
  supportsImagePromptStrength: false,
} as const;

const EXPANDED_FAL_IMAGE_MODEL_CONFIG = {
  ...OPENAI_IMAGE_MODEL_CONFIG,
  provider: "fal",
  pricingCategories: [FAL_IMAGE_COST_CATEGORY],
  billingMode: "fal_cost",
  supportsModeration: false,
  supportsMaskImage: false,
  supportsQuality: false,
  supportsBackground: false,
  supportsOutputCompression: false,
  supportsTransparentBackground: false,
} as const;

const IMAGE_MODEL_CONFIGS = {
  "recraft/recraft-v4.1-vector": {
    ...EXPANDED_FAL_IMAGE_MODEL_CONFIG,
    alias: "recraft-v4.1-vector",
    endpointId: "fal-ai/recraft/v4.1/text-to-vector",
    imageToImageEndpointId: "fal-ai/recraft/v4.1/text-to-vector",
    microUsdPerUnit: 80_000,
    estimatedBillableUnits: 1,
    sendsNumImages: false,
    sendsOutputFormat: false,
    sourceImageInput: "image_url",
    outputFormats: ["svg"],
  },
  "bytedance-seed/seedream-5-5": {
    ...EXPANDED_FAL_IMAGE_MODEL_CONFIG,
    alias: "seedream-5.5",
    endpointId: "bytedance/seedream/v5.5/text-to-image",
    imageToImageEndpointId: "bytedance/seedream/v5.5/edit",
    microUsdPerUnit: 30_000,
    estimatedBillableUnits: 1,
    outputFormats: ["png", "jpeg"],
    supportsBackground: true,
    supportsTransparentBackground: true,
  },
  "krea/krea-2-large": {
    ...EXPANDED_FAL_IMAGE_MODEL_CONFIG,
    alias: "krea-2-large",
    endpointId: "krea/v2/large/text-to-image",
    imageToImageEndpointId: "krea/v2/large/text-to-image",
    microUsdPerUnit: 1000,
    estimatedBillableUnits: 60,
    sizeParameter: "aspect_ratio",
    aspectRatios: ["1:1", "4:3", "3:2", "16:9", "2.35:1", "4:5", "2:3", "9:16"],
    sendsNumImages: false,
    sendsOutputFormat: false,
    sourceImageInput: "image_style_references",
    outputFormats: ["png"],
  },
  "google/gemini-nano-banana-2.1": {
    ...EXPANDED_FAL_IMAGE_MODEL_CONFIG,
    alias: "nano-banana-2.1",
    endpointId: "google/nano-banana-2.1",
    imageToImageEndpointId: "google/nano-banana-2.1/edit",
    microUsdPerUnit: 1_000_000,
    estimatedBillableUnits: 0.043,
    sizeParameter: "aspect_ratio",
    aspectRatios: [
      "auto",
      "21:9",
      "16:9",
      "3:2",
      "4:3",
      "5:4",
      "1:1",
      "4:5",
      "3:4",
      "2:3",
      "9:16",
      "4:1",
      "1:4",
      "8:1",
      "1:8",
    ],
  },
  [NANO_BANANA_3_MODEL]: {
    ...EXPANDED_FAL_IMAGE_MODEL_CONFIG,
    alias: "nano-banana-3",
    endpointId: "google/nano-banana-3",
    imageToImageEndpointId: "google/nano-banana-3/edit",
    microUsdPerUnit: 1_000_000,
    // Median Fal usage per output, split by the role of the image in the task.
    estimatedBillableUnits: { standalone: 0.077603, illustration: 0.074385 },
    sizeParameter: "aspect_ratio",
    aspectRatios: [
      "auto",
      "21:9",
      "16:9",
      "3:2",
      "4:3",
      "5:4",
      "1:1",
      "4:5",
      "3:4",
      "2:3",
      "9:16",
      "4:1",
      "1:4",
      "8:1",
      "1:8",
    ],
    supportsBackground: true,
    supportsTransparentBackground: true,
    supportsMaskImage: true,
  },
  "black-forest-labs/flux-3-1-image": {
    ...EXPANDED_FAL_IMAGE_MODEL_CONFIG,
    alias: "flux-3.1-image",
    endpointId: "blackforestlabs/flux-3.1/text-to-image",
    imageToImageEndpointId: "blackforestlabs/flux-3.1/edit-image",
    microUsdPerUnit: 30_000,
    estimatedBillableUnits: 1,
    sizeParameter: "aspect_ratio",
    aspectRatios: [
      "auto",
      "21:9",
      "2:1",
      "16:9",
      "3:2",
      "7:5",
      "4:3",
      "5:4",
      "1:1",
      "4:5",
      "3:4",
      "5:7",
      "2:3",
      "9:16",
      "1:2",
    ],
    sendsNumImages: false,
    outputFormats: ["png", "jpeg"],
    supportsQuality: true,
  },
  "openai/gpt-image-2.6-sunburst": {
    ...EXPANDED_FAL_IMAGE_MODEL_CONFIG,
    alias: "gpt-image-2.6-sunburst",
    endpointId: "openai/gpt-image-2.6/sunburst/text-to-image",
    imageToImageEndpointId: "openai/gpt-image-2.6/sunburst/edit",
    microUsdPerUnit: 1_000_000,
    estimatedBillableUnits: 0.044,
    supportsQuality: true,
    supportsBackground: true,
    supportsTransparentBackground: true,
  },
  "gpt-image-2.5-flare": {
    ...OPENAI_IMAGE_MODEL_CONFIG,
    estimatedTextTokens: 59,
    estimatedImageTokens: 196,
    alias: "gpt-image-2.5-flare",
    endpointId: "gpt-image-2.5-flare",
    imageToImageEndpointId: "gpt-image-2.5-flare",
  },
  "gpt-image-2.5-sunburst": {
    ...OPENAI_IMAGE_MODEL_CONFIG,
    // Median text input and image output for text-to-image jobs.
    estimatedTextTokens: 217,
    estimatedImageTokens: 180,
    alias: "gpt-image-2.5-sunburst",
    endpointId: "gpt-image-2.5-sunburst",
    imageToImageEndpointId: "gpt-image-2.5-sunburst",
  },
  "gpt-image-2": {
    alias: "gpt-image-2",
    endpointId: "openai/gpt-image-2",
    imageToImageEndpointId: "openai/gpt-image-2/edit",
    sourceImageInput: "image_urls",
    provider: "fal",
    sizeParameter: undefined,
    outputFormats: IMAGE_OUTPUT_FORMATS,
    pricingCategories: FAL_QUALITY_SIZE_IMAGE_PRICING_CATEGORIES,
    billingMode: "quality_size_image",
    supportsTransparentBackground: false,
    supportsOutputCompression: false,
    supportsModeration: false,
    supportsQuality: true,
    supportsBackground: false,
    usesOpenAiByok: true,
    supportsSeed: false,
    supportsSafetyTolerance: false,
    supportsEnhancePrompt: false,
    supportsMaskImage: true,
    supportsImagePromptStrength: false,
  },
  "fal-ai/flux-pro/v1.1": {
    alias: "flux-pro-1.1",
    endpointId: "fal-ai/flux-pro/v1.1",
    imageToImageEndpointId: "fal-ai/flux-pro/v1.1/redux",
    sourceImageInput: "image_url",
    provider: "fal",
    sizeParameter: "image_size",
    outputFormats: FAL_IMAGE_OUTPUT_FORMATS,
    pricingCategories: [FAL_OUTPUT_MEGAPIXEL_CATEGORY],
    billingMode: "megapixel",
    supportsTransparentBackground: false,
    supportsOutputCompression: false,
    supportsModeration: false,
    supportsQuality: false,
    supportsBackground: false,
    usesOpenAiByok: false,
    supportsSeed: true,
    supportsSafetyTolerance: true,
    supportsEnhancePrompt: true,
    supportsMaskImage: false,
    supportsImagePromptStrength: true,
  },
  "fal-ai/flux-pro/v1.1-ultra": {
    alias: "flux-pro-1.1-ultra",
    endpointId: "fal-ai/flux-pro/v1.1-ultra",
    imageToImageEndpointId: "fal-ai/flux-pro/v1.1-ultra/redux",
    sourceImageInput: "image_url",
    provider: "fal",
    sizeParameter: "aspect_ratio",
    outputFormats: FAL_IMAGE_OUTPUT_FORMATS,
    pricingCategories: [FAL_OUTPUT_IMAGE_CATEGORY],
    billingMode: "image",
    supportsTransparentBackground: false,
    supportsOutputCompression: false,
    supportsModeration: false,
    supportsQuality: false,
    supportsBackground: false,
    usesOpenAiByok: false,
    supportsSeed: true,
    supportsSafetyTolerance: true,
    supportsEnhancePrompt: false,
    supportsMaskImage: false,
    supportsImagePromptStrength: true,
  },
  [FLUX_2_PRO_MODEL]: {
    alias: "flux-2-pro",
    endpointId: FLUX_2_PRO_MODEL,
    imageToImageEndpointId: `${FLUX_2_PRO_MODEL}/edit`,
    sourceImageInput: "image_urls",
    provider: "fal",
    sizeParameter: "image_size",
    outputFormats: FAL_IMAGE_OUTPUT_FORMATS,
    pricingCategories: FLUX_2_PRO_PRICING_CATEGORIES,
    billingMode: "flux_2_processed_megapixel",
    supportsTransparentBackground: false,
    supportsOutputCompression: false,
    supportsModeration: false,
    supportsQuality: false,
    supportsBackground: false,
    usesOpenAiByok: false,
    supportsSeed: true,
    supportsSafetyTolerance: true,
    supportsEnhancePrompt: false,
    supportsMaskImage: false,
    supportsImagePromptStrength: false,
  },
  [QWEN_IMAGE_3_MODEL]: {
    alias: "qwen-image-3",
    endpointId: QWEN_IMAGE_3_MODEL,
    imageToImageEndpointId: "alibaba/qwen-image-3/edit",
    sourceImageInput: "image_urls",
    provider: "fal",
    sizeParameter: "image_size",
    outputFormats: IMAGE_OUTPUT_FORMATS,
    pricingCategories: FAL_PIXEL_TIER_IMAGE_PRICING_CATEGORIES,
    billingMode: "pixel_tier_image",
    supportsTransparentBackground: false,
    supportsOutputCompression: false,
    supportsModeration: false,
    supportsQuality: false,
    supportsBackground: false,
    usesOpenAiByok: false,
    supportsSeed: true,
    supportsSafetyTolerance: false,
    supportsEnhancePrompt: false,
    supportsMaskImage: false,
    supportsImagePromptStrength: false,
  },
  [IDEOGRAM_4_MODEL]: {
    alias: "ideogram-4",
    endpointId: IDEOGRAM_4_MODEL,
    imageToImageEndpointId: `${IDEOGRAM_4_MODEL}/image-to-image`,
    sourceImageInput: "image_url",
    provider: "fal",
    sizeParameter: "image_size",
    outputFormats: FAL_IMAGE_OUTPUT_FORMATS,
    pricingCategories: IDEOGRAM_4_PRICING_CATEGORIES,
    billingMode: "ideogram_rendering_speed_megapixel",
    supportsTransparentBackground: false,
    supportsOutputCompression: false,
    supportsModeration: false,
    supportsQuality: true,
    supportsBackground: false,
    usesOpenAiByok: false,
    supportsSeed: true,
    supportsSafetyTolerance: false,
    supportsEnhancePrompt: false,
    supportsMaskImage: false,
    supportsImagePromptStrength: false,
  },
  "fal-ai/bytedance/seedream/v4/text-to-image": {
    alias: "seedream4",
    endpointId: "fal-ai/bytedance/seedream/v4/text-to-image",
    imageToImageEndpointId: "fal-ai/bytedance/seedream/v4/edit",
    sourceImageInput: "image_urls",
    provider: "fal",
    sizeParameter: "image_size",
    outputFormats: ["png"],
    pricingCategories: [FAL_OUTPUT_IMAGE_CATEGORY],
    billingMode: "image",
    supportsTransparentBackground: false,
    supportsOutputCompression: false,
    supportsModeration: false,
    supportsQuality: false,
    supportsBackground: false,
    usesOpenAiByok: false,
    supportsSeed: true,
    supportsSafetyTolerance: false,
    supportsEnhancePrompt: false,
    supportsMaskImage: false,
    supportsImagePromptStrength: false,
  },
  [NANO_BANANA_2_MODEL]: {
    alias: "nano-banana-2",
    endpointId: NANO_BANANA_2_MODEL,
    imageToImageEndpointId: "fal-ai/nano-banana-2/edit",
    sourceImageInput: "image_urls",
    provider: "fal",
    sizeParameter: "aspect_ratio",
    outputFormats: IMAGE_OUTPUT_FORMATS,
    pricingCategories: [FAL_OUTPUT_IMAGE_CATEGORY],
    billingMode: "image",
    supportsTransparentBackground: false,
    supportsOutputCompression: false,
    supportsModeration: false,
    supportsQuality: false,
    supportsBackground: false,
    usesOpenAiByok: false,
    supportsSeed: true,
    supportsSafetyTolerance: true,
    supportsEnhancePrompt: false,
    supportsMaskImage: false,
    supportsImagePromptStrength: false,
  },
  [NANO_BANANA_2_LITE_MODEL]: {
    alias: "nano-banana-2-lite",
    endpointId: NANO_BANANA_2_LITE_MODEL,
    imageToImageEndpointId: "google/nano-banana-2-lite/edit",
    sourceImageInput: "image_urls",
    provider: "fal",
    sizeParameter: "aspect_ratio",
    outputFormats: IMAGE_OUTPUT_FORMATS,
    pricingCategories: [FAL_OUTPUT_IMAGE_CATEGORY],
    billingMode: "image",
    supportsTransparentBackground: false,
    supportsOutputCompression: false,
    supportsModeration: false,
    supportsQuality: false,
    supportsBackground: false,
    usesOpenAiByok: false,
    supportsSeed: true,
    supportsSafetyTolerance: true,
    supportsEnhancePrompt: false,
    supportsMaskImage: false,
    supportsImagePromptStrength: false,
  },
} as const satisfies Record<SelectableImageModel, unknown>;

const IMAGE_MODELS = Object.keys(IMAGE_MODEL_CONFIGS) as ImageModel[];
const L = logger("ImageGeneration");

type ImageQuality = (typeof OPENAI_IMAGE_QUALITIES)[number];
type ImageBackground = (typeof IMAGE_BACKGROUNDS)[number];
type ImageOutputFormat = (typeof IMAGE_ARTIFACT_FORMATS)[number];
type ImageModeration = (typeof IMAGE_MODERATIONS)[number];
type ImageSafetyTolerance = (typeof IMAGE_SAFETY_TOLERANCES)[number];
type ImageInputFidelity = (typeof IMAGE_INPUT_FIDELITIES)[number];
type ImagePricingCategory = (typeof IMAGE_PRICING_CATEGORIES)[number];
export type ImageModel = keyof typeof IMAGE_MODEL_CONFIGS;
export type ImageProvider = "fal" | "openai";
type ImageModelConfig = (typeof IMAGE_MODEL_CONFIGS)[ImageModel];

type ErrorStatus = 400 | 402 | 500 | 502 | 503;

interface ErrorBody {
  readonly error: {
    readonly message: string;
    readonly code: string;
  };
}

type ErrorResponse = {
  readonly status: ErrorStatus;
  readonly body: ErrorBody;
};

interface ImagePricingRow {
  readonly unitPrice: number;
  readonly unitSize: number;
}

export type ImagePricing = ReadonlyMap<string, ImagePricingRow>;

interface ImageOutputOptions {
  readonly outputFormat: ImageOutputFormat;
  readonly outputCompression: number | undefined;
}

export interface ImageOptions {
  readonly model: ImageModel;
  readonly provider: ImageProvider;
  readonly prompt: string;
  readonly size: string;
  readonly quality: ImageQuality;
  readonly background: ImageBackground;
  readonly outputFormat: ImageOutputFormat;
  readonly outputCompression: number | undefined;
  readonly moderation: ImageModeration;
  readonly seed: number | undefined;
  readonly safetyTolerance: ImageSafetyTolerance;
  readonly enhancePrompt: boolean;
  readonly sourceImageUrls: readonly string[];
  readonly maskImageUrl: string | undefined;
  readonly inputFidelity: ImageInputFidelity | undefined;
  readonly imagePromptStrength: number | undefined;
}

export interface ParsedImageGeneration {
  readonly model: ImageModel;
  readonly provider: ImageProvider;
  readonly imageBytes: Buffer;
  readonly revisedPrompt: string | undefined;
  readonly imageSize: string;
  readonly quality: string;
  readonly background: string;
  readonly outputFormat: ImageOutputFormat;
  readonly outputCompression: number | undefined;
  readonly moderation: ImageModeration;
  readonly safetyTolerance: ImageSafetyTolerance | undefined;
  readonly billing: readonly ImageBillingEntry[];
  readonly sourceUrl: string | undefined;
  readonly seed: number | undefined;
  readonly sourceImageUrls: readonly string[];
  readonly maskImageUrl: string | undefined;
  readonly inputFidelity: ImageInputFidelity | undefined;
  readonly imagePromptStrength: number | undefined;
}

interface RecordedImage {
  readonly id: string;
  readonly filename: string;
  readonly contentType: string;
  readonly size: number;
  readonly url: string;
  readonly privateArtifacts: boolean;
  readonly embedUrl: string | undefined;
  readonly creditsCharged: number;
  readonly model: string;
  readonly provider: ImageProvider;
  readonly imageSize: string;
  readonly quality: string;
  readonly background: string;
  readonly outputFormat: ImageOutputFormat;
  readonly outputCompression: number | undefined;
  readonly moderation: ImageModeration;
  readonly safetyTolerance: ImageSafetyTolerance | undefined;
  readonly revisedPrompt: string | undefined;
  readonly billingCategory: string | undefined;
  readonly billingQuantity: number | undefined;
  readonly sourceUrl: string | undefined;
  readonly seed: number | undefined;
  readonly sourceImageUrls: readonly string[];
  readonly maskImageUrl: string | undefined;
  readonly inputFidelity: ImageInputFidelity | undefined;
  readonly imagePromptStrength: number | undefined;
}

interface ImageBillingEntry {
  readonly category: ImagePricingCategory;
  readonly quantity: number;
}

interface FalImageFile {
  readonly url: string;
  readonly contentType: string | undefined;
  readonly width: number | undefined;
  readonly height: number | undefined;
}

interface FalImageResult {
  readonly image: FalImageFile;
  readonly revisedPrompt: string | undefined;
  readonly seed: number | undefined;
}

interface FalImageQueueHandle {
  readonly requestId: string | undefined;
  readonly statusUrl: string;
  readonly responseUrl: string;
}

function errorBody(message: string, code: string): ErrorBody {
  return { error: { message, code } };
}

function badRequest(message: string, code = "BAD_REQUEST") {
  return { status: 400 as const, body: errorBody(message, code) };
}

function badGateway(message: string, code: string) {
  return { status: 502 as const, body: errorBody(message, code) };
}

export function serviceUnavailable(message: string, code: string) {
  return { status: 503 as const, body: errorBody(message, code) };
}

export function insufficientCredits() {
  return {
    status: 402 as const,
    body: errorBody(
      "Insufficient credits. Please add credits to continue.",
      "INSUFFICIENT_CREDITS",
    ),
  };
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function readString(
  body: Record<string, unknown>,
  key: string,
  fallback: string,
): string {
  const value = body[key];
  return typeof value === "string" && value.trim().length > 0
    ? value.trim()
    : fallback;
}

function readOptionalInteger(
  body: Record<string, unknown>,
  key: string,
): number | ErrorResponse | undefined {
  const value = body[key];
  if (value === undefined || value === null || value === "") {
    return undefined;
  }

  const parsed =
    typeof value === "number"
      ? value
      : typeof value === "string" && value.trim().length > 0
        ? Number(value.trim())
        : Number.NaN;
  if (!Number.isInteger(parsed)) {
    return badRequest(`${key} must be an integer`);
  }

  return parsed;
}

function readOptionalNumberFromKeys(
  body: Record<string, unknown>,
  keys: readonly string[],
): number | ErrorResponse | undefined {
  for (const key of keys) {
    const value = body[key];
    if (value === undefined || value === null || value === "") {
      continue;
    }
    const parsed =
      typeof value === "number"
        ? value
        : typeof value === "string" && value.trim().length > 0
          ? Number(value.trim())
          : Number.NaN;
    if (!Number.isFinite(parsed)) {
      return badRequest(`${key} must be a number`);
    }
    return parsed;
  }
  return undefined;
}

function readOptionalStringFromKeys(
  body: Record<string, unknown>,
  keys: readonly string[],
): string | ErrorResponse | undefined {
  for (const key of keys) {
    const value = body[key];
    if (value === undefined || value === null || value === "") {
      continue;
    }
    if (typeof value !== "string" || value.trim().length === 0) {
      return badRequest(`${key} must be a non-empty string`);
    }
    return value.trim();
  }
  return undefined;
}

function includesString<T extends string>(
  values: readonly T[],
  value: string,
): value is T {
  return values.some((candidate) => {
    return candidate === value;
  });
}

function hasString(values: readonly string[], value: string): boolean {
  return values.includes(value);
}

function imageModelList(): string {
  return Object.keys(IMAGE_MODEL_ALIASES).join(", ");
}

function imagePricingKey(
  model: ImageModel,
  category: ImagePricingCategory,
): string {
  return `${model}:${category}`;
}

export function getMissingImagePricing(
  pricing: ImagePricing,
  model: ImageModel,
): readonly ImagePricingCategory[] {
  return IMAGE_MODEL_CONFIGS[model].pricingCategories.filter((category) => {
    return !pricing.has(imagePricingKey(model, category));
  });
}

function parseSize(size: string): {
  readonly width: number;
  readonly height: number;
} | null {
  const match = /^(\d+)x(\d+)$/.exec(size);
  if (!match) {
    return null;
  }
  return { width: Number(match[1]), height: Number(match[2]) };
}

function validateImageSize(
  model: ImageModel,
  size: string,
): ErrorResponse | null {
  if (size === "auto") {
    return null;
  }
  if (model === NANO_BANANA_3_MODEL && (size === "1K" || size === "2K")) {
    return null;
  }

  const parsed = parseSize(size);
  if (!parsed) {
    return badRequest(`Unsupported image size: ${size}`);
  }

  const { width, height } = parsed;
  const longEdge = Math.max(width, height);
  const shortEdge = Math.min(width, height);
  const pixels = width * height;
  const modelConfig = IMAGE_MODEL_CONFIGS[model];

  if (model === NANO_BANANA_3_MODEL && pixels > 2048 * 2048) {
    return badRequest("Nano Banana 3 currently supports 1K and 2K output");
  }
  if (longEdge > IMAGE_IO_MAX_EDGE) {
    return badRequest(
      `Unsupported image size: ${size}; max edge is ${IMAGE_IO_MAX_EDGE}px`,
    );
  }
  if (
    model === FLUX_2_PRO_MODEL &&
    (longEdge > FLUX_2_PRO_MAX_EDGE || pixels > FLUX_2_PRO_MAX_PIXELS)
  ) {
    return badRequest(
      `Unsupported image size for ${modelConfig.alias}: ${size}; max edge is ${FLUX_2_PRO_MAX_EDGE}px and total pixels must be at most ${FLUX_2_PRO_MAX_PIXELS}`,
    );
  }
  if (
    width % IMAGE_IO_EDGE_MULTIPLE !== 0 ||
    height % IMAGE_IO_EDGE_MULTIPLE !== 0
  ) {
    return badRequest(
      `Unsupported image size: ${size}; both edges must be multiples of ${IMAGE_IO_EDGE_MULTIPLE}px`,
    );
  }
  if (longEdge / shortEdge > IMAGE_IO_MAX_ASPECT_RATIO) {
    return badRequest(
      `Unsupported image size: ${size}; aspect ratio must be at most ${IMAGE_IO_MAX_ASPECT_RATIO}:1`,
    );
  }
  if (pixels < IMAGE_IO_MIN_PIXELS || pixels > IMAGE_IO_MAX_PIXELS) {
    return badRequest(
      `Unsupported image size: ${size}; total pixels must be between ${IMAGE_IO_MIN_PIXELS} and ${IMAGE_IO_MAX_PIXELS}`,
    );
  }
  if (model === QWEN_IMAGE_3_MODEL && pixels > QWEN_IMAGE_3_MAX_PIXELS) {
    return badRequest(
      `Unsupported image size for ${modelConfig.alias}: ${size}; total pixels must be at most ${QWEN_IMAGE_3_MAX_PIXELS}`,
    );
  }

  return null;
}

function readOptionalSafeInteger(
  body: Record<string, unknown>,
  key: string,
): number | ErrorResponse | undefined {
  const value = readOptionalInteger(body, key);
  if (typeof value === "object") {
    return value;
  }
  if (value !== undefined && (!Number.isSafeInteger(value) || value < 0)) {
    return badRequest(`${key} must be a non-negative safe integer`);
  }
  return value;
}

function readBoolean(
  body: Record<string, unknown>,
  key: string,
  fallback: boolean,
): boolean {
  const value = body[key];
  return typeof value === "boolean" ? value : fallback;
}

function parsePrompt(body: Record<string, unknown>): string | ErrorResponse {
  const prompt = typeof body.prompt === "string" ? body.prompt.trim() : "";
  if (prompt.length === 0) {
    return badRequest("prompt is required");
  }
  if (prompt.length > IMAGE_IO_MAX_PROMPT_LENGTH) {
    return badRequest(
      `prompt exceeds ${IMAGE_IO_MAX_PROMPT_LENGTH} characters`,
    );
  }

  return prompt;
}

function parseImageModel(
  body: Record<string, unknown>,
  defaultModel: ImageModel,
): ImageModel | ErrorResponse {
  const rawModel = readString(body, "model", defaultModel);
  const model = resolveImageModel(rawModel);
  if (!model) {
    return badRequest(
      `Unsupported image model: ${rawModel}. Available models: ${imageModelList()}`,
    );
  }

  return model;
}

function parseImageQuality(
  body: Record<string, unknown>,
  modelConfig: ImageModelConfig,
): ImageQuality | ErrorResponse {
  const quality = readString(body, "quality", DEFAULT_IMAGE_QUALITY);
  const qualities =
    modelConfig.provider === "openai" ||
    modelConfig.alias === "gpt-image-2.6-sunburst"
      ? OPENAI_IMAGE_QUALITIES
      : IMAGE_QUALITIES;
  if (!includesString(qualities, quality)) {
    return badRequest(`Unsupported image quality: ${quality}`);
  }

  return quality;
}

function parseImageBackground(
  body: Record<string, unknown>,
  modelConfig: ImageModelConfig,
): ImageBackground | ErrorResponse {
  const background = readString(body, "background", "auto");
  if (!includesString(IMAGE_BACKGROUNDS, background)) {
    return badRequest(`Unsupported image background: ${background}`);
  }
  if (
    background === "transparent" &&
    !modelConfig.supportsTransparentBackground
  ) {
    return badRequest(
      `${modelConfig.alias} does not support transparent backgrounds`,
    );
  }

  return background;
}

function parseImageOutputOptions(
  body: Record<string, unknown>,
  modelConfig: ImageModelConfig,
  background: ImageBackground,
): ImageOutputOptions | ErrorResponse {
  const defaultFormat = modelConfig.outputFormats[0];
  const requestedFormat = readString(body, "outputFormat", defaultFormat);
  const outputFormat =
    defaultFormat === "svg" && requestedFormat === "png"
      ? defaultFormat
      : requestedFormat;
  if (!includesString(IMAGE_ARTIFACT_FORMATS, outputFormat)) {
    return badRequest(`Unsupported image output format: ${outputFormat}`);
  }
  if (!hasString(modelConfig.outputFormats, outputFormat)) {
    return badRequest(
      `Unsupported image output format for ${modelConfig.alias}: ${outputFormat}`,
    );
  }

  const outputCompression = readOptionalInteger(body, "outputCompression");
  if (typeof outputCompression === "object") {
    return outputCompression;
  }
  if (
    outputCompression !== undefined &&
    (outputCompression < 0 || outputCompression > 100)
  ) {
    return badRequest("outputCompression must be between 0 and 100");
  }
  if (outputCompression !== undefined && outputFormat === "png") {
    return badRequest(
      "outputCompression is only supported for jpeg or webp output",
    );
  }
  if (
    outputCompression !== undefined &&
    !modelConfig.supportsOutputCompression
  ) {
    return badRequest(
      `outputCompression is not supported for ${modelConfig.alias}`,
    );
  }
  if (
    modelConfig.alias === "nano-banana-3" &&
    background === "transparent" &&
    outputFormat !== "png"
  ) {
    return badRequest(
      "Nano Banana 3 transparent backgrounds require png output",
    );
  }
  if (background === "transparent" && outputFormat === "jpeg") {
    return badRequest("transparent backgrounds require png or webp output");
  }

  return { outputFormat, outputCompression };
}

function parseImageModeration(
  body: Record<string, unknown>,
  modelConfig: ImageModelConfig,
): ImageModeration | ErrorResponse {
  const moderation = readString(body, "moderation", "auto");
  if (!includesString(IMAGE_MODERATIONS, moderation)) {
    return badRequest(`Unsupported image moderation: ${moderation}`);
  }
  if (moderation !== "auto" && !modelConfig.supportsModeration) {
    return badRequest(`moderation is not supported for ${modelConfig.alias}`);
  }

  return moderation;
}

function parseImageSeed(
  body: Record<string, unknown>,
  modelConfig: ImageModelConfig,
): number | ErrorResponse | undefined {
  const seed = readOptionalSafeInteger(body, "seed");
  if (typeof seed === "object") {
    return seed;
  }
  if (seed !== undefined && !modelConfig.supportsSeed) {
    return badRequest(`seed is not supported for ${modelConfig.alias}`);
  }

  return seed;
}

function parseSafetyTolerance(
  body: Record<string, unknown>,
  modelConfig: ImageModelConfig,
): ImageSafetyTolerance | ErrorResponse {
  const safetyTolerance = readString(body, "safetyTolerance", "4");
  if (!includesString(IMAGE_SAFETY_TOLERANCES, safetyTolerance)) {
    return badRequest(`Unsupported safety tolerance: ${safetyTolerance}`);
  }
  if (modelConfig.alias === "flux-2-pro" && safetyTolerance === "6") {
    return badRequest("flux-2-pro supports safetyTolerance from 1 to 5");
  }
  if (safetyTolerance !== "4" && !modelConfig.supportsSafetyTolerance) {
    return badRequest(
      `safetyTolerance is not supported for ${modelConfig.alias}`,
    );
  }

  return safetyTolerance;
}

function parseEnhancePrompt(
  body: Record<string, unknown>,
  modelConfig: ImageModelConfig,
): boolean | ErrorResponse {
  const enhancePrompt = readBoolean(
    body,
    "enhancePrompt",
    readBoolean(body, "enhance_prompt", false),
  );
  if (enhancePrompt && !modelConfig.supportsEnhancePrompt) {
    return badRequest(
      `enhancePrompt is not supported for ${modelConfig.alias}`,
    );
  }

  return enhancePrompt;
}

function appendSourceImageUrls(
  target: string[],
  value: unknown,
  key: string,
): ErrorResponse | null {
  if (value === undefined || value === null || value === "") {
    return null;
  }

  const values = Array.isArray(value) ? value : [value];
  for (const item of values) {
    if (typeof item !== "string" || item.trim().length === 0) {
      return badRequest(`${key} must contain non-empty strings`);
    }
    target.push(item.trim());
  }
  return null;
}

function parseSourceImageUrls(
  body: Record<string, unknown>,
  modelConfig: ImageModelConfig,
): readonly string[] | ErrorResponse {
  const sourceImageUrls: string[] = [];
  for (const key of [
    "imageUrl",
    "image_url",
    "imageUrls",
    "image_urls",
    "sourceImageUrls",
  ]) {
    const error = appendSourceImageUrls(sourceImageUrls, body[key], key);
    if (error) {
      return error;
    }
  }

  if (sourceImageUrls.length === 0) {
    return sourceImageUrls;
  }
  if (modelConfig.alias === "recraft-v4.1-vector") {
    return badRequest("Recraft V4.1 Vector generates from a text prompt");
  }
  const maxSourceImageUrls =
    modelConfig.provider === "openai" ||
    modelConfig.alias === "gpt-image-2.6-sunburst"
      ? 16
      : modelConfig.alias === "nano-banana-2" ||
          modelConfig.alias === "nano-banana-2-lite" ||
          modelConfig.alias === "nano-banana-2.1" ||
          modelConfig.alias === "nano-banana-3"
        ? NANO_BANANA_2_MAX_SOURCE_IMAGE_URLS
        : modelConfig.alias === "flux-2-pro"
          ? FLUX_2_PRO_MAX_SOURCE_IMAGE_URLS
          : modelConfig.alias === "qwen-image-3"
            ? QWEN_IMAGE_3_MAX_SOURCE_IMAGE_URLS
            : MAX_SOURCE_IMAGE_URLS;
  if (sourceImageUrls.length > maxSourceImageUrls) {
    return badRequest(
      `imageUrls supports at most ${maxSourceImageUrls} images`,
    );
  }
  if (
    modelConfig.sourceImageInput === "image_url" &&
    sourceImageUrls.length > 1
  ) {
    return badRequest(`${modelConfig.alias} accepts one source image`);
  }

  return sourceImageUrls;
}

function parseMaskImageUrl(
  body: Record<string, unknown>,
  modelConfig: ImageModelConfig,
  hasSourceImages: boolean,
): string | ErrorResponse | undefined {
  const maskImageUrl = readOptionalStringFromKeys(body, [
    "maskImageUrl",
    "mask_image_url",
  ]);
  if (typeof maskImageUrl === "object") {
    return maskImageUrl;
  }
  if (!maskImageUrl) {
    return undefined;
  }
  if (!hasSourceImages) {
    return badRequest("maskImageUrl requires imageUrl");
  }
  if (!modelConfig.supportsMaskImage) {
    return badRequest(`maskImageUrl is not supported for ${modelConfig.alias}`);
  }
  return maskImageUrl;
}

function parseInputFidelity(
  body: Record<string, unknown>,
  modelConfig: ImageModelConfig,
  hasSourceImages: boolean,
): ErrorResponse | undefined {
  const inputFidelity = readOptionalStringFromKeys(body, [
    "inputFidelity",
    "input_fidelity",
  ]);
  if (typeof inputFidelity === "object") {
    return inputFidelity;
  }
  if (!inputFidelity) {
    return undefined;
  }
  if (!includesString(IMAGE_INPUT_FIDELITIES, inputFidelity)) {
    return badRequest(`Unsupported input fidelity: ${inputFidelity}`);
  }
  if (!hasSourceImages) {
    return badRequest("inputFidelity requires imageUrl");
  }
  return badRequest(`inputFidelity is not supported for ${modelConfig.alias}`);
}

function parseImagePromptStrength(
  body: Record<string, unknown>,
  modelConfig: ImageModelConfig,
  hasSourceImages: boolean,
): number | ErrorResponse | undefined {
  const imagePromptStrength = readOptionalNumberFromKeys(body, [
    "imagePromptStrength",
    "image_prompt_strength",
  ]);
  if (typeof imagePromptStrength === "object") {
    return imagePromptStrength;
  }
  if (imagePromptStrength !== undefined) {
    if (imagePromptStrength < 0 || imagePromptStrength > 1) {
      return badRequest("imagePromptStrength must be between 0 and 1");
    }
    if (!hasSourceImages) {
      return badRequest("imagePromptStrength requires imageUrl");
    }
    if (!modelConfig.supportsImagePromptStrength) {
      return badRequest(
        `imagePromptStrength is not supported for ${modelConfig.alias}`,
      );
    }
    return imagePromptStrength;
  }
  return undefined;
}

function requestedImageSize(
  body: Record<string, unknown>,
  hasSourceImages: boolean,
): string {
  const defaultSize = hasSourceImages ? "auto" : DEFAULT_IMAGE_SIZE;
  return readString(body, "size", defaultSize);
}

/**
 * `options.model` is the caller-resolved model; when given, the body's `model`
 * is ignored. Without it the body's `model` is read, which is how a persisted
 * job request (already normalized with its model) is parsed again.
 */
export function parseImageOptions(
  body: unknown,
  options?: { readonly model?: ImageModel },
): ImageOptions | ErrorResponse {
  if (!isRecord(body)) {
    return badRequest("Invalid JSON body");
  }

  const model = options?.model ?? parseImageModel(body, DEFAULT_IMAGE_MODEL);
  if (typeof model === "object") {
    return model;
  }
  const modelConfig = IMAGE_MODEL_CONFIGS[model];

  const prompt = parsePrompt(body);
  if (typeof prompt === "object") {
    return prompt;
  }

  const sourceImageUrls = parseSourceImageUrls(body, modelConfig);
  if (typeof sourceImageUrls === "object" && "status" in sourceImageUrls) {
    return sourceImageUrls;
  }
  const hasSourceImages = sourceImageUrls.length > 0;

  const size = requestedImageSize(body, hasSourceImages);
  const sizeError = validateImageSize(model, size);
  if (sizeError) {
    return sizeError;
  }

  const quality = parseImageQuality(body, modelConfig);
  if (typeof quality === "object") {
    return quality;
  }

  const background = parseImageBackground(body, modelConfig);
  if (typeof background === "object") {
    return background;
  }

  const outputOptions = parseImageOutputOptions(body, modelConfig, background);
  if (typeof outputOptions === "object" && "status" in outputOptions) {
    return outputOptions;
  }

  const moderation = parseImageModeration(body, modelConfig);
  if (typeof moderation === "object") {
    return moderation;
  }

  const seed = parseImageSeed(body, modelConfig);
  if (typeof seed === "object") {
    return seed;
  }

  const safetyTolerance = parseSafetyTolerance(body, modelConfig);
  if (typeof safetyTolerance === "object") {
    return safetyTolerance;
  }

  const enhancePrompt = parseEnhancePrompt(body, modelConfig);
  if (typeof enhancePrompt === "object") {
    return enhancePrompt;
  }

  const maskImageUrl = parseMaskImageUrl(body, modelConfig, hasSourceImages);
  if (typeof maskImageUrl === "object") {
    return maskImageUrl;
  }

  const inputFidelity = parseInputFidelity(body, modelConfig, hasSourceImages);
  if (typeof inputFidelity === "object") {
    return inputFidelity;
  }

  const imagePromptStrength = parseImagePromptStrength(
    body,
    modelConfig,
    hasSourceImages,
  );
  if (typeof imagePromptStrength === "object") {
    return imagePromptStrength;
  }

  return {
    model,
    provider: modelConfig.provider,
    prompt,
    size,
    quality,
    background,
    outputFormat: outputOptions.outputFormat,
    outputCompression: outputOptions.outputCompression,
    moderation,
    seed,
    safetyTolerance,
    enhancePrompt,
    sourceImageUrls,
    maskImageUrl,
    inputFidelity: undefined,
    imagePromptStrength,
  };
}

function mapPricingRows(
  rows: readonly {
    readonly provider: string;
    readonly category: string;
    readonly unitPrice: number;
    readonly unitSize: number;
  }[],
): ImagePricing {
  const pricing = new Map<string, ImagePricingRow>();
  for (const row of rows) {
    const model = resolveImageModel(row.provider);
    if (model && includesString(IMAGE_PRICING_CATEGORIES, row.category)) {
      pricing.set(imagePricingKey(model, row.category), {
        unitPrice: row.unitPrice,
        unitSize: row.unitSize,
      });
    }
  }
  return pricing;
}

export const imagePricing$: Computed<Promise<ImagePricing>> = computed(
  async (get): Promise<ImagePricing> => {
    const db = get(db$);
    const rows = await db
      .select({
        provider: usagePricing.provider,
        category: usagePricing.category,
        unitPrice: usagePricing.unitPrice,
        unitSize: usagePricing.unitSize,
      })
      .from(usagePricing)
      .where(
        and(
          eq(usagePricing.kind, USAGE_KIND),
          inArray(usagePricing.provider, IMAGE_MODELS),
          inArray(usagePricing.category, [...IMAGE_PRICING_CATEGORIES]),
        ),
      );

    return mapPricingRows(rows);
  },
);

export const checkImageCredits$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    return await set(checkBillableOperationCredits$, args, signal);
  },
);

function readNumber(value: unknown): number | undefined {
  return typeof value === "number" ? value : undefined;
}

function contentTypeForFormat(format: ImageOutputFormat): string {
  if (format === "svg") {
    return "image/svg+xml";
  }
  if (format === "webp") {
    return "image/webp";
  }
  if (format === "jpeg") {
    return "image/jpeg";
  }
  return "image/png";
}

function normalizeImageContentType(value: string | null | undefined) {
  const contentType = value?.split(";")[0]?.trim().toLowerCase();
  if (
    contentType === "image/png" ||
    contentType === "image/webp" ||
    contentType === "image/jpeg"
  ) {
    return contentType;
  }
  return null;
}

function formatForContentType(contentType: string): ImageOutputFormat {
  if (contentType === "image/webp") {
    return "webp";
  }
  if (contentType === "image/jpeg") {
    return "jpeg";
  }
  return "png";
}

function extensionForFormat(format: ImageOutputFormat): string {
  return format === "jpeg" ? "jpg" : format;
}

function estimateImageCredits(
  model: ImageModel,
  billing: readonly ImageBillingEntry[],
  pricing: ImagePricing,
): number {
  return billing.reduce((total, row) => {
    const { category, quantity } = row;
    if (quantity <= 0) {
      return total;
    }
    const pricingRow = pricing.get(imagePricingKey(model, category));
    if (!pricingRow) {
      return total;
    }
    return (
      total + Math.ceil((quantity * pricingRow.unitPrice) / pricingRow.unitSize)
    );
  }, 0);
}

function falHeaders(falKey: string): Record<string, string> {
  return {
    Authorization: `Key ${falKey}`,
    "Content-Type": "application/json",
  };
}

function parseFalQueueHandle(value: unknown): FalImageQueueHandle | null {
  if (!isRecord(value)) {
    return null;
  }
  const statusUrl =
    typeof value.status_url === "string" ? value.status_url : undefined;
  const responseUrl =
    typeof value.response_url === "string" ? value.response_url : undefined;
  if (!statusUrl || !responseUrl) {
    return null;
  }
  return {
    requestId:
      typeof value.request_id === "string" ? value.request_id : undefined,
    statusUrl,
    responseUrl,
  };
}

function nearestFalAspectRatio(
  width: number,
  height: number,
  aspectRatios: readonly string[],
): string {
  const requestedRatio = width / height;
  let bestRatio = "16:9";
  let bestDistance = Number.POSITIVE_INFINITY;
  for (const ratio of aspectRatios) {
    if (ratio === "auto") {
      continue;
    }
    const [ratioWidth, ratioHeight] = ratio.split(":").map(Number) as [
      number,
      number,
    ];
    const distance = Math.abs(requestedRatio - ratioWidth / ratioHeight);
    if (distance < bestDistance) {
      bestRatio = ratio;
      bestDistance = distance;
    }
  }
  return bestRatio;
}

function falImageSize(options: ImageOptions) {
  if (options.size === "auto") {
    if (
      options.sourceImageUrls.length > 0 &&
      (options.model === FLUX_2_PRO_MODEL || options.model === IDEOGRAM_4_MODEL)
    ) {
      return "auto";
    }
    return "landscape_4_3";
  }
  const parsed = parseSize(options.size);
  if (!parsed) {
    return "landscape_4_3";
  }
  return parsed;
}

function falAspectRatio(options: ImageOptions): string {
  const config = IMAGE_MODEL_CONFIGS[options.model];
  const ratios =
    "aspectRatios" in config ? config.aspectRatios : FAL_IMAGE_ASPECT_RATIOS;
  if (
    options.model === NANO_BANANA_3_MODEL &&
    (options.size === "1K" || options.size === "2K")
  ) {
    return "1:1";
  }
  if (options.size === "auto") {
    if ("aspectRatios" in config) {
      return config.aspectRatios[0];
    }
    if (
      options.model === NANO_BANANA_2_MODEL ||
      options.model === NANO_BANANA_2_LITE_MODEL
    ) {
      return "auto";
    }
    return "16:9";
  }
  const parsed = parseSize(options.size);
  if (!parsed) {
    return "16:9";
  }
  return nearestFalAspectRatio(parsed.width, parsed.height, ratios);
}

function falSourceImageInput(
  modelConfig: ImageModelConfig,
  sourceImageUrls: readonly string[],
): Record<string, unknown> {
  if (modelConfig.sourceImageInput === "image_style_references") {
    return {
      image_style_references: sourceImageUrls.map((url) => {
        return { image_url: url };
      }),
    };
  }
  return modelConfig.sourceImageInput === "image_url"
    ? { image_url: sourceImageUrls[0] }
    : { image_urls: sourceImageUrls };
}

function ideogramRenderingSpeed(
  quality: ImageQuality,
): "TURBO" | "BALANCED" | "QUALITY" {
  if (quality === "low") {
    return "TURBO";
  }
  if (quality === "high") {
    return "QUALITY";
  }
  return "BALANCED";
}

function falImageCountInput(options: ImageOptions): Record<string, unknown> {
  const providerSelectsCount =
    options.model === FLUX_2_PRO_MODEL ||
    (options.model === IDEOGRAM_4_MODEL && options.sourceImageUrls.length > 0);
  const config = IMAGE_MODEL_CONFIGS[options.model];
  return providerSelectsCount ||
    ("sendsNumImages" in config && !config.sendsNumImages)
    ? {}
    : { num_images: 1 };
}

function falQualityInput(
  options: ImageOptions,
  modelConfig: ImageModelConfig,
): Record<string, unknown> {
  if (options.model === IDEOGRAM_4_MODEL) {
    return {
      rendering_speed: ideogramRenderingSpeed(options.quality),
      // Prompt compilation already happens in Okou. Disabling Ideogram's
      // expansion avoids changing the prompt and its separate $0.03 fee.
      expansion_model: "None",
    };
  }
  return modelConfig.supportsQuality && modelConfig.alias !== "flux-3.1-image"
    ? { quality: options.quality }
    : {};
}

export interface ImageProviderReferences {
  readonly sourceImageUrls: readonly string[];
  readonly maskImageUrl: string | undefined;
}

function falResolutionInput(options: ImageOptions): Record<string, unknown> {
  switch (IMAGE_MODEL_CONFIGS[options.model].alias) {
    case "flux-3.1-image": {
      return { resolution: falResolutionTier(options.size).toLowerCase() };
    }
    case "nano-banana-2.1":
    case "nano-banana-3": {
      return { resolution: falResolutionTier(options.size) };
    }
    case "nano-banana-2": {
      return { resolution: "1K" };
    }
    default: {
      return {};
    }
  }
}

function falImageInput(
  options: ImageOptions,
  references: ImageProviderReferences,
): Record<string, unknown> {
  const modelConfig = IMAGE_MODEL_CONFIGS[options.model];
  return {
    prompt: options.prompt,
    ...(modelConfig.sizeParameter === "aspect_ratio"
      ? { aspect_ratio: falAspectRatio(options) }
      : { image_size: falImageSize(options) }),
    ...falImageCountInput(options),
    ...(hasString(modelConfig.outputFormats, options.outputFormat) &&
    modelConfig.alias !== "seedream4" &&
    !("sendsOutputFormat" in modelConfig && !modelConfig.sendsOutputFormat)
      ? { output_format: options.outputFormat }
      : {}),
    ...falResolutionInput(options),
    ...(options.model === NANO_BANANA_3_MODEL
      ? { limit_generations: true }
      : {}),
    ...falQualityInput(options, modelConfig),
    ...(modelConfig.supportsBackground
      ? { background: options.background }
      : {}),
    ...(modelConfig.usesOpenAiByok
      ? { openai_api_key: env("OPENAI_API_KEY") }
      : {}),
    ...(modelConfig.supportsSeed && options.seed !== undefined
      ? { seed: options.seed }
      : {}),
    ...(modelConfig.supportsSafetyTolerance
      ? { safety_tolerance: options.safetyTolerance }
      : {}),
    ...(modelConfig.supportsEnhancePrompt
      ? { enhance_prompt: options.enhancePrompt }
      : {}),
    ...(options.sourceImageUrls.length > 0
      ? falSourceImageInput(modelConfig, references.sourceImageUrls)
      : {}),
    ...(modelConfig.supportsMaskImage && references.maskImageUrl
      ? options.model === NANO_BANANA_3_MODEL
        ? { mask_url: references.maskImageUrl }
        : { mask_image_url: references.maskImageUrl }
      : {}),
    ...(modelConfig.supportsImagePromptStrength &&
    options.imagePromptStrength !== undefined
      ? { image_prompt_strength: options.imagePromptStrength }
      : {}),
  };
}

function falResolutionTier(size: string): "1K" | "2K" {
  if (size === "2K") {
    return "2K";
  }
  const dimensions = parseSize(size);
  return dimensions && dimensions.width * dimensions.height > 2_100_000
    ? "2K"
    : "1K";
}

function falImageEndpointId(options: ImageOptions): string {
  const modelConfig = IMAGE_MODEL_CONFIGS[options.model];
  if (modelConfig.alias === "flux-3.1-image" && options.quality === "low") {
    return options.sourceImageUrls.length > 0
      ? "blackforestlabs/flux-3.1/fast/edit-image"
      : "blackforestlabs/flux-3.1/fast/text-to-image";
  }
  return options.sourceImageUrls.length > 0
    ? modelConfig.imageToImageEndpointId
    : modelConfig.endpointId;
}

async function readImageProviderErrorBody(
  response: Response,
  signal: AbortSignal,
): Promise<string> {
  const body = await response.text();
  signal.throwIfAborted();
  return redactPresignedUrls(body).slice(0, 4000);
}

export async function submitFalImageQueueGeneration(
  options: ImageOptions,
  references: ImageProviderReferences,
  falKey: string,
  webhookUrl: string,
  signal: AbortSignal,
): Promise<FalImageQueueHandle | ErrorResponse> {
  const endpointId = falImageEndpointId(options);
  const queueUrl = new URL(`${FAL_IMAGE_QUEUE_URL_PREFIX}/${endpointId}`);
  queueUrl.searchParams.set("fal_webhook", webhookUrl);
  const acceptedResponse = await settle(
    accept(
      fetch(queueUrl, {
        method: "POST",
        headers: falHeaders(falKey),
        body: JSON.stringify(falImageInput(options, references)),
      }),
      [200],
    ),
  );
  let response: Response;
  if (acceptedResponse.ok) {
    response = acceptedResponse.value;
  } else if (
    acceptedResponse.error instanceof HttpStatusError &&
    acceptedResponse.error.status >= 300
  ) {
    response = acceptedResponse.error.response;
  } else {
    throw acceptedResponse.error;
  }

  if (!response.ok) {
    const errorBody = await readImageProviderErrorBody(response, signal);
    L.error("Fal image queue request failed", {
      endpointId,
      model: options.model,
      status: response.status,
      body: errorBody,
    });
    return badGateway("Image generation failed", "FAL_IMAGE_REQUEST_FAILED");
  }

  const body: unknown = await response.json();
  const handle = parseFalQueueHandle(body);
  if (!handle) {
    return badGateway("Fal returned no queue handle", "NO_QUEUE_HANDLE");
  }
  return handle;
}

function falQueueResponseUrl(value: string | undefined): URL | null {
  if (!value || !URL.canParse(value)) {
    return null;
  }
  const url = new URL(value);
  const queueOrigin = new URL(FAL_IMAGE_QUEUE_URL_PREFIX);
  return url.origin === queueOrigin.origin ? url : null;
}

export async function getFalImageBillableUnits(
  options: ImageOptions,
  responseUrl: string | undefined,
  falKey: string | undefined,
  signal: AbortSignal,
): Promise<number | ErrorResponse | undefined> {
  const modelConfig = IMAGE_MODEL_CONFIGS[options.model];
  if (
    modelConfig.billingMode !== "flux_2_processed_megapixel" &&
    modelConfig.billingMode !== "fal_cost"
  ) {
    return undefined;
  }
  const url = falQueueResponseUrl(responseUrl);
  if (!url) {
    return badGateway("Fal returned no billing details", "NO_BILLING_UNITS");
  }
  if (!falKey) {
    return serviceUnavailable(
      "Fal image generation is not configured",
      "NOT_CONFIGURED",
    );
  }

  const acceptedResponse2 = await settle(
    accept(
      fetch(url, {
        method: "GET",
        headers: falHeaders(falKey),
      }),
      [200],
    ),
  );
  let response: Response;
  if (acceptedResponse2.ok) {
    response = acceptedResponse2.value;
  } else if (
    acceptedResponse2.error instanceof HttpStatusError &&
    acceptedResponse2.error.status >= 300
  ) {
    response = acceptedResponse2.error.response;
  } else {
    throw acceptedResponse2.error;
  }
  if (!response.ok) {
    const errorBody = await readImageProviderErrorBody(response, signal);
    L.error("Fal image billing response failed", {
      model: options.model,
      status: response.status,
      body: errorBody,
    });
    return badGateway("Fal returned no billing details", "NO_BILLING_UNITS");
  }

  const rawBillableUnits = response.headers.get(FAL_BILLABLE_UNITS_HEADER);
  await response.arrayBuffer();
  signal.throwIfAborted();
  const billableUnits = Number(rawBillableUnits);
  if (
    !rawBillableUnits ||
    !Number.isFinite(billableUnits) ||
    billableUnits <= 0
  ) {
    return badGateway("Fal returned no billing details", "NO_BILLING_UNITS");
  }
  return billableUnits;
}

function parseFalImageFile(value: unknown): FalImageFile | null {
  if (!isRecord(value) || typeof value.url !== "string") {
    return null;
  }
  return {
    url: value.url,
    contentType:
      typeof value.content_type === "string" ? value.content_type : undefined,
    width: readNumber(value.width),
    height: readNumber(value.height),
  };
}

function readFalSeed(value: unknown): number | undefined {
  return typeof value === "number" && Number.isSafeInteger(value)
    ? value
    : undefined;
}

export function parseFalImageResult(
  value: unknown,
): FalImageResult | ErrorResponse {
  if (!isRecord(value) || !Array.isArray(value.images)) {
    return badGateway("Model returned no image data", "NO_IMAGE_RETURNED");
  }

  const image = parseFalImageFile(value.images[0]);
  if (!image) {
    return badGateway("Model returned no image data", "NO_IMAGE_RETURNED");
  }

  return {
    image,
    revisedPrompt:
      typeof value.prompt === "string"
        ? value.prompt
        : typeof value.description === "string"
          ? value.description
          : undefined,
    seed: readFalSeed(value.seed),
  };
}

type ImageDimensions = Pick<FalImageFile, "width" | "height">;
type ImageBillingOptions = Pick<ImageOptions, "model" | "size" | "quality">;

function megapixelsForImage(
  image: ImageDimensions,
  options: ImageBillingOptions,
): number {
  if (image.width && image.height) {
    return Math.max(1, Math.ceil((image.width * image.height) / 1_000_000));
  }
  const parsed = parseSize(options.size);
  if (!parsed) {
    return 1;
  }
  return Math.max(1, Math.ceil((parsed.width * parsed.height) / 1_000_000));
}

function providerMegapixelsForImage(
  image: ImageDimensions,
): number | ErrorResponse {
  if (!image.width || !image.height) {
    return badGateway("Fal returned no billing details", "NO_BILLING_UNITS");
  }
  // fal's pricing examples treat 1024x1024 as one MP and 2048x2048 as four.
  return Math.max(1, Math.ceil((image.width * image.height) / (1024 * 1024)));
}

/**
 * fal returns Qwen Image 3 files without dimensions, so the tier falls back to
 * the requested size. An unparsed size means the request carried `auto` and
 * therefore sent a fal size preset; every preset fal accepts tops out at
 * 1024x1024, which stays under the tier split.
 */
function pixelsForImage(
  image: ImageDimensions,
  options: ImageBillingOptions,
): number {
  if (image.width && image.height) {
    return image.width * image.height;
  }
  const parsed = parseSize(options.size);
  return parsed ? parsed.width * parsed.height : FAL_SIZE_PRESET_MAX_PIXELS;
}

function falPixelTierImageCategory(
  image: ImageDimensions,
  options: ImageBillingOptions,
): ImagePricingCategory {
  return pixelsForImage(image, options) > QWEN_IMAGE_3_STANDARD_TIER_MAX_PIXELS
    ? "output_image.2k"
    : "output_image.1k";
}

function ideogramMegapixelCategory(
  options: ImageBillingOptions,
): ImagePricingCategory {
  return `output_megapixel.${ideogramRenderingSpeed(options.quality).toLowerCase()}` as ImagePricingCategory;
}

function flux2AdditionalProcessedMegapixels(falBillableUnits: number): number {
  // Fal reports one billable unit for the first processed MP and half a unit
  // for each additional processed MP, matching FLUX.2 Pro's tiered pricing.
  return Math.max(0, Math.round((falBillableUnits - 1) * 2));
}

function falBillingEntries(
  image: ImageDimensions,
  options: ImageBillingOptions,
  falBillableUnits: number | undefined,
): readonly ImageBillingEntry[] | ErrorResponse {
  const modelConfig = IMAGE_MODEL_CONFIGS[options.model];
  if (modelConfig.billingMode === "fal_cost") {
    if (falBillableUnits === undefined) {
      return badGateway("Fal returned no billing details", "NO_BILLING_UNITS");
    }
    const rate =
      modelConfig.alias === "flux-3.1-image" && options.quality === "low"
        ? modelConfig.microUsdPerUnit / 2
        : modelConfig.microUsdPerUnit;
    return [
      {
        category: FAL_IMAGE_COST_CATEGORY,
        quantity: Math.round(falBillableUnits * rate),
      },
    ];
  }
  if (modelConfig.billingMode === "flux_2_processed_megapixel") {
    if (falBillableUnits === undefined) {
      throw new Error("FLUX.2 Pro requires Fal billable units");
    }
    return [
      { category: "processed_megapixel.first", quantity: 1 },
      {
        category: "processed_megapixel.additional",
        quantity: flux2AdditionalProcessedMegapixels(falBillableUnits),
      },
    ];
  }
  if (modelConfig.billingMode === "ideogram_rendering_speed_megapixel") {
    const outputMegapixels = providerMegapixelsForImage(image);
    if (typeof outputMegapixels !== "number") {
      return outputMegapixels;
    }
    return [
      {
        category: ideogramMegapixelCategory(options),
        quantity: outputMegapixels,
      },
    ];
  }
  if (modelConfig.billingMode === "pixel_tier_image") {
    return [
      { category: falPixelTierImageCategory(image, options), quantity: 1 },
    ];
  }
  if (modelConfig.billingMode === "megapixel") {
    return [
      {
        category: FAL_OUTPUT_MEGAPIXEL_CATEGORY,
        quantity: megapixelsForImage(image, options),
      },
    ];
  }
  if (modelConfig.billingMode === "quality_size_image") {
    return [
      { category: falQualitySizeImageCategory(image, options), quantity: 1 },
    ];
  }
  return [{ category: FAL_OUTPUT_IMAGE_CATEGORY, quantity: 1 }];
}

function falQualitySizeImageCategory(
  image: ImageDimensions,
  options: ImageBillingOptions,
): ImagePricingCategory {
  const quality =
    options.quality === "high" || options.quality === "low"
      ? options.quality
      : "medium";
  const imageSize =
    image.width && image.height
      ? `${image.width}x${image.height}`
      : options.size;
  const sizeTier =
    imageSize === "auto" || imageSize === "1024x1024" ? "standard" : "large";
  return `output_image.${quality}.${sizeTier}` as ImagePricingCategory;
}

interface ImageEstimateSpec {
  readonly kind: RunEstimateWorkload["kind"];
  readonly imageSize?: string;
  readonly imageQuality?: ImageQuality;
  readonly imageShape?: "square" | "non-square";
}

// GPT Image 2 typically generates high-quality standalone images and low-quality
// landscape illustrations for slides and websites. Never change generation defaults.
function estimatedImageOptions(
  model: ImageModel,
  spec: ImageEstimateSpec,
): ImageBillingOptions {
  let quality: ImageQuality = DEFAULT_IMAGE_QUALITY;
  let size = DEFAULT_IMAGE_SIZE;
  if (model === "gpt-image-2") {
    const illustration =
      spec.kind === "presentation" || spec.kind === "website";
    if (spec.kind === "image") {
      quality = "high";
    } else if (illustration) {
      quality = "low";
    }
    // All non-square outputs share the large tier.
    if (
      spec.imageShape === "non-square" ||
      (!spec.imageShape && illustration)
    ) {
      size = "1536x1024";
    }
  }
  return {
    model,
    size:
      spec.imageSize && !validateImageSize(model, spec.imageSize)
        ? spec.imageSize
        : size,
    quality: spec.imageQuality ?? quality,
  };
}

/** Apply the live rate card to estimated usage. Settlement uses provider usage. */
export function estimateImageUnitCredits(
  pricing: ImagePricing,
  model: ImageModel,
  spec: ImageEstimateSpec,
): number {
  if (getMissingImagePricing(pricing, model).length > 0) {
    throw new Error(`Missing image pricing for ${model}`);
  }
  const config = IMAGE_MODEL_CONFIGS[model];
  if (config.billingMode === "tokens") {
    return estimateImageCredits(
      model,
      [
        { category: "tokens.input.text", quantity: config.estimatedTextTokens },
        {
          category: "tokens.output.image",
          quantity: config.estimatedImageTokens,
        },
      ],
      pricing,
    );
  }
  const options = estimatedImageOptions(model, spec);
  const dimensions = parseSize(options.size) ?? { width: 1024, height: 1024 };
  let units: number | undefined;
  if (config.billingMode === "fal_cost") {
    const estimate = config.estimatedBillableUnits;
    units =
      typeof estimate === "number"
        ? estimate
        : estimate[spec.kind === "image" ? "standalone" : "illustration"];
  } else if (config.billingMode === "flux_2_processed_megapixel") {
    // Only output dimensions are known before the agent selects any inputs.
    const megapixels = providerMegapixelsForImage(dimensions);
    if (typeof megapixels !== "number") {
      throw new Error(megapixels.body.error.message);
    }
    units = 1 + (megapixels - 1) / 2;
  }
  const billing = falBillingEntries(dimensions, options, units);
  if ("status" in billing) {
    throw new Error(billing.body.error.message);
  }
  return estimateImageCredits(model, billing, pricing);
}

export async function downloadFalImage(
  result: FalImageResult,
  options: ImageOptions,
  falBillableUnits: number | undefined,
  _signal: AbortSignal,
): Promise<ParsedImageGeneration | ErrorResponse> {
  const billing = falBillingEntries(result.image, options, falBillableUnits);
  if ("status" in billing) {
    return billing;
  }

  const acceptedResponse3 = await settle(
    accept(fetch(result.image.url, { method: "GET" }), [200]),
  );
  let response: Response;
  if (acceptedResponse3.ok) {
    response = acceptedResponse3.value;
  } else if (
    acceptedResponse3.error instanceof HttpStatusError &&
    acceptedResponse3.error.status >= 300
  ) {
    response = acceptedResponse3.error.response;
  } else {
    throw acceptedResponse3.error;
  }
  if (!response.ok) {
    return badGateway(
      "Could not download generated image",
      "IMAGE_DOWNLOAD_FAILED",
    );
  }

  const imageBytes = Buffer.from(await response.arrayBuffer());
  if (imageBytes.byteLength === 0) {
    return badGateway("Model returned empty image", "NO_IMAGE_RETURNED");
  }

  const contentType =
    normalizeImageContentType(result.image.contentType) ??
    normalizeImageContentType(response.headers.get("content-type")) ??
    contentTypeForFormat(options.outputFormat);
  const outputFormat =
    options.outputFormat === "svg" ? "svg" : formatForContentType(contentType);
  if (outputFormat === "svg" && !isStaticSvg(imageBytes)) {
    return badGateway(
      "Fal returned an unsupported SVG",
      "INVALID_IMAGE_FORMAT",
    );
  }
  const imageSize =
    result.image.width && result.image.height
      ? `${result.image.width}x${result.image.height}`
      : options.size;
  const modelConfig = IMAGE_MODEL_CONFIGS[options.model];

  return {
    model: options.model,
    provider: "fal",
    imageBytes,
    revisedPrompt: result.revisedPrompt,
    imageSize,
    quality: modelConfig.supportsQuality ? options.quality : "model-default",
    background: modelConfig.supportsBackground ? options.background : "auto",
    outputFormat,
    outputCompression: undefined,
    moderation: options.moderation,
    safetyTolerance: modelConfig.supportsSafetyTolerance
      ? options.safetyTolerance
      : undefined,
    billing,
    sourceUrl: result.image.url,
    seed: result.seed ?? options.seed,
    sourceImageUrls: options.sourceImageUrls,
    maskImageUrl: options.maskImageUrl,
    inputFidelity: options.inputFidelity,
    imagePromptStrength: options.imagePromptStrength,
  };
}

interface RecordGeneratedImageArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly runId: string | undefined;
  readonly privateArtifacts: boolean;
  readonly pricing: ImagePricing;
  readonly generation: ParsedImageGeneration;
  readonly generationId: string;
}

export const storeGeneratedImage$ = command(
  async (
    { set },
    params: RecordGeneratedImageArgs,
    signal: AbortSignal,
  ): Promise<RecordedImage> => {
    const artifact = await set(
      storeGeneratedArtifactObject$,
      {
        userId: params.userId,
        orgId: params.orgId,
        privateArtifacts: params.privateArtifacts,
        identity: { id: params.generationId, variant: "image" },
        filenamePrefix: "image",
        extension: extensionForFormat(params.generation.outputFormat),
        body: params.generation.imageBytes,
        contentType: contentTypeForFormat(params.generation.outputFormat),
        runId: params.runId,
        skipCatalogRegistration: true,
      },
      signal,
    );
    const { id: fileId, filename, key: s3Key, url } = artifact;
    const contentType = contentTypeForFormat(params.generation.outputFormat);

    if (!artifact.isPrivate) {
      await set(writeDb$)
        .insert(files)
        .values({
          id: fileId,
          orgId: params.orgId,
          ownerUserId: params.userId,
          storageKey: s3Key,
          filename,
          contentType,
          sizeBytes: params.generation.imageBytes.byteLength,
          origin: "agent",
        })
        .onConflictDoNothing({ target: files.id });
      signal.throwIfAborted();
    }

    await set(
      upsertGeneratedImageArtifact$,
      {
        fileId,
        orgId: params.orgId,
        userId: params.userId,
        filename,
        sourceUrl: url,
        model: params.generation.model,
        provider: params.generation.provider,
        runId: params.runId,
      },
      signal,
    );
    signal.throwIfAborted();

    return recordedImage(params, {
      fileId,
      filename,
      contentType,
      artifact,
      url,
    });
  },
);

export const settleGeneratedImageUsage$ = command(
  async (
    { set },
    params: Omit<
      RecordGeneratedImageArgs,
      "generation" | "pricing" | "privateArtifacts"
    > & {
      readonly generation: Pick<ParsedImageGeneration, "model" | "billing">;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const usageRows = params.generation.billing.filter((row) => {
      return row.quantity > 0;
    });

    await set(
      recordProviderUsageBatch$,
      {
        orgId: params.orgId,
        userId: params.userId,
        runId: params.runId,
        events: usageRows.map((row) => {
          return {
            idempotencyKey: builtInGenerationUsageIdempotencyKey({
              generationId: params.generationId,
              category: row.category,
            }),
            orgId: params.orgId,
            userId: params.userId,
            kind: USAGE_KIND,
            provider: params.generation.model,
            category: row.category,
            quantity: row.quantity,
          };
        }),
      },
      signal,
    );
    signal.throwIfAborted();

    await set(
      processUsageEventKeys$,
      {
        orgId: params.orgId,
        idempotencyKeys: usageRows.map((row) => {
          return builtInGenerationUsageIdempotencyKey({
            generationId: params.generationId,
            category: row.category,
          });
        }),
      },
      signal,
    );
    signal.throwIfAborted();
  },
);

function recordedImage(
  params: RecordGeneratedImageArgs,
  stored: {
    readonly fileId: string;
    readonly filename: string;
    readonly contentType: string;
    readonly artifact: { readonly isPrivate: boolean };
    readonly url: string;
  },
): RecordedImage {
  const { fileId, filename, contentType, artifact, url } = stored;
  return {
    id: fileId,
    filename,
    contentType,
    size: params.generation.imageBytes.byteLength,
    url,
    privateArtifacts: artifact.isPrivate,
    // Models such as seedream4 only emit PNG. Serving the stored object
    // through Cloudflare Image Resizing negotiates AVIF/WebP per request, so
    // pages embedding this image download a fraction of the PNG bytes.
    embedUrl:
      artifact.isPrivate || params.generation.outputFormat === "svg"
        ? undefined
        : r2ImageTransformUrl(url, {}),
    creditsCharged: estimateImageCredits(
      params.generation.model,
      params.generation.billing,
      params.pricing,
    ),
    model: params.generation.model,
    provider: params.generation.provider,
    imageSize: params.generation.imageSize,
    quality: params.generation.quality,
    background: params.generation.background,
    outputFormat: params.generation.outputFormat,
    outputCompression: params.generation.outputCompression,
    moderation: params.generation.moderation,
    safetyTolerance: params.generation.safetyTolerance,
    revisedPrompt: params.generation.revisedPrompt,
    billingCategory: params.generation.billing[0]?.category,
    billingQuantity: params.generation.billing[0]?.quantity,
    sourceUrl: artifact.isPrivate ? undefined : params.generation.sourceUrl,
    seed: params.generation.seed,
    sourceImageUrls: params.generation.sourceImageUrls,
    maskImageUrl: params.generation.maskImageUrl,
    inputFidelity: params.generation.inputFidelity,
    imagePromptStrength: params.generation.imagePromptStrength,
  };
}

export const recordGeneratedImage$ = command(
  async (
    { set },
    params: RecordGeneratedImageArgs,
    signal: AbortSignal,
  ): Promise<RecordedImage> => {
    const result = await set(storeGeneratedImage$, params, signal);
    await set(settleGeneratedImageUsage$, params, signal);
    return result;
  },
);
