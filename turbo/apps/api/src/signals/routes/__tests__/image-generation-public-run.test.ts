import { randomUUID } from "node:crypto";
import { PutObjectCommand } from "@aws-sdk/client-s3";
import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import { builtInGenerationContract } from "@okouai/api-contracts/contracts/built-in-generation";
import {
  imageIoGenerateContract,
  type ImageIoGenerateRequest,
} from "@okouai/api-contracts/contracts/image-io-generate";
import { usageRecordContract } from "@okouai/api-contracts/contracts/usage-record";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { webhookBuiltInGenerationFalContract } from "@okouai/api-contracts/contracts/webhooks";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { billingStatusRoutes } from "../billing-status";
import { builtInGenerationRoutes } from "../built-in-generation";
import { imageIoGenerateRoutes } from "../image-io-generate";
import { usageRecordRoutes } from "../usage-record";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { webhooksBuiltInGenerationRoutes } from "../webhooks-built-in-generations";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createImageIoTestApp,
  createImageRun,
  tokenRequest,
} from "./helpers/public-image-run";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const runs = createRunsApi(context);
const generate = setupApp({ context, routes: imageIoGenerateRoutes })(
  imageIoGenerateContract,
);
const generations = setupApp({ context, routes: builtInGenerationRoutes })(
  builtInGenerationContract,
);
const callbacks = setupApp({
  context,
  routes: webhooksBuiltInGenerationRoutes,
})(webhookBuiltInGenerationFalContract);
const billing = setupApp({ context, routes: billingStatusRoutes })(
  billingStatusContract,
);
const usage = setupApp({ context, routes: usageRecordRoutes })(
  usageRecordContract,
);
const preferences = setupApp({ context, routes: userModelPreferenceRoutes })(
  userModelPreferenceContract,
);
const imageOrigin = "https://image-cdn.test";
const imageBytes = Buffer.from("provider image bytes");
const prompt = "Illustrate the new release at sunrise";
const inputSafetyMessage =
  "The content could not be processed because it contained material flagged by a content checker.";
const inputSafety = Object.freeze({
  type: "content_policy_violation",
  loc: ["body", "prompt"],
  msg: inputSafetyMessage,
});
const closePending = Object.freeze({
  status: "ERROR",
  payload: { detail: [inputSafety] },
});

function mockProvider() {
  const requests: {
    callback: URL;
    body: unknown;
    path: string;
    authorization: string | null;
  }[] = [];
  server.use(
    http.post("https://queue.fal.run/*", async ({ request }) => {
      const url = new URL(request.url);
      const rawCallback = url.searchParams.get("fal_webhook");
      if (!rawCallback) {
        throw new Error(
          "Expected a signed callback URL from the image-generation service",
        );
      }
      requests.push({
        callback: new URL(rawCallback),
        body: await request.json(),
        path: url.pathname,
        authorization: request.headers.get("authorization"),
      });
      const key = `https://queue.fal.run/requests/image-${requests.length}`;
      return HttpResponse.json({
        request_id: `image-${requests.length}`,
        response_url: key,
        status_url: `${key}/status`,
      });
    }),
    http.get("https://queue.fal.run/requests/:id", () => {
      return HttpResponse.json(successfulImage().payload, {
        headers: { "x-fal-billable-units": "0.053" },
      });
    }),
    http.get(`${imageOrigin}/:image`, ({ params }) => {
      const suffix = String(params.image).split(".").at(-1);
      const contentType = suffix === "jpg" ? "image/jpeg" : `image/${suffix}`;
      return new HttpResponse(new Uint8Array(imageBytes), {
        headers: { "content-type": contentType },
      });
    }),
  );
  return requests;
}

