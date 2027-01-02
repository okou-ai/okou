import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { act, cleanup, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import { initSentry } from "../../../lib/sentry.ts";
import { now } from "../../../lib/time.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { externalProtocolHandler } from "../../../test/mocks/external-protocol-handler.ts";
import type { SentryMock } from "../../../test/mocks/sentry-behavior.ts";
import { installPlatformLifecycle } from "../../../test/platform-lifecycle.ts";
import {
  RUN_PATH,
  RUN_THREAD_ID,
} from "../../okou-page/__tests__/chat-run-test-fixtures.ts";
import { textContinuityDraft } from "../../okou-page/__tests__/chat-continuity-test-helpers.ts";
import { mockChatLifecycle } from "../../okou-page/__tests__/chat-test-helpers.ts";
import { findAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";

const context = testContext();

const referralHost = "app.okou.ai";
const referralTag = "utm_source=artifact&utm_medium=referral&utm_campaign=";
const unknownPath = "/missing-navigation-case";

function referralPageviews() {
  vi.spyOn(navigator, "webdriver", "get").mockReturnValue(false);
  const requests: Request[] = [];
  context.mocks.http.post("https://plausible.io/api/event", ({ request }) => {
    requests.push(request);
    return new Response(null, { status: 202 });
  });
  return requests;
}

function openNavigationPage(path: string) {
  context.mocks.browser.matchMedia((query) => {
    return query === "(min-width: 48rem)";
  });
  return setupPage({
    context,
    host: "app.okou.ai",
    path,
  });
}

async function workflowsLink() {
  const rail = await screen.findByRole("navigation", { name: "Sidebar" });
  return within(rail).getByLabelText("Workflows");
}

function serveSnapshot(initial: Response) {
  let snapshot = initial;
  context.mocks.http.get(
    "https://static.okou.io/service-status/v1.json",
    () => {
      return snapshot.clone();
    },
  );
  return (next: Response) => {
    snapshot = next;
  };
}

function incidentSnapshot(id: string, name: string) {
  return HttpResponse.json({
    checkedAt: now(),
    summary: {
      page: { url: "https://status.okou.ai", status: "HASISSUES" },
      activeIncidents: [{ id, name, status: "INVESTIGATING" }],
      activeMaintenances: [],
    },
  });
}

async function reportedRead(sentry: SentryMock, phase: string) {
  const report = await waitFor(() => {
    const exception = sentry.reports.find((item) => {
      return item.type === "exception";
    });
    expect(exception?.context).toMatchObject({
      tags: { logger: "Promise", "promise.phase": phase },
    });
    return exception;
  });
  expect(report?.error).toMatchObject({
    name: "TypeError",
    message: "Failed to fetch",
  });
  const event = await sentry.initializations[0]?.options?.beforeSend?.(
    { type: undefined },
    { originalException: report?.error },
  );
  return event?.contexts?.fetch_failure;
}

test("continuing a shared artifact keeps the prompt through login but reports only one sanitized landing", async () => {
  const requests = referralPageviews();
  const prompt = "Summarize https://app.okou.ai/artifacts/shore023ab.png";
  const query = new URLSearchParams({ prompt, extra: "private" });
  await startPage({
    context,
    host: referralHost,
    auth: null,
    path: "/?" + referralTag + "shared_continue&" + query + "#detail",
  });
  await waitFor(() => {
    expect(location.pathname).toBe("/sign-in");
  });
  expect(Object.fromEntries(new URL(location.href).searchParams)).toStrictEqual(
    {
      redirect_url: "https://app.okou.ai/?" + query + "#detail",
    },
  );
  expect(requests).toHaveLength(1);
  expect(requests[0].credentials).toBe("omit");
  expect(requests[0].referrerPolicy).toBe("no-referrer");
  await expect(requests[0].json()).resolves.toStrictEqual({
    domain: "okou.ai",
    name: "pageview",
    url: "https://app.okou.ai/?" + referralTag + "shared_continue",
    referrer: null,
  });
});

test("a background Continue counts once when the reader opens the redirected sign-in tab", async () => {
  const requests = referralPageviews();
  const tab = context.mocks.browser.visibilityState("hidden");
  const target = "https://app.okou.ai/?prompt=Private#detail";
  const departure = createTestRuntime(context);
  installPlatformLifecycle(departure.signal);
  await startPage({
    context: departure,
    host: referralHost,
    auth: null,
    path: "/?" + referralTag + "hosted_continue&prompt=Private#detail",
  });
  await waitFor(() => {
    expect(location.pathname).toBe("/sign-in");
  });
  const address = location.href;
  expect(new URL(address).searchParams.get("redirect_url")).toBe(target);
  expect(requests).toHaveLength(0);

  cleanup();
  vi.mocked(history.replaceState).mockRestore();
  departure.dispose();
  const arrival = createTestRuntime(context);
  installPlatformLifecycle(arrival.signal);
  await setupPage({
    context: arrival,
    host: referralHost,
    auth: null,
    path: address,
  });
  await expect(screen.findByTestId("clerk-sign-in")).resolves.toHaveAttribute(
    "data-clerk-force-redirect-url",
    target,
  );
  expect(location.search).toBe(
    "?" + new URLSearchParams({ redirect_url: target }),
  );
  expect(requests).toHaveLength(0);
  tab.changeTo("visible");
  tab.changeTo("hidden");
  tab.changeTo("visible");
  await waitFor(() => {
    expect(requests).toHaveLength(1);
  });
  await expect(requests[0].json()).resolves.toStrictEqual({
    domain: "okou.ai",
    name: "pageview",
    url: "https://app.okou.ai/?" + referralTag + "hosted_continue",
    referrer: null,
  });
});

test("the shared access marker is consumed without forwarding or changing the Clerk fragment", async () => {
  const requests = referralPageviews();
  const hash =
    "#/?" +
    new URLSearchParams({
      redirect_url: "https://app.okou.ai/artifacts/shore023ab.png",
    });
  await setupPage({
    context,
    host: referralHost,
    auth: null,
    path: "/sign-in?" + referralTag + "shared_access" + hash,
  });
  expect(location.search).toBe("");
  expect(location.hash).toBe(hash);
  expect(requests).toHaveLength(1);
  await expect(requests[0].json()).resolves.toStrictEqual({
    domain: "okou.ai",
    name: "pageview",
    url: "https://app.okou.ai/sign-in?" + referralTag + "shared_access",
    referrer: null,
  });
});

test("a hosted access landing keeps the private destination with Clerk and waits for a visible tab", async () => {
  const requests = referralPageviews();
  const tab = context.mocks.browser.visibilityState("hidden");
  const target = "https://app.okou.ai/hosted-site-authorize?state=private";
  const query = new URLSearchParams({ redirect_url: target });
  await setupPage({
    context,
    host: referralHost,
    auth: null,
    path: "/sign-in?" + query + "&" + referralTag + "hosted_access",
  });
  await expect(screen.findByTestId("clerk-sign-in")).resolves.toHaveAttribute(
    "data-clerk-force-redirect-url",
    target,
  );
  expect(requests).toHaveLength(0);
  tab.changeTo("visible");
  tab.changeTo("hidden");
  tab.changeTo("visible");
  await waitFor(() => {
    expect(requests).toHaveLength(1);
  });
  await expect(requests[0].json()).resolves.toStrictEqual({
    domain: "okou.ai",
    name: "pageview",
    url: "https://app.okou.ai/sign-in?" + referralTag + "hosted_access",
    referrer: null,
  });
});

test.each([
  [referralHost, "utm_source=google&utm_medium=cpc"],
  [
    referralHost,
    "utm_source=google&utm_medium=referral&utm_campaign=shared_access",
  ],
  [
    referralHost,
    "utm_source=artifact&utm_medium=cpc&utm_campaign=shared_access",
  ],
  [referralHost, referralTag + "shared_logo"],
  [
    referralHost,
    referralTag + "shared_continue&redirect_url=https://other.example/",
  ],
  [
    referralHost,
    referralTag + "hosted_continue&redirect_url=https://app.okou.ai/settings",
  ],
  [referralHost, referralTag + "unknown"],
  [referralHost, referralTag + "shared_access&utm_campaign=private"],
  ["staging-app.omby.ai", referralTag + "shared_access"],
])(
  "no referral pageview on %s for sign-in with %s",
  async (hostname, query) => {
    const requests = referralPageviews();
    await setupPage({
      context,
      host: hostname,
      path: "/sign-in?" + query,
      auth: null,
    });
    await expect(
      screen.findByTestId("clerk-sign-in"),
    ).resolves.toBeInTheDocument();
    expect(requests).toHaveLength(0);
  },
);

test("a Plausible opt-out skips the landing and leaves the artifact prompt usable", async () => {
  const requests = referralPageviews();
  const storage = new Storage();
  storage.setItem("plausible_ignore", "true");
  vi.spyOn(window, "localStorage", "get").mockReturnValue(storage);
  await setupPage({
    context,
    host: referralHost,
    path: "/?" + referralTag + "hosted_continue&prompt=Review+the+report",
  });
  await expect(
    screen.findByText("Review the report", {
      selector: "[contenteditable=true] p",
    }),
  ).resolves.toBeInTheDocument();
  expect(requests).toHaveLength(0);
});

test("link-navigation-001 Both exits from the missing page reach their labeled destinations", async () => {
  await openNavigationPage(unknownPath);
  const browse = await findAction("link", "Browse workflows");
  expect(browse).toHaveAttribute("href", "/workflows");
  await expect(findAction("link", "Back to home")).resolves.toHaveAttribute(
    "href",
    "/",
  );
  click(browse);
  await expect(
    screen.findByRole("heading", { name: "Workflows" }),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/workflows");
  history.back();
  click(await screen.findByText("Back to home"));
  await expect(workflowsLink()).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/");
});

test("Leaving Home during startup cancels its draft read and Back opens a fresh, live page", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query === "(min-width: 48rem)";
  });
  const started = context.mocks.deferred<AbortSignal>();
  const resumed = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  const delivered = context.mocks.deferred<void>();
  context.mocks.api(composerDraftContract.get, async ({ request, respond }) => {
    if (!started.settled()) {
      started.resolve(request.signal);
      await release.promise;
      delivered.resolve();
      return respond(200, textContinuityDraft("Superseded agenda"));
    }
    resumed.resolve(request.signal);
    return respond(200, textContinuityDraft("Updated agenda"));
  });
  const app = await startPage({ context, host: "app.okou.ai", path: "/" });
  await app.content;
  const initialRead = await started.promise;
  expect(initialRead.aborted).toBeFalsy();
  click(await workflowsLink());
  await screen.findByRole("heading", { name: "Workflows" });
  expect(initialRead.aborted).toBeTruthy();
  await app.ready;
  expect(location.pathname).toBe("/workflows");

  history.back();
  const nextRead = await resumed.promise;
  await waitFor(() => {
    expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
      "Updated agenda",
    );
  });
  release.resolve();
  await delivered.promise;
  expect(nextRead.aborted).toBeFalsy();
  expect(location.pathname).toBe("/");
  const editor = screen.getByRole("textbox", { name: "Message" });
  expect(editor).toHaveTextContent("Updated agenda");
  expect(editor).not.toHaveTextContent("Superseded agenda");
});

