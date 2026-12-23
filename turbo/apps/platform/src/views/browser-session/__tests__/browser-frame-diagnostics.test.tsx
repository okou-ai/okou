import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { act, fireEvent, screen, waitFor } from "@testing-library/react";
import { userEvent } from "@testing-library/user-event";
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

test("browser-frame-diagnostics-01 same-binding revalidation gates input and resumes live stream without restarting screencast", async () => {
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
  let revalidating = false;
  const revalidationEntered = context.mocks.deferred<void>();
  const releaseRevalidation = context.mocks.deferred<void>();
  context.mocks.api(browserContract.get, async ({ query, respond }) => {
    if (revalidating && query?.viewer === "native") {
      revalidationEntered.resolve();
      await releaseRevalidation.promise;
    }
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

  const startCountBefore = page.cdp.requests.filter((entry) => {
    return entry.method === "Page.startScreencast";
  }).length;
  const stopCountBefore = page.cdp.requests.filter((entry) => {
    return entry.method === "Page.stopScreencast";
  }).length;
  const detachCountBefore = page.cdp.requests.filter((entry) => {
    return entry.method === "Target.detachFromTarget";
  }).length;

  const surface = screen
    .getByRole<HTMLCanvasElement>("img", { name: "Live browser view" })
    .getContext("2d");
  if (!surface) {
    throw new Error("Missing visible browser canvas");
  }
  let paintedWidth = 0;
  vi.spyOn(surface, "drawImage").mockImplementation((source) => {
    paintedWidth = (source as ImageBitmap).width;
  });

  const inputBefore = proxyInput();
  inputBefore.focus();
  fireEvent.keyDown(inputBefore, { key: "Shift", code: "ShiftLeft" });
  await waitFor(() => {
    expect(page.cdp.inputForTarget("example-page")).toContainEqual(
      expect.objectContaining({
        method: "Input.dispatchKeyEvent",
        params: expect.objectContaining({ type: "rawKeyDown", key: "Shift" }),
      }),
    );
  });

  // Hold any unexpected future frames to verify resumption does not require a new first frame.
  page.cdp.holdTargetFrames("example-page");
  revalidating = true;
  context.mocks.ably.trigger("browserSessionChanged", {
    threadId: browser.threadId,
  });
  await revalidationEntered.promise;
  await waitFor(() => {
    expect(proxyInput()).toBeDisabled();
    expect(page.cdp.inputForTarget("example-page")).toContainEqual(
      expect.objectContaining({
        method: "Input.dispatchKeyEvent",
        params: expect.objectContaining({ type: "keyUp", key: "Shift" }),
      }),
    );
  });

  releaseRevalidation.resolve();
  await expectStreamingAt("https://example.com");
  const input = proxyInput();
  expect(input).toBeEnabled();
  input.focus();
  fireEvent.input(input, {
    data: "resumed",
    inputType: "insertText",
    target: { value: "resumed" },
  });
  await waitFor(() => {
    expect(page.cdp.inputForTarget("example-page")).toContainEqual(
      expect.objectContaining({
        method: "Input.insertText",
        params: { text: "resumed" },
      }),
    );
  });

  // Verify subsequent live frames still paint (display sync did not leave geometry suspended).
  page.cdp.frame("AAAA", page.cdp.pageSession("example-page"), 1491, 2);
  await waitFor(() => {
    expect(paintedWidth).toBe(1491);
  });

  expect(
    page.cdp.requests.filter((entry) => {
      return entry.method === "Page.startScreencast";
    }),
  ).toHaveLength(startCountBefore);
  expect(
    page.cdp.requests.filter((entry) => {
      return entry.method === "Page.stopScreencast";
    }),
  ).toHaveLength(stopCountBefore);
  expect(
    page.cdp.requests.filter((entry) => {
      return entry.method === "Target.detachFromTarget";
    }),
  ).toHaveLength(detachCountBefore);
  expect(page.cdp.connections()).toBe(1);
  expect(telemetry.reports).toStrictEqual([]);
});

test("browser-frame-diagnostics-02 zero frames after screencast start exhausts in frame-receipt and recovers via Retry live image", async () => {
  const advance = browserRecoveryClock(context.signal);
  const telemetry = observeDiagnostics();
  const { cdp, viewer, openPage } = arrangeNativePage(context);

  await openPage();
  await expectStreamingAt("https://example.com");

  const initialStop = cdp.holdNext("Page.stopScreencast");
  cdp.frame("!corrupt", cdp.pageSession("example-page"));
  await initialStop.received;
  await screen.findByText("Reconnecting…");
  expect(proxyInput()).toBeDisabled();
  await acknowledgeReply(initialStop);

  for (const backoff of [1000, 2000, 4000]) {
    const capture = cdp.holdNext("Page.startScreencast");
    const attempt = cdp.holdTargetFrames("example-page");
    advance(backoff);
    await capture.received;
    await attempt.received;
    expect(proxyInput()).toBeDisabled();
    await acknowledgeReply(capture);
    const stop = cdp.holdNext("Page.stopScreencast");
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
              phase: "awaiting-frame",
              frames_received: 0,
              frames_dropped: 0,
              frames_pushed: 0,
              decode_started: 0,
              frames_rejected: 0,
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
    viewer.cdpUrl,
    cdp.pageSession("example-page"),
    viewer.extension.runtimeId,
    "example.com",
  ]) {
    expect(external).not.toContain(sensitive);
  }

  const reportedCount = telemetry.reports.length;
  const manualRetry = cdp.holdTargetFrames("example-page");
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
    expect(cdp.inputForTarget("example-page")).toContainEqual(
      expect.objectContaining({
        method: "Input.insertText",
        params: { text: "recovered" },
      }),
    );
  });
  expect(cdp.connections()).toBe(1);
  expect(telemetry.reports).toHaveLength(reportedCount);
});

