import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { act, fireEvent, screen, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { browserRecoveryClock } from "../../../__tests__/browser-recovery-clock.ts";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { initSentry } from "../../../lib/sentry.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
} from "../../okou-page/__tests__/chat-run-test-fixtures.ts";
import {
  arrangeNativePage,
  expectStreamingAt,
} from "./browser-native-page-fixture.ts";

const context = testContext();

function observeDiagnostics() {
  const destination = context.mocks.sentry();
  initSentry();
  return destination;
}

async function acknowledgeReply(
  reply: ReturnType<ReturnType<typeof arrangeNativePage>["cdp"]["holdNext"]>,
) {
  const received = context.mocks.deferred<void>();
  await reply.release(undefined, () => {
    if (!received.settled()) {
      received.resolve();
    }
  });
  await act(async () => {
    await received.promise;
  });
}

function proxyInput() {
  return screen.getByLabelText("Remote browser input");
}

// Include non-enumerable Error details when checking the external Sentry report.
function reportText(report: unknown) {
  return JSON.stringify(report, (_key, value: unknown) => {
    if (value instanceof Error) {
      return {
        ...value,
        message: value.message,
        stack: value.stack,
        cause: value.cause,
      };
    }
    return value;
  });
}

test("browser-frame-diagnostics-01 active lease revalidation with zero frames exhausts in frame-receipt and recovers via Retry live image", async () => {
  const advance = browserRecoveryClock(context.signal);
  const telemetry = observeDiagnostics();
  const page = arrangeNativePage(context);
  const { browser } = page.viewer;
  const runId = "b0000000-0000-4000-a000-000000000901";

  createChatRunFixtures(context).installRunChat({
    threadId: browser.threadId,
    cloudBrowserEnabled: true,
    chatEvents: [
      assistantEvent({
        id: "session-card",
        runId,
        seqId: 1,
        text: browser.viewerUrl,
      }),
      completedEvent({ id: "plan-complete", runId, seqId: 2 }),
    ],
  });

  function snapshot() {
    return { browser, viewer: page.viewer };
  }
  context.mocks.api(browserContract.get, ({ respond }) => {
    return respond(200, snapshot());
  });
  context.mocks.api(browserContract.open, ({ respond }) => {
    return respond(200, snapshot());
  });
  let leaseRenewals = 0;
  const pauseHeartbeat = context.mocks.deferred<void>();
  context.mocks.api(browserContract.leaseByThread, async ({ respond }) => {
    leaseRenewals++;
    if (leaseRenewals > 1) {
      await pauseHeartbeat.promise;
    }
    return respond(200, { browser });
  });

  await setupPage({
    context,
    path: "/chats/" + browser.threadId,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.CloudBrowserPanel]: true },
  });

  const card = await screen.findByLabelText("Open Shared browser browser");
  click(card);
  await expectStreamingAt("https://example.com");
  await waitFor(() => {
    expect(leaseRenewals).toBeGreaterThanOrEqual(1);
  });

  let capture = page.cdp.holdNext("Page.startScreencast");
  const revalidatedCapture = page.cdp.holdTargetFrames("example-page");
  context.mocks.ably.trigger("browserSessionChanged", {
    threadId: browser.threadId,
  });
  await capture.received;
  await revalidatedCapture.received;
  expect(proxyInput()).toBeDisabled();
  await acknowledgeReply(capture);

  const initialStop = page.cdp.holdNext("Page.stopScreencast");
  advance(30_001);
  await initialStop.received;
  await screen.findByText("Reconnecting…");
  expect(proxyInput()).toBeDisabled();
  await acknowledgeReply(initialStop);

  for (const backoff of [1000, 2000, 4000]) {
    capture = page.cdp.holdNext("Page.startScreencast");
    const attempt = page.cdp.holdTargetFrames("example-page");
    advance(backoff);
    await capture.received;
    await attempt.received;
    expect(proxyInput()).toBeDisabled();
    await acknowledgeReply(capture);
    const stop = page.cdp.holdNext("Page.stopScreencast");
    advance(30_001);
    await stop.received;
    await acknowledgeReply(stop);
  }

  await screen.findByText("Browser view unavailable");
  await screen.findByText(
    "The browser did not receive a usable image in time.",
  );
  expect(screen.queryByText("Reconnecting…")).toBeNull();
  expect(proxyInput()).toBeDisabled();

  const retryButton = screen.getByText("Retry live image", {
    selector: "button",
  });
  expect(retryButton).toBeEnabled();

  await waitFor(() => {
    expect(telemetry.reports).toStrictEqual([
      expect.objectContaining({
        type: "exception",
        context: expect.objectContaining({
          tags: expect.objectContaining({ browser_event: "recovery-stopped" }),
          contexts: expect.objectContaining({
            browser_viewer: { kind: "frame", transient: true },
            browser_recovery: {
              outcome: "exhausted",
              phase: "frame-receipt",
            },
            browser_frame: {
              stage: "frame-receipt",
              phase: "awaiting-frame",
              frames_received: 0,
              frames_pushed: 0,
              decode_started: 0,
              frames_rejected: 0,
              dropped_before_fence: 0,
              dropped_out_of_order: 0,
              dropped_suspended: 0,
              dropped_not_accepting: 0,
              admitted: true,
              fenced: true,
            },
          }),
        }),
      }),
    ]);
  });

  const external = reportText(telemetry.reports);
  for (const sensitive of [
    page.viewer.cdpUrl,
    page.cdp.pageSession("example-page"),
    page.viewer.extension.runtimeId,
    "example.com",
  ]) {
    expect(external).not.toContain(sensitive);
  }

  const reportedCount = telemetry.reports.length;
  const manualRetry = page.cdp.holdTargetFrames("example-page");
  click(retryButton);
  await manualRetry.received;
  manualRetry.release();

  await expectStreamingAt("https://example.com");
  const input = proxyInput();
  expect(input).toBeEnabled();
  input.focus();
  fireEvent.input(input, {
    data: "recovered",
    inputType: "insertText",
    target: { value: "recovered" },
  });
  await waitFor(() => {
    expect(page.cdp.inputForTarget("example-page")).toContainEqual(
      expect.objectContaining({
        method: "Input.insertText",
        params: { text: "recovered" },
      }),
    );
  });
  expect(page.cdp.connections()).toBe(1);
  expect(telemetry.reports).toHaveLength(reportedCount);
});