test("link-navigation-002 The error page sends the support action to Okou's mail recipient", async () => {
  const mail = externalProtocolHandler("mailto:");
  await openNavigationPage("/_/error");
  const alert = await screen.findByRole("alert");
  click(within(alert).getByText("support"));
  expect(mail).toStrictEqual(["mailto:contact@okou.ai"]);
});

test("link-navigation-004 Back traverses directly to the missing page after reselecting Workflows", async () => {
  await openNavigationPage(unknownPath);
  click(await screen.findByText("Browse workflows"));
  await screen.findByRole("heading", { name: "Workflows" });
  const link = await workflowsLink();
  expect(link).toHaveAttribute("aria-current", "page");
  click(link);
  expect(location.pathname).toBe("/workflows");
  history.back();
  await expect(
    screen.findByText("That page isn't here."),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(unknownPath);
});

test.each([
  {
    modifier: "Meta",
    title:
      "link-navigation-005 Meta activation leaves the Workflows link to the browser",
  },
  {
    modifier: "plain",
    title: "A plain Workflows link activation navigates in the current tab",
  },
] as const)("$title", async ({ modifier }) => {
  await openNavigationPage("/");
  const link = await workflowsLink();
  const activation = context.mocks.deferred<{
    claimed: boolean;
    meta: boolean;
  }>();
  // The document sees the bubbling event after the Router has handled it.
  document.addEventListener(
    "click",
    (event) => {
      return activation.resolve({
        claimed: event.defaultPrevented,
        meta: event.metaKey,
      });
    },
    { once: true, signal: context.signal },
  );
  const user = userEvent.setup();
  if (modifier === "Meta") {
    await user.keyboard("{Meta>}");
  }
  await user.click(link);
  if (modifier === "Meta") {
    await user.keyboard("{/Meta}");
  }
  await expect(activation.promise).resolves.toStrictEqual({
    claimed: modifier === "plain",
    meta: modifier === "Meta",
  });
  expect(link).toHaveAttribute("href", "/workflows");
  if (modifier === "plain") {
    await screen.findByRole("heading", { name: "Workflows" });
  }
});

test("service-status-notice-001 the investigating incident links to its update and can be dismissed", async () => {
  const title = "Delayed API requests in the billing region";
  serveSnapshot(incidentSnapshot("api-billing-delay", title));
  context.mocks.browser.matchMedia((query) => {
    return query === "(min-width: 48rem)";
  });
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  const region = await screen.findByRole("region", {
    name: "Service status updates",
  });
  const incident = within(region).getByRole("status", {
    name: "Investigating: " + title,
  });
  expect(within(incident).getByText(title)).toBeInTheDocument();
  expect(within(incident).getByText("Investigating")).toBeInTheDocument();
  expect(
    queryAllByRoleFast("link", incident).find((link) => {
      return link.textContent?.trim() === "View latest updates";
    }),
  ).toHaveAttribute("href", "https://status.okou.ai/api-billing-delay");
  const dismiss = queryAllByRoleFast("button", incident).find((button) => {
    return button.getAttribute("aria-label") === "Dismiss service update";
  });
  if (!dismiss) {
    throw new Error("Missing dismiss control for the billing incident");
  }
  click(dismiss);
  await waitFor(() => {
    expect(
      screen.queryByRole("region", { name: "Service status updates" }),
    ).not.toBeInTheDocument();
  });
});

test("service-status-notice-003 mobile home displays its navigation and the current API incident", async () => {
  context.mocks.browser.matchMedia(false);
  serveSnapshot(
    incidentSnapshot(
      "mobile-api-delay",
      "Delayed API requests on the public gateway",
    ),
  );
  await setupPage({ context, path: "/connectors", host: "app.okou.ai" });
  const nav = await screen.findByRole("navigation", {
    name: "Main navigation",
  });
  const home = queryAllByRoleFast("link", nav).find((link) => {
    return link.textContent?.trim() === "Chats";
  });
  if (!home) {
    throw new Error("Missing Chats tab in mobile navigation");
  }
  click(home);
  const incident = await screen.findByRole("status", {
    name: "Investigating: Delayed API requests on the public gateway",
  });
  await waitFor(() => {
    expect(window.location.pathname).toBe("/");
    expect(incident).toBeVisible();
    expect(
      screen.getByRole("navigation", { name: "Main navigation" }),
    ).toBeVisible();
  });
});

test("A signed-in page picks up incident and maintenance notifications after reconnect", async () => {
  context.mocks.browser.matchMedia(true);
  const update = serveSnapshot(incidentSnapshot("uploads", "Slow uploads"));
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  await screen.findByText("Slow uploads");
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscriptionOnChannel(
        "service-status",
        "serviceStatusChanged",
      ),
    ).toBeTruthy();
  });

  context.mocks.ably.triggerConnectionState("suspended");
  update(incidentSnapshot("network", "Slow network"));
  await act(() => {
    context.mocks.ably.triggerReconnect();
  });
  expect(screen.getByText("Slow uploads")).toBeVisible();
  context.mocks.ably.triggerOnChannel("service-status", "serviceStatusChanged");
  await screen.findByText("Slow network");
  expect(screen.queryByText("Slow uploads")).not.toBeInTheDocument();

  update(
    HttpResponse.json({
      checkedAt: now(),
      summary: {
        page: { url: "https://status.okou.ai", status: "UNDERMAINTENANCE" },
        activeIncidents: [],
        activeMaintenances: [
          {
            id: "migration",
            name: "Storage migration",
            status: "INPROGRESS",
          },
        ],
      },
    }),
  );
  context.mocks.ably.triggerOnChannel("service-status", "serviceStatusChanged");
  await screen.findByText("Storage migration");
  expect(screen.queryByText("Slow network")).not.toBeInTheDocument();

  update(
    HttpResponse.json({
      checkedAt: now(),
      summary: {
        page: { url: "https://status.okou.ai", status: "UP" },
        activeIncidents: [],
        activeMaintenances: [],
      },
    }),
  );
  context.mocks.ably.triggerOnChannel("service-status", "serviceStatusChanged");
  await waitFor(() => {
    expect(screen.queryByText("Storage migration")).not.toBeInTheDocument();
  });
});

