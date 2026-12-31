// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { screen, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { startPlatformEntrypoint } from "../../lib/platform-entrypoint.ts";
import { testContext } from "../../signals/__tests__/test-helpers.ts";
import { prepareSignedOutDocument } from "./entrypoint-fixture.ts";

const context = testContext();

test("sign-in keeps the prompt for the user and removes it from analytics URLs and person properties", async () => {
  const destination = new URL(
    "/prompt?utm_source=ad&prompt=private%26text&template=brief&prom%70t=second#g",
    location.origin,
  );
  const signIn = new URL("/sign-in", location.origin);
  signIn.searchParams.set("redirect_url", destination.href);
  const { posthog, sentry } = prepareSignedOutDocument(context, signIn.href);
  startPlatformEntrypoint();
  const form = await screen.findByTestId("clerk-sign-in");
  expect(form).toHaveAttribute(
    "data-clerk-force-redirect-url",
    destination.href,
  );

  const capture = posthog.initializations[0]?.config?.before_send;
  if (typeof capture !== "function") {
    throw new Error("Missing PostHog before_send");
  }
  const clean = new URL(
    "/prompt?utm_source=ad&template=brief#g",
    location.origin,
  );
  const cleanSignIn = new URL(signIn);
  cleanSignIn.searchParams.set("redirect_url", clean.href);
  const firstVisit = new URL("/sign-up?gclid=click", location.origin);
  firstVisit.searchParams.set("sign_up_force_redirect_url", signIn.href);
  const cleanFirstVisit = new URL(firstVisit);
  cleanFirstVisit.searchParams.set(
    "sign_up_force_redirect_url",
    cleanSignIn.href,
  );
  const event = capture({
    uuid: crypto.randomUUID(),
    event: "Onboarding: StartClicked",
    properties: {
      $current_url: signIn.href,
      $referrer: destination.href,
      $session_entry_url: "/sign-up#/verify?" + signIn.searchParams,
      $session_entry_referrer: destination.href,
      $set: { $current_url: destination.href },
      $set_once: { $initial_referrer: signIn.href },
      prompt: "private text",
      prompt_length: 12,
      prompt_edited: true,
    },
    $set: { $referrer: destination.href },
    $set_once: { $initial_current_url: firstVisit.href },
  });
  expect(event?.properties).toStrictEqual({
    $current_url: cleanSignIn.href,
    $referrer: clean.href,
    $session_entry_url: "/sign-up#/verify?" + cleanSignIn.searchParams,
    $session_entry_referrer: clean.href,
    $set: { $current_url: clean.href },
    $set_once: { $initial_referrer: cleanSignIn.href },
    prompt_length: 12,
    prompt_edited: true,
  });
  expect(event?.$set).toStrictEqual({ $referrer: clean.href });
  expect(event?.$set_once).toStrictEqual({
    $initial_current_url: cleanFirstVisit.href,
  });
  const report = await sentry.initializations[0]?.options?.beforeSend?.(
    { type: undefined, request: { url: signIn.href } },
    {},
  );
  expect(report?.request?.url).toBe(cleanSignIn.href);
});

test("gift sign-in preserves the code for the user and redacts it from errors and analytics", async () => {
  const gift = new URL(
    "https://www.okou.ai/en/gift?redeemCode=PRIVATE-GIFT%2B7",
  );
  const signIn = new URL("/sign-in", location.origin);
  signIn.searchParams.set("redirect_url", gift.href);
  const { sentry, posthog } = prepareSignedOutDocument(context, signIn.href);
  startPlatformEntrypoint();
  const form = await screen.findByTestId("clerk-sign-in");
  expect(form).toHaveAttribute("data-clerk-force-redirect-url", gift.href);

  const cleanGift = new URL(gift);
  cleanGift.searchParams.set("redeemCode", "[redacted]");
  const cleanSignIn = new URL(signIn);
  cleanSignIn.searchParams.set("redirect_url", cleanGift.href);
  const report = await sentry.initializations[0]?.options?.beforeSend?.(
    {
      type: undefined,
      request: { url: signIn.href, headers: { Referer: gift.href } },
    },
    {},
  );
  expect(report?.request).toMatchObject({
    url: cleanSignIn.href,
    headers: { Referer: cleanGift.href },
  });
  const capture = posthog.initializations[0]?.config?.before_send;
  if (typeof capture !== "function") {
    throw new Error("Missing PostHog before_send");
  }
  const event = capture({
    uuid: "gift-sign-in-event",
    event: "$pageview",
    properties: { $current_url: signIn.href, $referrer: gift.href },
  });
  expect(event?.properties).toMatchObject({
    $current_url: cleanSignIn.href,
    $referrer: cleanGift.href,
  });
});