test("browser-frame-diagnostics-02 screencast start rejection reports screencast-start without leaking provider details", async () => {
  const telemetry = observeDiagnostics();
  const { cdp, viewer, openPage } = arrangeNativePage(context);
  const privateError = "internal-screencast-secret-419 at " + viewer.cdpUrl;
  cdp.failNext("Page.startScreencast", privateError, -32_601);

  await openPage();
  await screen.findByText("Browser view unavailable");
  expect(proxyInput()).toBeDisabled();

  await waitFor(() => {
    expect(telemetry.reports).toContainEqual(
      expect.objectContaining({
        type: "exception",
        error: expect.objectContaining({
          request: { method: "Page.startScreencast", code: -32_601 },
        }),
        context: expect.objectContaining({
          tags: expect.objectContaining({ browser_event: "recovery-stopped" }),
          contexts: expect.objectContaining({
            browser_recovery: {
              outcome: "terminal",
              phase: "screencast-start",
            },
          }),
        }),
      }),
    );
  });

  const report = telemetry.reports.find((entry) => {
    return entry.type === "exception";
  });
  expect(report?.context).not.toHaveProperty("contexts.browser_frame");

  const failedSession = cdp.requests.find((entry) => {
    return entry.method === "Page.startScreencast";
  })?.sessionId;
  if (!failedSession) {
    throw new Error("Expected a page session for the failed screencast start");
  }
  const external = reportText(telemetry.reports);
  for (const sensitive of [
    privateError,
    viewer.cdpUrl,
    failedSession,
    viewer.extension.runtimeId,
  ]) {
    expect(external).not.toContain(sensitive);
  }
});

test("browser-frame-diagnostics-03 pre-fence frames dropped during retries report frame-dropped with dropped_before_fence", async () => {
  const advance = browserRecoveryClock(context.signal);
  const telemetry = observeDiagnostics();
  const { cdp, openPage } = arrangeNativePage(context);

  await openPage();
  await expectStreamingAt("https://example.com");

  const initialStop = cdp.holdNext("Page.stopScreencast");
  cdp.frame("!corrupt", cdp.pageSession("example-page"));
  await initialStop.received;
  await screen.findByText("Reconnecting…");
  await acknowledgeReply(initialStop);

  for (const [attemptIndex, backoff] of [1000, 2000, 4000].entries()) {
    const capture = cdp.holdNext("Page.startScreencast");
    const attempt = cdp.holdTargetFrames("example-page");
    advance(backoff);
    await capture.received;
    await attempt.received;
    await acknowledgeReply(capture);
    const frameNumber = attemptIndex + 10;
    // Fixture captureBoundary yields fence = 1; timestamp 0.5 predates the fence.
    attempt.release("AAAA", frameNumber, undefined, 0.5);
    await waitFor(() => {
      expect(cdp.requests).toContainEqual(
        expect.objectContaining({
          method: "Page.screencastFrameAck",
          params: { sessionId: frameNumber },
        }),
      );
    });
    const stop = cdp.holdNext("Page.stopScreencast");
    advance(30_001);
    await stop.received;
    await acknowledgeReply(stop);
  }

  await screen.findByText("Browser view unavailable");
  expect(proxyInput()).toBeDisabled();
  expect(
    screen.getByText("Retry live image", { selector: "button" }),
  ).toBeEnabled();

  await waitFor(() => {
    expect(telemetry.reports).toStrictEqual([
      expect.objectContaining({
        type: "exception",
        context: expect.objectContaining({
          contexts: expect.objectContaining({
            browser_recovery: {
              outcome: "exhausted",
              phase: "frame-receipt",
            },
            browser_frame: {
              stage: "frame-receipt",
              phase: "frame-dropped",
              frames_received: 1,
              frames_pushed: 0,
              decode_started: 0,
              frames_rejected: 0,
              dropped_before_fence: 1,
              dropped_out_of_order: 0,
              dropped_suspended: 0,
              dropped_not_accepting: 0,
              admitted: true,
              fenced: true,
            },
          }),
        }),
      }),
    ]);
  });
});

