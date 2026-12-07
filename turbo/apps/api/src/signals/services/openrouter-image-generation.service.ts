import type { Buffer } from "node:buffer";
import { command } from "ccstate";
import { SaxesParser } from "saxes";

import { env } from "../../lib/env";
import { logger } from "../../lib/log";
import {
  builtInGenerationIsPrivate,
  completeBuiltInGenerationJob$,
  failBuiltInGenerationJob$,
  getBuiltInGenerationWebhookJob$,
  markBuiltInGenerationRunning$,
} from "./built-in-generation.service";
import {
  imagePricing$,
  OPENROUTER_IMAGE_COST_CATEGORY,
  settleGeneratedImageUsage$,
  storeGeneratedImage$,
  type ImageOptions,
  type ImageProviderReferences,
  type ParsedImageGeneration,
} from "./image-generation.service";
import { generateOpenRouterImage } from "./openrouter-image-response";

const L = logger("OpenRouterImage");
const IMAGE_FORMAT_BY_MIME = new Map<
  string,
  ParsedImageGeneration["outputFormat"]
>([
  ["image/png", "png"],
  ["image/jpeg", "jpeg"],
  ["image/webp", "webp"],
  ["image/svg+xml", "svg"],
] as const);
const SVG_NAMESPACE = "http://www.w3.org/2000/svg";
const SVG_ELEMENTS = new Set([
  "svg",
  "g",
  "defs",
  "path",
  "rect",
  "circle",
  "ellipse",
  "line",
  "polyline",
  "polygon",
  "linearGradient",
  "radialGradient",
  "stop",
  "clipPath",
  "mask",
  "title",
  "desc",
  "text",
  "tspan",
  "use",
]);

