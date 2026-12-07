import { afterEach, describe, expect, it, vi } from "vitest";

import { OPENROUTER_IMAGE_MODELS } from "@okouai/api-contracts/contracts/image-models";
import { generateOpenRouterImage } from "../../services/openrouter-image-response";

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("OpenRouter Images API", () => {
  it.each(OPENROUTER_IMAGE_MODELS)(
    "sends the canonical model ID and returns the actual charge for %s",
    async (model) => {
      const fetchImage = vi.fn<typeof fetch>().mockResolvedValue(
        Response.json({
          data: [{ b64_json: "aW1hZ2U=", media_type: "image/png" }],
          usage: { cost: 0.03636 },
        }),
      );
      vi.stubGlobal("fetch", fetchImage);

      const result = await generateOpenRouterImage(
        {
          model,
          prompt: "A mountain",
          sourceImageUrls: ["https://example.com/ref.png"],
        },
        "test-key",
        new AbortController().signal,
      );

      expect(fetchImage).toHaveBeenCalledWith(
        "https://openrouter.ai/api/v1/images",
        expect.objectContaining({
          method: "POST",
          redirect: "error",
          body: JSON.stringify({
            model,
            prompt: "A mountain",
            response_format: "b64_json",
            input_references: [
              {
                type: "image_url",
                image_url: { url: "https://example.com/ref.png" },
              },
            ],
          }),
        }),
      );
      expect(result).toMatchObject({ ok: true, costUsd: 0.03636 });
    },
  );

  it("requires verified cost to return a successful result", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn<typeof fetch>().mockResolvedValue(
        Response.json({
          data: [{ b64_json: "aW1hZ2U=", media_type: "image/png" }],
        }),
      ),
    );

    const result = await generateOpenRouterImage(
      { model: "krea/krea-2-large", prompt: "A mountain" },
      "test-key",
      new AbortController().signal,
    );

    expect(result).toStrictEqual({ ok: false, status: 502 });
  });

  it("reports a provider failure after one submission attempt", async () => {
    const fetchImage = vi
      .fn<typeof fetch>()
      .mockResolvedValue(new Response(null, { status: 404 }));
    vi.stubGlobal("fetch", fetchImage);

    const result = await generateOpenRouterImage(
      { model: "krea/krea-2-large", prompt: "A mountain" },
      "test-key",
      new AbortController().signal,
    );

    expect(result).toStrictEqual({ ok: false, status: 404 });
    expect(fetchImage).toHaveBeenCalledTimes(1);
  });
});
