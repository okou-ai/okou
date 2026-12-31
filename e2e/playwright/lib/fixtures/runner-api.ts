// Preloaded only by the runner-token CLI tests. Exercise the real Stripe SDK
// and reject any network request outside the three expected HTTP contracts.
import assert from "node:assert/strict";
import { registerHooks } from "node:module";
import { BatchInterceptor } from "@mswjs/interceptors";
import nodeInterceptors from "@mswjs/interceptors/presets/node";
import Stripe from "stripe";

registerHooks({
  resolve(specifier, context, next) {
    if (
      specifier === "@playwright/test" ||
      specifier.startsWith("playwright")
    ) {
      throw new Error("Runner preparation loaded Playwright");
    }
    return next(specifier, context);
  },
});

const roles = [
  "runner-real-codex",
  "runner-mock-claude",
  "runner-real-codex-built-in",
];
const scenario = process.env.SCENARIO;
const jobRef = process.env.JOB_REF;
const started = new Set<string>();
const settled = new Set<string>();
const credited = new Set<string>();
const approved = new Map<string, string>();
const previewMisses = new Map<string, string>();
let devices = 0;

function gateway404() {
  return new Response("PRIVATE_EDGE_ERROR", {
    status: 404,
    headers: { "x-vm0-preview-gateway": "1" },
  });
}

function missOnce(request: Request, key: string) {
  const requestId = request.headers.get("x-client-request-id");
  assert.ok(requestId);
  const previous = previewMisses.get(key);
  if (previous) {
    assert.equal(requestId, previous);
    return false;
  }
  previewMisses.set(key, requestId);
  return true;
}

function metadata(id: string) {
  return {
    vm0_environment: "preview",
    job_ref: jobRef,
    orgId: `org_${id}`,
    tier: "pro",
    purpose: "usage_pack_subscription",
    usagePackSubscriptionId: `00000000-0000-4000-8000-00000000000${id}`,
    priceId: "price_plan",
  };
}

async function clerk(request: Request, path: string) {
  assert.equal(request.headers.get("authorization"), "Bearer sk_test_clerk");
  assert.equal(request.headers.has("x-vercel-protection-bypass"), false);
  const id = path.match(/_(\d)/)?.[1];
  if (path.startsWith("/v1/organizations/") && id) {
    started.add(id);
    return Response.json({
      id: `org_${id}`,
      created_by: `user_${id}`,
      private_metadata: {
        vm0CiTest: {
          jobRef,
          generation: scenario === "wrong-owner" ? "900-2" : "900-1",
          role: roles[Number(id) - 1],
        },
      },
    });
  }
  assert.equal(started.size, 3, "all three runners must start together");
  assert.equal(request.method, "POST");
  if (path === "/v1/sessions") {
    const { user_id, active_organization_id } = await request.json();
    const runner = user_id.slice(-1);
    assert.equal(active_organization_id, `org_${runner}`);
    return Response.json({
      id: `sess_${runner}`,
      user_id,
      status: "active",
      last_active_organization_id:
        scenario === "wrong-session" ? "org_other" : active_organization_id,
    });
  }
  assert.equal(path, `/v1/sessions/sess_${id}/tokens`);
  assert.deepEqual(await request.json(), { expires_in_seconds: 300 });
  if (scenario === "invalid-json") {
    return new Response("PRIVATE_PROVIDER_ERROR");
  }
  return Response.json({ jwt: `private_jwt_${id}` });
}

