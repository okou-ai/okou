import { Buffer } from "node:buffer";

import { array, number, object, string } from "zod";

import type { OpenRouterImageModel } from "@okouai/api-contracts/contracts/image-models";

interface OpenRouterImageRequest {
  readonly model: OpenRouterImageModel;
  readonly prompt: string;
  readonly aspectRatio?: string;
  readonly resolution?: string;
  readonly quality?: string;
  readonly background?: string;
  readonly sourceImageUrls?: readonly string[];
  readonly outputFormat?: "png" | "jpeg" | "webp" | "svg";
}

const openRouterImageResponseSchema = object({
  data: array(
    object({
      b64_json: string().min(1),
      media_type: string(),
    }),
  ).nonempty(),
  usage: object({ cost: number().nonnegative() }),
});

export async function generateOpenRouterImage(
  options: OpenRouterImageRequest,
  apiKey: string,
  signal: AbortSignal,
) {
  const response = await fetch("https://openrouter.ai/api/v1/images", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${apiKey}`,
      "Content-Type": "application/json",
    },
    redirect: "error",
    signal,
    body: JSON.stringify({
      model: options.model,
      prompt: options.prompt,
      response_format: "b64_json",
      aspect_ratio: options.aspectRatio,
      resolution: options.resolution,
      quality: options.quality,
      background: options.background,
      output_format: options.outputFormat,
      input_references: options.sourceImageUrls?.map((url) => {
        return { type: "image_url", image_url: { url } };
      }),
    }),
  });

  if (!response.ok) {
    await response.body?.cancel();
    return { ok: false as const, status: response.status };
  }

  const payload: unknown = await response.json();
  const parsed = openRouterImageResponseSchema.safeParse(payload);
  if (!parsed.success) {
    return { ok: false as const, status: 502 };
  }

  return {
    ok: true as const,
    images: parsed.data.data.map((image) => {
      return {
        bytes: Buffer.from(image.b64_json, "base64"),
        mediaType: image.media_type,
      };
    }),
    costUsd: parsed.data.usage.cost,
  };
}
