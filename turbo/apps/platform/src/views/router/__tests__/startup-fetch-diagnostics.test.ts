import { cleanup, screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { setupPage, startPage } from "../../../__tests__/page-helper.ts";
import { now } from "../../../lib/time.ts";
import { initSentry } from "../../../lib/sentry.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import type { SentryMock } from "../../../test/mocks/sentry-behavior.ts";
import {
  RUN_PATH,
  RUN_THREAD_ID,
} from "../../okou-page/__tests__/chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "../../okou-page/__tests__/chat-test-helpers.ts";

const context = testContext();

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
  window.dispatchEvent(new Event("online"));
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
  window.dispatchEvent(new Event("online"));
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