test("platform-entrypoint-023 The application removes Discord approval data before either analytics provider initializes", async () => {
  const clean = "https://app.okou.ai/works?discord=pending";
  const { sentry, posthog, root } = prepareSignedOutDocument(
    context,
    clean +
      "#discord_oauth=approve&state=local-state&approval_proof=local-proof",
  );
  const seen = new Map<string, string>();
  vi.spyOn(sentry.initializations, "push").mockImplementation((...events) => {
    seen.set("Sentry", location.href);
    return Array.prototype.push.apply(sentry.initializations, events);
  });
  vi.spyOn(posthog.initializations, "push").mockImplementation((...events) => {
    seen.set("PostHog", location.href);
    return Array.prototype.push.apply(posthog.initializations, events);
  });
  startPlatformEntrypoint();
  expect(location.href).toBe(clean);
  expect(Object.fromEntries(seen)).toStrictEqual({
    Sentry: clean,
    PostHog: clean,
  });
  await waitFor(() => {
    return expect(root.childElementCount).toBeGreaterThan(0);
  });
});

test.each([
  ["sentry-reporting-003", "/connectors/slack/callback"],
  ["sentry-reporting-004", "/connectors/microsoft-365/callback"],
  ["sentry-reporting-005", "/connectors/github/callback"],
  ["sentry-reporting-007", "/api/integrations/teams/oauth/callback"],
  ["sentry-reporting-008", "/api/github/app/setup/callback"],
])(
  "%s The reporting SDK filters the callback %s from errors and navigation",
  async (_id, path) => {
    const { sentry } = prepareSignedOutDocument(
      context,
      "https://app.okou.ai/sign-in",
    );
    startPlatformEntrypoint();
    await expect(screen.findByTestId("clerk-sign-in")).resolves.toBeVisible();
    const handler = sentry.initializations[0]?.options;
    const callback = new URL(path, location.origin);
    callback.search = new URLSearchParams({
      integration: "workspace",
      code: "fixture-code-78",
      state: "fixture-state-78",
    }).toString();
    const signIn = new URL("/sign-in", location.origin);
    signIn.searchParams.set("redirect_url", callback.href);
    const event = await handler?.beforeSend?.(
      { type: undefined, request: { url: callback.href } },
      {},
    );
    const navigated = handler?.beforeBreadcrumb?.(
      {
        category: "navigation",
        data: {
          from: "/",
          to: callback.pathname + callback.search,
          status_code: 200,
        },
      },
      {},
    );
    const redirected = await handler?.beforeSend?.(
      {
        type: undefined,
        request: {
          url: signIn.href,
          headers: { Referer: callback.href, "User-Agent": "FixtureDesktop" },
        },
      },
      {},
    );
    expect(event?.request?.url).toContain(path);
    expect(navigated?.data).toMatchObject({
      status_code: 200,
      to: expect.stringContaining(path),
    });
    expect(redirected?.request).toMatchObject({
      url: expect.stringContaining("/sign-in"),
      headers: {
        "User-Agent": "FixtureDesktop",
        Referer: expect.stringContaining(path),
      },
    });
    for (const received of [event, navigated, redirected]) {
      expect(JSON.stringify(received)).not.toMatch(
        /fixture-(?:code|state)-78/u,
      );
    }
  },
);