test.each([
  { state: "unavailable", status: 503 },
  { state: "stale", status: 200 },
])(
  "A signed-out page reads public notices when the snapshot is $state and refreshes on return",
  async ({ status }) => {
    context.mocks.browser.matchMedia(true);
    const visibility = context.mocks.browser.visibilityState("visible");
    const update = serveSnapshot(
      status === 200
        ? HttpResponse.json({
            checkedAt: now() - 15 * 60_000,
            summary: {
              page: { url: "https://status.okou.ai", status: "UP" },
              activeIncidents: [],
              activeMaintenances: [],
            },
          })
        : new HttpResponse(null, { status }),
    );
    context.mocks.http.get("https://status.okou.ai/summary.json", () => {
      return HttpResponse.json({
        page: { url: "https://status.okou.ai", status: "HASISSUES" },
        activeIncidents: [
          { id: "api", name: "API degradation", status: "MONITORING" },
        ],
      });
    });
    await setupPage({
      context,
      auth: null,
      host: "app.okou.ai",
      path: "/connectors/google-drive/redirecting",
    });
    await screen.findByText("API degradation");
    expect(
      context.mocks.ably.hasSubscriptionOnChannel(
        "service-status",
        "serviceStatusChanged",
      ),
    ).toBeFalsy();
    visibility.changeTo("hidden");
    update(incidentSnapshot("files", "File delay"));
    visibility.changeTo("visible");
    await screen.findByText("File delay");
    expect(screen.queryByText("API degradation")).not.toBeInTheDocument();
  },
);

