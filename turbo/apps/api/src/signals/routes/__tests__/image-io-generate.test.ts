import { readPersonalArtifacts } from "./helpers/personal-artifacts";
import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import { createHostBddApi } from "./helpers/api-bdd-host";
import {
  hostedTextFile,
  uploadHostedTextFiles,
} from "./helpers/api-bdd-host-files";
import { Buffer } from "node:buffer";
import { randomUUID } from "node:crypto";
import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import {
  builtInGenerationContract,
  type BuiltInGenerationResponse,
} from "@okouai/api-contracts/contracts/built-in-generation";
import {
  imageIoGenerateContract,
  imageIoGenerateResponseSchema,
  type ImageIoGenerateResponse,
} from "@okouai/api-contracts/contracts/image-io-generate";
import type { ImageModelId } from "@okouai/api-contracts/contracts/image-models";
import { usageRecordContract } from "@okouai/api-contracts/contracts/usage-record";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { http, HttpResponse } from "msw";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { createAppWithRoutes } from "../../../app-factory-core";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
import { mockEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { billingStatusRoutes } from "../billing-status";
import { builtInGenerationRoutes } from "../built-in-generation";
import { imageIoGenerateRoutes } from "../image-io-generate";
import { usageRecordRoutes } from "../usage-record";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { webhooksBuiltInGenerationRoutes } from "../webhooks-built-in-generations";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { mockClerkUsers } from "./helpers/clerk-users";
import { createImageRun } from "./helpers/public-image-run";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { purchaseToolCredits } from "./helpers/public-tool-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

const FAL_KEY = "test-fal-key";

const REALTIME_TOKEN_REQUEST = Object.freeze({
  keyName: "test-key",
  timestamp: 1_700_000_000_000,
  capability: '{"user:test-user":["subscribe"]}',
  clientId: "test-user",
  nonce: "test-nonce",
  mac: "test-mac",
});

interface CapturedFalRequest {
  readonly url: string;
  readonly pathname: string;
  readonly webhookUrl: string | null;
  readonly authorization: string | null;
  readonly body: Record<string, unknown>;
}

interface S3Tracker {
  readonly putKeys: string[];
  readonly headKeys: string[];
  readonly signedKeys: string[];
}

function signIn(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return headers;
}

function configureImageProviderEnv(): void {
  mockEnv("FAL_KEY", FAL_KEY);
  context.mocks.ably.createTokenRequest.mockResolvedValue(
    REALTIME_TOKEN_REQUEST,
  );
  context.mocks.ably.publish.mockResolvedValue(undefined);
}

function installStorageTracker(
  ownedPublicArtifacts: Readonly<Record<string, string>> = {},
): S3Tracker {
  const tracker: S3Tracker = {
    putKeys: [],
    headKeys: [],
    signedKeys: [],
  };
  context.mocks.s3.getSignedUrl.mockImplementation(
    (_client: unknown, command: unknown) => {
      const { input } = command as {
        readonly input: { readonly Bucket?: string; readonly Key?: string };
      };
      const key = input.Key ?? "";
      tracker.signedKeys.push(key);
      return Promise.resolve(
        `https://r2.signed.example.test/${input.Bucket ?? "bucket"}/${key}?X-Amz-Signature=test`,
      );
    },
  );
  context.mocks.s3.send.mockImplementation((command: unknown) => {
    const { constructor, input } = command as {
      readonly constructor: { readonly name: string };
      readonly input: { readonly Key?: string };
    };
    const key = input.Key ?? "";
    if (constructor.name === "PutObjectCommand") {
      tracker.putKeys.push(key);
      return Promise.resolve({ ETag: '"put"' });
    }
    if (constructor.name === "HeadObjectCommand") {
      tracker.headKeys.push(key);
      const ownerUserId = ownedPublicArtifacts[key];
      if (ownerUserId) {
        return Promise.resolve({
          ContentLength: 64,
          ContentType: "image/png",
          Metadata: { "user-id": encodeURIComponent(ownerUserId) },
        });
      }
      return Promise.reject(
        Object.assign(new Error(`Missing S3 key: ${key}`), {
          name: "NotFound",
          $metadata: { httpStatusCode: 404 },
        }),
      );
    }
    return Promise.resolve({});
  });
  return tracker;
}

async function setImageModel(
  actor: ApiTestUser,
  selectedImageModel: ImageModelId,
): Promise<void> {
  signIn(actor);
  await accept(
    setupApp({ context, routes: userModelPreferenceRoutes })(
      userModelPreferenceContract,
    ).updateImageModel({
      headers,
      body: { selectedImageModel },
    }),
    [200],
  );
}

async function setupAdmin(options: {
  readonly credits: number;
  readonly model: ImageModelId;
}): Promise<ApiTestUser> {
  configureImageProviderEnv();
  const admin = bdd.user({ orgRole: "org:admin" });
  mockClerkUsers(context, [{ id: admin.userId, createdAt: now() }]);
  if (options.credits > 0) {
    const subscription = await publicPlanLifecycle(
      context,
      admin,
      "pro",
      undefined,
      { stripeTransport: "http" },
    ).update("active");
    await purchaseToolCredits(context, admin, {
      credits: options.credits,
      customerId: subscription.customer,
      invoiceId: `in_credit_${randomUUID().slice(0, 8)}`,
      stripeTransport: "http",
    });
  }
  await setImageModel(admin, options.model);
  return admin;
}

async function setupQwenImage3() {
  const admin = await setupAdmin({
    credits: 1000,
    model: "alibaba/qwen-image-3/text-to-image",
  });
  await createAuthDeviceSupportApi(context).updateFeatureSwitches(admin, {
    qwenImage35: false,
  });
  return admin;
}

function setupNanoBanana3() {
  return setupAdmin({
    credits: 1000,
    model: "google/gemini-nano-banana-3",
  });
}

function generateClient(actor: ApiTestUser) {
  signIn(actor);
  return setupApp({ context, routes: imageIoGenerateRoutes })(
    imageIoGenerateContract,
  );
}

async function readGeneration(
  actor: ApiTestUser,
  generationId: string,
): Promise<BuiltInGenerationResponse> {
  signIn(actor);
  const response = await accept(
    setupApp({ context, routes: builtInGenerationRoutes })(
      builtInGenerationContract,
    ).get({
      headers,
      params: { generationId },
    }),
    [200],
  );
  return response.body;
}

async function readBalance(actor: ApiTestUser): Promise<number> {
  signIn(actor);
  const response = await accept(
    setupApp({ context, routes: billingStatusRoutes })(
      billingStatusContract,
    ).get({ headers }),
    [200],
  );
  return response.body.credits;
}

function parseCompletedResult(
  job: BuiltInGenerationResponse,
): ImageIoGenerateResponse {
  expect(job.status).toBe("completed");
  return imageIoGenerateResponseSchema.parse(job.result);
}

async function postFalWebhook(
  webhookUrl: string | null,
  body: Record<string, unknown>,
): Promise<void> {
  if (!webhookUrl) {
    throw new Error("Expected fal_webhook query parameter on Fal request");
  }
  const parsed = new URL(webhookUrl);
  const app = createAppWithRoutes({
    signal: context.signal,
    routes: webhooksBuiltInGenerationRoutes,
  });
  const response = await app.request(`${parsed.pathname}${parsed.search}`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(body),
  });
  expect(response.status).toBe(200);
}