test("sentry-reporting-009 The reporting SDK drops migrated client-side noise errors while preserving actionable failures", async () => {
  const { sentry } = prepareSignedOutDocument(
    context,
    "https://app.okou.ai/sign-in",
  );
  startPlatformEntrypoint();
  await expect(
    screen.findByTestId("clerk-sign-in"),
  ).resolves.toBeInTheDocument();
  const options = sentry.initializations[0]?.options;
  const ignoreErrors = options?.ignoreErrors ?? [];

  async function isDropped(candidate: {
    message?: string;
    exception?: { values: { type?: string; value?: string }[] };
  }): Promise<boolean> {
    const messages: string[] = [];
    if (candidate.message) {
      messages.push(candidate.message);
    }
    const lastException = candidate.exception?.values.at(-1);
    if (lastException?.value) {
      messages.push(lastException.value);
      if (lastException.type) {
        messages.push(`${lastException.type}: ${lastException.value}`);
      }
    }
    const matchedIgnore = messages.some((message) => {
      return ignoreErrors.some((pattern) => {
        return typeof pattern === "string"
          ? message.includes(pattern)
          : pattern.test(message);
      });
    });
    if (matchedIgnore) {
      return true;
    }
    const result = await options?.beforeSend?.(
      { type: undefined, ...candidate },
      {},
    );
    return result === null;
  }

  const dropped = [
    {
      exception: { values: [{ type: "TypeError", value: "Failed to fetch" }] },
    },
    { exception: { values: [{ type: "TypeError", value: "Load failed" }] } },
    {
      exception: {
        values: [{ type: "Error", value: "ClerkJS: Network error (timeout)" }],
      },
    },
    {
      exception: {
        values: [
          {
            type: "Error",
            value: "Unable to connect (network unreachable); code=80003",
          },
        ],
      },
    },
    {
      exception: {
        values: [
          {
            type: "Error",
            value: "Clerk: Network request failed while offline",
          },
        ],
      },
    },
    {
      exception: {
        values: [{ type: "Error", value: "Request failed with Error:426" }],
      },
    },
    { exception: { values: [{ type: "ApiError", value: "Error: 426" }] } },
    { exception: { values: [{ type: "ApiError", value: "HTTP 426" }] } },
    {
      exception: {
        values: [
          {
            type: "SharedDatabaseHttpError",
            value: "Shared database request failed with status 426",
          },
        ],
      },
    },
    { exception: { values: [{ type: "Error", value: '"Error: 426"' }] } },
    {
      exception: {
        values: [
          { type: "AbortError", value: "signal is aborted without reason" },
        ],
      },
    },
    { message: "AbortError" },
    { exception: { values: [{ type: "AbortError", value: "" }] } },
    {
      exception: {
        values: [
          {
            type: "Error",
            value: "Cannot attach presence channel while in suspended state",
          },
        ],
      },
    },
    {
      exception: {
        values: [
          {
            type: "ChatDatabaseHttpError",
            value: "Chat database request failed with status 401",
          },
        ],
      },
    },
    {
      exception: {
        values: [
          {
            type: "UnhandledRejection",
            value:
              "Non-Error promise rejection captured with value: Object Not Found Matching Id:1234, MethodName:update, ParamCount:4",
          },
        ],
      },
    },
  ];

  for (const candidate of dropped) {
    await expect(isDropped(candidate)).resolves.toBeTruthy();
  }

  const kept = [
    {
      exception: {
        values: [
          {
            type: "TypeError",
            value: "NetworkError when attempting to fetch resource.",
          },
        ],
      },
    },
    {
      exception: {
        values: [
          {
            type: "ChatDatabaseHttpError",
            value: "Chat database request failed with status 500",
          },
        ],
      },
    },
    { exception: { values: [{ type: "ApiError", value: "HTTP 500" }] } },
    {
      exception: {
        values: [
          {
            type: "Error",
            value:
              "Non-Error promise rejection captured with value: Object Not Found Matching Id:1234, MethodName:update, ParamCount:4",
          },
        ],
      },
    },
    {
      exception: {
        values: [
          {
            type: "TypeError",
            value: "Cannot read properties of undefined (reading 'id')",
          },
        ],
      },
    },
  ];

  for (const candidate of kept) {
    await expect(isDropped(candidate)).resolves.toBeFalsy();
  }
});

test("Sentry drops injected in-app browser errors but keeps the same failure in app code", async () => {
  const { sentry } = prepareSignedOutDocument(
    context,
    "https://app.okou.ai/sign-up",
  );
  startPlatformEntrypoint();
  await expect(
    screen.findByTestId("clerk-sign-up"),
  ).resolves.toBeInTheDocument();

  // The page mock records initialization without running the SDK's URL filters.
  const sdk = await vi.importActual<typeof import("@sentry/react")>(
    import.meta.resolve("@sentry/react"),
  );
  const client = new sdk.BrowserClient({
    ...sentry.initializations[0]?.options,
    enabled: true,
    dsn: "https://public@example.invalid/1",
    stackParser: sdk.defaultStackParser,
    integrations: [sdk.eventFiltersIntegration()],
    transport(options) {
      return sdk.createTransport(options, () => {
        return Promise.resolve({ statusCode: 200 });
      });
    },
  });
  const deliveredIds: (string | undefined)[] = [];
  client.on("beforeSendEvent", (event) => {
    deliveredIds.push(event.event_id);
  });
  client.init();

  const injected = "iabjs://navigation_performance_logger_android";
  function report(source: string) {
    const error = new Error("Error invoking postMessage: Java object is gone");
    error.stack = `Error: ${error.message}
    at sendDataToNative (${source}:1:11722)
    at sendJsBlockingTimeMessage (${injected}:1:16303)`;
    return client.captureException(error);
  }
  report(injected);
  report("IABJS://logger");
  const appEvent = report("https://app.okou.ai/assets/app.js");
  await client.close();
  expect(deliveredIds).toStrictEqual([appEvent]);
});