test("A slow subscription keeps the initial notice visible until a notification arrives", async () => {
  context.mocks.browser.matchMedia(true);
  const gate = context.mocks.ably.deferSubscribeOnChannel(
    "service-status",
    "serviceStatusChanged",
  );
  const update = serveSnapshot(incidentSnapshot("uploads", "Slow uploads"));
  await setupPage({ context, host: "app.okou.ai", path: "/" });
  await gate.started;
  await screen.findByText("Slow uploads");
  update(incidentSnapshot("queue", "Queue delays"));
  await act(() => {
    gate.attach();
  });
  expect(screen.getByText("Slow uploads")).toBeVisible();
  context.mocks.ably.triggerOnChannel("service-status", "serviceStatusChanged");
  await screen.findByText("Queue delays");
  expect(screen.queryByText("Slow uploads")).not.toBeInTheDocument();
});

test("A failed startup GET preserves the error page and identifies the API operation", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  context.mocks.http.get("*" + featureSwitchesContract.enabled.path, () => {
    return HttpResponse.error();
  });
  const page = await startPage({ context, path: "/onboarding" });
  await expect(page.ready).rejects.toThrow("Failed to fetch");
  await expect(screen.findByRole("alert")).resolves.toBeInTheDocument();
  await expect(reportedRead(sentry, "entrance")).resolves.toStrictEqual({
    method: "GET",
    resource: "api",
    operation: featureSwitchesContract.enabled.path,
    signal: "absent",
    root_aborted: false,
  });
});

