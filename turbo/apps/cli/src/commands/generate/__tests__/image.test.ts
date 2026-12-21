/**
 * Tests for okou generate image command
 *
 * Tests command-level behavior via parseAsync() following CLI testing principles:
 * - Entry point: command.parseAsync()
 * - Mock (external): backend image route via MSW
 * - Real (internal): All CLI code and fetch
 */

import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { http, HttpResponse } from "msw";
import chalk from "chalk";
import { server } from "../../../mocks/server";
import { createGenerateCommand } from "../index";
import { imageCommand } from "../image";
import {
  ablyRealtimeFake,
  ablyTokenExchangeHandler,
  deferred,
} from "../../../test-fixtures/ably-realtime";

import {
  GENERATION_ARTIFACT_ID,
  serveGenerationVisibility,
} from "./artifact-visibility-fixtures";

const generateCommand = createGenerateCommand();

vi.mock("ably", async () => {
  const { FakeRealtime } = await import("../../../test-fixtures/ably-realtime");
  return { Realtime: FakeRealtime };
});

const IMAGE_URL = "http://localhost:3000/api/image-io/generate";
const IMAGE_GENERATION_ID = "00000000-0000-4000-8000-000000000001";
const IMAGE_STATUS_URL = `http://localhost:3000/api/built-in-generations/${IMAGE_GENERATION_ID}`;
const IMAGE_RESULT = {
  id: "image-file-id",
  filename: "image-image-fi.png",
  contentType: "image/png",
  size: 19,
  url: "http://localhost:3000/f/user-1/image-file-id/image-image-fi.png",
  creditsCharged: 65,
  model: "gpt-image-2",
  provider: "fal",
  imageSize: "1024x1024",
  quality: "medium",
  background: "opaque",
  outputFormat: "png",
  moderation: "auto",
};

function acceptImage() {
  return HttpResponse.json(
    {
      generationId: IMAGE_GENERATION_ID,
      type: "image",
      status: "queued",
      realtime: {},
    },
    { status: 202 },
  );
}

function completeImage(result: Record<string, unknown>) {
  return http.get(IMAGE_STATUS_URL, () => {
    return HttpResponse.json({
      generationId: IMAGE_GENERATION_ID,
      type: "image",
      status: "completed",
      result,
      createdAt: "2026-05-15T00:00:00.000Z",
      startedAt: "2026-05-15T00:00:01.000Z",
      completedAt: "2026-05-15T00:00:02.000Z",
    });
  });
}

function buildRunToken(): string {
  const header = Buffer.from(JSON.stringify({ alg: "HS256" })).toString(
    "base64url",
  );
  const body = Buffer.from(
    JSON.stringify({
      userId: "user-image",
      runId: "run-image",
      orgId: "org-image",
      scope: "okou",
      capabilities: ["file:write"],
      iat: 1000,
      exp: 2000,
    }),
  ).toString("base64url");
  return `vm0_sandbox_${header}.${body}.test-signature`;
}