async function activeImage(
  model = "openai/gpt-image-2.6-sunburst",
  credits = 1000,
) {
  mockEnv("FAL_KEY", "image-fixture-fal-key");
  mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.test");
  context.mocks.ably.createTokenRequest.mockResolvedValue(tokenRequest);
  context.mocks.ably.publish.mockResolvedValue(undefined);
  const requests = mockProvider();
  const owner = await createImageRun(context, model, credits, {
    providerCleanupBody: closePending,
  });
  const headers = { authorization: `Bearer ${owner.token}` };
  function session() {
    createRouteMocks(context).clerk.session(
      owner.userId,
      owner.orgId,
      owner.actor.orgRole,
    );
    return { authorization: "Bearer clerk-session" };
  }
  function submit(body: ImageIoGenerateRequest = {}, caller = headers) {
    return owner.run(() => {
      return generate.post({
        headers: caller,
        body: { prompt, size: "1024x1024", ...body },
      });
    });
  }
  async function settle(generationId: string, body: object) {
    const request = requests.find(({ callback }) => {
      return callback.pathname.endsWith(`/${generationId}`);
    });
    const token = request?.callback.searchParams.get("token");
    if (!request || !token) {
      throw new Error("Expected the callback issued for this generation");
    }
    const visualKey = request.callback.searchParams.get("visualKey");
    await owner.run(() => {
      return accept(
        callbacks.post({
          params: { generationId },
          query: { token, ...(visualKey ? { visualKey } : {}) },
          body: JSON.stringify(body),
          extraHeaders: { "content-type": "application/json" },
        }),
        [200],
      );
    });
  }
  return { ...owner, headers, session, requests, submit, settle };
}

type ActiveImage = Awaited<ReturnType<typeof activeImage>>;

function imageThreadId(image: ActiveImage): string {
  const threadId = image.execution.platformEnvironment.OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error("Expected image run to carry a chat thread id");
  }
  return threadId;
}

async function readGeneration(
  image: ActiveImage,
  generationId: string,
  headers = image.headers,
) {
  return (
    await accept(generations.get({ headers, params: { generationId } }), [200])
  ).body;
}

async function imageCredits(image: ActiveImage) {
  return (await accept(billing.get({ headers: image.session() }), [200])).body
    .credits;
}

async function usageRecord(image: ActiveImage) {
  return (
    await accept(usage.get({ headers: image.session(), query: {} }), [200])
  ).body;
}

async function expectImageSlotsFull(image: ActiveImage) {
  const app = createImageIoTestApp(context, image);
  const response = await app.request("/api/image-io/generate", {
    method: "POST",
    headers: { ...image.headers, "content-type": "application/json" },
    body: JSON.stringify({ prompt, size: "1024x1024" }),
  });
  expect(response.status).toBe(429);
  await expect(response.json()).resolves.toStrictEqual({
    error: {
      code: "BUILT_IN_RUN_CONCURRENCY_LIMIT",
      message:
        "This run already has 3 built-in generations in progress, which is the limit. Keep at most 3 in flight and start the next one only after an earlier one finishes.",
    },
  });
}

function artifactWrites() {
  return context.mocks.s3.send.mock.calls.flatMap(([command]) => {
    return command instanceof PutObjectCommand &&
      command.input.Bucket === "test-private-artifacts"
      ? [command.input]
      : [];
  });
}

function successfulImage(file = "result.png", width = 1024, height = 1024) {
  return {
    status: "OK",
    payload: {
      images: [{ url: `${imageOrigin}/${file}`, width, height }],
      revised_prompt: "A warm sunrise at the launch",
    },
  };
}

function imageEvents(generationId: string, status: "completed" | "failed") {
  return context.mocks.ably.publish.mock.calls.flatMap(([event, body]) => {
    return event === `built-in-generation:${generationId}` &&
      typeof body === "object" &&
      body !== null &&
      "status" in body &&
      body.status === status
      ? [body]
      : [];
  });
}

async function assertFalRejection(
  detail: { type: string; loc: readonly (string | number)[]; msg: string },
  error: { code: string; message: string },
  status = 422,
) {
  const image = await activeImage();
  const { body } = await accept(image.submit(), [202]);
  const id = body.generationId;
  await image.settle(id, {
    status: "ERROR",
    error: `Unexpected status code: ${status}`,
    payload: {
      detail: [
        {
          ...detail,
          input: "private-provider-input",
          context: {
            url: "https://private-reference.test/image.png",
            requestId: "provider-request-private",
          },
        },
      ],
    },
  });
  return assertFailedImage(image, id, error);
}