test("browser-frame-diagnostics-04 repeated decode failures exhaust in accepted-image with decode-failed", async () => {
  const advance = browserRecoveryClock(context.signal);
  const telemetry = observeDiagnostics();
  const { cdp, openPage } = arrangeNativePage(context);

  await openPage();
  await expectStreamingAt("https://example.com");

  const initialStop = cdp.holdNext("Page.stopScreencast");
  cdp.frame("!corrupt", cdp.pageSession("example-page"));
  await initialStop.received;
  await screen.findByText("Reconnecting…");
  await acknowledgeReply(initialStop);

  for (const backoff of [1000, 2000, 4000]) {
    const capture = cdp.holdNext("Page.startScreencast");
    const attempt = cdp.holdTargetFrames("example-page");
    advance(backoff);
    await capture.received;
    await attempt.received;
    await acknowledgeReply(capture);
    const stop = cdp.holdNext("Page.stopScreencast");
    attempt.release("!corrupt");
    await stop.received;
    await acknowledgeReply(stop);
  }

  await screen.findByText("Browser view unavailable");
  expect(proxyInput()).toBeDisabled();
  expect(
    screen.getByText("Retry live image", { selector: "button" }),
  ).toBeEnabled();

  await waitFor(() => {
    expect(telemetry.reports).toStrictEqual([
      expect.objectContaining({
        type: "exception",
        context: expect.objectContaining({
          contexts: expect.objectContaining({
            browser_recovery: {
              outcome: "exhausted",
              phase: "accepted-image",
            },
            browser_frame: {
              stage: "accepted-image",
              phase: "decode-failed",
              frames_received: 1,
              frames_pushed: 1,
              decode_started: 1,
              frames_rejected: 0,
              dropped_before_fence: 0,
              dropped_out_of_order: 0,
              dropped_suspended: 0,
              dropped_not_accepting: 0,
              admitted: true,
              fenced: true,
            },
          }),
        }),
      }),
    ]);
  });
});

test("browser-frame-diagnostics-05 a stalled image decode exhausts in accepted-image with decoding", async () => {
  const advance = browserRecoveryClock(context.signal);
  const telemetry = observeDiagnostics();
  const { cdp, openPage } = arrangeNativePage(context);

  await openPage();
  await expectStreamingAt("https://example.com");

  const initialStop = cdp.holdNext("Page.stopScreencast");
  cdp.frame("!corrupt", cdp.pageSession("example-page"));
  await initialStop.received;
  await screen.findByText("Reconnecting…");
  await acknowledgeReply(initialStop);

  const decode = globalThis.createImageBitmap.bind(globalThis);
  const releaseDecode = context.mocks.deferred<void>();
  vi.spyOn(globalThis, "createImageBitmap").mockImplementation(
    async (source: ImageBitmapSource) => {
      const image = await decode(source);
      await releaseDecode.promise;
      return image;
    },
  );
  context.signal.addEventListener(
    "abort",
    () => {
      if (!releaseDecode.settled()) {
        releaseDecode.resolve();
      }
    },
    { once: true },
  );

  for (const [attemptIndex, backoff] of [1000, 2000, 4000].entries()) {
    const capture = cdp.holdNext("Page.startScreencast");
    const attempt = cdp.holdTargetFrames("example-page");
    advance(backoff);
    await capture.received;
    await attempt.received;
    await acknowledgeReply(capture);
    const frameNumber = attemptIndex + 2;
    attempt.release("AAAA", frameNumber);
    await waitFor(() => {
      expect(cdp.requests).toContainEqual(
        expect.objectContaining({
          method: "Page.screencastFrameAck",
          params: { sessionId: frameNumber },
        }),
      );
    });
    const stop = cdp.holdNext("Page.stopScreencast");
    advance(30_001);
    await stop.received;
    await acknowledgeReply(stop);
  }

  await screen.findByText("Browser view unavailable");
  expect(proxyInput()).toBeDisabled();
  expect(
    screen.getByText("Retry live image", { selector: "button" }),
  ).toBeEnabled();

  await waitFor(() => {
    expect(telemetry.reports).toStrictEqual([
      expect.objectContaining({
        type: "exception",
        context: expect.objectContaining({
          contexts: expect.objectContaining({
            browser_recovery: {
              outcome: "exhausted",
              phase: "accepted-image",
            },
            browser_frame: {
              stage: "accepted-image",
              phase: "decoding",
              frames_received: 1,
              frames_pushed: 1,
              decode_started: 1,
              frames_rejected: 0,
              dropped_before_fence: 0,
              dropped_out_of_order: 0,
              dropped_suspended: 0,
              dropped_not_accepting: 0,
              admitted: true,
              fenced: true,
            },
          }),
        }),
      }),
    ]);
  });
});