async function stripe(request: Request, url: URL) {
  assert.equal(request.headers.get("authorization"), "Bearer sk_test_stripe");
  assert.equal(request.headers.has("x-vercel-protection-bypass"), false);
  if (request.method === "GET") {
    const id = url.pathname.slice(-1);
    assert.equal(url.pathname, `/v1/checkout/sessions/cs_test_${id}`);
    assert.deepEqual([...url.searchParams.values()].sort(), [
      "customer",
      "line_items",
    ]);
    if (scenario === "invalid-stripe-response") {
      return new Response("PRIVATE_PROVIDER_ERROR", { status: 502 });
    }
    const customer = {
      id: `cus_${id}`,
      livemode: false,
      metadata: {
        vm0_environment: "preview",
        job_ref: jobRef,
        orgId: scenario === "wrong-customer" ? "org_other" : `org_${id}`,
      },
    };
    return Response.json({
      id: `cs_test_${id}`,
      object: "checkout.session",
      customer,
      mode: "subscription",
      status: "open",
      subscription: null,
      livemode: scenario === "live-session",
      metadata: {
        ...metadata(id),
        job_ref: scenario === "wrong-job" ? "pr-456" : jobRef,
        ...(scenario === "bad-snapshot"
          ? { usagePackSubscriptionId: "invalid" }
          : {}),
      },
      line_items: {
        has_more: false,
        data: ["price_pack", "price_plan"].map((price) => ({
          price: {
            id: price,
            active: true,
            currency: "usd",
            livemode: scenario === "live-price",
            recurring: { interval: "month", interval_count: 1 },
          },
          quantity: 1,
        })),
      },
    });
  }

  const body = new URLSearchParams(await request.text());
  const id = body.get("customer")?.slice(-1);
  assert.ok(id);
  const key = `runner:${metadata(id).usagePackSubscriptionId}`;
  if (url.pathname === "/v1/payment_methods/pm_card_visa/attach") {
    assert.equal(request.headers.get("idempotency-key"), `${key}:card`);
    return Response.json({
      id: `pm_${id}`,
      customer: `cus_${id}`,
      livemode: false,
    });
  }
  assert.equal(url.pathname, "/v1/subscriptions");
  assert.equal(request.headers.get("idempotency-key"), `${key}:subscription`);
  assert.equal(body.get("default_payment_method"), `pm_${id}`);
  assert.equal(body.get("payment_behavior"), "error_if_incomplete");
  assert.equal(body.get("cancel_at_period_end"), "true");
  assert.equal(body.get("expand[0]"), "latest_invoice");
  for (const [field, value] of Object.entries(metadata(id))) {
    assert.equal(body.get(`metadata[${field}]`), value);
  }
  const items = ["price_pack", "price_plan"].map((price, index) => {
    assert.equal(body.get(`items[${index}][price]`), price);
    assert.equal(body.get(`items[${index}][quantity]`), "1");
    return { price: { id: price }, quantity: 1 };
  });
  if (scenario === "stripe-error") {
    return Response.json(
      {
        error: {
          type: "invalid_request_error",
          message: "PRIVATE_PROVIDER_ERROR",
        },
      },
      { status: 400, headers: { "request-id": "req_fixture" } },
    );
  }
  return Response.json({
    id: `sub_${id}`,
    customer: `cus_${id}`,
    livemode: false,
    status: "active",
    items: { data: items, has_more: false },
    metadata: metadata(id),
    latest_invoice: {
      id: `in_${id}`,
      object: "invoice",
      customer: `cus_${id}`,
      livemode: false,
      status:
        scenario === "unpaid" || (scenario === "partial" && id === "2")
          ? "open"
          : "paid",
      billing_reason: "subscription_create",
      currency: "usd",
      amount_paid: 2000,
      parent: {
        subscription_details: {
          subscription:
            scenario === "unrelated-invoice" ? "sub_other" : `sub_${id}`,
          metadata: metadata(id),
        },
      },
      lines: {
        has_more: false,
        data: [
          {
            id: `il_${id}`,
            amount: 2000,
            quantity: 1,
            pricing: { price_details: { price: "price_pack" } },
          },
        ],
      },
    },
  });
}

async function webhook(request: Request) {
  assert.equal(request.headers.has("authorization"), false);
  const event = await Stripe.webhooks.constructEventAsync(
    await request.text(),
    request.headers.get("stripe-signature") ?? "",
    "whsec_fixture",
    undefined,
    Stripe.createSubtleCryptoProvider(),
  );
  assert.equal(event.livemode, false);
  assert.ok(
    event.type === "checkout.session.completed" ||
      event.type === "invoice.paid",
  );
  const id = event.data.object.id?.slice(-1);
  assert.ok(id);
  if (event.type === "checkout.session.completed") {
    assert.ok(settled.has(id), "Checkout raced the initial paid invoice");
    const session = event.data.object;
    assert.equal(session.invoice, `in_${id}`);
    assert.equal(session.id, `cs_test_${id}`);
    assert.equal(session.customer, `cus_${id}`);
    assert.equal(session.subscription, `sub_${id}`);
    assert.equal(session.payment_status, "paid");
    assert.deepEqual(session.metadata, metadata(id));
    assert.equal(session.url, undefined);
    if (scenario === "checkout-error") {
      return new Response("PRIVATE_PROVIDER_ERROR", { status: 500 });
    }
    if (
      scenario === "gateway-404" &&
      id === "3" &&
      missOnce(request, event.id)
    ) {
      return gateway404();
    }
  } else {
    assert.equal(event.type, "invoice.paid");
    assert.equal(event.data.object.id, `in_${id}`);
    assert.equal(event.data.object.lines.data[0].id, `il_${id}`);
    assert.deepEqual(
      event.data.object.parent?.subscription_details?.metadata,
      metadata(id),
    );
    if (scenario === "webhook-error") {
      return new Response("PRIVATE_PROVIDER_ERROR", {
        status: 401,
        headers: { "retry-after": "PRIVATE_PROVIDER_ERROR" },
      });
    }
    settled.add(id);
  }
  return new Response("OK");
}