async function assertFailedImage(
  image: ActiveImage,
  id: string,
  error: { code: string; message: string },
) {
  const publicResult = await readGeneration(image, id);
  expect(publicResult).toMatchObject({ error });
  expect(publicResult).not.toHaveProperty("result");
  const notifications = imageEvents(id, "failed");
  expect(notifications).toStrictEqual([
    expect.objectContaining({ status: "failed", error }),
  ]);
  expect(JSON.stringify([publicResult, notifications])).not.toMatch(
    /private-provider-input|private-reference\.test|provider-request-private|Unexpected status code/u,
  );
  expect(artifactWrites()).toStrictEqual([]);
  await expect(imageCredits(image)).resolves.toBe(image.initialCredits);
  await expect(usageRecord(image)).resolves.toMatchObject({
    totalCredits: 0,
    rows: [],
  });
  return publicResult;
}

const inputSafetyRejected = Object.freeze({
  code: "GENERATION_INPUT_SAFETY_REJECTED",
  message: "The prompt or reference image was blocked by the safety filter.",
});
const outputSafetyBlocked = Object.freeze({
  code: "GENERATION_OUTPUT_SAFETY_BLOCKED",
  message: "The generated image was blocked by the safety filter.",
});
const mediaUnreachable = Object.freeze({
  code: "GENERATION_INPUT_MEDIA_UNREACHABLE",
  message: "An input image could not be downloaded by the generation provider.",
});
const invalidParameters = Object.freeze({
  code: "GENERATION_INVALID_PARAMETERS",
  message: "The image generation request contains invalid parameters.",
});
const generationFailed = Object.freeze({
  code: "GENERATION_FAILED",
  message: "Image generation failed.",
});
const firstReferenceInput = "https://private-reference.test/image.png";

function schemeError(scheme: string) {
  return {
    type: "value_error",
    loc: ["body", "image_urls"],
    msg: `Value error, Invalid URL scheme '${scheme}' in image URL. Only http://, https://, and data: URLs are supported. Browser-only URLs like blob: cannot be used.`,
  };
}

test("rejects an unauthenticated Fal callback before processing its payload", async () => {
  const response = await accept(
    callbacks.post({
      params: { generationId: randomUUID() },
      query: { visualKey: "abc", token: "invalid" },
      body: "null",
      extraHeaders: { "content-type": "application/json" },
    }),
    [401],
  );
  expect(response.body).toStrictEqual({ error: "Invalid token" });
});

test(
  "image-io-generate-018 returns an actionable input safety result without charges",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      assertFalRejection(inputSafety, inputSafetyRejected, 503),
    ).resolves.toMatchObject({ status: "failed" });
  },
);

const policyViolation = Object.freeze({
  type: "content_policy_violation",
  loc: ["body", "image_urls", 0],
  msg: "Request rejected by partner content policy",
  input: "private-provider-input",
  categories: ["model_moderated"],
});

test.each([
  {
    scenario: "a partner-moderated reference image policy rejection",
    status: 422,
    detail: [policyViolation],
    error: inputSafetyRejected,
  },
  {
    scenario: "a generic body policy rejection without provider wording",
    status: 422,
    detail: [{ type: "content_policy_violation", loc: ["body"] }],
    error: inputSafetyRejected,
  },
  {
    scenario: "a policy rejection without a location",
    status: 422,
    detail: [
      {
        type: "content_policy_violation",
        msg: "Content policy violation",
      },
    ],
    error: inputSafetyRejected,
  },
  {
    scenario: "multiple policy rejections across prompt and reference inputs",
    status: 422,
    detail: [
      inputSafety,
      {
        type: "content_policy_violation",
        loc: ["body", "input", "prompt"],
        msg: "Prompt flagged by model moderation",
      },
    ],
    error: inputSafetyRejected,
  },
  {
    scenario: "a structured output safety filter policy rejection",
    status: 422,
    detail: [
      {
        type: "content_policy_violation",
        loc: ["body"],
        msg: outputSafetyBlocked.message,
      },
    ],
    error: outputSafetyBlocked,
  },
  {
    scenario: "mixed policy rejection and downstream service failure",
    status: 422,
    detail: [policyViolation, { type: "downstream_service_error" }],
    error: generationFailed,
  },
  {
    scenario: "mixed output safety and input policy rejections",
    status: 422,
    detail: [
      {
        type: "content_policy_violation",
        loc: ["body"],
        msg: outputSafetyBlocked.message,
      },
      policyViolation,
    ],
    error: generationFailed,
  },
  {
    scenario: "a policy rejection with a malformed location",
    status: 422,
    detail: [{ ...policyViolation, loc: "body.prompt" }],
    error: generationFailed,
  },
  {
    scenario: "a policy rejection mixed with a malformed detail entry",
    status: 422,
    detail: [policyViolation, "unexpected-entry"],
    error: generationFailed,
  },
])(
  "classifies $scenario",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async ({ status, detail, error }) => {
    const image = await activeImage();
    const { body } = await accept(
      image.submit({ imageUrls: [firstReferenceInput] }),
      [202],
    );
    const id = body.generationId;
    await image.settle(id, {
      status: "ERROR",
      error: `Unexpected status code: ${status}`,
      payload: { detail },
    });
    const publicResult = await assertFailedImage(image, id, error);
    expect(publicResult.status).toBe("failed");
    expect(JSON.stringify(publicResult)).not.toMatch(
      /partner content policy|model_moderated|Prompt flagged by model moderation/u,
    );
  },
);

