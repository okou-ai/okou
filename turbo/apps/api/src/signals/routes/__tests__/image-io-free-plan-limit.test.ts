import { Buffer } from "node:buffer";
import { randomUUID } from "node:crypto";

import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { billingStatusRoutes } from "../billing-status";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { mockClerkUsers } from "./helpers/clerk-users";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createPublicImageMember } from "./helpers/public-image-member";
import {
  createImageIoTestApp,
  createImageRun,
  postFalWebhookEnvelope,
  tokenRequest,
} from "./helpers/public-image-run";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);

const DAY_MS = 24 * 60 * 60 * 1000;
const GENERATE_PATH = "/api/image-io/generate";
const FAL_GPT_IMAGE_1_URL =
  "https://queue.fal.run/fal-ai/gpt-image-1/text-to-image";
const FAL_GPT_MEDIA_URL = "https://fal.media/files/test/free-plan-image.webp";
const IMAGE_REQUEST = JSON.stringify({
  prompt: "a small robot painting a sunflower",
  size: "1024x1024",
  quality: "auto",
  background: "opaque",
  outputFormat: "webp",
});
function completedImage(): Record<string, unknown> {
  return {
    status: "COMPLETED",
    payload: {
      images: [
        {
          url: FAL_GPT_MEDIA_URL,
          width: 1024,
          height: 1024,
          content_type: "image/webp",
        },
      ],
      prompt: "A small robot paints a sunflower.",
    },
  };
}

interface Member {
  readonly userId: string;
  readonly orgId: string;
}

function authHeaders() {
  return { authorization: "Bearer clerk-session" };
}

/** Records each Fal submission URL; its `fal_webhook` settles that image. */
function serveFalImages(): string[] {
  const requestUrls: string[] = [];
  server.use(
    http.post(FAL_GPT_IMAGE_1_URL, ({ request }) => {
      requestUrls.push(request.url);
      const requestId = `free-plan-image-${requestUrls.length}`;
      return HttpResponse.json({
        request_id: requestId,
        status_url: `https://queue.fal.run/test/requests/${requestId}/status`,
        response_url: `https://queue.fal.run/test/requests/${requestId}/response`,
      });
    }),
    http.get(FAL_GPT_MEDIA_URL, () => {
      return new HttpResponse(Buffer.from("fake image bytes"), {
        headers: { "Content-Type": "image/webp" },
      });
    }),
  );
  return requestUrls;
}

async function enableFreeImageLimit(member: Member): Promise<void> {
  await updateFeatureSwitchesForUser(context, member, {
    [FeatureSwitchKey.FreeImageQuota]: true,
  });
}

async function settleImage(
  app: ReturnType<typeof createImageIoTestApp>,
  requestUrl: string | undefined,
  body: Record<string, unknown> = completedImage(),
): Promise<void> {
  await postFalWebhookEnvelope(app, requestUrl ?? null, body);
  await flushWaitUntilForTest();
}

/** Cancels a Plan through Stripe so the workspace returns to the free plan. */
async function cancelPlan(
  fixture: Awaited<ReturnType<typeof createImageRun>>,
  subscriptionId: string,
): Promise<void> {
  await createWebhookCallbackApi(context).postStripeEvent(
    {
      id: `evt_free_image_plan_deleted_${randomUUID()}`,
      type: "customer.subscription.deleted",
      created: Math.floor(now() / 1000),
      data: {
        object: {
          id: subscriptionId,
          customer: fixture.customerId,
          status: "canceled",
          metadata: {},
          items: { data: [{ price: { id: env("OKOU_PRICE_PRO")?.[0] } }] },
        },
      },
    },
    [200],
    fixture.run,
  );
  await flushWaitUntilForTest();
  mocks.clerk.session(fixture.userId, fixture.orgId);
  const status = await accept(
    setupApp({ context, routes: billingStatusRoutes })(
      billingStatusContract,
    ).get({ headers: authHeaders() }),
    [200],
  );
  expect(status.body).toMatchObject({ tier: "limited-free-1" });
}