function isStaticSvg(value: Buffer): boolean {
  let safe = true;
  let rootSeen = false;
  const parser = new SaxesParser({ xmlns: true });
  parser.on("error", () => {
    safe = false;
  });
  parser.on("doctype", () => {
    safe = false;
  });
  parser.on("processinginstruction", () => {
    safe = false;
  });
  parser.on("opentag", (tag) => {
    if (
      tag.uri !== SVG_NAMESPACE ||
      !SVG_ELEMENTS.has(tag.local) ||
      (!rootSeen && tag.local !== "svg")
    ) {
      safe = false;
    }
    rootSeen = true;
    for (const attr of Object.values(tag.attributes)) {
      if (attr.uri === "http://www.w3.org/2000/xmlns/") {
        continue;
      }
      if (
        /^on/i.test(attr.local) ||
        attr.local === "style" ||
        attr.local === "base" ||
        (attr.local === "href" && !/^#[\w.:-]+$/.test(attr.value)) ||
        (/url\s*\(/i.test(attr.value) && !/^url\(#[\w.:-]+\)$/.test(attr.value))
      ) {
        safe = false;
      }
    }
  });
  parser.write(value.toString("utf8")).close();
  return rootSeen && safe;
}

const ASPECT_RATIOS = [
  [1, 1],
  [16, 9],
  [9, 16],
  [3, 2],
  [2, 3],
  [4, 3],
  [3, 4],
] as const;

function dimensions(size: string) {
  if (size === "auto") {
    return {};
  }
  const [width = 1024, height = 1024] = size.split("x").map(Number);
  const ratio = width / height;
  const [w, h] = ASPECT_RATIOS.reduce((best, pair) => {
    return Math.abs(Math.log(ratio / (pair[0] / pair[1]))) <
      Math.abs(Math.log(ratio / (best[0] / best[1])))
      ? pair
      : best;
  });
  return {
    aspectRatio: `${w}:${h}`,
    resolution: width * height > 2_100_000 ? "2K" : "1K",
  };
}

interface OpenRouterImageCapabilities {
  readonly resolution?: true;
  readonly quality?: "fast-or-quality" | "native";
  readonly background?: true;
  readonly outputFormat?: true;
}

const MODEL_CAPABILITIES: Partial<
  Record<ImageOptions["model"], OpenRouterImageCapabilities>
> = {
  "recraft/recraft-v4.1-vector": { outputFormat: true },
  "bytedance-seed/seedream-5-5": {
    resolution: true,
    background: true,
    outputFormat: true,
  },
  "krea/krea-2-large": {},
  "google/gemini-nano-banana-2.1": { resolution: true },
  "black-forest-labs/flux-3-1-image": {
    resolution: true,
    quality: "fast-or-quality",
    outputFormat: true,
  },
  "openai/gpt-image-2.6-sunburst": {
    quality: "native",
    background: true,
    outputFormat: true,
  },
};

function requestOptions(
  options: ImageOptions,
  references: ImageProviderReferences,
) {
  const capabilities = MODEL_CAPABILITIES[options.model];
  if (!capabilities) {
    throw new Error("OpenRouter image model capabilities are missing");
  }
  const { aspectRatio, resolution } = dimensions(options.size);
  const quality =
    capabilities.quality === "fast-or-quality"
      ? options.quality === "low"
        ? "low"
        : "high"
      : capabilities.quality === "native"
        ? options.quality
        : undefined;
  return {
    model: options.model,
    prompt: options.prompt,
    aspectRatio,
    resolution: capabilities.resolution ? resolution : undefined,
    quality,
    background: capabilities.background ? options.background : undefined,
    outputFormat: capabilities.outputFormat ? options.outputFormat : undefined,
    sourceImageUrls:
      references.sourceImageUrls.length > 0
        ? references.sourceImageUrls
        : undefined,
  };
}

export const submitOpenRouterImageJob$ = command(
  async (
    { get, set },
    args: {
      readonly generationId: string;
      readonly options: ImageOptions;
      readonly references: ImageProviderReferences;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const apiKey = env("OPENROUTER_IMAGE_API_KEY");
    if (!apiKey) {
      return false;
    }
    const job = await set(
      getBuiltInGenerationWebhookJob$,
      args.generationId,
      signal,
    );
    if (!job || job.status !== "queued") {
      return false;
    }
    await set(markBuiltInGenerationRunning$, job.id, signal);

    try {
      const result = await generateOpenRouterImage(
        requestOptions(args.options, args.references),
        apiKey,
        signal,
      );
      if (!result.ok) {
        L.warn("OpenRouter image generation request failed", {
          generationId: job.id,
          status: result.status,
        });
        throw new Error("OpenRouter image generation request failed");
      }
      const [image] = result.images;
      const format = IMAGE_FORMAT_BY_MIME.get(image?.mediaType ?? "");
      const expectSvg = args.options.outputFormat === "svg";
      if (
        !image ||
        !format ||
        image.bytes.length === 0 ||
        (format === "svg" ? !expectSvg || !isStaticSvg(image.bytes) : expectSvg)
      ) {
        throw new Error("OpenRouter returned an unsupported image");
      }
      const generation: ParsedImageGeneration = {
        ...args.options,
        provider: "openrouter",
        imageBytes: image.bytes,
        imageSize: args.options.size,
        outputFormat: format,
        billing: [
          {
            category: OPENROUTER_IMAGE_COST_CATEGORY,
            quantity: Math.round(result.costUsd * 1_000_000),
          },
        ],
        revisedPrompt: undefined,
        sourceUrl: undefined,
      };
      const ownership = {
        generationId: job.id,
        orgId: job.orgId,
        userId: job.userId,
        runId: job.runId ?? undefined,
        billingRunId: job.billingRunId,
        billingContext: job.billingContext,
      };
      const stored = await set(
        storeGeneratedImage$,
        {
          ...ownership,
          privateArtifacts: builtInGenerationIsPrivate(job.request),
          pricing: await get(imagePricing$),
          generation,
        },
        signal,
      );
      await set(
        settleGeneratedImageUsage$,
        { ...ownership, generation },
        signal,
      );
      await set(
        completeBuiltInGenerationJob$,
        { generationId: job.id, result: stored },
        signal,
      );
      return true;
    } catch {
      await set(
        failBuiltInGenerationJob$,
        {
          generationId: job.id,
          error: {
            code: "IMAGE_GENERATION_FAILED",
            message: "OpenRouter could not complete image generation.",
          },
        },
        new AbortController().signal,
      );
      return false;
    }
  },
);