test(
  "image-io-generate-019 gives the member a recoverable reference download error",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      assertFalRejection(
        {
          type: "file_download_error",
          loc: ["body", "input", "image_urls", 0],
          msg: "Failed to download the file. Please check if the URL is accessible and try again.",
        },
        mediaUnreachable,
      ),
    ).resolves.toMatchObject({ status: "failed" });
  },
);

const downloadError = Object.freeze({
  type: "file_download_error",
  loc: ["body", "image_urls", 0],
  msg: "File download error",
  input: firstReferenceInput,
});
const secondInput = "https://private-reference.test/second.png";

test.each([
  {
    scenario: "Fal's short download message",
    status: 422,
    detail: [downloadError],
    error: mediaUnreachable,
  },
  {
    scenario: "two input downloads with different provider wording",
    status: 422,
    detail: [
      downloadError,
      {
        type: "file_download_error",
        loc: ["body", "image_urls", 1],
        msg: `Could not retrieve ${secondInput}`,
        input: secondInput,
      },
    ],
    error: mediaUnreachable,
  },
  {
    scenario: "a download failure with an unknown location",
    status: 422,
    detail: [downloadError, { ...downloadError, loc: ["body", "output"] }],
    error: generationFailed,
  },
  {
    scenario: "mixed input and provider failures",
    status: 422,
    detail: [downloadError, { type: "downstream_service_error" }],
    error: generationFailed,
  },
  {
    scenario: "a short download message with a 503 status",
    status: 503,
    detail: [downloadError],
    error: mediaUnreachable,
  },
  {
    scenario: "an input download without a message or outer status",
    status: undefined,
    detail: [{ type: "file_download_error", loc: ["body", "image_urls", 0] }],
    error: mediaUnreachable,
  },
  {
    scenario: "a download error without an input location",
    status: 422,
    detail: [{ type: "file_download_error", msg: downloadError.msg }],
    error: generationFailed,
  },
])(
  "reports the public image error for $scenario",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async ({ status, detail, error }) => {
    const image = await activeImage();
    const { body } = await accept(
      image.submit({ imageUrls: [downloadError.input, secondInput] }),
      [202],
    );
    const id = body.generationId;
    await image.settle(id, {
      status: "ERROR",
      error:
        status === undefined ? undefined : `Unexpected status code: ${status}`,
      payload: { detail },
    });
    await expect(assertFailedImage(image, id, error)).resolves.toMatchObject({
      status: "failed",
    });
  },
);

test(
  "image-io-generate-020 maps a provider rejection of a reference with no usable protocol",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      assertFalRejection(schemeError(":"), mediaUnreachable),
    ).resolves.toMatchObject({ status: "failed" });
  },
);

test(
  "image-io-generate-021 maps a provider rejection of a local-file reference",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      assertFalRejection(schemeError("file:"), mediaUnreachable),
    ).resolves.toMatchObject({ status: "failed" });
  },
);

test(
  "image-io-generate-022 tells the member when the provider cannot read reference media",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      assertFalRejection(
        {
          type: "image_load_error",
          loc: ["body", "image_url"],
          msg: "Failed to load the image. Please ensure the image file is not corrupted and is in a supported format.",
        },
        {
          code: "GENERATION_INPUT_MEDIA_INVALID",
          message:
            "An input image could not be read by the generation provider.",
        },
      ),
    ).resolves.toMatchObject({ status: "failed" });
  },
);