function installFalSuccessFixture(options: {
  readonly endpointPath: string;
  readonly imageUrl: string;
  readonly contentType: string;
  readonly imageBytes?: Uint8Array;
  readonly billableUnits?: number;
  readonly requestId?: string;
}): {
  readonly requests: CapturedFalRequest[];
  readonly responseUrl: string;
  readonly requestId: string;
} {
  const requests: CapturedFalRequest[] = [];
  const requestId = options.requestId ?? `fal_req_${randomUUID().slice(0, 8)}`;
  const statusUrl = `https://queue.fal.run/${options.endpointPath}/requests/${requestId}/status`;
  const responseUrl = `https://queue.fal.run/${options.endpointPath}/requests/${requestId}`;
  const bytes = options.imageBytes ?? new Uint8Array([1, 2, 3, 4, 5, 6, 7, 8]);

  server.use(
    http.post(
      `https://queue.fal.run/${options.endpointPath}`,
      async ({ request }) => {
        const parsedUrl = new URL(request.url);
        const body = (await request.json()) as Record<string, unknown>;
        requests.push({
          url: request.url,
          pathname: parsedUrl.pathname,
          webhookUrl: parsedUrl.searchParams.get("fal_webhook"),
          authorization: request.headers.get("authorization"),
          body,
        });
        return HttpResponse.json({
          request_id: requestId,
          status_url: statusUrl,
          response_url: responseUrl,
        });
      },
    ),
    http.get(options.imageUrl, () => {
      return new HttpResponse(bytes, {
        status: 200,
        headers: { "content-type": options.contentType },
      });
    }),
    ...(options.billableUnits === undefined
      ? []
      : [
          http.get(responseUrl, ({ request }) => {
            expect(request.headers.get("authorization")).toBe(`Key ${FAL_KEY}`);
            return HttpResponse.json(
              { images: [{ url: options.imageUrl }] },
              {
                status: 200,
                headers: {
                  "x-fal-billable-units": String(options.billableUnits),
                },
              },
            );
          }),
        ]),
  );

  return { requests, responseUrl, requestId };
}

function readRealtimeGenerationEvents(): readonly {
  readonly eventName: string;
  readonly payload: Record<string, unknown>;
}[] {
  return context.mocks.ably.publish.mock.calls.flatMap((call) => {
    const eventName = typeof call[0] === "string" ? call[0] : "";
    const payload =
      typeof call[1] === "object" && call[1] !== null
        ? (call[1] as Record<string, unknown>)
        : {};
    return eventName.startsWith("built-in-generation:")
      ? [{ eventName, payload }]
      : [];
  });
}

function expectShortArtifactPathname(url: string, extension: string): void {
  const pathname = new URL(url).pathname;
  expect(pathname.startsWith("/artifacts/")).toBeTruthy();
  expect(pathname.endsWith(extension)).toBeTruthy();
}

