import assert from "node:assert/strict";
import {
  createServer,
  type IncomingMessage,
  type ServerResponse,
} from "node:http";
import { test } from "node:test";

import {
  completeRunnerOnboarding,
  createRunnerCheckout,
  enableRunnerDebugCapture,
  readRunnerSubscription,
} from "./runner-onboarding";

test("runner setup completes free onboarding and creates checkout through public authenticated APIs", async () => {
  const paths: string[] = [];
  await withApi(
    async (request, response) => {
      paths.push(request.method + " " + request.url);
      assert.equal(request.headers.authorization, "Bearer session-token");
      assert.equal(
        request.headers["x-vercel-protection-bypass"],
        "preview-bypass",
      );
      assert.match(
        String(request.headers["x-client-request-id"]),
        /^[0-9a-f-]{36}$/,
      );
      const chunks: Buffer[] = [];
      for await (const chunk of request) {
        chunks.push(Buffer.from(chunk));
      }
      const body: unknown = JSON.parse(Buffer.concat(chunks).toString());
      if (request.url === "/api/onboarding/complete") {
        assert.deepEqual(body, {});
        send(response, { onboardingComplete: true, needsOnboarding: false });
      } else {
        assert.deepEqual(body, {
          tier: "pro",
          memberUsagePacks: [{ memberId: "user_runner", usagePackUsd: 20 }],
          successUrl:
            "https://app.example.test/?billing=pro&billing_session_id={CHECKOUT_SESSION_ID}",
          cancelUrl: "https://app.example.test/",
        });
        send(response, { url: "https://checkout.stripe.com/c/pay/session" });
      }
    },
    async (apiUrl) => {
      const options = {
        apiUrl,
        clerkSessionToken: "session-token",
        vercelAutomationBypassSecret: "preview-bypass",
      };
      await completeRunnerOnboarding(options);
      const checkout = await createRunnerCheckout({
        ...options,
        appUrl: "https://app.example.test",
        memberId: "user_runner",
      });
      assert.equal(checkout, "https://checkout.stripe.com/c/pay/session");
      assert.deepEqual(paths, [
        "POST /api/onboarding/complete",
        "POST /api/billing/usage-pack-checkout",
      ]);
    },
  );
});

test("runner route checks opt into a bounded capture window with the member session", async () => {
  const requests: unknown[] = [];
  await withApi(
    async (request, response) => {
      assert.equal(request.headers.authorization, "Bearer session-token");
      const body: Buffer[] = [];
      for await (const chunk of request) {
        body.push(Buffer.from(chunk));
      }
      requests.push([
        request.method,
        request.url,
        JSON.parse(Buffer.concat(body).toString()),
      ]);
      send(
        response,
        request.url === "/api/feature-switches"
          ? { effectiveSwitches: { _debug: true } }
          : { debugRunUntil: new Date(Date.now() + 3600000).toISOString() },
      );
    },
    async (apiUrl) => {
      await enableRunnerDebugCapture({
        apiUrl,
        clerkSessionToken: "session-token",
      });
      assert.deepEqual(requests, [
        ["POST", "/api/feature-switches", { switches: { _debug: true } }],
        ["POST", "/api/user-preferences", { debugRunDuration: "1h" }],
      ]);
    },
  );
});

test("checkout failure reports its request ID and Retry-After without replaying the purchase", async () => {
  let requests = 0;
  let requestId: string | undefined;
  await withApi(
    (request, response) => {
      requests += 1;
      requestId = String(request.headers["x-client-request-id"]);
      response.setHeader("retry-after", "10");
      send(response, { error: { message: "Unavailable" } }, 503);
    },
    async (apiUrl) => {
      await assert.rejects(
        createRunnerCheckout({
          apiUrl,
          appUrl: "https://app.example.test",
          memberId: "user_runner",
          clerkSessionToken: "session-token",
        }),
        (error: unknown) => {
          assert.ok(error instanceof Error);
          assert.match(error.message, /HTTP 503/);
          assert.ok(requestId && error.message.includes(requestId));
          assert.match(error.message, /retry_after=10/);
          return true;
        },
      );
      assert.equal(requests, 1);
    },
  );
});

test("runner entitlement requires settled Pro, unrestricted models and the purchasing member's credits", async () => {
  const status = {
    orgId: "org_runner",
    tier: "pro",
    status: "active",
    hasSubscription: true,
    subscriptionStatus: "active",
    onboardingPaymentPending: true,
    restrictedBuiltInModels: false,
  };
  let memberId = "user_other";
  await withApi(
    (request, response) => {
      assert.equal(request.method, "GET");
      if (request.url === "/api/billing/status") {
        send(response, status);
        return;
      }
      assert.equal(request.url, "/api/billing/usage-pack-credits");
      send(response, {
        purchasedCredits: 20_000,
        hasUsagePack: true,
        memberCredits: [{ memberId, purchasedCredits: 20_000 }],
      });
    },
    async (apiUrl) => {
      const options = {
        apiUrl,
        clerkSessionToken: "session-token",
        organizationId: status.orgId,
        memberId: "user_runner",
      };
      assert.equal(await readRunnerSubscription(options), "pending");
      memberId = options.memberId;
      assert.equal(await readRunnerSubscription(options), "pending");
      status.onboardingPaymentPending = false;
      status.restrictedBuiltInModels = true;
      assert.equal(await readRunnerSubscription(options), "pending");
      status.restrictedBuiltInModels = false;
      assert.equal(await readRunnerSubscription(options), "ready");
      memberId = "user_other";
      assert.equal(await readRunnerSubscription(options), "pending");
    },
  );
});

test("runner setup rejects unsuccessful completion and non-Stripe checkout destinations", async () => {
  await withApi(
    (request, response) => {
      send(
        response,
        request.url === "/api/onboarding/complete"
          ? { onboardingComplete: false, needsOnboarding: true }
          : { url: "https://unexpected.example.test/" },
      );
    },
    async (apiUrl) => {
      const options = { apiUrl, clerkSessionToken: "session-token" };
      await assert.rejects(
        completeRunnerOnboarding(options),
        /did not return completed onboarding/,
      );
      await assert.rejects(
        createRunnerCheckout({
          ...options,
          appUrl: "https://app.example.test",
          memberId: "user_runner",
        }),
        /hosted Stripe Checkout/,
      );
    },
  );
});

async function withApi(
  handler: (
    request: IncomingMessage,
    response: ServerResponse,
  ) => void | Promise<void>,
  run: (apiUrl: string) => Promise<void>,
): Promise<void> {
  const server = createServer(handler);
  await new Promise<void>((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", resolve);
  });
  const address = server.address();
  assert.ok(address && typeof address !== "string");
  try {
    await run("http://127.0.0.1:" + address.port);
  } finally {
    await new Promise<void>((resolve, reject) =>
      server.close((error) => (error ? reject(error) : resolve())),
    );
  }
}

function send(response: ServerResponse, body: unknown, status = 200): void {
  response.writeHead(status, { "content-type": "application/json" });
  response.end(JSON.stringify(body));
}