test(
  "image-io-generate-023 reports a prompt and reference combination the provider rejected",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      assertFalRejection(
        {
          type: "invalid_request",
          loc: ["prompt"],
          msg: "Could not generate images with the given prompts and images. Please try again with different inputs.",
        },
        invalidParameters,
      ),
    ).resolves.toMatchObject({ status: "failed" });
  },
);

test(
  "image-io-generate-024 reports a provider-rejected aspect ratio without billing",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      assertFalRejection(
        {
          type: "literal_error",
          loc: ["body", "aspect_ratio"],
          msg: "Input should be 'auto', '21:9', '16:9', '3:2', '4:3', '5:4', '1:1', '4:5', '3:4', '2:3', '9:16', '4:1', '1:4', '8:1' or '1:8'",
        },
        invalidParameters,
      ),
    ).resolves.toMatchObject({ status: "failed" });
  },
);

test(
  "image-io-generate-026 surfaces the provider's minimum prompt constraint without billing",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      assertFalRejection(
        {
          type: "string_too_short",
          loc: ["body", "prompt"],
          msg: "String should have at least 3 characters",
        },
        invalidParameters,
      ),
    ).resolves.toMatchObject({ status: "failed" });
  },
);

test(
  "image-io-generate-005 keeps the dispatched model after a member changes their preference",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const image = await activeImage("bytedance-seed/seedream-5-5");
    server.use(
      http.get("https://queue.fal.run/requests/image-1", () => {
        return HttpResponse.json(successfulImage().payload, {
          headers: { "x-fal-billable-units": "1" },
        });
      }),
    );
    expect(image.execution.platformEnvironment.OKOU_RUN_IMAGE_MODEL).toBe(
      "seedream-5.5",
    );
    await accept(
      preferences.update({
        headers: image.session(),
        body: {
          selectedModel: "claude-fable-5-1",
          serviceTier: null,
          selectedImageModel: "gpt-image-2",
        },
      }),
      [200],
    );
    const fromRun = await accept(image.submit(), [202]);
    const fromMember = await accept(image.submit({}, image.session()), [202]);
    expect(
      image.requests.map(({ path }) => {
        return path;
      }),
    ).toStrictEqual([
      "/bytedance/seedream/v5.5/text-to-image",
      "/openai/gpt-image-2.6/sunburst/text-to-image",
    ]);
    await image.settle(fromRun.body.generationId, successfulImage());
    await image.settle(fromMember.body.generationId, successfulImage());
  },
);

test(
  "a dispatched Qwen Image 3.5 Run keeps its fal endpoint and price after the member switches back to 3",
  { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const qwen3 = "alibaba/qwen-image-3/text-to-image";
    const image = await activeImage(qwen3, 0);
    await createAuthDeviceSupportApi(context).updateFeatureSwitches(
      image.actor,
      {
        qwenImage35: false,
      },
    );
    const fromMember = await accept(image.submit({}, image.session()), [202]);
    const { body } = await accept(image.submit(), [202]);
    expect(
      image.requests.map(({ path }) => {
        return path;
      }),
    ).toStrictEqual([
      "/alibaba/qwen-image-3/text-to-image",
      "/alibaba/qwen-image-3.5/text-to-image",
    ]);
    await image.settle(fromMember.body.generationId, successfulImage());
    await expect(
      readGeneration(image, fromMember.body.generationId, image.session()),
    ).resolves.toMatchObject({
      status: "completed",
      result: { model: qwen3, provider: "fal", creditsCharged: 40 },
    });
    await image.settle(body.generationId, successfulImage());
    await expect(
      readGeneration(image, body.generationId),
    ).resolves.toMatchObject({
      status: "completed",
      result: {
        model: "alibaba/qwen-image-3.5",
        provider: "fal",
        creditsCharged: 12,
      },
    });
  },
);