describe("free-plan built-in image limits", () => {
  beforeEach(() => {
    context.mocks.s3.send.mockResolvedValue({});
    context.mocks.ably.publish.mockResolvedValue(undefined);
    context.mocks.ably.createTokenRequest.mockResolvedValue(tokenRequest);
  });

  afterEach(async () => {
    clearMockNow();
    await flushWaitUntilForTest();
  });

  it("allows four images per free-plan Run and does not count failed images", async () => {
    const fixture = await createImageRun(context, "gpt-image-1", 10_000);
    await fixture.run(async () => {
      await cancelPlan(fixture, fixture.subscriptionId);
      mockClerkUsers(context, [{ id: fixture.userId, createdAt: now() }]);
      await enableFreeImageLimit(fixture);

      const requestUrls = serveFalImages();
      const app = createImageIoTestApp(context);
      const generate = () => {
        return fixture.request(app, GENERATE_PATH, {
          method: "POST",
          headers: { authorization: `Bearer ${fixture.token}` },
          body: IMAGE_REQUEST,
        });
      };
      for (let image = 0; image < 3; image++) {
        expect((await generate()).status).toBe(202);
      }
      await settleImage(app, requestUrls[0]);
      await settleImage(app, requestUrls[1]);
      await settleImage(app, requestUrls[2], {
        status: "ERROR",
        error: "Image provider failed",
      });

      // Two completed and two in-flight images reach the Run limit.
      expect((await generate()).status).toBe(202);
      expect((await generate()).status).toBe(202);
      const limited = await generate();

      expect(limited.status).toBe(402);
      await expect(limited.json()).resolves.toStrictEqual({
        error: {
          message:
            "Free plan limit reached: up to 4 images per run. Deliver the images already generated in this run and do not retry. Tell the user they can send a new message to generate more, and run `okou upgrade pro` to offer the upgrade.",
          code: "FREE_IMAGE_RUN_LIMIT",
        },
      });
      expect(requestUrls).toHaveLength(5);
    });
  });

  it("allows ten completed images per 30-day cycle counted from registration", async () => {
    const fixture = await createPublicImageMember(context, { credits: 10_000 });
    await fixture.run(async () => {
      const registeredAt = now() - 45 * DAY_MS;
      const resetsAt = new Date(registeredAt + 60 * DAY_MS);
      mockClerkUsers(context, [
        { id: fixture.userId, createdAt: registeredAt },
      ]);
      await enableFreeImageLimit(fixture);
      mocks.clerk.session(fixture.userId, fixture.orgId);
      await accept(
        setupApp({ context, routes: userModelPreferenceRoutes })(
          userModelPreferenceContract,
        ).update({
          headers: authHeaders(),
          body: {
            selectedModel: null,
            serviceTier: null,
            selectedImageModel: "gpt-image-1",
          },
        }),
        [200],
      );

      const requestUrls = serveFalImages();
      const app = createImageIoTestApp(context, fixture);
      const generate = () => {
        return app.request(GENERATE_PATH, {
          method: "POST",
          headers: authHeaders(),
          body: IMAGE_REQUEST,
        });
      };
      for (let image = 0; image < 10; image++) {
        expect((await generate()).status).toBe(202);
        await settleImage(app, requestUrls[image]);
      }
      const limited = await generate();

      expect(limited.status).toBe(402);
      await expect(limited.json()).resolves.toStrictEqual({
        error: {
          message: `Free plan limit reached: 10 images every 30 days. The allowance resets at ${resetsAt.toISOString()}. Deliver the images already generated and do not retry. Tell the user when the allowance resets, and run \`okou upgrade pro\` to offer the upgrade.`,
          code: "FREE_IMAGE_QUOTA_EXHAUSTED",
        },
      });
      expect(requestUrls).toHaveLength(10);

      mockNow(resetsAt);
      expect((await generate()).status).toBe(202);
      await settleImage(app, requestUrls[10]);
      expect(requestUrls).toHaveLength(11);
    });
  });

  it("does not limit a paid workspace and clears the free-plan count it replaces", async () => {
    const fixture = await createImageRun(context, "gpt-image-1", 10_000);
    await fixture.run(async () => {
      const registeredAt = now();
      await enableFreeImageLimit(fixture);
      const requestUrls = serveFalImages();
      const app = createImageIoTestApp(context);
      const generate = () => {
        // Plan changes reset the Clerk mocks this request relies on.
        mockClerkUsers(context, [
          { id: fixture.userId, createdAt: registeredAt },
        ]);
        mocks.clerk.session(fixture.userId, fixture.orgId);
        return fixture.request(app, GENERATE_PATH, {
          method: "POST",
          headers: authHeaders(),
          body: IMAGE_REQUEST,
        });
      };
      const generateCompletedImage = async () => {
        expect((await generate()).status).toBe(202);
        await settleImage(app, requestUrls.at(-1));
      };

      await cancelPlan(fixture, fixture.subscriptionId);
      for (let image = 0; image < 10; image++) {
        await generateCompletedImage();
      }
      expect((await generate()).status).toBe(402);

      const plan = await createRunsApi(context).grantProEntitlement(
        fixture.actor,
        { customerId: fixture.customerId },
      );
      await generateCompletedImage();

      await cancelPlan(fixture, plan.subscriptionId);
      await generateCompletedImage();
      expect(requestUrls).toHaveLength(12);
    });
  });
});