test("A transient status disconnect recovers without capturing an exception during a redirect", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  context.mocks.browser.matchMedia(true);
  let offline = true;
  context.mocks.http.get(
    "https://static.okou.io/service-status/v1.json",
    () => {
      if (offline) {
        offline = false;
        return HttpResponse.error();
      }
      return HttpResponse.json({
        checkedAt: now(),
        summary: {
          page: { url: "https://status.okou.ai", status: "HASISSUES" },
          activeMaintenances: [],
          activeIncidents: [
            {
              id: "upload",
              name: "Delayed file uploads",
              status: "MONITORING",
            },
          ],
        },
      });
    },
  );
  await setupPage({
    context,
    auth: null,
    host: "app.okou.ai",
    path: "/connectors/google-drive/redirecting?label=Google+Drive",
  });
  await screen.findByText("Delayed file uploads");
  expect(
    screen.getByRole("heading", { name: "Redirecting to Google Drive…" }),
  ).toBeInTheDocument();
  expect(
    sentry.reports.filter((item) => {
      return item.type === "exception";
    }),
  ).toHaveLength(0);
});

test("Only the live app reports a network failure during chat catch-up", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const original = createTestRuntime(context);
  const pending =
    context.mocks.deferred<ReadableStreamDefaultController<Uint8Array>>();
  const route = chatThreadEventsContract.catchUp;
  context.mocks.http.post("*" + route.path, () => {
    return new Response(
      new ReadableStream<Uint8Array>({
        start(controller) {
          pending.resolve(controller);
        },
      }),
      { headers: { "Content-Type": "application/json" } },
    );
  });
  await setupPage({ context: original, path: RUN_PATH });
  const body = await pending.promise;
  cleanup();
  original.dispose();
  // The connection can fail as the document is discarded, even after headers.
  body.error(new TypeError("NetworkError when attempting to fetch resource."));

  context.mocks.http.post("*" + route.path, () => {
    return HttpResponse.error();
  });
  await setupPage({ context, path: RUN_PATH });
  await expect(reportedRead(sentry, "daemon")).resolves.toStrictEqual({
    method: "POST",
    resource: "api",
    operation: route.path,
    signal: "active",
    root_aborted: false,
  });
  expect(sentry.reports).toHaveLength(1);
});