test(
  "image-io-generate-008 settles an admitted image after the member cancels its Run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const image = await activeImage();
    const { body } = await accept(image.submit(), [202]);
    const channelName = `user-org:${image.userId}:${image.orgId}:generation:${body.generationId}`;
    expect(body).toMatchObject({
      status: "queued",
      realtime: { channelName },
    });
    expect(context.mocks.ably.createTokenRequest).toHaveBeenCalledWith(
      expect.objectContaining({
        capability: { [channelName]: ["subscribe"] },
        timestamp: expect.any(Number),
      }),
    );
    await image.cancelRun();
    const afterCancel = await accept(image.submit(), [403]);
    expect(afterCancel.body).toStrictEqual({
      error: {
        code: "FORBIDDEN",
        message: "This run is no longer active",
      },
    });
    expect(image.requests).toHaveLength(1);
    await image.settle(body.generationId, successfulImage());
    expect(
      channelsPublishedTo(
        context.mocks,
        `built-in-generation:${body.generationId}`,
      ),
    ).toStrictEqual([channelName]);
    await expect(
      readGeneration(image, body.generationId, image.session()),
    ).resolves.toMatchObject({
      status: "completed",
      result: {
        creditsCharged: 53,
        billingCategory: "fal.cost_microusd",
      },
    });
    await expect(imageCredits(image)).resolves.toBe(image.initialCredits - 53);
    await expect(
      runs.readThreadRunOutcome(image.actor, imageThreadId(image), image.runId),
    ).resolves.toMatchObject({
      status: "cancelled",
    });
  },
);

test(
  "image-io-generate-010 admits three pending images and rejects a fourth before it reaches Fal",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const image = await activeImage("openai/gpt-image-2.6-sunburst", 10_000);
    await accept(image.submit(), [202]);
    await accept(image.submit(), [202]);
    await accept(image.submit(), [202]);
    await expectImageSlotsFull(image);
    expect(image.requests).toStrictEqual(
      Array.from({ length: 3 }, () => {
        return expect.objectContaining({
          authorization: "Key image-fixture-fal-key",
          body: expect.objectContaining({
            prompt,
            image_size: { width: 1024, height: 1024 },
            num_images: 1,
            output_format: "png",
            quality: "medium",
            background: "auto",
          }),
        });
      }),
    );
    await expect(imageCredits(image)).resolves.toBe(image.initialCredits);
  },
);

test(
  "image-io-generate-012 reclaims one image slot on completion and keeps it occupied on callback replay",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const image = await activeImage("openai/gpt-image-2.6-sunburst", 10_000);
    const first = await accept(image.submit({ outputFormat: "webp" }), [202]);
    await accept(image.submit(), [202]);
    await accept(image.submit(), [202]);
    await expectImageSlotsFull(image);

    const id = first.body.generationId;
    const completion = successfulImage("result.webp");
    await image.settle(id, completion);
    await expect(readGeneration(image, id)).resolves.toMatchObject({
      status: "completed",
      result: { creditsCharged: 53, contentType: "image/webp" },
    });
    await expect(imageCredits(image)).resolves.toBe(image.initialCredits - 53);

    const replacement = await accept(image.submit(), [202]);
    expect(replacement.body.generationId).not.toBe(id);
    await image.settle(id, completion);
    await expectImageSlotsFull(image);
    expect(image.requests).toHaveLength(4);
    await expect(imageCredits(image)).resolves.toBe(image.initialCredits - 53);
  },
);

test(
  "image-io-generate-013 publishes and bills a private WebP once after repeated provider callbacks",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const image = await activeImage("openai/gpt-image-2.6-sunburst", 10_000);
    const { body } = await accept(
      image.submit({
        quality: "auto",
        background: "opaque",
        outputFormat: "webp",
      }),
      [202],
    );
    const id = body.generationId;
    const completion = successfulImage("result.webp");
    await image.settle(id, completion);
    await image.settle(id, completion);
    await image.settle(id, closePending);
    const result = await readGeneration(image, id);
    expect(result).toMatchObject({
      status: "completed",
      result: {
        contentType: "image/webp",
        size: imageBytes.length,
        creditsCharged: 53,
        model: "openai/gpt-image-2.6-sunburst",
        provider: "fal",
        privateArtifacts: true,
        quality: "auto",
        background: "opaque",
        outputFormat: "webp",
        url: expect.stringMatching(/\/artifacts\//u),
      },
    });
    expect(result).not.toHaveProperty("result.sourceUrl");
    expect(result).not.toHaveProperty("result.embedUrl");
    expect(imageEvents(id, "completed")).toHaveLength(1);
    expect(artifactWrites()).toStrictEqual([
      expect.objectContaining({ ContentType: "image/webp", Body: imageBytes }),
    ]);
    await expect(imageCredits(image)).resolves.toBe(image.initialCredits - 53);
    await expect(usageRecord(image)).resolves.toMatchObject({
      totalCredits: 53,
      rows: [expect.objectContaining({ credits: 53 })],
    });
    await expect(
      runs.readThreadRunOutcome(image.actor, imageThreadId(image), image.runId),
    ).resolves.toMatchObject({
      status: "running",
    });
  },
);