test("browser-frame-diagnostics-03 screencast start rejection reports screencast-start without leaking provider details", async () => {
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

test("browser-frame-diagnostics-04 pre-fence frames dropped during retries report frame-dropped with last_drop_reason", async () => {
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
              phase: "frame-dropped",
              frames_received: 1,
              frames_dropped: 1,
              last_drop_reason: "before-fence",
              frames_pushed: 0,
              decode_started: 0,
              frames_rejected: 0,
              admitted: true,
              fenced: true,
            },
          }),
        }),
      }),
    ]);
  });
});

test("browser-frame-diagnostics-05 repeated decode failures exhaust in accepted-image with decode-failed", async () => {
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
              phase: "decode-failed",
              frames_received: 1,
              frames_dropped: 0,
              frames_pushed: 1,
              decode_started: 1,
              frames_rejected: 0,
              admitted: true,
              fenced: true,
            },
          }),
        }),
      }),
    ]);
  });
});

test("browser-frame-diagnostics-06 a stalled image decode exhausts in accepted-image with decoding", async () => {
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
      try {
        await releaseDecode.promise;
      } catch (error) {
        image.close();
        throw error;
      }
      return image;
    },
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
              phase: "decoding",
              frames_received: 1,
              frames_dropped: 0,
              frames_pushed: 1,
              decode_started: 1,
              frames_rejected: 0,
              admitted: true,
              fenced: true,
            },
          }),
        }),
      }),
    ]);
  });
});