describe("POST /api/image-io/generate", () => {
  it.each([
    {
      model: "recraft/recraft-v4.1-vector",
      endpointPath: "fal-ai/recraft/v4.1/text-to-vector",
      units: 1,
      credits: 80,
      format: "svg",
    },
    {
      model: "bytedance-seed/seedream-5-5",
      endpointPath: "bytedance/seedream/v5.5/text-to-image",
      units: 1,
      credits: 30,
      format: "png",
    },
    {
      model: "krea/krea-2-large",
      endpointPath: "krea/v2/large/text-to-image",
      units: 60,
      credits: 60,
      format: "png",
    },
    {
      model: "google/gemini-nano-banana-3",
      endpointPath: "google/nano-banana-3",
      units: 0.0413468,
      credits: 42,
      format: "png",
    },
    {
      model: "black-forest-labs/flux-3-1-image",
      endpointPath: "blackforestlabs/flux-3.1/text-to-image",
      units: 1,
      credits: 30,
      format: "png",
    },
    {
      model: "openai/gpt-image-2.6-sunburst",
      endpointPath: "openai/gpt-image-2.6/sunburst/text-to-image",
      units: 0.0436,
      credits: 44,
      format: "png",
    },
  ] as const)(
    "queues and settles Fal output for $model",
    async ({ model, endpointPath, units, credits, format }) => {
      const admin = await setupAdmin({ credits: 1000, model });
      installStorageTracker();
      const imageUrl = `https://fal.media/expanded.${format}`;
      const contentType = format === "svg" ? "image/svg+xml" : "image/png";
      const fal = installFalSuccessFixture({
        endpointPath,
        imageUrl,
        contentType,
        imageBytes:
          format === "svg"
            ? new Uint8Array(
                Buffer.from(
                  '<svg xmlns="http://www.w3.org/2000/svg" style="display: block;"><path d="M0 0L1 1"/><metadata><recraft-signature>abc</recraft-signature></metadata></svg>',
                ),
              )
            : undefined,
        billableUnits: units,
      });
      const response = await accept(
        generateClient(admin).post({
          headers,
          body: {
            prompt: "A blue icon",
            title: "Navigation icon",
            size: "1024x1024",
          },
        }),
        [202],
      );
      expect(fal.requests).toHaveLength(1);
      await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
        request_id: fal.requestId,
        status: "OK",
        payload: { images: [{ url: imageUrl, content_type: contentType }] },
      });
      expect(
        parseCompletedResult(
          await readGeneration(admin, response.body.generationId),
        ),
      ).toMatchObject({
        model,
        provider: "fal",
        contentType,
        creditsCharged: credits,
      });
      const catalog = await readPersonalArtifacts(context, headers);
      expect(catalog.artifacts).toMatchObject([
        { kind: "image", title: "Navigation icon" },
      ]);
      await expect(readBalance(admin)).resolves.toBe(1000 - credits);
    },
  );

  it.each([
    { size: "1K", resolution: "1K", aspectRatio: "1:1" },
    { size: "2K", resolution: "2K", aspectRatio: "1:1" },
    { size: "1024x1536", resolution: "1K", aspectRatio: "2:3" },
    { size: "2048x2048", resolution: "2K", aspectRatio: "1:1" },
  ])(
    "maps Nano Banana 3 size $size to its Fal resolution",
    async ({ size, resolution, aspectRatio }) => {
      const admin = await setupNanoBanana3();
      const imageUrl = "https://fal.media/nano-banana-3.png";
      installStorageTracker();
      const fal = installFalSuccessFixture({
        endpointPath: "google/nano-banana-3",
        imageUrl,
        contentType: "image/png",
        billableUnits: 0.0413468,
      });
      const response = await accept(
        generateClient(admin).post({
          headers,
          body: { prompt: "A blue icon", size },
        }),
        [202],
      );
      expect(fal.requests[0]?.body).toStrictEqual({
        prompt: "A blue icon",
        aspect_ratio: aspectRatio,
        resolution,
        num_images: 1,
        output_format: "png",
        background: "auto",
        limit_generations: true,
      });
      const completion = {
        request_id: fal.requestId,
        status: "OK",
        payload: { images: [{ url: imageUrl, content_type: "image/png" }] },
      };
      await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, completion);
      await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, completion);
      expect(
        parseCompletedResult(
          await readGeneration(admin, response.body.generationId),
        ),
      ).toMatchObject({
        model: "google/gemini-nano-banana-3",
        creditsCharged: 42,
      });
      await expect(readBalance(admin)).resolves.toBe(958);
    },
  );

  it("edits Nano Banana 3 references with a binary mask and transparent PNG output", async () => {
    const admin = await setupNanoBanana3();
    installStorageTracker();
    mockEnv("FAL_WEBHOOK_BASE_URL", "https://tunnel.example.test");
    const imageUrls = Array.from({ length: 14 }, (_, index) => {
      return `https://images.example.test/reference-${index}.png`;
    });
    const maskImageUrl = "https://images.example.test/mask.png";
    const imageUrl = "https://fal.media/nano-banana-3-edit.png";
    const fal = installFalSuccessFixture({
      endpointPath: "google/nano-banana-3/edit",
      imageUrl,
      contentType: "image/png",
      billableUnits: 0.07,
    });
    const response = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "Replace the white masked area with a blue vase",
          imageUrls,
          maskImageUrl,
          background: "transparent",
        },
      }),
      [202],
    );
    expect(fal.requests[0]?.webhookUrl).toContain(
      `https://tunnel.example.test/api/webhooks/built-in-generations/fal/${response.body.generationId}?`,
    );
    expect(fal.requests[0]?.body).toStrictEqual({
      prompt: "Replace the white masked area with a blue vase",
      image_urls: imageUrls,
      mask_url: maskImageUrl,
      aspect_ratio: "auto",
      resolution: "1K",
      num_images: 1,
      output_format: "png",
      background: "transparent",
      limit_generations: true,
    });
    await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
      request_id: fal.requestId,
      status: "OK",
      payload: { images: [{ url: imageUrl, content_type: "image/png" }] },
    });
    expect(
      parseCompletedResult(
        await readGeneration(admin, response.body.generationId),
      ),
    ).toMatchObject({
      model: "google/gemini-nano-banana-3",
      background: "transparent",
      outputFormat: "png",
      sourceImageUrls: imageUrls,
      maskImageUrl,
      creditsCharged: 70,
    });
    await expect(readBalance(admin)).resolves.toBe(930);
  });

  it.each([
    {
      body: { background: "transparent", outputFormat: "webp" },
      message: "Nano Banana 3 transparent backgrounds require png output",
    },
    {
      body: { background: "transparent", outputFormat: "jpeg" },
      message: "Nano Banana 3 transparent backgrounds require png output",
    },
    {
      body: { size: "4096x4096" },
      message: "Nano Banana 3 currently supports 1K and 2K output",
    },
    { body: { size: "4K" }, message: "Unsupported image size: 4K" },
    {
      body: { maskImageUrl: "https://images.example.test/mask.png" },
      message: "maskImageUrl requires imageUrl",
    },
    {
      body: {
        imageUrls: Array.from({ length: 15 }, (_, index) => {
          return `https://images.example.test/reference-${index}.png`;
        }),
      },
      message: "imageUrls supports at most 14 images",
    },
  ])(
    "rejects an invalid Nano Banana 3 request: $message",
    async ({ body, message }) => {
      const admin = await setupNanoBanana3();
      const fal = installFalSuccessFixture({
        endpointPath: "google/nano-banana-3",
        imageUrl: "https://fal.media/unused.png",
        contentType: "image/png",
      });
      const response = await accept(
        generateClient(admin).post({
          headers,
          body: { prompt: "A blue icon", ...body },
        }),
        [400],
      );
      expect(response.body.error.message).toBe(message);
      expect(fal.requests).toHaveLength(0);
      await expect(readBalance(admin)).resolves.toBe(1000);
    },
  );

  it("image-io-generate-001 returns 401 when not authenticated", async () => {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const response = await accept(
      setupApp({ context, routes: imageIoGenerateRoutes })(
        imageIoGenerateContract,
      ).post({
        headers: {},
        body: { prompt: "a cat" },
      }),
      [401],
    );

    expect(response.body).toStrictEqual({
      error: { message: "Not authenticated", code: "UNAUTHORIZED" },
    });
  });

  it("image-io-generate-002 rejects empty prompts before provider generation", async () => {
    const admin = await setupAdmin({
      credits: 10_000,
      model: "openai/gpt-image-2.6-sunburst",
    });

    const response = await accept(
      generateClient(admin).post({
        headers,
        body: { prompt: "   \t\n  " },
      }),
      [400],
    );

    expect(response.body).toStrictEqual({
      error: { message: "prompt is required", code: "BAD_REQUEST" },
    });
    await expect(readBalance(admin)).resolves.toBe(10_000);
  });

  it("image-io-generate-003 rejects transparent background requests before provider generation", async () => {
    const admin = await setupAdmin({ credits: 1000, model: "ideogram/v4" });

    const response = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "a floating glass cube",
          background: "transparent",
          outputFormat: "webp",
        },
      }),
      [400],
    );

    expect(response.body).toStrictEqual({
      error: {
        message: "ideogram-4 does not support transparent backgrounds",
        code: "BAD_REQUEST",
      },
    });
  });

  it("image-io-generate-004 keeps Ideogram 4 limited to its supported quality levels", async () => {
    const admin = await setupAdmin({ credits: 1000, model: "ideogram/v4" });

    const response = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "a botanical illustration",
          quality: "xhigh",
        },
      }),
      [400],
    );

    expect(response.body).toStrictEqual({
      error: {
        message: "Unsupported image quality: xhigh",
        code: "BAD_REQUEST",
      },
    });
  });

  it(
    "image-io-generate-006 uses the catalog default in a real Run with an unset member preference",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const imageRun = await createImageRun(context, null, 0);

      const preference = await imageRun.run(async () => {
        signIn(imageRun.actor);
        return await accept(
          setupApp({ context, routes: userModelPreferenceRoutes })(
            userModelPreferenceContract,
          ).get({ headers }),
          [200],
        );
      });

      expect(preference.body.selectedImageModel).toBeNull();
      expect(imageRun.execution.platformEnvironment.OKOU_RUN_IMAGE_MODEL).toBe(
        "nano-banana-3",
      );
    },
  );

  it("image-io-generate-007 returns 402 when the org has no spendable credits", async () => {
    const admin = await setupAdmin({
      credits: 0,
      model: "google/gemini-nano-banana-3",
    });

    const response = await accept(
      generateClient(admin).post({
        headers,
        body: { prompt: "a cat" },
      }),
      [402],
    );

    expect(response.body).toStrictEqual({
      error: {
        message: "Insufficient credits. Please add credits to continue.",
        code: "INSUFFICIENT_CREDITS",
      },
    });
    await expect(readBalance(admin)).resolves.toBe(0);
  });

  it("image-io-generate-064 does not complete a job after the status route times it out", async () => {
    mockNow(new Date("2026-05-15T12:00:00Z"));
    const admin = await setupAdmin({
      credits: 1000,
      model: "openai/gpt-image-2.6-sunburst",
    });
    const storage = installStorageTracker();
    const fal = installFalSuccessFixture({
      endpointPath: "openai/gpt-image-2.6/sunburst/text-to-image",
      imageUrl: "https://fal.media/late-image.webp",
      contentType: "image/webp",
    });

    const accepted = await accept(
      generateClient(admin).post({
        headers,
        body: { prompt: "a late image" },
      }),
      [202],
    );

    expect(fal.requests).toHaveLength(1);
    expect(fal.requests[0]?.authorization).toBe(`Key ${FAL_KEY}`);
    expect(fal.requests[0]?.webhookUrl).toContain(
      `http://localhost:3000/api/webhooks/built-in-generations/fal/${accepted.body.generationId}?`,
    );
    expect(fal.requests[0]?.body).toStrictEqual({
      prompt: "a late image",
      image_size: { width: 1024, height: 1024 },
      num_images: 1,
      output_format: "png",
      quality: "medium",
      background: "auto",
    });

    mockNow(new Date("2026-05-15T12:16:00Z"));
    const timedOut = await readGeneration(admin, accepted.body.generationId);
    expect(timedOut).toMatchObject({
      generationId: accepted.body.generationId,
      status: "failed",
      error: {
        code: "GENERATION_TIMEOUT",
        message: "Generation timed out. Please try again.",
      },
    });

    await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
      request_id: fal.requestId,
      status: "OK",
      payload: {
        images: [
          {
            url: "https://fal.media/late-image.webp",
            content_type: "image/webp",
            width: 1024,
            height: 1024,
          },
        ],
      },
    });

    const afterLateWebhook = await readGeneration(
      admin,
      accepted.body.generationId,
    );
    expect(afterLateWebhook).toMatchObject({
      generationId: accepted.body.generationId,
      status: "failed",
      error: {
        code: "GENERATION_TIMEOUT",
        message: "Generation timed out. Please try again.",
      },
    });
    expect(storage.putKeys).toStrictEqual([]);
    await expect(readBalance(admin)).resolves.toBe(1000);
  });

  it("image-io-generate-048 maps Fal failure evidence for status outside the provider fallback set through status and realtime", async () => {
    const admin = await setupAdmin({
      credits: 1000,
      model: "openai/gpt-image-2.6-sunburst",
    });
    const storage = installStorageTracker();
    const privatePrompt = "confidential-board-deck-prompt-94821";
    const privateReferenceHost = "private-assets.internal.example";
    const privateReferenceUrl = `https://${privateReferenceHost}/secret/image.png?token=tok_secret_99`;
    const providerRequestId = "fal_req_secret_403_id";
    const fal = installFalSuccessFixture({
      endpointPath: "openai/gpt-image-2.6/sunburst/edit",
      imageUrl: "https://fal.media/unused-403.png",
      contentType: "image/png",
      requestId: providerRequestId,
    });

    const accepted = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: privatePrompt,
          imageUrl: privateReferenceUrl,
        },
      }),
      [202],
    );

    await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
      request_id: providerRequestId,
      gateway_request_id: "gw_secret_req_403",
      status: "ERROR",
      error: "Invalid status code: 403",
    });

    const job = await readGeneration(admin, accepted.body.generationId);
    expect(job).toMatchObject({
      generationId: accepted.body.generationId,
      status: "failed",
      error: {
        code: "GENERATION_FAILED",
        message: "Image generation failed.",
      },
    });
    expect(job.result).toBeUndefined();

    const realtimeFailed = readRealtimeGenerationEvents().find((entry) => {
      return (
        entry.eventName ===
          `built-in-generation:${accepted.body.generationId}` &&
        entry.payload.status === "failed"
      );
    });
    expect(realtimeFailed?.payload).toMatchObject({
      generationId: accepted.body.generationId,
      status: "failed",
      error: {
        code: "GENERATION_FAILED",
        message: "Image generation failed.",
      },
    });
    expect(realtimeFailed?.payload.result).toBeUndefined();

    const serializedOutputs = JSON.stringify({
      status: job,
      realtime: realtimeFailed?.payload,
    });
    const serializedWithoutIdsOrTimestamps = JSON.stringify(
      {
        status: job,
        realtime: realtimeFailed?.payload,
      },
      (key, value: unknown) => {
        if (key === "generationId" || key.endsWith("At")) {
          return undefined;
        }
        return value;
      },
    );
    for (const secret of [
      privatePrompt,
      privateReferenceHost,
      "Invalid status code: 403",
      "tok_secret_99",
      providerRequestId,
      "gw_secret_req_403",
    ]) {
      expect(serializedOutputs).not.toContain(secret);
    }
    expect(serializedWithoutIdsOrTimestamps).not.toContain("403");

    expect(storage.putKeys).toStrictEqual([]);
    await expect(readBalance(admin)).resolves.toBe(1000);

    signIn(admin);
    const usage = await accept(
      setupApp({ context, routes: usageRecordRoutes })(usageRecordContract).get(
        {
          headers,
          query: { scope: "mine", range: "today", tz: "UTC" },
        },
      ),
      [200],
    );
    expect(usage.body.totalCredits).toBe(0);
    expect(usage.body.rows).toStrictEqual([]);
  });

  it("image-io-generate-065 rejects a Qwen Image 3 size above the provider's pixel cap", async () => {
    const admin = await setupQwenImage3();

    const response = await accept(
      generateClient(admin).post({
        headers,
        body: { prompt: "a wide panorama", size: "3840x2160" },
      }),
      [400],
    );

    expect(response.body).toStrictEqual({
      error: {
        message:
          "Unsupported image size for qwen-image-3: 3840x2160; total pixels must be at most 4194304",
        code: "BAD_REQUEST",
      },
    });
    await expect(readBalance(admin)).resolves.toBe(1000);
  });

  it("image-io-generate-067 generates image-to-image through fal at standard provider prices", async () => {
    const admin = await setupAdmin({
      credits: 1000,
      model: "fal-ai/flux-pro/v1.1",
    });
    installStorageTracker();
    const referenceUrl = "https://images.example.test/ref-flux-redux.png";
    const fal = installFalSuccessFixture({
      endpointPath: "fal-ai/flux-pro/v1.1/redux",
      imageUrl: "https://fal.media/flux-redux-out.jpg",
      contentType: "image/jpeg",
    });

    const accepted = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "restyle as watercolor",
          imageUrl: referenceUrl,
          outputFormat: "jpeg",
          seed: 42,
        },
      }),
      [202],
    );

    expect(fal.requests).toHaveLength(1);
    expect(fal.requests[0]?.authorization).toBe(`Key ${FAL_KEY}`);
    expect(fal.requests[0]?.body).toStrictEqual({
      prompt: "restyle as watercolor",
      image_size: "landscape_4_3",
      num_images: 1,
      output_format: "jpeg",
      seed: 42,
      safety_tolerance: "4",
      enhance_prompt: false,
      image_url: referenceUrl,
    });

    await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
      request_id: fal.requestId,
      status: "OK",
      payload: {
        seed: 42,
        images: [
          {
            url: "https://fal.media/flux-redux-out.jpg",
            content_type: "image/jpeg",
            width: 1536,
            height: 1024,
          },
        ],
      },
    });

    const result = parseCompletedResult(
      await readGeneration(admin, accepted.body.generationId),
    );
    expect(result).toMatchObject({
      creditsCharged: 80,
      billingCategory: "output_megapixel",
      billingQuantity: 2,
      sourceImageUrls: [referenceUrl],
      seed: 42,
    });
    expect(result.sourceUrl).toBeUndefined();
    expect(result.imagePromptStrength).toBeUndefined();
    expectShortArtifactPathname(result.url, ".jpg");
    await expect(readBalance(admin)).resolves.toBe(920);
  });

  it("image-io-generate-068 generates with FLUX.2 Pro and bills the first and additional output megapixels", async () => {
    const admin = await setupAdmin({
      credits: 1000,
      model: "fal-ai/flux-2-pro",
    });
    installStorageTracker();
    const fal = installFalSuccessFixture({
      endpointPath: "fal-ai/flux-2-pro",
      imageUrl: "https://fal.media/flux-2-pro-out.png",
      contentType: "image/png",
      billableUnits: 1.5,
    });

    const accepted = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "studio product shot",
          size: "1536x1024",
          outputFormat: "png",
          seed: 42,
          safetyTolerance: "5",
        },
      }),
      [202],
    );

    expect(fal.requests[0]?.body).toStrictEqual({
      prompt: "studio product shot",
      image_size: { width: 1536, height: 1024 },
      output_format: "png",
      seed: 42,
      safety_tolerance: "5",
    });

    await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
      request_id: fal.requestId,
      status: "OK",
      payload: {
        seed: 42,
        images: [
          {
            url: "https://fal.media/flux-2-pro-out.png",
            content_type: "image/png",
            width: 1536,
            height: 1024,
          },
        ],
      },
    });

    const result = parseCompletedResult(
      await readGeneration(admin, accepted.body.generationId),
    );
    expect(result).toMatchObject({
      creditsCharged: 45,
      model: "fal-ai/flux-2-pro",
      provider: "fal",
      billingCategory: "processed_megapixel.first",
      billingQuantity: 1,
      seed: 42,
    });
    await expect(readBalance(admin)).resolves.toBe(955);
  });

  it("preserves input order and deployment identity for repeated hosted image references", async () => {
    const admin = await setupAdmin({
      credits: 1000,
      model: "fal-ai/flux-2-pro",
    });
    installArtifactStorageHttp(context);
    const host = createHostBddApi(context);
    const prepared = await host.prepareHostedSite(admin, {
      site: `refs-${randomUUID().slice(0, 8)}`,
      title: "Artwork",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [
        hostedTextFile("/index.html", "Artwork"),
        hostedTextFile("/a-d4dc5666.svg", "<svg/>", "image/svg+xml"),
        hostedTextFile("/b-f68e724d.svg", "<svg />", "image/svg+xml"),
      ],
    });
    await uploadHostedTextFiles(prepared, {
      "/index.html": "Artwork",
      "/a-d4dc5666.svg": "<svg/>",
      "/b-f68e724d.svg": "<svg />",
    });
    await host.completeHostedSite(admin, prepared.deploymentId);
    const fal = installFalSuccessFixture({
      endpointPath: "fal-ai/flux-2-pro/edit",
      imageUrl: "https://fal.media/edited.png",
      contentType: "image/png",
    });
    const first = `https://${prepared.publicSlug}.okou.app/b-f68e724d.svg`;
    const external = "https://images.example.test/input.png";
    const exact = `https://dpl-${prepared.deploymentId}.okou.app/a-d4dc5666.svg`;
    await accept(
      generateClient(admin).post({
        headers,
        body: { prompt: "blend", imageUrls: [first, external, exact, first] },
      }),
      [202],
    );
    const urls = fal.requests[0]?.body.image_urls;
    if (!Array.isArray(urls)) {
      throw new Error("Expected image references");
    }
    expect(urls).toHaveLength(4);
    expect(urls[1]).toBe(external);
    for (const [index, path] of [
      [0, "/b-f68e724d.svg"],
      [2, "/a-d4dc5666.svg"],
      [3, "/b-f68e724d.svg"],
    ] as const) {
      const url = new URL(String(urls[index]));
      expect(url.hostname).toBe(`dpl-${prepared.deploymentId}.okou.app`);
      expect(url.searchParams.get("path")).toBe(path);
    }
  });

  it("image-io-generate-069 edits up to nine references with FLUX.2 Pro and uses Fal billing units", async () => {
    const admin = await setupAdmin({
      credits: 1000,
      model: "fal-ai/flux-2-pro",
    });
    installStorageTracker();
    const fal = installFalSuccessFixture({
      endpointPath: "fal-ai/flux-2-pro/edit",
      imageUrl: "https://fal.media/flux-2-pro-edit.png",
      contentType: "image/png",
      billableUnits: 3,
    });

    const tenUrls = Array.from({ length: 10 }, (_value, index) => {
      return `https://images.example.test/ref-${String(index + 1)}.png`;
    });
    const rejected = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "combine references",
          imageUrls: tenUrls,
        },
      }),
      [400],
    );
    expect(rejected.body.error.message).toBe(
      "imageUrls supports at most 9 images",
    );
    expect(fal.requests).toStrictEqual([]);

    const refs = [
      "https://images.example.test/ref-a.png",
      "https://images.example.test/ref-b.png",
    ];
    const accepted = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "blend two scenes",
          imageUrls: refs,
          outputFormat: "png",
        },
      }),
      [202],
    );

    expect(fal.requests).toHaveLength(1);
    expect(fal.requests[0]?.body).toStrictEqual({
      prompt: "blend two scenes",
      image_size: "auto",
      output_format: "png",
      safety_tolerance: "4",
      image_urls: refs,
    });

    await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
      request_id: fal.requestId,
      status: "OK",
      payload: {
        images: [
          {
            url: "https://fal.media/flux-2-pro-edit.png",
            content_type: "image/png",
            width: 1024,
            height: 1024,
          },
        ],
      },
    });

    const result = parseCompletedResult(
      await readGeneration(admin, accepted.body.generationId),
    );
    expect(result).toMatchObject({
      creditsCharged: 90,
      model: "fal-ai/flux-2-pro",
      sourceImageUrls: refs,
    });
    await expect(readBalance(admin)).resolves.toBe(910);
  });

  it("image-io-generate-070 maps Ideogram 4 quality to rendering speed without paid prompt expansion", async () => {
    const admin = await setupAdmin({ credits: 1000, model: "ideogram/v4" });
    installStorageTracker();
    const fal = installFalSuccessFixture({
      endpointPath: "ideogram/v4",
      imageUrl: "https://fal.media/ideogram-v4-out.png",
      contentType: "image/png",
    });

    const accepted = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "editorial poster typography",
          size: "2048x1024",
          quality: "high",
          outputFormat: "png",
          seed: 17,
        },
      }),
      [202],
    );

    expect(fal.requests[0]?.body).toStrictEqual({
      prompt: "editorial poster typography",
      image_size: { width: 2048, height: 1024 },
      num_images: 1,
      output_format: "png",
      rendering_speed: "QUALITY",
      expansion_model: "None",
      seed: 17,
    });

    await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
      request_id: fal.requestId,
      status: "OK",
      payload: {
        seed: 17,
        images: [
          {
            url: "https://fal.media/ideogram-v4-out.png",
            content_type: "image/png",
            width: 2048,
            height: 1024,
          },
        ],
      },
    });

    const result = parseCompletedResult(
      await readGeneration(admin, accepted.body.generationId),
    );
    expect(result).toMatchObject({
      creditsCharged: 50,
      model: "ideogram/v4",
      quality: "high",
      billingCategory: "output_megapixel.quality",
      billingQuantity: 2,
    });
  });

  it("image-io-generate-071 routes Ideogram 4 single-image edits and rejects multiple references", async () => {
    const admin = await setupAdmin({ credits: 1000, model: "ideogram/v4" });
    installStorageTracker();
    const fal = installFalSuccessFixture({
      endpointPath: "ideogram/v4/image-to-image",
      imageUrl: "https://fal.media/ideogram-v4-edit.png",
      contentType: "image/png",
    });

    const rejected = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "remix two images",
          imageUrls: [
            "https://images.example.test/one.png",
            "https://images.example.test/two.png",
          ],
        },
      }),
      [400],
    );
    expect(rejected.body.error.message).toBe(
      "ideogram-4 accepts one source image",
    );
    expect(fal.requests).toStrictEqual([]);

    const sourceUrl = "https://images.example.test/poster.png";
    const accepted = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "clean up typography",
          imageUrl: sourceUrl,
          quality: "low",
          outputFormat: "png",
        },
      }),
      [202],
    );

    expect(fal.requests).toHaveLength(1);
    expect(fal.requests[0]?.body).toStrictEqual({
      prompt: "clean up typography",
      image_size: "auto",
      output_format: "png",
      rendering_speed: "TURBO",
      expansion_model: "None",
      image_url: sourceUrl,
    });

    await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
      request_id: fal.requestId,
      status: "OK",
      payload: {
        images: [
          {
            url: "https://fal.media/ideogram-v4-edit.png",
            content_type: "image/png",
            width: 1024,
            height: 1024,
          },
        ],
      },
    });

    const result = parseCompletedResult(
      await readGeneration(admin, accepted.body.generationId),
    );
    expect(result).toMatchObject({
      creditsCharged: 8,
      billingCategory: "output_megapixel.turbo",
      sourceImageUrls: [sourceUrl],
    });
  });

  it.each([
    { count: 0, edge: 1024, credits: 12, format: "webp" },
    { count: 1, edge: 1024, credits: 20, format: "jpeg" },
    { count: 10, edge: 2048, credits: 104, format: "png" },
  ] as const)(
    "uses fal for Qwen Image 3.5 and charges once for $count references and one $edge px output",
    async ({ count, edge, credits, format }) => {
      const admin = await setupAdmin({
        credits: 1000,
        model: "alibaba/qwen-image-3/text-to-image",
      });
      const { putPaths } = installArtifactStorageHttp(context);
      const prompt =
        count === 1
          ? "Make the teapot blue, preserve the background"
          : "A blue teapot on a transparent background";
      const imageUrls = Array.from({ length: count }, (_, index) => {
        return `https://images.example.test/${index}.png`;
      });
      const endpointPath = count
        ? "alibaba/qwen-image-3.5/edit"
        : "alibaba/qwen-image-3.5/text-to-image";
      const imageUrl = `https://fal.media/qwen35.${format}`;
      const contentType = `image/${format}`;
      const fal = installFalSuccessFixture({
        endpointPath,
        imageUrl,
        contentType,
        // 2048 × 2048 PNG header for a callback with no dimensions.
        ...(count === 10
          ? {
              imageBytes: Buffer.from(
                "89504e470d0a1a0a0000000d4948445200000800000008000806000000",
                "hex",
              ),
            }
          : {}),
      });
      const receipt = await accept(
        generateClient(admin).post({
          headers,
          body: {
            prompt,
            imageUrls,
            size: count ? "auto" : "1024x1024",
            outputFormat: format,
            background: count === 1 ? "opaque" : "transparent",
            inputFidelity: count === 1 ? "high" : undefined,
            seed: 42,
          },
        }),
        [202],
      );
      expect(receipt.body.clientReconciliation).toBeUndefined();
      expect(fal.requests[0]?.authorization).toBe(`Key ${FAL_KEY}`);
      expect(fal.requests[0]?.body).toStrictEqual({
        prompt,
        num_images: 1,
        output_format: format,
        seed: 42,
        ...(count
          ? { image_urls: imageUrls }
          : { image_size: { width: 1024, height: 1024 } }),
        ...(count === 1
          ? { background: "auto", consistent_edit: true }
          : { background: "transparent" }),
      });
      const { generationId } = receipt.body;
      const outsider = bdd.user({ orgId: admin.orgId });
      const jobs = setupApp({ context, routes: builtInGenerationRoutes })(
        builtInGenerationContract,
      );
      await accept(
        jobs.get({ headers: signIn(outsider), params: { generationId } }),
        [404],
      );
      await expect(readBalance(admin)).resolves.toBe(1000);
      const callback = {
        request_id: fal.requestId,
        status: "OK",
        payload: {
          images: [
            {
              url: imageUrl,
              content_type: contentType,
              ...(count === 10 ? {} : { width: edge, height: edge }),
            },
          ],
        },
      };
      const webhook = fal.requests[0]?.webhookUrl ?? null;
      await postFalWebhook(webhook, callback);
      const result = parseCompletedResult(
        await readGeneration(admin, generationId),
      );
      expect(result).toMatchObject({
        provider: "fal",
        model: "alibaba/qwen-image-3.5",
        creditsCharged: credits,
        imageSize: `${edge}x${edge}`,
        outputFormat: format,
        billingCategory: edge === 1024 ? "output_image.1k" : "output_image.2k",
      });
      // The reference JSON and the image are separate objects.
      const writes = [...putPaths];
      expect(
        writes.filter((path) => {
          return path.endsWith(`/${result.id}/${result.filename}`);
        }),
      ).toHaveLength(1);
      await expect(readBalance(admin)).resolves.toBe(1000 - credits);
      await postFalWebhook(webhook, callback);
      expect(fal.requests).toHaveLength(1);
      expect(putPaths).toStrictEqual(writes);
      await expect(readBalance(admin)).resolves.toBe(1000 - credits);
    },
  );

  it("validates Qwen Image 3.5 options before sending a request to fal", async () => {
    const admin = await setupAdmin({
      credits: 1000,
      model: "alibaba/qwen-image-3/text-to-image",
    });
    const imageUrl = "https://images.example.test/teapot.png";
    const client = generateClient(admin);
    for (const options of [
      { imageUrl, inputFidelity: "high", background: "transparent" },
      { outputFormat: "jpeg", background: "transparent" },
      {
        imageUrls: Array.from({ length: 11 }, (_, index) => {
          return `https://images.example.test/${index}.png`;
        }),
      },
      { seed: 2_147_483_648 },
      { prompt: "A".repeat(5001) },
    ] as const) {
      await accept(
        client.post({ headers, body: { prompt: "A teapot", ...options } }),
        [400],
      );
    }
    mockEnv("FAL_KEY", undefined);
    const response = await accept(
      client.post({ headers, body: { prompt: "Blue teapot" } }),
      [503],
    );
    expect(response.body.error.code).toBe("NOT_CONFIGURED");
    await expect(readBalance(admin)).resolves.toBe(1000);
  });

  it.each(["provider rejection", "unreadable auto-sized image"] as const)(
    "does not charge for a fal Qwen Image 3.5 failure (%s)",
    async (failure) => {
      const admin = await setupAdmin({
        credits: 1000,
        model: "alibaba/qwen-image-3/text-to-image",
      });
      const fal = installFalSuccessFixture({
        endpointPath: "alibaba/qwen-image-3.5/text-to-image",
        imageUrl: "https://fal.media/unused.png",
        contentType: "image/png",
      });
      const receipt = await accept(
        generateClient(admin).post({
          headers,
          body: { prompt: "A blue teapot", size: "auto" },
        }),
        [202],
      );
      expect(fal.requests[0]?.body.image_size).toBeNull();
      await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
        request_id: fal.requestId,
        ...(failure === "provider rejection"
          ? { status: "ERROR", error: "Invalid status code: 403" }
          : {
              status: "OK",
              payload: { images: [{ url: "https://fal.media/unused.png" }] },
            }),
      });
      await expect(
        readGeneration(admin, receipt.body.generationId),
      ).resolves.toMatchObject({ status: "failed" });
      await expect(readBalance(admin)).resolves.toBe(1000);
    },
  );

  it("image-io-generate-073 generates Qwen Image 3 images through fal and bills the standard resolution tier", async () => {
    const admin = await setupQwenImage3();
    installStorageTracker();
    const fal = installFalSuccessFixture({
      endpointPath: "alibaba/qwen-image-3/text-to-image",
      imageUrl: "https://fal.media/qwen-1k.png",
      contentType: "image/png",
    });

    const accepted = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "isometric tea house",
          size: "1024x1024",
          outputFormat: "png",
          seed: 7,
        },
      }),
      [202],
    );

    expect(fal.requests[0]?.body).toStrictEqual({
      prompt: "isometric tea house",
      image_size: { width: 1024, height: 1024 },
      num_images: 1,
      output_format: "png",
      seed: 7,
    });

    await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
      request_id: fal.requestId,
      status: "OK",
      payload: {
        seed: 7,
        images: [
          {
            url: "https://fal.media/qwen-1k.png",
            content_type: "image/png",
            width: 1024,
            height: 1024,
          },
        ],
      },
    });

    const result = parseCompletedResult(
      await readGeneration(admin, accepted.body.generationId),
    );
    expect(result).toMatchObject({
      creditsCharged: 40,
      model: "alibaba/qwen-image-3/text-to-image",
      provider: "fal",
      billingCategory: "output_image.1k",
      billingQuantity: 1,
      privateArtifacts: true,
      seed: 7,
    });
    expectShortArtifactPathname(result.url, ".png");
    await expect(readBalance(admin)).resolves.toBe(960);
  });

  it("image-io-generate-074 bills Qwen Image 3 at the high resolution tier above 2,250,000 output pixels", async () => {
    const admin = await setupQwenImage3();
    installStorageTracker();
    const fal = installFalSuccessFixture({
      endpointPath: "alibaba/qwen-image-3/text-to-image",
      imageUrl: "https://fal.media/qwen-2k.png",
      contentType: "image/png",
    });

    const accepted = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "high resolution botanical mural",
          size: "2048x2048",
        },
      }),
      [202],
    );

    await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
      request_id: fal.requestId,
      status: "OK",
      payload: {
        images: [
          {
            url: "https://fal.media/qwen-2k.png",
            content_type: "image/png",
            width: 2048,
            height: 2048,
          },
        ],
      },
    });

    const result = parseCompletedResult(
      await readGeneration(admin, accepted.body.generationId),
    );
    expect(result).toMatchObject({
      creditsCharged: 75,
      billingCategory: "output_image.2k",
      billingQuantity: 1,
    });
    await expect(readBalance(admin)).resolves.toBe(925);
  });

  it("image-io-generate-075 edits with Qwen Image 3 through fal and caps its reference images at three", async () => {
    const admin = await setupQwenImage3();
    const firstKey = "artifacts/abcdef1234.png";
    const secondKey = "artifacts/xyzabc5678.png";
    const storage = installStorageTracker({
      [firstKey]: admin.userId,
      [secondKey]: admin.userId,
    });
    const fal = installFalSuccessFixture({
      endpointPath: "alibaba/qwen-image-3/edit",
      imageUrl: "https://fal.media/qwen-edit.png",
      contentType: "image/png",
    });

    const rejected = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "too many inputs",
          imageUrls: [
            "https://images.example.test/1.png",
            "https://images.example.test/2.png",
            "https://images.example.test/3.png",
            "https://images.example.test/4.png",
          ],
        },
      }),
      [400],
    );
    expect(rejected.body).toStrictEqual({
      error: {
        message: "imageUrls supports at most 3 images",
        code: "BAD_REQUEST",
      },
    });
    expect(fal.requests).toStrictEqual([]);

    const shortResizedUrl =
      "https://a.okou.io/cdn-cgi/image/width=512/abcdef1234.png";
    const cdnArtifactUrl = "https://cdn.okou.io/artifacts/xyzabc5678.png";
    const externalUrl = "https://images.example.test/external-ref.png";
    const sourceUrls = [shortResizedUrl, cdnArtifactUrl, externalUrl];

    const accepted = await accept(
      generateClient(admin).post({
        headers,
        body: {
          prompt: "combine owned and external references",
          imageUrls: sourceUrls,
        },
      }),
      [202],
    );

    expect(fal.requests).toHaveLength(1);
    expect(storage.headKeys).toStrictEqual([firstKey, secondKey]);
    expect(storage.signedKeys).toStrictEqual([firstKey, secondKey]);
    const sentUrls = fal.requests[0]?.body.image_urls;
    expect(Array.isArray(sentUrls)).toBeTruthy();
    if (!Array.isArray(sentUrls)) {
      throw new Error("Expected image_urls array sent to Fal");
    }
    expect(sentUrls).toHaveLength(3);
    expect(String(sentUrls[0])).toContain(firstKey);
    expect(String(sentUrls[1])).toContain(secondKey);
    expect(sentUrls[2]).toBe(externalUrl);

    await postFalWebhook(fal.requests[0]?.webhookUrl ?? null, {
      request_id: fal.requestId,
      status: "OK",
      payload: {
        images: [
          {
            url: "https://fal.media/qwen-edit.png",
            content_type: "image/png",
            width: 1024,
            height: 768,
          },
        ],
      },
    });

    const result = parseCompletedResult(
      await readGeneration(admin, accepted.body.generationId),
    );
    expect(result).toMatchObject({
      creditsCharged: 40,
      model: "alibaba/qwen-image-3/text-to-image",
      billingCategory: "output_image.1k",
      privateArtifacts: true,
      sourceImageUrls: sourceUrls,
    });
    expectShortArtifactPathname(result.url, ".png");
    await expect(readBalance(admin)).resolves.toBe(960);
  });

  it("image-io-generate-079 records a failed job when fal image generation fails", async () => {
    const admin = await setupAdmin({
      credits: 1000,
      model: "openai/gpt-image-2.6-sunburst",
    });
    const storage = installStorageTracker();
    const captured: CapturedFalRequest[] = [];
    server.use(
      http.post(
        "https://queue.fal.run/openai/gpt-image-2.6/sunburst/text-to-image",
        async ({ request }) => {
          const parsedUrl = new URL(request.url);
          captured.push({
            url: request.url,
            pathname: parsedUrl.pathname,
            webhookUrl: parsedUrl.searchParams.get("fal_webhook"),
            authorization: request.headers.get("authorization"),
            body: (await request.json()) as Record<string, unknown>,
          });
          return HttpResponse.text("rate limit exceeded", { status: 429 });
        },
      ),
    );

    const response = await accept(
      generateClient(admin).post({
        headers,
        body: { prompt: "a cat" },
      }),
      [502],
    );

    expect(response.body).toStrictEqual({
      error: {
        message: "Image generation failed",
        code: "FAL_IMAGE_REQUEST_FAILED",
      },
    });
    expect(captured).toHaveLength(1);
    expect(captured[0]?.authorization).toBe(`Key ${FAL_KEY}`);
    expect(captured[0]?.body).toStrictEqual({
      prompt: "a cat",
      image_size: { width: 1024, height: 1024 },
      num_images: 1,
      output_format: "png",
      quality: "medium",
      background: "auto",
    });

    const failedEvent = readRealtimeGenerationEvents().find((entry) => {
      return entry.payload.status === "failed";
    });
    const generationId =
      typeof failedEvent?.payload.generationId === "string"
        ? failedEvent.payload.generationId
        : undefined;
    if (!generationId) {
      throw new Error("Expected failed realtime event with generationId");
    }
    expect(failedEvent?.payload).toMatchObject({
      generationId,
      status: "failed",
      error: {
        message: "Image generation failed",
        code: "FAL_IMAGE_REQUEST_FAILED",
      },
    });

    const job = await readGeneration(admin, generationId);
    expect(job).toMatchObject({
      generationId,
      status: "failed",
      error: {
        message: "Image generation failed",
        code: "FAL_IMAGE_REQUEST_FAILED",
      },
    });
    expect(storage.putKeys).toStrictEqual([]);
    await expect(readBalance(admin)).resolves.toBe(1000);
  });
});