test("browser-frame-diagnostics-06 split-transport screencast start timeout exhausts in screencast-start with request metadata", async () => {
  const advance = browserRecoveryClock(context.signal);
  const telemetry = observeDiagnostics();
  const { cdp, viewer, openPage } = arrangeNativePage(context);

  await openPage();
  await expectStreamingAt("https://example.com");

  click(screen.getByLabelText("Browser settings"));
  const mode = await screen.findByText("Connection mode");
  fireEvent.keyDown(mode, { key: "ArrowRight" });
  const splitOption = await screen.findByText("Separate image connection");
  click(splitOption);

  await waitFor(() => {
    const start = cdp.requests
      .filter((entry) => {
        return entry.method === "Page.startScreencast";
      })
      .at(-1);
    const control = cdp.requests
      .filter((entry) => {
        return entry.method === "Browser.getWindowForTarget";
      })
      .at(-1);
    expect(cdp.activeConnections()).toBe(2);
    expect(start?.connectionId).toBeDefined();
    expect(start?.connectionId).not.toBe(control?.connectionId);
  });
  await expectStreamingAt("https://example.com");

  cdp.disconnect({ code: 1006, reason: "Image transport lost" }, 1);
  await screen.findByText("Reconnecting…");
  expect(proxyInput()).toBeDisabled();

  for (const backoff of [1000, 2000, 4000]) {
    const capture = cdp.holdNext("Page.startScreencast");
    const attempt = cdp.holdTargetFrames("example-page");
    advance(backoff);
    await capture.received;
    await attempt.received;
    const controlSession = cdp.requests
      .filter((entry) => {
        return entry.method === "Page.enable";
      })
      .at(-1)?.sessionId;
    if (!controlSession) {
      throw new Error("Expected a control session for the retry attempt");
    }
    advance(30_001);
    await waitFor(() => {
      expect(cdp.activeConnections()).toBe(1);
      expect(cdp.requests).toContainEqual(
        expect.objectContaining({
          method: "Target.detachFromTarget",
          params: { sessionId: controlSession },
        }),
      );
    });
  }

  await screen.findByText("Browser view unavailable");
  expect(proxyInput()).toBeDisabled();
  expect(
    screen.getByText("Retry live image", { selector: "button" }),
  ).toBeEnabled();

  await waitFor(() => {
    expect(telemetry.reports).toStrictEqual([
      expect.objectContaining({
        type: "exception",
        error: expect.objectContaining({
          request: { method: "Page.startScreencast" },
        }),
        context: expect.objectContaining({
          tags: expect.objectContaining({ browser_event: "recovery-stopped" }),
          contexts: expect.objectContaining({
            browser_viewer: {
              kind: "frame",
              transient: true,
              role: "frames",
            },
            browser_recovery: {
              outcome: "exhausted",
              phase: "screencast-start",
            },
            browser_connection: expect.objectContaining({
              source: "response-timeout",
              role: "frames",
            }),
          }),
        }),
      }),
    ]);
  });

  const report = telemetry.reports[0];
  expect(report?.context).not.toHaveProperty("contexts.browser_frame");

  const failedSession = cdp.requests
    .filter((entry) => {
      return entry.method === "Page.startScreencast";
    })
    .at(-1)?.sessionId;
  if (!failedSession) {
    throw new Error("Expected a frame session for the timed-out screencast");
  }
  const external = reportText(telemetry.reports);
  for (const sensitive of [
    viewer.cdpUrl,
    failedSession,
    viewer.extension.runtimeId,
  ]) {
    expect(external).not.toContain(sensitive);
  }
});