test("browser-frame-diagnostics-07 split-transport screencast start timeout exhausts in screencast-start with request metadata", async () => {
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

function arrangeRevalidatingPage() {
  const page = arrangeNativePage(context);
  const { browser } = page.viewer;
  let revalidating = false;
  const revalidationEntered = context.mocks.deferred<void>();
  const releaseRevalidation = context.mocks.deferred<void>();
  const pauseHeartbeat = context.mocks.deferred<void>();
  let leaseRenewals = 0;
  context.mocks.api(browserContract.get, async ({ respond }) => {
    if (revalidating) {
      revalidationEntered.resolve();
      await releaseRevalidation.promise;
    }
    return respond(200, { browser, viewer: page.viewer });
  });
  context.mocks.api(browserContract.leaseByThread, async ({ respond }) => {
    leaseRenewals++;
    if (leaseRenewals > 1) {
      await pauseHeartbeat.promise;
    }
    return respond(200, { browser });
  });
  return {
    page,
    browser,
    beginRevalidation() {
      revalidating = true;
      context.mocks.ably.trigger("browserSessionChanged", {
        threadId: browser.threadId,
      });
    },
    revalidationEntered: revalidationEntered.promise,
    finishRevalidation() {
      releaseRevalidation.resolve();
    },
  };
}

test("browser-frame-diagnostics-08 same-binding revalidation during in-flight capture stop restores live stream", async () => {
  const telemetry = observeDiagnostics();
  const session = arrangeRevalidatingPage();
  const { page } = session;

  await page.openPage();
  await expectStreamingAt("https://example.com");

  const stop = page.cdp.holdNext("Page.stopScreencast");
  await userEvent.click(screen.getByLabelText("Browser settings"));
  await userEvent.click(await screen.findByText("Image format"));
  await userEvent.click(await screen.findByText("PNG"));
  await stop.received;

  session.beginRevalidation();
  await session.revalidationEntered;
  await acknowledgeReply(stop);
  expect(proxyInput()).toBeDisabled();

  session.finishRevalidation();
  await expectStreamingAt("https://example.com");
  const input = proxyInput();
  expect(input).toBeEnabled();
  input.focus();
  fireEvent.input(input, {
    data: "reconfigured",
    inputType: "insertText",
    target: { value: "reconfigured" },
  });
  await waitFor(() => {
    expect(page.cdp.inputForTarget("example-page")).toContainEqual(
      expect.objectContaining({
        method: "Input.insertText",
        params: { text: "reconfigured" },
      }),
    );
  });
  expect(telemetry.reports).toStrictEqual([]);
});

test("browser-frame-diagnostics-09 visibility toggle during pending revalidation waits for authority before restarting capture", async () => {
  const telemetry = observeDiagnostics();
  const visibility = context.mocks.browser.visibilityState("visible");
  const session = arrangeRevalidatingPage();
  const { page } = session;

  await page.openPage();
  await expectStreamingAt("https://example.com");

  const startCountBefore = page.cdp.requests.filter((entry) => {
    return entry.method === "Page.startScreencast";
  }).length;

  session.beginRevalidation();
  await session.revalidationEntered;
  await waitFor(() => {
    expect(proxyInput()).toBeDisabled();
  });

  visibility.changeTo("hidden");
  visibility.changeTo("visible");
  await waitFor(() => {
    expect(
      page.cdp.requests.filter((entry) => {
        return entry.method === "Target.detachFromTarget";
      }).length,
    ).toBeGreaterThanOrEqual(1);
  });
  expect(
    page.cdp.requests.filter((entry) => {
      return entry.method === "Page.startScreencast";
    }),
  ).toHaveLength(startCountBefore);

  session.finishRevalidation();
  await expectStreamingAt("https://example.com");
  const input = proxyInput();
  expect(input).toBeEnabled();
  input.focus();
  fireEvent.input(input, {
    data: "visible-again",
    inputType: "insertText",
    target: { value: "visible-again" },
  });
  await waitFor(() => {
    expect(page.cdp.inputForTarget("example-page")).toContainEqual(
      expect.objectContaining({
        method: "Input.insertText",
        params: { text: "visible-again" },
      }),
    );
  });
  expect(telemetry.reports).toStrictEqual([]);
});

test("browser-frame-diagnostics-10 capture reconfiguration racing same-binding revalidation does not fail the viewer", async () => {
  const telemetry = observeDiagnostics();
  const session = arrangeRevalidatingPage();
  const { page } = session;

  await page.openPage();
  await expectStreamingAt("https://example.com");

  await userEvent.click(screen.getByLabelText("Browser settings"));
  await userEvent.click(await screen.findByText("Image format"));
  const pngOption = await screen.findByText("PNG");

  const stopCountBefore = page.cdp.requests.filter((entry) => {
    return entry.method === "Page.stopScreencast";
  }).length;

  act(() => {
    fireEvent.click(pngOption);
    session.beginRevalidation();
  });

  await session.revalidationEntered;
  await waitFor(() => {
    expect(proxyInput()).toBeDisabled();
  });
  expect(
    page.cdp.requests.filter((entry) => {
      return entry.method === "Page.stopScreencast";
    }),
  ).toHaveLength(stopCountBefore);

  session.finishRevalidation();
  await waitFor(() => {
    expect(page.cdp.requests).toContainEqual(
      expect.objectContaining({
        method: "Page.startScreencast",
        params: expect.objectContaining({ format: "png" }),
      }),
    );
  });
  await expectStreamingAt("https://example.com");
  const input = proxyInput();
  expect(input).toBeEnabled();
  input.focus();
  fireEvent.input(input, {
    data: "png-after-revalidation",
    inputType: "insertText",
    target: { value: "png-after-revalidation" },
  });
  await waitFor(() => {
    expect(page.cdp.inputForTarget("example-page")).toContainEqual(
      expect.objectContaining({
        method: "Input.insertText",
        params: { text: "png-after-revalidation" },
      }),
    );
  });
  expect(telemetry.reports).toStrictEqual([]);
});

test("browser-frame-diagnostics-11 in-flight tab creation is cancelled across same-binding revalidation", async () => {
  const telemetry = observeDiagnostics();
  const session = arrangeRevalidatingPage();
  const { page } = session;

  await page.openPage();
  await expectStreamingAt("https://example.com");

  const startCountBefore = page.cdp.requests.filter((entry) => {
    return entry.method === "Page.startScreencast";
  }).length;
  const targetInfoCountBefore = page.cdp.requests.filter((entry) => {
    return entry.method === "Target.getTargetInfo";
  }).length;

  const creation = page.cdp.holdNextNative("createTab");
  await userEvent.click(
    screen.getByLabelText("New tab", { selector: "button" }),
  );
  await creation.received;

  session.beginRevalidation();
  await session.revalidationEntered;
  await waitFor(() => {
    expect(proxyInput()).toBeDisabled();
  });

  await creation.release();
  expect(
    page.cdp.requests.filter((entry) => {
      return entry.method === "Target.getTargetInfo";
    }),
  ).toHaveLength(targetInfoCountBefore);

  session.finishRevalidation();
  await expectStreamingAt("https://example.com");
  const input = proxyInput();
  expect(input).toBeEnabled();
  expect(
    page.cdp.requests.filter((entry) => {
      return entry.method === "Page.startScreencast";
    }),
  ).toHaveLength(startCountBefore);
  expect(telemetry.reports).toStrictEqual([]);
});
