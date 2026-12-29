import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { onboardingStatusContract } from "@okouai/api-contracts/contracts/onboarding";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import {
  cleanup,
  screen,
  waitForElementToBeRemoved,
} from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { click, setupPage, startPage } from "../../../__tests__/page-helper.ts";
import { initSentry } from "../../../lib/sentry.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { bootstrapSkeleton } from "../../../test/bootstrap-skeleton.ts";
import type { SentryMock } from "../../../test/mocks/sentry-behavior.ts";
import {
  findButton,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

const context = testContext();
const onboarding = onboardingStatusContract.getStatus.path;
const preferences = userPreferencesContract.get.path;
const indicators = chatThreadsContract.indicators.path;
const promptPath = "/onboarding?prompt=Hello";

function disconnect(operation: string) {
  let offline = true;
  context.mocks.http.get("*" + operation, () => {
    return offline ? HttpResponse.error() : undefined;
  });
  return () => {
    offline = false;
  };
}

function pendingRead(operation: string) {
  const pending =
    context.mocks.deferred<ReadableStreamDefaultController<Uint8Array>>();
  context.mocks.http.get("*" + operation, () => {
    return new Response(
      new ReadableStream<Uint8Array>({
        start(controller) {
          pending.resolve(controller);
        },
      }),
      { headers: { "Content-Type": "application/json" } },
    );
  });
  return pending.promise;
}

function networkError() {
  // happy-dom wraps ordinary stream errors in EncodingError. Preserve the
  // error name and message that Firefox exposes to fetch callers.
  return new DOMException(
    "NetworkError when attempting to fetch resource.",
    "TypeError",
  );
}

async function expectReadReport(
  sentry: SentryMock,
  operation: string,
  phase: string,
) {
  expect(sentry.reports).toHaveLength(1);
  const [report] = sentry.reports;
  expect(report).toMatchObject({
    type: "exception",
    context: { tags: { "promise.phase": phase } },
  });
  const event = await sentry.initializations[0]?.options?.beforeSend?.(
    { type: undefined },
    { originalException: report?.type === "exception" ? report.error : null },
  );
  expect(event?.contexts?.fetch_failure).toMatchObject({
    method: "GET",
    operation,
  });
}

test.each([preferences, onboarding])(
  "a disconnected %s offers a manual refresh and restores the original prompt on a fresh load",
  async (operation) => {
    const sentry = context.mocks.sentry();
    initSentry();
    const reload = vi
      .spyOn(window.location, "reload")
      .mockImplementation(() => {});
    const attempt = createTestRuntime(context);
    context.mocks.data.onboardingStatus({
      needsOnboarding: true,
      onboardingComplete: false,
    });
    const reconnect = disconnect(operation);
    const page = await startPage({ context: attempt, path: promptPath });
    await expect(page.ready).rejects.toThrow("Failed to fetch");
    await page.content;
    const notice = screen.getByRole("alert");
    expect(notice).toContainElement(
      screen.getByRole("heading", { name: "Loading failed" }),
    );
    expect(notice).toHaveTextContent(
      "Check your connection, then refresh the page.",
    );
    const refresh = await findButton("Refresh");
    expect(bootstrapSkeleton()).toHaveAttribute("aria-hidden", "true");
    expect(refresh.closest("[inert]")).toBeNull();
    expect(reload).not.toHaveBeenCalled();
    click(refresh);
    expect(reload).toHaveBeenCalledTimes(1);

    await expectReadReport(sentry, operation, "entrance");
    const retryPath = location.pathname + location.search;
    expect(retryPath).toBe(promptPath);
    attempt.dispose();
    reconnect();
    await setupPage({ context, path: retryPath });
    await expect(
      screen.findByRole("textbox", { name: "Onboarding prompt" }),
    ).resolves.toHaveValue("Hello");
  },
);

test("a failed initial indicator read leaves the chat usable until a live update recovers it", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const pending = pendingRead(indicators);
  await setupPage({ context, path: RUN_PATH });
  const body = await pending;
  body.error(networkError());
  const refresh = await findButton("Refresh");
  const editor = await screen.findByRole("textbox", { name: "Message" });
  expect(refresh).toBeEnabled();
  await expectReadReport(sentry, indicators, "daemon");
  context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
    return respond(200, { threads: {}, unreadAt: {} });
  });
  const recovered = waitForElementToBeRemoved(refresh);
  context.mocks.ably.trigger("chatIndicatorsChanged", {});
  await recovered;
  expect(editor).toBeInTheDocument();
});

test("two disconnected workspace reads show one refresh button alongside the open workspace", async () => {
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const pending = pendingRead(onboarding);
  disconnect(indicators);
  const page = await startPage({ context, path: "/workflows" });
  await page.content;
  const refresh = await findButton("Refresh");
  const body = await pending;
  body.error(networkError());
  await expect(page.ready).rejects.toThrow("NetworkError");
  await expect(
    screen.findByRole("heading", { name: "Workflows" }),
  ).resolves.toBeInTheDocument();
  expect(screen.getByRole("alert")).toContainElement(refresh);
});

test("an old onboarding route cannot interrupt the workspace after navigation", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  const pending = pendingRead(onboarding);
  const page = await startPage({ context, path: promptPath });
  const body = await pending;
  history.pushState(null, "", "/workflows");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await page.content;
  body.error(networkError());
  await page.ready;
  await expect(
    screen.findByRole("heading", { name: "Workflows" }),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("Loading failed")).toBeNull();
  expect(sentry.reports).toStrictEqual([]);
});

test("a disconnected preferences request after app disposal is a cancellation", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  const app = createTestRuntime(context);
  const pending = pendingRead(preferences);
  const page = await startPage({ context: app, path: "/workflows" });
  const body = await pending;
  app.dispose();
  body.error(networkError());
  await expect(page.ready).rejects.toMatchObject({ name: "AbortError" });
  expect(sentry.reports).toStrictEqual([]);
});

test("only the live workspace reports a disconnected indicator read after reload", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const app = createTestRuntime(context);
  const pending = pendingRead(indicators);
  await setupPage({ context: app, path: RUN_PATH });
  const body = await pending;
  cleanup();
  app.dispose();
  body.error(networkError());

  disconnect(indicators);
  await setupPage({ context, path: RUN_PATH });
  await expect(findButton("Refresh")).resolves.toBeEnabled();
  await expectReadReport(sentry, indicators, "daemon");
});