test(
  "image-io-generate-014 settles an output rejection once and returns its admission slot",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const image = await activeImage();
    const { body } = await accept(image.submit(), [202]);
    const id = body.generationId;
    const failed = {
      status: "ERROR",
      error: "Unexpected status code: 422",
      payload: {
        detail: "The generated image was blocked by the safety filter.",
        input: "private-provider-input",
        requestId: "provider-request-private",
      },
    };
    await Promise.all([image.settle(id, failed), image.settle(id, failed)]);
    const error = {
      code: "GENERATION_OUTPUT_SAFETY_BLOCKED",
      message: "The generated image was blocked by the safety filter.",
    };
    const result = await readGeneration(image, id);
    expect(result).toMatchObject({ status: "failed", error });
    expect(JSON.stringify(result)).not.toMatch(
      /private-provider-input|provider-request-private|Unexpected status code/u,
    );
    await image.settle(id, failed);
    await image.settle(id, successfulImage());
    await expect(readGeneration(image, id)).resolves.toStrictEqual(result);
    expect(imageEvents(id, "failed")).toHaveLength(1);
    for (let index = 0; index < 3; index += 1) {
      await accept(image.submit(), [202]);
    }
    expect(artifactWrites()).toStrictEqual([]);
    await expect(imageCredits(image)).resolves.toBe(image.initialCredits);
    await expect(usageRecord(image)).resolves.toMatchObject({
      totalCredits: 0,
      rows: [],
    });
  },
);

test(
  "image-io-generate-066 settles a private FLUX image using the provider's megapixels",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const image = await activeImage("fal-ai/flux-pro/v1.1");
    const { body } = await accept(
      image.submit({ size: "1536x1024", outputFormat: "jpeg", seed: 99 }),
      [202],
    );
    await image.settle(
      body.generationId,
      successfulImage("result.jpg", 1536, 1024),
    );
    expect(image.requests).toStrictEqual([
      expect.objectContaining({
        body: expect.objectContaining({
          image_size: { width: 1536, height: 1024 },
          output_format: "jpeg",
          seed: 99,
          safety_tolerance: "4",
          enhance_prompt: false,
        }),
      }),
    ]);
    await expect(
      readGeneration(image, body.generationId),
    ).resolves.toMatchObject({
      status: "completed",
      result: {
        creditsCharged: 80,
        model: "fal-ai/flux-pro/v1.1",
        provider: "fal",
        quality: "model-default",
        billingCategory: "output_megapixel",
        billingQuantity: 2,
        privateArtifacts: true,
        seed: 99,
        url: expect.stringMatching(/\/artifacts\/[^/]+/u),
      },
    });
    expect(artifactWrites()).toStrictEqual([
      expect.objectContaining({ ContentType: "image/jpeg", Body: imageBytes }),
    ]);
    await expect(imageCredits(image)).resolves.toBe(image.initialCredits - 80);
  },
);

test(
  "image-io-generate-027 reports an unavailable image provider without publishing or charging for an artifact",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const providerMessage = "Downstream service unavailable";
    const result = await assertFalRejection(
      {
        type: "downstream_service_unavailable",
        loc: ["body"],
        msg: providerMessage,
      },
      {
        code: "GENERATION_PROVIDER_UNAVAILABLE",
        message: "The image generation provider is temporarily unavailable.",
      },
    );
    expect(result.status).toBe("failed");
    expect(JSON.stringify(result)).not.toContain(providerMessage);
  },
);