describe("GET /api/built-in-generations/:generationId", () => {
  it("built-in-generation-001 times out an image accepted 16 minutes ago when its status is read", async () => {
    mockNow(new Date("2026-05-15T12:00:00Z"));
    const admin = await setupAdmin({
      credits: 1000,
      model: "openai/gpt-image-2.6-sunburst",
    });
    const fal = installFalSuccessFixture({
      endpointPath: "openai/gpt-image-2.6/sunburst/text-to-image",
      imageUrl: "https://fal.media/stale-image.png",
      contentType: "image/png",
    });
    const accepted = await accept(
      generateClient(admin).post({
        headers,
        body: { prompt: "a lighthouse at dusk" },
      }),
      [202],
    );
    const { generationId } = accepted.body;
    expect(fal.requests).toHaveLength(1);
    context.mocks.ably.publish.mockClear();
    const readAt = new Date("2026-05-15T12:16:00Z");
    mockNow(readAt);

    const status = await readGeneration(admin, generationId);

    expect(status).toMatchObject({
      generationId,
      type: "image",
      status: "failed",
      completedAt: readAt.toISOString(),
      error: {
        code: "GENERATION_TIMEOUT",
        message: "Generation timed out. Please try again.",
      },
    });
    expect(readRealtimeGenerationEvents()).toStrictEqual([
      {
        eventName: `built-in-generation:${generationId}`,
        payload: expect.objectContaining({
          generationId,
          type: "image",
          status: "failed",
        }),
      },
    ]);
  });

  it("built-in-generation-002 returns the owned job from POST /reconcile and rejects another member", async () => {
    const admin = await setupAdmin({
      credits: 1000,
      model: "openai/gpt-image-2.6-sunburst",
    });
    const outsider = bdd.user({ orgId: admin.orgId });
    installFalSuccessFixture({
      endpointPath: "openai/gpt-image-2.6/sunburst/text-to-image",
      imageUrl: "https://fal.media/reconcile-compat.png",
      contentType: "image/png",
    });
    const accepted = await accept(
      generateClient(admin).post({
        headers,
        body: { prompt: "a lighthouse at sunrise" },
      }),
      [202],
    );
    const { generationId } = accepted.body;

    signIn(admin);
    const reconciled = await accept(
      setupApp({ context, routes: builtInGenerationRoutes })(
        builtInGenerationContract,
      ).reconcile({
        headers,
        params: { generationId },
      }),
      [200],
    );
    expect(reconciled.body).toMatchObject({
      generationId,
      type: "image",
      status: "running",
    });

    signIn(outsider);
    await accept(
      setupApp({ context, routes: builtInGenerationRoutes })(
        builtInGenerationContract,
      ).reconcile({
        headers,
        params: { generationId },
      }),
      [404],
    );
  });
});