describe("okou generate image command", () => {
  vi.spyOn(process, "exit").mockImplementation((() => {
    throw new Error("process.exit called");
  }) as never);
  const mockConsoleLog = vi.spyOn(console, "log").mockImplementation(() => {});
  const mockConsoleError = vi
    .spyOn(console, "error")
    .mockImplementation(() => {});

  beforeEach(() => {
    ablyRealtimeFake.reset();
    server.use(
      ablyTokenExchangeHandler,
      http.post(`${IMAGE_STATUS_URL}/reconcile`, () => {
        return HttpResponse.json({
          generationId: IMAGE_GENERATION_ID,
          status: "running",
          type: "image",
        });
      }),
    );
    chalk.level = 0;
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", "test-token");
    imageCommand.setOptionValue("visibility", undefined);
    imageCommand.setOptionValue("wait", undefined);
  });

  afterEach(() => {
    mockConsoleLog.mockClear();
    mockConsoleError.mockClear();
    vi.unstubAllEnvs();
  });

  it.each(["only-me", "org", "public"] as const)(
    "creates a private image and presents its requested %s visibility",
    async (visibility) => {
      vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
      const artifact = serveGenerationVisibility("image.png", visibility);
      server.use(
        http.post(`${IMAGE_URL}/private`, async ({ request }) => {
          expect(await request.json()).toMatchObject({
            requirePrivateArtifact: true,
          });
          return acceptImage();
        }),
        completeImage({
          ...IMAGE_RESULT,
          id: GENERATION_ARTIFACT_ID,
          url: artifact.url,
        }),
      );

      await generateCommand.parseAsync([
        "node",
        "cli",
        "image",
        "--raw-prompt",
        "A watercolor fox",
        "--visibility",
        visibility,
        "--wait",
        "--json",
      ]);

      const output = mockConsoleLog.mock.calls.flat().join("\n");
      expect(JSON.parse(output)).toMatchObject({
        url: artifact.url,
        ownerUrl: artifact.ownerUrl,
        visibility,
        inlineMarkdownLink: `[${IMAGE_RESULT.filename}](<${artifact.url}>)`,
        previewMarkdownBlock: `![${IMAGE_RESULT.filename}](<${artifact.url}>)`,
      });
      if (visibility === "public") {
        expect(output).not.toContain(artifact.sharingUrl);
      }
    },
  );

  it("rejects explicit visibility before billing when private artifacts are disabled", async () => {
    let publicFallbackCalled = false;
    server.use(
      http.post(`${IMAGE_URL}/private`, () => {
        return HttpResponse.json(
          {
            error: {
              code: "FORBIDDEN",
              message:
                "Private artifact creation is unavailable for this request",
            },
          },
          { status: 403 },
        );
      }),
      http.post(IMAGE_URL, () => {
        publicFallbackCalled = true;
        return acceptImage();
      }),
    );
    await expect(
      generateCommand.parseAsync([
        "node",
        "cli",
        "image",
        "--raw-prompt",
        "A watercolor fox",
        "--visibility",
        "only-me",
        "--wait",
      ]),
    ).rejects.toThrow("process.exit called");
    expect(publicFallbackCalled).toBe(false);
    expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
      "Private artifact creation is unavailable",
    );
  });

  it.each([
    { mode: "provider listing", args: [] },
    { mode: "connector guidance", args: ["--provider", "replicate"] },
    {
      mode: "prompt compilation",
      args: [
        "--style",
        "image-style:ink-storefront",
        "--prompt",
        "A storefront",
        "--compile",
      ],
    },
  ])("rejects visibility during $mode", async ({ args }) => {
    await expect(
      generateCommand.parseAsync([
        "node",
        "cli",
        "image",
        ...args,
        "--visibility",
        "public",
      ]),
    ).rejects.toThrow("process.exit called");
    expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
      "--visibility is only available for direct built-in generation",
    );
    expect(mockConsoleLog).not.toHaveBeenCalled();
  });

  it("should generate an image and print the /f file URL", async () => {
    let capturedBody: unknown;
    server.use(
      http.post(IMAGE_URL, async ({ request }) => {
        expect(request.headers.get("authorization")).toBe("Bearer test-token");
        expect(request.headers.get("content-type")).toBe("application/json");
        capturedBody = await request.json();

        return acceptImage();
      }),
      completeImage({
        ...IMAGE_RESULT,
        imageSize: "1024x1024",
        quality: "auto",
        background: "opaque",
        outputFormat: "webp",
        outputCompression: 50,
        moderation: "low",
      }),
    );

    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--raw-prompt",
      "A watercolor fox",
      "--quality",
      "auto",
      "--background",
      "opaque",
      "--format",
      "webp",
      "--compression",
      "50",
      "--moderation",
      "low",
      "--wait",
    ]);

    expect(capturedBody).toEqual({
      prompt: "A watercolor fox",
      quality: "auto",
      background: "opaque",
      outputFormat: "webp",
      outputCompression: 50,
      moderation: "low",
      safetyTolerance: "4",
    });
    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    expect(stdout).toContain(`Image generated: ${IMAGE_RESULT.url}`);
    expect(stdout).toContain(`File: ${IMAGE_RESULT.filename}`);
    expect(stdout).toContain("Size: 1024x1024");
    expect(stdout).toContain("Quality: auto");
    expect(stdout).toContain("Format: webp");
    expect(stdout).toContain("Compression: 50");
    expect(stdout).toContain("Moderation: low");
    expect(stdout).toContain("Credits charged: 65");
    expect(stdout).toContain("Model: gpt-image-2");
    expect(stdout).toContain("Provider: fal");
    expect(stdout).toContain(
      `[${IMAGE_RESULT.filename}](<${IMAGE_RESULT.url}>)`,
    );
    expect(stdout).toContain(
      `\n\n![${IMAGE_RESULT.filename}](<${IMAGE_RESULT.url}>)\n\n`,
    );
    expect(stdout).toContain("creates two user-facing references");
  });

  it.each([
    { name: "outside a run", insideRun: false },
    { name: "inside a run", insideRun: true },
  ])(
    "should leave model and size to the server $name",
    async ({ insideRun }) => {
      vi.stubEnv("OKOU_TOKEN", insideRun ? buildRunToken() : "test-token");
      let capturedBody: unknown;
      server.use(
        http.post(IMAGE_URL, async ({ request }) => {
          capturedBody = await request.json();
          return acceptImage();
        }),
      );

      await generateCommand.parseAsync([
        "node",
        "cli",
        "image",
        "--raw-prompt",
        "Server-selected model",
      ]);

      expect(capturedBody).toEqual({
        prompt: "Server-selected model",
        quality: "medium",
        background: "auto",
        outputFormat: "png",
        moderation: "auto",
        safetyTolerance: "4",
      });
    },
  );

  it("should send an explicit size", async () => {
    let capturedBody: unknown;
    server.use(
      http.post(IMAGE_URL, async ({ request }) => {
        capturedBody = await request.json();
        return acceptImage();
      }),
    );

    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--raw-prompt",
      "Explicit size",
      "--size",
      "1536x1024",
    ]);

    expect(capturedBody).toEqual({
      prompt: "Explicit size",
      size: "1536x1024",
      quality: "medium",
      background: "auto",
      outputFormat: "png",
      moderation: "auto",
      safetyTolerance: "4",
    });
  });

  it("should surface the CDN embed URL when it differs from the file URL", async () => {
    const embedUrl =
      "https://cdn.vm7.io/cdn-cgi/image/fit=scale-down,format=auto,quality=85,metadata=none/artifacts/abc.png";
    server.use(
      http.post(IMAGE_URL, () => {
        return acceptImage();
      }),
      completeImage({ ...IMAGE_RESULT, embedUrl }),
    );

    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--raw-prompt",
      "A watercolor fox",
      "--wait",
    ]);

    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    expect(stdout).toContain(`Image generated: ${IMAGE_RESULT.url}`);
    expect(stdout).toContain(`Embed this URL in HTML: ${embedUrl}`);
    expect(stdout).toContain(
      `[${IMAGE_RESULT.filename}](<${IMAGE_RESULT.url}>)`,
    );
    expect(stdout).toContain(
      `${embedUrl} is for embedding the image in authored HTML`,
    );
  });

  it("should omit the embed line when the API does not return one", async () => {
    server.use(
      http.post(IMAGE_URL, () => {
        return acceptImage();
      }),
      completeImage(IMAGE_RESULT),
    );

    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--raw-prompt",
      "A watercolor fox",
      "--wait",
    ]);

    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    expect(stdout).toContain(`Image generated: ${IMAGE_RESULT.url}`);
    expect(stdout).not.toContain("Embed this URL in HTML");
  });

  it("should print the complete image result as one JSON object", async () => {
    server.use(
      http.post(IMAGE_URL, () => {
        return acceptImage();
      }),
      completeImage(IMAGE_RESULT),
    );

    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--raw-prompt",
      "A watercolor fox",
      "--json",
      "--wait",
    ]);

    expect(mockConsoleLog.mock.calls).toHaveLength(1);
    expect(JSON.parse(String(mockConsoleLog.mock.calls[0]?.[0]))).toEqual({
      ...IMAGE_RESULT,
      inlineMarkdownLink: `[${IMAGE_RESULT.filename}](<${IMAGE_RESULT.url}>)`,
      previewMarkdownBlock: `![${IMAGE_RESULT.filename}](<${IMAGE_RESULT.url}>)`,
      artifactPresentationContext: expect.stringContaining(
        "outside code fences",
      ),
    });
  });

  it("escapes the artifact label in the Markdown presentation fields", async () => {
    vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
    const url = "https://app.okou.ai/artifacts/abcxyz1234.png#detail";
    const filename = String.raw`Launch [v2]\image.png`;
    const label = String.raw`Launch \[v2\]\\image.png`;
    server.use(
      http.post(IMAGE_URL, () => {
        return acceptImage();
      }),
      completeImage({ ...IMAGE_RESULT, filename, url }),
    );

    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--raw-prompt",
      "A product image",
      "--json",
      "--wait",
    ]);

    expect(JSON.parse(String(mockConsoleLog.mock.calls[0]?.[0]))).toMatchObject(
      {
        filename,
        url,
        inlineMarkdownLink: `[${label}](<${url}>)`,
        previewMarkdownBlock: `![${label}](<${url}>)`,
        artifactPresentationContext: expect.stringContaining(
          "own Markdown paragraph",
        ),
      },
    );
  });

  it.each([
    ["provider listing", ["image", "--json"]],
    ["connector guidance", ["image", "--provider", "replicate", "--json"]],
    [
      "prompt compilation",
      [
        "image",
        "--style",
        "image-style:ink-storefront",
        "--prompt",
        "A florist named Luna Floral",
        "--compile",
        "--json",
      ],
    ],
  ])("should reject JSON output for %s", async (_mode, args) => {
    await expect(async () => {
      await generateCommand.parseAsync(["node", "cli", ...args]);
    }).rejects.toThrow("process.exit called");

    expect(mockConsoleError).toHaveBeenCalledWith(
      expect.stringContaining(
        "--json is only available for direct built-in generation",
      ),
    );
    expect(mockConsoleLog).not.toHaveBeenCalled();
  });

  it("should pass fal model controls to the image API", async () => {
    let capturedBody: unknown;
    server.use(
      http.post(IMAGE_URL, async ({ request }) => {
        capturedBody = await request.json();

        return acceptImage();
      }),
      completeImage({
        ...IMAGE_RESULT,
        model: "fal-ai/flux-pro/v1.1",
        provider: "fal",
        quality: "model-default",
        billingCategory: "output_megapixel",
        billingQuantity: 2,
        safetyTolerance: "5",
        seed: 123,
      }),
    );

    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--raw-prompt",
      "A product hero shot",
      "--format",
      "jpeg",
      "--seed",
      "123",
      "--safety-tolerance",
      "5",
      "--enhance-prompt",
      "--wait",
    ]);

    expect(capturedBody).toEqual({
      prompt: "A product hero shot",
      quality: "medium",
      background: "auto",
      outputFormat: "jpeg",
      moderation: "auto",
      seed: 123,
      safetyTolerance: "5",
      enhancePrompt: true,
    });
    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    expect(stdout).toContain("Safety tolerance: 5");
    expect(stdout).toContain("Seed: 123");
    expect(stdout).toContain("Model: fal-ai/flux-pro/v1.1");
    expect(stdout).toContain("Provider: fal");
  });

  it("should pass image-to-image controls to the image API", async () => {
    let capturedBody: unknown;
    server.use(
      http.post(IMAGE_URL, async ({ request }) => {
        capturedBody = await request.json();

        return acceptImage();
      }),
      completeImage({
        ...IMAGE_RESULT,
        model: "fal-ai/flux-pro/v1.1",
        provider: "fal",
        outputFormat: "jpeg",
        sourceImageUrls: ["https://example.com/mockup.png"],
        imagePromptStrength: 0.2,
      }),
    );

    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--compiled-prompt",
      "Turn this mockup into a polished product shot",
      "--image-url",
      "https://example.com/mockup.png",
      "--image-prompt-strength",
      "0.2",
      "--format",
      "jpeg",
      "--wait",
    ]);

    expect(capturedBody).toEqual({
      prompt: "Turn this mockup into a polished product shot",
      quality: "medium",
      background: "auto",
      outputFormat: "jpeg",
      moderation: "auto",
      safetyTolerance: "4",
      imageUrls: ["https://example.com/mockup.png"],
      imagePromptStrength: 0.2,
    });
    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    expect(stdout).toContain("Model: fal-ai/flux-pro/v1.1");
    expect(stdout).toContain("Provider: fal");
  });

  it("should pass Nano Banana 2 edit controls to the image API", async () => {
    let capturedBody: unknown;
    server.use(
      http.post(IMAGE_URL, async ({ request }) => {
        capturedBody = await request.json();

        return acceptImage();
      }),
      completeImage({
        ...IMAGE_RESULT,
        model: "fal-ai/nano-banana-2",
        provider: "fal",
        outputFormat: "webp",
        sourceImageUrls: [
          "https://example.com/reference-1.png",
          "https://example.com/reference-2.png",
        ],
      }),
    );

    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--compiled-prompt",
      "Combine these references into a campaign image",
      "--image-url",
      "https://example.com/reference-1.png",
      "--image-url",
      "https://example.com/reference-2.png",
      "--format",
      "webp",
      "--seed",
      "456",
      "--safety-tolerance",
      "5",
      "--wait",
    ]);

    expect(capturedBody).toEqual({
      prompt: "Combine these references into a campaign image",
      quality: "medium",
      background: "auto",
      outputFormat: "webp",
      moderation: "auto",
      seed: 456,
      safetyTolerance: "5",
      imageUrls: [
        "https://example.com/reference-1.png",
        "https://example.com/reference-2.png",
      ],
    });
    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    expect(stdout).toContain("Model: fal-ai/nano-banana-2");
    expect(stdout).toContain("Provider: fal");
  });

  it("should print styled image prompt compilation instructions with --style and --compile", async () => {
    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--style",
      "image-style:ink-storefront",
      "--prompt",
      "A florist named Luna Floral",
      "--compile",
    ]);

    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    expect(stdout).toContain(
      "# Okou generate image prompt compile image-style:ink-storefront",
    );
    expect(stdout).toContain("image prompt-compilation packet");
    expect(stdout).toContain("## Selected Image Style");
    expect(stdout).toContain("image-style:ink-storefront");
    expect(stdout).toContain("Single-color hand-drawn ink fineliner");
    expect(stdout).not.toContain("portrait 1024x1536");
    expect(stdout).toContain("## Style Source");
    expect(stdout).toContain("okou-ai/okou-skills");
    expect(stdout).toContain("ink-storefront");
    expect(stdout).toContain("## Prompt Compiler Task");
    expect(stdout).toContain("If unavailable, stop without generating");
    expect(stdout).toContain("references, examples, and templates");
    expect(stdout).toContain(
      "Return only the compiled prompt text when preparing the next command",
    );
    expect(stdout).toContain("## Artifact Output Model");
    expect(stdout).toContain("## Requested Parameters");
    expect(stdout.indexOf("## Prompt Compiler Task")).toBeLessThan(
      stdout.indexOf("## Artifact Output Model"),
    );
    expect(stdout.indexOf("## Artifact Output Model")).toBeLessThan(
      stdout.indexOf("## Requested Parameters"),
    );
    expect(stdout).toContain(
      "Image model if direct image generation is used: the user's Settings › Built-in tools image model (default gpt-image-2)",
    );
    expect(stdout).toContain(
      "Requested size: model default (1024x1024, or auto with --image-url)",
    );
    expect(stdout).toContain("Source image URLs: none");
    expect(stdout).toContain("## Image Authoring Rules");
    expect(stdout).toContain("CLI fallback values last");
    expect(stdout).toContain(
      "`--background` accepts only `auto`, `opaque`, or `transparent`",
    );
    expect(stdout).toContain("--compiled-prompt");
  });

  it("should report an explicit size in style compilation", async () => {
    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--style",
      "image-style:ink-storefront",
      "--prompt",
      "A florist named Luna Floral",
      "--compile",
      "--size",
      "1024x1536",
    ]);

    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    expect(stdout).toContain("Requested size: 1024x1536");
    expect(stdout).toContain(
      "Image model if direct image generation is used: the user's Settings › Built-in tools image model",
    );
  });

  it.each([
    "ink-storefront",
    "emboss-deboss",
    "swiss-modernism-poster",
    "bauhaus-poster",
    "brutalist-design-poster",
    "risograph-poster",
    "art-deco-poster",
    "mid-century-modern-poster",
    "punk-collage-poster",
    "pop-art-poster",
    "japanese-minimalism-poster",
    "ukiyo-e-poster",
    "surrealism-poster",
    "dark-gothic-poster",
    "kinetic-type-poster",
    "cyanotype-poster",
    "exploded-view",
    "technical-blueprint",
    "wireframe-3d",
    "cutaway-view",
    "flow-visualization",
    "point-cloud",
    "clay-render",
    "x-ray-view",
    "parametric-design",
    "low-poly",
    "voxel-art",
    "topographic-map",
    "precision-minimalism",
    "functional-design",
    "glassmorphism",
    "cyber-minimalism",
    "screen-print",
    "liquid-metal",
    "anodized-aluminium",
    "brushed-metal",
    "glazed-ceramic",
    "translucent-resin",
    "fluted-glass",
    "soft-textile",
    "carbon-fiber",
    "natural-wood",
    "grained-leather",
    "frosted-glass",
    "silk-satin",
    "pearlescent-finish",
    "embossed-paper",
  ])("prints an R2-backed style packet for %s", async (slug) => {
    await generateCommand.parseAsync([
      "node",
      "cli",
      "image",
      "--style",
      `image-style:${slug}`,
      "--style-source",
      "r2",
      "--prompt",
      "A florist named Luna Floral",
      "--compile",
    ]);

    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    expect(stdout).toContain(`Registry resource: \`image-style:${slug}\``);
    expect(stdout).toContain(
      `okou resource pull image-style:${slug} --dir ./generated/resources`,
    );
    expect(stdout).toContain(
      `./generated/resources/illustration-template/${slug}`,
    );
  });

  it("should fail with mode guidance when no image prompt mode is selected", async () => {
    await expect(async () => {
      await generateCommand.parseAsync([
        "node",
        "cli",
        "image",
        "--prompt",
        "Anything",
      ]);
    }).rejects.toThrow("process.exit called");

    const stderr = mockConsoleError.mock.calls.flat().join("\n");
    expect(stderr).toContain("Choose one image prompt mode");
    expect(stderr).toContain("--compiled-prompt");
    expect(stderr).toContain("--raw-prompt");
    expect(stderr).toContain("image-style:notion-illustration");
    expect(stderr).toContain("image-style:vm0-illustration");
  });

  it("should reject compile mode without a prompt", async () => {
    await expect(async () => {
      await generateCommand.parseAsync([
        "node",
        "cli",
        "image",
        "--style",
        "image-style:notion-illustration",
        "--compile",
      ]);
    }).rejects.toThrow("process.exit called");

    const stderr = mockConsoleError.mock.calls.flat().join("\n");
    expect(stderr).toContain(
      "--compile requires --prompt <text> or piped stdin",
    );
  });

  it("should fail with style listing when --style id is unknown", async () => {
    await expect(async () => {
      await generateCommand.parseAsync([
        "node",
        "cli",
        "image",
        "--style",
        "image-style:does-not-exist",
        "--prompt",
        "Anything",
        "--compile",
      ]);
    }).rejects.toThrow("process.exit called");

    const stderr = mockConsoleError.mock.calls.flat().join("\n");
    expect(stderr).toContain("Unknown image style: image-style:does-not-exist");
    expect(stderr).toContain("image-style:notion-illustration");
  });

  it("should reject --style without --compile", async () => {
    await expect(async () => {
      await generateCommand.parseAsync([
        "node",
        "cli",
        "image",
        "--style",
        "image-style:notion-illustration",
        "--prompt",
        "Anything",
      ]);
    }).rejects.toThrow("process.exit called");

    const stderr = mockConsoleError.mock.calls.flat().join("\n");
    expect(stderr).toContain("--style can only be used with --compile");
  });

  it("observes legacy worker-managed jobs without requesting client reconciliation", async () => {
    const calls: string[] = [];
    server.use(
      http.post(IMAGE_URL, () => {
        calls.push("submit");
        return HttpResponse.json(
          {
            generationId: IMAGE_GENERATION_ID,
            type: "image",
            status: "queued",
            realtime: {},
          },
          { status: 202 },
        );
      }),
      http.post(`${IMAGE_STATUS_URL}/reconcile`, () => {
        calls.push("unexpected-refresh");
        return HttpResponse.json(
          { error: { message: "Not requested by this job" } },
          { status: 400 },
        );
      }),
      http.get(IMAGE_STATUS_URL, () => {
        calls.push("get");
        return HttpResponse.json({
          generationId: IMAGE_GENERATION_ID,
          type: "image",
          status: "completed",
          result: IMAGE_RESULT,
        });
      }),
    );
    await generateCommand.parseAsync([
      "node",
      "okou",
      "image",
      "--raw-prompt",
      "A fox",
      "--wait",
      "--json",
    ]);
    expect(calls).toEqual(["submit", "get"]);
    expect(
      JSON.parse(mockConsoleLog.mock.calls.flat().join("\n")),
    ).toMatchObject(IMAGE_RESULT);
  });

  it("returns a durable job receipt without waiting for completion", async () => {
    const receipt = {
      generationId: IMAGE_GENERATION_ID,
      type: "image",
      status: "queued",
      clientReconciliation: true,
      realtime: {
        channelName: "user:user-1",
        eventName: "completed",
        tokenRequest: { mac: "private-realtime-signature" },
      },
    };
    let submissions = 0;
    let refreshes = 0;
    let queries = 0;
    server.use(
      http.post(IMAGE_URL, () => {
        submissions++;
        return HttpResponse.json(receipt, { status: 202 });
      }),
      http.post(`${IMAGE_STATUS_URL}/reconcile`, () => {
        refreshes++;
        return HttpResponse.json({
          generationId: IMAGE_GENERATION_ID,
          status: "running",
          type: "image",
        });
      }),
      http.get(IMAGE_STATUS_URL, () => {
        queries++;
        return HttpResponse.json({});
      }),
    );
    await generateCommand.parseAsync([
      "node",
      "okou",
      "image",
      "--raw-prompt",
      "A watercolor fox",
      "--json",
    ]);
    expect(JSON.parse(mockConsoleLog.mock.calls.flat().join("\n"))).toEqual({
      generationId: IMAGE_GENERATION_ID,
      type: "image",
      status: "queued",
    });
    expect(mockConsoleLog.mock.calls.flat().join("\n")).not.toContain(
      "private-realtime-signature",
    );
    expect(submissions).toBe(1);
    expect(refreshes).toBe(0);
    expect(queries).toBe(0);
  });

  it.each([
    ["refresh", 60_000],
    ["query", 60_000],
    ["refresh", 15 * 60 * 1000],
    ["query", 15 * 60 * 1000],
  ] as const)(
    "bounds and cancels a stalled %s request at %i ms without losing the receipt",
    async (phase, deadlineMs) => {
      const deadline = new AbortController();
      const realTimeout = AbortSignal.timeout;
      const timeout = vi
        .spyOn(AbortSignal, "timeout")
        .mockImplementation((ms) => {
          return ms === deadlineMs ? deadline.signal : realTimeout(ms);
        });
      const started = deferred<void>();
      const aborted = deferred<void>();
      let submissions = 0;
      let refreshes = 0;
      let queries = 0;
      async function stall(request: Request): Promise<Response> {
        request.signal.addEventListener(
          "abort",
          () => {
            aborted.resolve();
          },
          { once: true },
        );
        started.resolve();
        await aborted.promise;
        return new HttpResponse(null, { status: 503 });
      }
      server.use(
        http.post(IMAGE_URL, () => {
          submissions++;
          return HttpResponse.json(
            {
              generationId: IMAGE_GENERATION_ID,
              type: "image",
              status: "queued",
              clientReconciliation: true,
              realtime: {},
            },
            { status: 202 },
          );
        }),
        http.post(`${IMAGE_STATUS_URL}/reconcile`, ({ request }) => {
          refreshes++;
          return phase === "refresh"
            ? stall(request)
            : HttpResponse.json({
                generationId: IMAGE_GENERATION_ID,
                status: "running",
                type: "image",
              });
        }),
        http.get(IMAGE_STATUS_URL, ({ request }) => {
          queries++;
          return stall(request);
        }),
      );
      try {
        const finished = expect(
          generateCommand.parseAsync([
            "node",
            "okou",
            "image",
            "--raw-prompt",
            "A fox",
            "--wait",
          ]),
        ).rejects.toThrow("process.exit called");
        await started.promise;
        expect(timeout).toHaveBeenCalledWith(15 * 60 * 1000);
        expect(timeout).toHaveBeenCalledWith(60_000);
        deadline.abort(new DOMException("Request timed out", "TimeoutError"));
        await finished;
        await aborted.promise;
        expect(submissions).toBe(1);
        expect(refreshes).toBe(1);
        expect(queries).toBe(phase === "query" ? 1 : 0);
        expect(mockConsoleLog).not.toHaveBeenCalled();
        const stderr = mockConsoleError.mock.calls.flat().join("\n");
        expect(stderr).toContain(
          `okou generate get ${IMAGE_GENERATION_ID} --refresh --json`,
        );
        expect(stderr).toContain("do not submit another job");
        expect(stderr).toContain("504");
      } finally {
        timeout.mockRestore();
      }
    },
  );

  it("does not retry refresh failures or submit a replacement while waiting", async () => {
    let submissions = 0;
    let refreshes = 0;
    let queries = 0;
    server.use(
      http.post(IMAGE_URL, () => {
        submissions++;
        return HttpResponse.json(
          {
            generationId: IMAGE_GENERATION_ID,
            type: "image",
            status: "queued",
            clientReconciliation: true,
            realtime: {},
          },
          { status: 202 },
        );
      }),
      http.post(`${IMAGE_STATUS_URL}/reconcile`, () => {
        refreshes++;
        return HttpResponse.json(
          { error: { message: "Refresh unavailable" } },
          { status: 503 },
        );
      }),
      http.get(IMAGE_STATUS_URL, () => {
        queries++;
        return HttpResponse.json({});
      }),
    );
    await expect(
      generateCommand.parseAsync([
        "node",
        "okou",
        "image",
        "--raw-prompt",
        "A fox",
        "--wait",
      ]),
    ).rejects.toThrow("process.exit called");
    expect(submissions).toBe(1);
    expect(refreshes).toBe(1);
    expect(queries).toBe(0);
    expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
      "Refresh unavailable",
    );
  });

  it.each([IMAGE_RESULT.url, "https://app.okou.ai/artifacts/abcxyz1234.png"])(
    "reconciles an async generation and delivers the final artifact for %s",
    async (url) => {
      vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
      const expectedUrl = url;
      let statusRequested = false;
      let submissions = 0;
      let reconciliations = 0;
      server.use(
        http.post(`${IMAGE_STATUS_URL}/reconcile`, ({ request }) => {
          expect(request.headers.get("authorization")).toBe(
            "Bearer test-token",
          );
          reconciliations++;
          return HttpResponse.json({
            generationId: IMAGE_GENERATION_ID,
            status: "running",
            type: "image",
          });
        }),
        http.post(IMAGE_URL, () => {
          submissions++;
          return HttpResponse.json(
            {
              generationId: IMAGE_GENERATION_ID,
              type: "image",
              status: "queued",
              clientReconciliation: true,
              realtime: {
                channelName: "user:user-1",
                eventName: `built-in-generation:${IMAGE_GENERATION_ID}`,
                tokenRequest: {
                  keyName: "test-key",
                  timestamp: 1_700_000_000_000,
                  capability: '{"user:user-1":["subscribe"]}',
                  clientId: "user-1",
                  nonce: "test-nonce",
                  mac: "test-mac",
                },
              },
            },
            { status: 202 },
          );
        }),
        http.get(IMAGE_STATUS_URL, ({ request }) => {
          statusRequested = true;
          expect(reconciliations).toBe(1);
          expect(request.headers.get("authorization")).toBe(
            "Bearer test-token",
          );
          return HttpResponse.json({
            generationId: IMAGE_GENERATION_ID,
            type: "image",
            status: "completed",
            result: { ...IMAGE_RESULT, url },
            createdAt: "2026-05-15T00:00:00.000Z",
            startedAt: "2026-05-15T00:00:01.000Z",
            completedAt: "2026-05-15T00:00:02.000Z",
          });
        }),
      );

      await generateCommand.parseAsync([
        "node",
        "cli",
        "image",
        "--raw-prompt",
        "Async please",
        "--wait",
      ]);

      const stdout = mockConsoleLog.mock.calls.flat().join("\n");
      expect(statusRequested).toBe(true);
      expect(submissions).toBe(1);
      expect(reconciliations).toBe(1);
      expect(stdout).toContain(`Image generated: ${expectedUrl}`);
      expect(stdout).toContain(`![${IMAGE_RESULT.filename}](<${expectedUrl}>)`);
    },
  );

  it("polls the same job to completion when realtime is unavailable", async () => {
    let submissions = 0;
    let refreshes = 0;
    let queries = 0;
    server.use(
      http.post(IMAGE_URL, () => {
        submissions++;
        return HttpResponse.json(
          {
            generationId: IMAGE_GENERATION_ID,
            type: "image",
            status: "queued",
            clientReconciliation: true,
            realtime: {
              channelName: "user:user-1",
              eventName: `built-in-generation:${IMAGE_GENERATION_ID}`,
              tokenRequest: { keyName: "test.key" },
            },
          },
          { status: 202 },
        );
      }),
      http.post(
        "https://main.realtime.ably.net/keys/test.key/requestToken",
        () => {
          return new HttpResponse(null, { status: 503 });
        },
      ),
      http.post(`${IMAGE_STATUS_URL}/reconcile`, async ({ request }) => {
        expect(await request.json()).toEqual({});
        refreshes++;
        return HttpResponse.json({
          generationId: IMAGE_GENERATION_ID,
          status: refreshes > 1 ? "completed" : "running",
          type: "image",
        });
      }),
      http.get(IMAGE_STATUS_URL, () => {
        queries++;
        expect(refreshes).toBe(queries);
        return HttpResponse.json({
          generationId: IMAGE_GENERATION_ID,
          type: "image",
          status: refreshes > 1 ? "completed" : "running",
          ...(refreshes > 1 ? { result: IMAGE_RESULT } : {}),
        });
      }),
    );
    await generateCommand.parseAsync([
      "node",
      "okou",
      "image",
      "--raw-prompt",
      "A fox",
      "--wait",
      "--json",
    ]);
    expect(submissions).toBe(1);
    expect(refreshes).toBe(2);
    expect(queries).toBe(2);
    expect(
      JSON.parse(mockConsoleLog.mock.calls.flat().join("\n")),
    ).toMatchObject({
      ...IMAGE_RESULT,
      previewMarkdownBlock: `![${IMAGE_RESULT.filename}](<${IMAGE_RESULT.url}>)`,
    });
  });

  it("prints a completed image while cancelling unfinished token redemption", async () => {
    const started = deferred<void>();
    const aborted = deferred<void>();
    let reads = 0;
    server.use(
      http.post(
        "https://main.realtime.ably.net/keys/test.key/requestToken",
        async ({ request }) => {
          request.signal.addEventListener(
            "abort",
            () => {
              return aborted.resolve();
            },
            {
              once: true,
            },
          );
          started.resolve();
          await aborted.promise;
          return new HttpResponse(null, { status: 503 });
        },
      ),
      http.post(IMAGE_URL, () => {
        return HttpResponse.json(
          {
            generationId: IMAGE_GENERATION_ID,
            type: "image",
            status: "queued",
            clientReconciliation: true,
            realtime: {
              channelName: "user:user-1",
              eventName: `built-in-generation:${IMAGE_GENERATION_ID}`,
              tokenRequest: {
                keyName: "test.key",
                timestamp: 1,
                capability: '{"user:user-1":["subscribe"]}',
                nonce: "nonce",
                mac: "mac",
              },
            },
          },
          { status: 202 },
        );
      }),
      http.get(IMAGE_STATUS_URL, async () => {
        const complete = ++reads > 1;
        if (complete) await started.promise;
        return HttpResponse.json({
          generationId: IMAGE_GENERATION_ID,
          type: "image",
          status: complete ? "completed" : "running",
          ...(complete ? { result: IMAGE_RESULT } : {}),
          createdAt: "2026-10-12T00:00:00Z",
          startedAt: "2026-10-12T00:00:01Z",
          completedAt: complete ? "2026-10-12T00:00:02Z" : null,
        });
      }),
    );
    await generateCommand.parseAsync([
      "node",
      "okou",
      "image",
      "--raw-prompt",
      "A watercolor fox",
      "--wait",
    ]);
    await aborted.promise;
    expect(mockConsoleLog.mock.calls.flat().join("\n")).toContain(
      `Image generated: ${IMAGE_RESULT.url}`,
    );
  });

  it("uses the shared notification transport for a pending image and closes it after printing the result", async () => {
    const pendingRead = deferred<void>();
    let complete = false;
    let reads = 0;
    server.use(
      http.post(IMAGE_URL, () => {
        return HttpResponse.json(
          {
            generationId: IMAGE_GENERATION_ID,
            type: "image",
            status: "queued",
            clientReconciliation: true,
            realtime: {
              channelName: "user:user-1",
              eventName: `built-in-generation:${IMAGE_GENERATION_ID}`,
              tokenRequest: {
                keyName: "test.key",
                timestamp: 1,
                capability: '{"user:user-1":["subscribe"]}',
                nonce: "nonce",
                mac: "mac",
              },
            },
          },
          { status: 202 },
        );
      }),
      http.get(IMAGE_STATUS_URL, () => {
        if (++reads === 2) pendingRead.resolve();
        return HttpResponse.json({
          generationId: IMAGE_GENERATION_ID,
          type: "image",
          status: complete ? "completed" : "running",
          ...(complete ? { result: IMAGE_RESULT } : {}),
          createdAt: "2026-10-10T00:00:00Z",
          startedAt: "2026-10-10T00:00:01Z",
          completedAt: complete ? "2026-10-10T00:00:02Z" : null,
        });
      }),
    );
    const running = generateCommand.parseAsync([
      "node",
      "okou",
      "image",
      "--raw-prompt",
      "A watercolor fox",
      "--wait",
    ]);
    const client = await ablyRealtimeFake.created.promise;
    await pendingRead.promise;
    complete = true;
    client.publish();
    await running;
    expect(mockConsoleLog.mock.calls.flat().join("\n")).toContain(
      `Image generated: ${IMAGE_RESULT.url}`,
    );
    expect(client.closed).toBe(true);
  });

  it("should explain an async output safety block with manual retry guidance", async () => {
    let statusRequested = false;
    server.use(
      http.post(IMAGE_URL, () => {
        return HttpResponse.json(
          {
            generationId: IMAGE_GENERATION_ID,
            type: "image",
            status: "queued",
            clientReconciliation: true,
            realtime: {
              channelName: "user:user-1",
              eventName: `built-in-generation:${IMAGE_GENERATION_ID}`,
              tokenRequest: {
                keyName: "test-key",
                timestamp: 1_700_000_000_000,
                capability: '{"user:user-1":["subscribe"]}',
                clientId: "user-1",
                nonce: "test-nonce",
                mac: "test-mac",
              },
            },
          },
          { status: 202 },
        );
      }),
      http.get(IMAGE_STATUS_URL, () => {
        statusRequested = true;
        return HttpResponse.json({
          generationId: IMAGE_GENERATION_ID,
          type: "image",
          status: "failed",
          error: {
            message: "The generated image was blocked by the safety filter.",
            code: "GENERATION_OUTPUT_SAFETY_BLOCKED",
          },
          createdAt: "2026-05-15T00:00:00.000Z",
          startedAt: "2026-05-15T00:00:01.000Z",
          completedAt: "2026-05-15T00:00:02.000Z",
        });
      }),
    );

    await expect(async () => {
      await generateCommand.parseAsync([
        "node",
        "cli",
        "image",
        "--raw-prompt",
        "A safe landscape",
        "--wait",
      ]);
    }).rejects.toThrow("process.exit called");

    expect(statusRequested).toBe(true);
    const stderr = mockConsoleError.mock.calls.flat().join("\n");
    expect(stderr).toContain("Generated image blocked");
    expect(stderr).toContain(
      "Try again once. If it is blocked again, change the prompt or reference image before retrying.",
    );
    expect(stderr).not.toContain("Generation failed");
    expect(stderr).not.toContain("500");
  });

  it.each([
    {
      caseName: "input safety rejection",
      code: "GENERATION_INPUT_SAFETY_REJECTED",
      message:
        "The prompt or reference image was blocked by the safety filter.",
      title: "Image request blocked",
      guidance:
        "Change the prompt or reference image before trying again. Retrying the unchanged request is unlikely to help.",
    },
    {
      caseName: "unreachable input image",
      code: "GENERATION_INPUT_MEDIA_UNREACHABLE",
      message:
        "An input image could not be downloaded by the generation provider.",
      title: "Input image unavailable",
      guidance:
        "Use a public URL that returns the image directly without authentication or a browser challenge, then try again.",
    },
    {
      caseName: "invalid input image",
      code: "GENERATION_INPUT_MEDIA_INVALID",
      message: "An input image could not be read by the generation provider.",
      title: "Input image invalid",
      guidance:
        "Replace or re-encode the image in a supported format, then try again.",
    },
    {
      caseName: "invalid generation parameters",
      code: "GENERATION_INVALID_PARAMETERS",
      message: "The image generation request contains invalid parameters.",
      title: "Invalid image generation options",
      guidance: "Correct the image generation parameters before trying again.",
    },
    {
      caseName: "unavailable generation provider",
      code: "GENERATION_PROVIDER_UNAVAILABLE",
      message: "The image generation provider is temporarily unavailable.",
      title: "Image provider unavailable",
      guidance:
        "The image generation provider is temporarily unavailable. Please try again shortly.",
    },
  ])(
    "should explain an async $caseName with actionable guidance",
    async ({ code, message, title, guidance }) => {
      server.use(
        http.post(IMAGE_URL, () => {
          return HttpResponse.json(
            {
              generationId: IMAGE_GENERATION_ID,
              type: "image",
              status: "queued",
              clientReconciliation: true,
              realtime: {
                channelName: "user:user-1",
                eventName: `built-in-generation:${IMAGE_GENERATION_ID}`,
                tokenRequest: {
                  keyName: "test-key",
                  timestamp: 1_700_000_000_000,
                  capability: '{"user:user-1":["subscribe"]}',
                  clientId: "user-1",
                  nonce: "test-nonce",
                  mac: "test-mac",
                },
              },
            },
            { status: 202 },
          );
        }),
        http.get(IMAGE_STATUS_URL, () => {
          return HttpResponse.json({
            generationId: IMAGE_GENERATION_ID,
            type: "image",
            status: "failed",
            error: { message, code },
            createdAt: "2026-05-15T00:00:00.000Z",
            startedAt: "2026-05-15T00:00:01.000Z",
            completedAt: "2026-05-15T00:00:02.000Z",
          });
        }),
      );

      await expect(async () => {
        await generateCommand.parseAsync([
          "node",
          "cli",
          "image",
          "--raw-prompt",
          "A safe landscape",
          "--wait",
        ]);
      }).rejects.toThrow("process.exit called");

      const stderr = mockConsoleError.mock.calls.flat().join("\n");
      expect(stderr).toContain(title);
      expect(stderr).toContain(guidance);
      expect(stderr).not.toContain("Generation failed");
      expect(stderr).not.toContain("Unexpected status code");
    },
  );

  it("should describe image generation model capabilities in help", () => {
    let helpOutput = "";
    imageCommand.configureOutput({
      writeOut: (str: string) => {
        helpOutput += str;
      },
    });

    imageCommand.outputHelp();
    const normalizedHelpOutput = helpOutput.replace(/\s+/g, " ");

    expect(helpOutput).toContain("gpt-image-2");
    expect(helpOutput).toContain("gpt-image-2.5-flare");
    expect(helpOutput).toContain("gpt-image-2.5-sunburst");
    expect(normalizedHelpOutput).toContain("xhigh and max");
    expect(normalizedHelpOutput).toContain(
      "The image model is not a command option. Built-in generation uses the image model selected in Settings › Built-in tools, or gpt-image-2 when none is selected.",
    );
    expect(normalizedHelpOutput).toContain(
      "(default: 1024x1024, or auto with --image-url)",
    );
    expect(normalizedHelpOutput).toContain(
      "depends on the image model selected in Settings",
    );
    expect(helpOutput).toContain("flux-pro-1.1");
    expect(helpOutput).toContain("nano-banana-2");
    expect(helpOutput).toContain("3840x2160");
    expect(helpOutput).toContain("edges divisible by 16");
    expect(helpOutput).toContain("--compression <0-100>");
    expect(helpOutput).toContain("Moderation strictness: auto or low");
    expect(helpOutput).toContain(
      "Uses OpenAI and fal.ai for built-in image model execution",
    );
    expect(helpOutput).toContain("--seed");
    expect(helpOutput).toContain("--safety-tolerance");
    expect(helpOutput).toContain("--image-url");
    expect(helpOutput).toContain("--image-prompt-strength");
    expect(helpOutput).toContain("Nano Banana 2 models accept up to 14");
    expect(helpOutput).toContain("qwen-image-3");
    expect(helpOutput).toContain("nano-banana-2-lite");
    expect(helpOutput).toContain("flux-2-pro");
    expect(helpOutput).toContain("ideogram-4");
    expect(helpOutput).toContain("--style <id>");
    expect(helpOutput).toContain("--style-source <source>");
    expect(helpOutput).toContain("--compile");
    expect(helpOutput).toContain("--compiled-prompt");
    expect(helpOutput).toContain("--raw-prompt");

    expect(helpOutput).toContain("--json");

    expect(helpOutput).toContain("provider");
    expect(helpOutput).toContain("default");
    expect(helpOutput).toContain("Provider: 'built-in' to run Okou's pipeline");
    expect(helpOutput).toContain("not support transparent");
    expect(helpOutput).toContain("backgrounds");
    expect(helpOutput).toContain("Image-to-image");
    expect(helpOutput).toContain("Image Styles:");
    expect(helpOutput).toContain("image-style:notion-illustration");
    expect(helpOutput).toContain("Notion-editorial-style hand-drawn");
    expect(helpOutput).toContain("image-style:vm0-illustration");
    expect(helpOutput).toContain("Generate Okou in-app");
    expect(helpOutput).toContain("image-style:flat-poster");
    expect(helpOutput).toContain(
      "an optional short wordmark supplied by the user",
    );
    expect(helpOutput).toContain("omitted when none is supplied");
  });

  it("should surface API errors", async () => {
    server.use(
      http.post(IMAGE_URL, () => {
        return HttpResponse.json(
          {
            error: {
              message: "Not enough credits",
              code: "INSUFFICIENT_CREDITS",
            },
          },
          { status: 402 },
        );
      }),
    );

    await expect(async () => {
      await generateCommand.parseAsync([
        "node",
        "cli",
        "image",
        "--raw-prompt",
        "hello",
      ]);
    }).rejects.toThrow("process.exit called");

    expect(mockConsoleError).toHaveBeenCalledWith(
      expect.stringContaining("Credits depleted"),
    );
  });
});