async function preview(request: Request, path: string) {
  assert.equal(
    request.headers.get("x-vercel-protection-bypass"),
    "private_bypass",
  );
  if (path === "/api/webhooks/stripe") {
    return await webhook(request);
  }
  const auth = request.headers.get("authorization");
  if (path === "/api/cli/auth/device") {
    assert.equal(auth, null);
    return Response.json({ device_code: `private_code_${++devices}` });
  }
  if (path === "/api/cli/auth/token") {
    assert.equal(auth, null);
    const id = approved.get((await request.json()).device_code);
    assert.ok(id);
    return Response.json({ access_token: `private_token_${id}` });
  }
  const id = auth?.match(/^Bearer private_jwt_(\d)$/)?.[1];
  assert.ok(id);
  switch (path) {
    case "/api/onboarding/complete":
      if (scenario === "unmarked-404") {
        return new Response("PRIVATE_HOST_ERROR", { status: 404 });
      }
      if (scenario === "persistent-404") return gateway404();
      if (scenario === "api-404") {
        return Response.json(
          { error: "PRIVATE_API_ERROR" },
          {
            status: 404,
            headers: { "x-vm0-preview-gateway": "1" },
          },
        );
      }
      if (scenario === "gateway-404" && id === "2" && missOnce(request, path)) {
        return gateway404();
      }
      return Response.json({
        onboardingComplete: true,
        needsOnboarding: false,
      });
    case "/api/billing/status":
      return Response.json(
        settled.has(id) || scenario === "already-paid"
          ? {
              orgId: `org_${id}`,
              tier: "pro",
              hasSubscription: true,
              status: "active",
              subscriptionStatus: "active",
              restrictedBuiltInModels: false,
              onboardingPaymentPending: false,
            }
          : {
              orgId: `org_${id}`,
              tier: "limited-free-1",
              subscriptionStatus: null,
              hasSubscription: false,
            },
      );
    case "/api/billing/usage-pack-checkout":
      if (scenario === "purchase-404") return gateway404();
      assert.deepEqual((await request.json()).memberUsagePacks, [
        { memberId: `user_${id}`, usagePackUsd: 20 },
      ]);
      return Response.json({
        url:
          scenario === "live-url"
            ? "https://checkout.stripe.com/pay/cs_live_PRIVATE?session=cs_test_fixture"
            : `https://checkout.stripe.com/pay/cs_test_${id}#PRIVATE_CHECKOUT`,
      });
    case "/api/billing/usage-pack-credits": {
      if (!settled.has(id) && scenario !== "already-paid") {
        if (
          scenario === "gateway-404" &&
          id === "1" &&
          missOnce(request, path)
        ) {
          return gateway404();
        }
        return Response.json({
          hasUsagePack: false,
          purchasedCredits: 0,
          totalCredits: 400,
          memberCredits: [],
        });
      }
      const ready = credited.has(id) || scenario === "already-paid";
      credited.add(id);
      const purchasedCredits = ready ? 20_000 : 0;
      return Response.json({
        hasUsagePack: true,
        purchasedCredits,
        totalCredits: purchasedCredits + 400,
        memberCredits: [{ memberId: `user_${id}`, purchasedCredits }],
      });
    }
    case "/api/feature-switches":
      assert.notEqual(id, "3");
      return Response.json({});
    case "/api/user-preferences":
      assert.notEqual(id, "3");
      return Response.json({
        debugRunUntil: new Date(Date.now() + 3600000).toISOString(),
      });
    case "/api/cli/auth/approve":
      assert.ok(credited.has(id));
      approved.set((await request.json()).device_code, id);
      return Response.json({ success: true });
    default:
      assert.fail(`Unexpected preview request to ${path}`);
  }
}

// Intercept only inside this test child process. No unmatched request may
// reach the provider or preview.
const http = new BatchInterceptor({
  name: "runner-api",
  interceptors: nodeInterceptors,
});
http.apply();
process.once("exit", () => http.dispose());
http.on("request", async ({ request, initiator, controller }) => {
  const url = new URL(request.url);
  console.log(request.method, url.pathname);
  try {
    // The Node interceptor now exposes the wire request. Check fetch options
    // on the original Request, before Node adds the encoded body length.
    assert.ok(initiator instanceof Request);
    assert.equal(initiator.redirect, "error");
    if (url.origin === "https://api.clerk.com") {
      controller.respondWith(await clerk(request, url.pathname));
    } else if (url.origin === "https://api.stripe.com") {
      if (request.method !== "GET") {
        assert.equal(initiator.headers.has("content-length"), false);
      }
      controller.respondWith(await stripe(request, url));
    } else {
      assert.equal(url.origin, process.env.OKOU_API_BACKEND_URL);
      controller.respondWith(await preview(request, url.pathname));
    }
  } catch (error) {
    console.error("HTTP fixture mismatch", error);
    controller.respondWith(Response.error());
  }
});
