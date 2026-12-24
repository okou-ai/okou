import { cleanup, screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { setupPage, startPage } from "../../../__tests__/page-helper.ts";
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

test("A background status failure during connector redirect omits the private request URL", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  context.mocks.http.get("https://api.instatus.com/issues", () => {
    return HttpResponse.error();
  });
  await setupPage({
    context,
    auth: null,
    host: "app.okou.ai",
    path: "/connectors/google-drive/redirecting?label=Google+Drive",
  });
  expect(
    screen.getByRole("heading", { name: "Redirecting to Google Drive…" }),
  ).toBeInTheDocument();
  await expect(reportedRead(sentry, "daemon")).resolves.toStrictEqual({
    method: "GET",
    resource: "service_status",
    operation: "issues",
    signal: "absent",
    root_aborted: false,
  });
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