test("A failed conversation read reports the route template without the thread ID or cursor", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const target = context.mocks.deferred<string>();
  context.mocks.http.get(
    "*" + chatThreadEventsContract.rows.path,
    ({ request }) => {
      target.resolve(request.url);
      return HttpResponse.error();
    },
  );
  const page = await startPage({ context, path: RUN_PATH });
  await expect(page.ready).rejects.toThrow("Failed to fetch");
  const [report] = sentry.reports;
  expect(report?.type).toBe("exception");
  const options = sentry.initializations[0]?.options;
  const breadcrumb = options?.beforeBreadcrumb?.(
    {
      category: "fetch",
      level: "error",
      data: { method: "GET", url: await target.promise },
    },
    {},
  );
  expect(breadcrumb?.data).toStrictEqual({ method: "GET", url: "[Filtered]" });
  const event = await options?.beforeSend?.(
    {
      type: undefined,
      request: {
        url: location.href,
        headers: {
          Referer: "https://example.org/?private=1",
          "User-Agent": "Firefox",
        },
      },
    },
    { originalException: report?.type === "exception" ? report.error : null },
  );
  expect(event?.request).toStrictEqual({
    url: "/chats/:threadId",
    headers: { "User-Agent": "Firefox" },
  });
  expect(event?.contexts?.fetch_failure).toStrictEqual({
    method: "GET",
    resource: "api",
    operation: chatThreadEventsContract.rows.path,
    signal: "active",
    root_aborted: false,
  });
});

test("Sustained status failures are reported once and incomplete snapshots preserve the last good notice", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  context.mocks.browser.matchMedia(true);
  const visibility = context.mocks.browser.visibilityState("visible");
  const cache = "https://static.okou.io/service-status/v1.json";
  let respond = (): Response => {
    return HttpResponse.error();
  };
  context.mocks.http.get(cache, () => {
    return respond();
  });
  await setupPage({
    context,
    auth: null,
    host: "app.okou.ai",
    path: "/connectors/google-drive/redirecting",
  });
  await waitFor(() => {
    expect(sentry.reports).toHaveLength(1);
  });
  const [failure] = sentry.reports;
  expect(failure).toMatchObject({
    type: "exception",
    context: { tags: { logger: "ServiceStatus" } },
  });
  const event = await sentry.initializations[0]?.options?.beforeSend?.(
    { type: undefined },
    { originalException: failure?.type === "exception" ? failure.error : null },
  );
  expect(event?.contexts?.fetch_failure).toMatchObject({
    resource: "service_status",
    operation: "issues",
    method: "GET",
    signal: "active",
  });
  const stillOffline = context.mocks.deferred<void>();
  respond = () => {
    if (!stillOffline.settled()) {
      stillOffline.resolve();
    }
    return HttpResponse.error();
  };
  visibility.changeTo("hidden");
  visibility.changeTo("visible");
  await stillOffline.promise;
  respond = () => {
    return HttpResponse.json({
      checkedAt: now(),
      summary: {
        page: { url: "https://status.okou.ai", status: "HASISSUES" },
        activeIncidents: [
          { id: "billing", name: "Payments delayed", status: "INVESTIGATING" },
        ],
        activeMaintenances: [],
      },
    });
  };
  visibility.changeTo("hidden");
  visibility.changeTo("visible");
  await screen.findByText("Payments delayed");
  expect(sentry.reports).toHaveLength(1);
  visibility.changeTo("hidden");
  respond = () => {
    return HttpResponse.json({
      checkedAt: now(),
      summary: {
        page: { url: "https://status.okou.ai", status: "HASISSUES" },
        activeMaintenances: [],
      },
    });
  };
  visibility.changeTo("visible");
  await waitFor(() => {
    expect(sentry.reports).toHaveLength(2);
  });
  expect(sentry.reports[1]).toMatchObject({
    type: "exception",
    context: { tags: { logger: "ServiceStatus" } },
  });
  expect(screen.getByText("Payments delayed")).toBeInTheDocument();
});
