import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { act, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { mockMonotonicNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { expectStreamingAt } from "./browser-native-page-fixture.ts";
import {
  endpoint,
  exhaust,
  exhausted,
  foreign,
  newTab,
  nextImage,
  online,
  pageTab,
  primary,
  proxy,
  refresh,
  refreshWhileStreaming,
  sibling,
  write,
} from "./browser-automatic-recovery-test-helpers.ts";

const context = testContext();

async function recoveringBrowser() {
  const live = await online(context);
  const handshake = live.cdp.holdNext(
    "Target.attachToTarget",
    primary.targetId,
  );
  const surface = screen
    .getByRole<HTMLCanvasElement>("img", { name: "Live browser view" })
    .getContext("2d");
  if (!surface) {
    throw new Error("Missing visible browser canvas");
  }
  let paintedWidth = 0;
  let replacementWasCleared = false;
  vi.spyOn(surface, "drawImage").mockImplementation((source) => {
    paintedWidth = (source as ImageBitmap).width;
  });
  vi.spyOn(surface, "clearRect").mockImplementation(() => {
    if (paintedWidth === 1491) {
      replacementWasCleared = true;
    }
    paintedWidth = 0;
  });
  live.cdp.disconnect({ code: 1006 }, 0);
  await screen.findByText("Reconnecting…");
  live.time(1000);
  await handshake.received;
  expect(proxy()).toBeDisabled();

  return {
    live,
    handshake,
    paintedWidth: () => {
      return paintedWidth;
    },
    replacementWasCleared: () => {
      return replacementWasCleared;
    },
  };
}

async function interruptSharedImageRecovery() {
  const live = await online(context);
  await userEvent.click(screen.getByLabelText("Browser settings"));
  await userEvent.click(await screen.findByText("Connection mode"));
  expect(
    (await screen.findByText("Shared connection")).closest(
      '[role="menuitemradio"]',
    ),
  ).toHaveAttribute("aria-checked", "true");
  await userEvent.keyboard("{Escape}{Escape}");
  const initial = await nextImage(live, 1);
  live.time(140_000);
  const replacement = live.cdp.holdTargetFrames(primary.targetId);
  await act(() => {
    live.cdp.disconnect({ code: 1006 }, 0);
  });
  live.time(142_000);
  await replacement.received;
  return { live, initial, replacement };
}

test("browser-automatic-recovery-001 A confirmed Ledger image survives same-binding revalidation and a second failure", async () => {
  const live = await online(context);
  const image = await nextImage(live, 1);
  const descriptor = refresh(context, live, "same");
  await descriptor.arrived;
  image.release();
  expect(proxy()).toBeDisabled();
  await descriptor.release();
  await expectStreamingAt(primary.url);
  await write(live, "a");
  const another = live.cdp.holdTargetFrames(primary.targetId);
  live.cdp.frame("!later", live.cdp.pageSession(primary.targetId));
  await screen.findByText("Reconnecting…");
  live.time(2000);
  await another.received;
  another.release();
  await expectStreamingAt(primary.url);
  expect(live.cdp.connections()).toBe(1);
  expect(live.errors.reports).toStrictEqual([]);
});

test("browser-automatic-recovery-005 A suspended descriptor retires the recovering viewer", async () => {
  const live = await online(context);
  const image = await nextImage(live, 1);
  const descriptor = refresh(context, live, "suspended");
  await descriptor.arrived;
  image.release();
  expect(proxy()).toBeDisabled();
  await descriptor.release();
  await screen.findByText("Start browser", { selector: "button" });
  expect(proxy()).toBeDisabled();
  expect(screen.queryByText("Reconnecting…")).toBeNull();
});

test.each([
  ["006", 1],
  ["007", 3],
] as const)(
  "browser-automatic-recovery-%s A new endpoint supplies Ledger after %i failed pictures",
  async (_id, failures) => {
    const live = await online(context);
    const current = await nextImage(live, failures);
    const descriptor = refresh(context, live, "replacement");
    await descriptor.arrived;
    current.release();
    const image = live.cdp.holdTargetFrames(primary.targetId);
    await descriptor.release();
    await image.received;
    expect(live.cdp.connections(endpoint)).toBe(1);
    expect(proxy()).toBeDisabled();
    image.release();
    await expectStreamingAt(primary.url);
    await write(live, "r");
    expect(live.cdp.connections()).toBe(2);
    expect(live.errors.reports).toStrictEqual([]);
  },
);

test("browser-automatic-recovery-003 The original deadline expires while the success descriptor is pending", async () => {
  const live = await online(context);
  const image = await nextImage(live, 3);
  live.time(179_000);
  const descriptor = refresh(context, live, "same");
  await descriptor.arrived;
  image.release();
  live.time(180_001);
  await waitFor(() => {
    return expect(exhausted(live)).toHaveLength(1);
  });
  expect(proxy()).toBeDisabled();
  await descriptor.release();
  await expectStreamingAt(primary.url);
  await write(live, "d");
  expect(exhausted(live)).toHaveLength(1);
  expect(live.cdp.connections()).toBe(1);
});

test("browser-automatic-recovery-069 A replaced native worker restores Other in its own window", async () => {
  const live = await online(context);
  await userEvent.click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  const proof = live.cdp.holdNextMembership(sibling.targetId);
  live.cdp.resetWorker();
  await screen.findByText("Reconnecting…");
  live.time(1000);
  await proof.received;
  expect(proxy()).toBeDisabled();
  await proof.release();
  await expectStreamingAt(sibling.url);
  expect(pageTab(sibling.title)).toHaveAttribute("aria-selected", "true");
  expect(
    screen.queryByLabelText(foreign.title, { selector: '[role="tab"]' }),
  ).toBeNull();
  await write(live, "w", sibling.targetId);
});

test("browser-automatic-recovery-072 Retry live image restores the local stream after exhaustion", async () => {
  const live = await online(context);
  const reported = await exhaust(live);
  const retry = screen.getByText("Retry live image", { selector: "button" });
  expect(retry).toBeEnabled();
  await userEvent.click(retry);
  await expectStreamingAt(primary.url);
  await write(live, "i");
  expect(live.cdp.connections()).toBe(1);
  expect(live.errors.reports).toStrictEqual(reported);
});

test("browser-automatic-recovery-099 A transient disconnect during revalidation can retry after the same endpoint is confirmed", async () => {
  const live = await online(context);
  const descriptor = await refreshWhileStreaming(context, live, "same");
  live.cdp.disconnect({ code: 1006 });
  await descriptor.release();
  await screen.findByText("Reconnecting…");
  live.time(1000);
  await expectStreamingAt(primary.url);
  expect(live.cdp.connections()).toBe(2);
  expect(live.errors.reports).toStrictEqual([]);
});

test("browser-automatic-recovery-033 Two transient descriptor errors recover the selected tab in the assigned window", async () => {
  const live = await online(context);
  await userEvent.click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  const errors = vi.spyOn(console, "error");
  const failures = [
    {
      status: 503 as const,
      interval: 1000,
      received: context.mocks.deferred<void>(),
    },
    {
      status: 500 as const,
      interval: 2000,
      received: context.mocks.deferred<void>(),
    },
  ];
  const success = context.mocks.deferred<void>();
  const pending = context.mocks.deferred<void>();
  context.mocks.api(browserContract.get, async ({ respond }) => {
    const failure = failures.shift();
    if (failure !== undefined) {
      failure.received.resolve();
      return respond(failure.status, {
        error: {
          code: "INTERNAL_SERVER_ERROR",
          message: "Browser service is temporarily unavailable",
        },
      });
    }
    if (!pending.settled()) {
      pending.resolve();
    }
    await success.promise;
    return respond(200, { browser: live.viewer.browser, viewer: live.viewer });
  });
  live.cdp.disconnect({ code: 1006 });
  await screen.findByText("Reconnecting…");
  const [firstFailure, secondFailure] = failures;
  await act(async () => {
    live.time(1000);
    await firstFailure!.received.promise;
  });
  await act(async () => {
    live.time(3000);
    await secondFailure!.received.promise;
  });
  await act(async () => {
    live.time(7000);
    await pending.promise;
  });
  expect(proxy()).toBeDisabled();
  success.resolve();
  await expectStreamingAt(sibling.url);
  expect(pageTab(sibling.title)).toHaveAttribute("aria-selected", "true");
  await write(live, "t", sibling.targetId);
  expect(
    screen.queryByLabelText(foreign.title, { selector: '[role="tab"]' }),
  ).toBeNull();
  expect(live.errors.reports).toStrictEqual([]);
  expect(
    errors.mock.calls.filter((args) => {
      return typeof args[0] === "string" && args[0].startsWith("[E]");
    }),
  ).toStrictEqual([]);
});

test.each(["during", "after"] as const)(
  "An assigned window conflict %s repaint keeps its terminal diagnostics through manual reconnect",
  async (timing) => {
    const live = await online(context);
    const interrupted = await nextImage(live, 1);
    const requested = context.mocks.deferred<void>();
    const answer = context.mocks.deferred<void>();
    let missing = true;
    context.mocks.api(browserContract.get, async ({ respond }) => {
      if (!missing) {
        return respond(200, {
          browser: live.viewer.browser,
          viewer: live.viewer,
        });
      }
      requested.resolve();
      await answer.promise;
      return respond(409, {
        error: { code: "CONFLICT", message: "Assigned window lost" },
      });
    });
    if (timing === "after") {
      const painted = context.mocks.deferred<void>();
      const canvas = screen
        .getByLabelText<HTMLCanvasElement>("Live browser view")
        .getContext("2d")!;
      const draw = canvas.drawImage.bind(canvas);
      vi.spyOn(canvas, "drawImage").mockImplementationOnce((image, x, y) => {
        draw(image, x, y);
        painted.resolve();
      });
      interrupted.release();
      await painted.promise;
    }
    context.mocks.ably.trigger("browserSessionChanged", {
      threadId: live.viewer.browser.threadId,
    });
    await requested.promise;
    if (timing === "during") {
      interrupted.release();
    }
    answer.resolve();
    await screen.findByText("Browser view unavailable");
    const telemetry = [...live.errors.reports];
    expect(telemetry).toStrictEqual([
      expect.objectContaining({
        context: expect.objectContaining({
          tags: expect.objectContaining({ browser_event: "recovery-stopped" }),
          contexts: expect.objectContaining({
            browser_http: { status: 409, code: "CONFLICT" },
            browser_viewer: { kind: "protocol", transient: false },
            browser_recovery: { outcome: "terminal", phase: "acquisition" },
          }),
        }),
      }),
    ]);
    missing = false;
    await userEvent.click(
      screen.getByText("Reconnect", { selector: "button" }),
    );
    await expectStreamingAt(primary.url);
    await write(live, "v");
    expect(live.errors.reports).toStrictEqual(telemetry);
  },
);

test.each([
  { elapsed: 70_000, expired: false, name: "Early frame control" },
  { elapsed: 180_000, expired: true, name: "Expired frame control" },
])(
  "$name A replacement image held until $elapsed ms distinguishes the original episode deadline",
  async ({ elapsed, expired }) => {
    const live = await online(context);
    const oldSession = live.cdp.pageSession(primary.targetId);
    const original = await nextImage(live, 3);
    live.time(65_000);
    expect(exhausted(live)).toHaveLength(0);
    live.time(expired ? 179_000 : 69_000);
    const binding = refresh(context, live, "replacement");
    await binding.arrived;
    const replacement = live.cdp.holdTargetFrames(primary.targetId);
    await binding.release();
    await replacement.received;
    expect(proxy()).toBeDisabled();
    live.time(elapsed - (expired ? 1 : 0));
    expect(exhausted(live)).toHaveLength(0);
    live.time(elapsed);
    await waitFor(() => {
      return expect(exhausted(live)).toHaveLength(expired ? 1 : 0);
    });
    if (!expired) {
      replacement.release();
      await expectStreamingAt(primary.url);
      await write(live, "c");
      return;
    }
    replacement.release("!damaged");
    original.release("!damaged");
    const manual = await screen.findByText("Reconnect", { selector: "button" });
    const before = [...live.errors.reports];

    live.time(184_000);
    expect(proxy()).toBeDisabled();
    expect(screen.queryByText("Reconnecting…")).toBeNull();
    expect(manual).toBeEnabled();
    expect(live.errors.reports).toStrictEqual(before);
    await userEvent.click(manual);
    await expectStreamingAt(primary.url);
    await write(live, "h");
    const recipient = live.cdp.pageSession(primary.targetId);
    expect(recipient).not.toBe(oldSession);
    expect(live.cdp.requestsAt(endpoint)).toContainEqual(
      expect.objectContaining({
        sessionId: recipient,
        params: expect.objectContaining({ text: "h" }),
      }),
    );
    expect(live.errors.reports).toStrictEqual(before);
  },
);

test("Manual reconnect creates the next tab in the reassigned window after its descriptor arrives", async () => {
  const live = await online(context);
  let mayReconnect = false;
  const waiting = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const assigned = {
    ...live.viewer.browser,
    window: {
      instanceId: crypto.randomUUID(),
      primaryWindowId: foreign.windowId,
    },
  };
  context.mocks.api(browserContract.get, async ({ respond }) => {
    if (!mayReconnect) {
      return respond(409, {
        error: { code: "CONFLICT", message: "Window was closed" },
      });
    }
    if (!waiting.settled()) {
      waiting.resolve();
    }
    await release.promise;
    return respond(200, {
      browser: assigned,
      viewer: { ...live.viewer, browser: assigned, cdpUrl: endpoint },
    });
  });
  live.cdp.disconnect({ code: 1006 });
  await screen.findByText("Reconnecting…");
  live.time(1000);
  const reconnect = await screen.findByText("Reconnect", {
    selector: "button",
  });
  mayReconnect = true;
  try {
    await userEvent.click(reconnect);
    await waiting.promise;
    expect(proxy()).toBeDisabled();
    expect(newTab()).toBeDisabled();
    expect(
      screen.queryByLabelText(foreign.title, { selector: '[role="tab"]' }),
    ).toBeNull();
  } finally {
    release.resolve();
  }
  await expectStreamingAt(foreign.url);
  expect(pageTab(foreign.title)).toHaveAttribute("aria-selected", "true");
  for (const former of [primary, sibling]) {
    expect(
      screen.queryByLabelText(former.title, { selector: '[role="tab"]' }),
    ).toBeNull();
  }
  await userEvent.click(newTab());
  await waitFor(() => {
    expect(pageTab("New tab")).toHaveAttribute("aria-selected", "true");
    expect(live.cdp.targets).toContainEqual(
      expect.objectContaining({
        url: "about:blank",
        windowId: foreign.windowId,
      }),
    );
  });
});

test("A recovering Ledger needs its pending browser handshake to accept typing", async () => {
  const { live, handshake, paintedWidth } = await recoveringBrowser();
  let received = false;
  await handshake.release(undefined, () => {
    received = true;
  });
  expect(received).toBeTruthy();
  await expectStreamingAt(primary.url);
  await write(live, "z");
  expect(paintedWidth()).toBe(1440);
});

test.each([
  ["browser-automatic-recovery-054", "binding"],
  ["browser-automatic-recovery-055", "chat"],
] as const)(
  "%s replacing the %s preserves the next picture and input after the old handshake is released",
  async (_id, change) => {
    const { live, handshake, paintedWidth, replacementWasCleared } =
      await recoveringBrowser();
    const nextChat = "d0000000-0000-4000-9000-000000000005";
    const threadId =
      change === "chat" ? nextChat : live.viewer.browser.threadId;
    const browser = {
      ...live.viewer.browser,
      threadId,
      window: {
        instanceId: "d0000000-0000-4000-9000-000000000019",
        primaryWindowId: foreign.windowId,
      },
    };
    context.mocks.api(browserContract.get, ({ respond }) => {
      return respond(200, {
        browser,
        viewer: { ...live.viewer, browser, cdpUrl: endpoint },
      });
    });
    if (change === "chat") {
      history.replaceState(null, "", "/browsers/" + nextChat);
      history.pushState(null, "", "/browsers/" + live.viewer.browser.threadId);
      history.back();
    } else {
      context.mocks.ably.trigger("browserSessionChanged", { threadId });
    }
    await expectStreamingAt(foreign.url);
    expect(pageTab(foreign.title)).toHaveAttribute("aria-selected", "true");
    live.cdp.frame("AAAA", live.cdp.pageSession(foreign.targetId), 1491, 2);
    await waitFor(() => {
      return expect(paintedWidth()).toBe(1491);
    });
    await write(live, "a", foreign.targetId);
    let oldTransportRead = false;
    await handshake.release(undefined, () => {
      oldTransportRead = true;
    });
    expect(oldTransportRead).toBeFalsy();
    expect(paintedWidth()).toBe(1491);
    await write(live, "z", foreign.targetId);
    await expectStreamingAt(foreign.url);
    expect(pageTab(foreign.title)).toHaveAttribute("aria-selected", "true");
    expect(replacementWasCleared()).toBeFalsy();
  },
);

test("browser-automatic-recovery-075 Shared control recovers before the original deadline", async () => {
  const { live, initial, replacement } = await interruptSharedImageRecovery();
  live.time(145_000);
  replacement.release();
  await expectStreamingAt(primary.url);
  await write(live, "c");
  expect(exhausted(live)).toHaveLength(0);
  initial.release();
});

test("Shared control replacement exhausts the original episode at 180 seconds", async () => {
  const { live, initial } = await interruptSharedImageRecovery();
  live.time(180_001);
  await waitFor(() => {
    return expect(exhausted(live)).toHaveLength(1);
  });
  expect(proxy()).toBeDisabled();
  initial.release();
});

test("browser-automatic-recovery-008 The last original attempt starts in second 179 and leaves the next four seconds idle", async () => {
  const live = await online(context);
  const at = (value: number) => {
    return act(() => {
      return mockMonotonicNow(value, context.signal);
    });
  };
  at(0);
  live.cdp.frame("!unsupported", live.cdp.pageSession(primary.targetId));
  await screen.findByText("Reconnecting…");
  for (const [start, end] of [
    [20_000, 40_000],
    [50_000, 65_000],
  ] as const) {
    const capture = live.cdp.holdNext("Page.startScreencast");
    const frame = live.cdp.holdTargetFrames(primary.targetId);
    at(start);
    await Promise.all([capture.received, frame.received]);
    const read = context.mocks.deferred<void>();
    await capture.release(undefined, () => {
      if (!read.settled()) {
        read.resolve();
      }
    });
    await act(async () => {
      await read.promise;
    });
    const stop = live.cdp.holdNext("Page.stopScreencast");
    at(end);
    frame.release("!unreadable");
    await stop.received;
    const stopped = context.mocks.deferred<void>();
    await stop.release(undefined, () => {
      if (!stopped.settled()) {
        stopped.resolve();
      }
    });
    await act(async () => {
      await stopped.promise;
    });
  }
  const last = live.cdp.holdTargetFrames(primary.targetId);
  at(179_000);
  await last.received;
  const changing = refresh(context, live, "replacement");
  await changing.arrived;
  const initialize = live.cdp.holdNext("Page.enable");
  changing.release();
  await initialize.received;
  const finalImage = live.cdp.holdTargetFrames(primary.targetId);
  at(179_999);
  expect(live.errors.reports).toHaveLength(0);
  at(180_000);
  await waitFor(() => {
    return expect(exhausted(live)).toHaveLength(1);
  });
  await initialize.release();
  await finalImage.received;
  finalImage.release("!replacement");
  await waitFor(() => {
    return expect(exhausted(live)).toHaveLength(1);
  });
  const telemetry = [...live.errors.reports];
  const arrivals = () => {
    return live.cdp.requestsAt(endpoint).filter((request) => {
      return request.method === "Page.startScreencast";
    }).length;
  };
  const count = arrivals();
  for (const second of [181_000, 182_000, 183_000, 184_000]) {
    await act(() => {
      mockMonotonicNow(second, context.signal);
    });
    expect(arrivals()).toBe(count);
    expect(proxy()).toBeDisabled();
  }
  await userEvent.click(
    await screen.findByText("Reconnect", { selector: "button" }),
  );
  await expectStreamingAt(primary.url);
  await write(live, "r");
  expect(live.cdp.requestsAt(endpoint)).toContainEqual(
    expect.objectContaining({
      sessionId: live.cdp.pageSession(primary.targetId),
      params: expect.objectContaining({ text: "r" }),
    }),
  );
  expect(live.errors.reports).toStrictEqual(telemetry);
});

test("The descriptor conflict is consumed before the terminal protocol report reaches the reporter", async () => {
  const live = await online(context);
  const image = await nextImage(live, 1);
  const originalJson = Response.prototype.json;
  let seenBeforeReport: number | undefined;
  vi.spyOn(Response.prototype, "json").mockImplementation(async function (
    this: Response,
  ) {
    const value: unknown = await originalJson.call(this);
    if (this.status === 409) {
      seenBeforeReport = live.errors.reports.length;
    }
    return value;
  });
  let missing = true;
  context.mocks.api(browserContract.get, ({ respond }) => {
    return missing
      ? respond(409, {
          error: {
            code: "CONFLICT",
            message: "Assigned window no longer exists",
          },
        })
      : respond(200, { browser: live.viewer.browser, viewer: live.viewer });
  });
  context.mocks.ably.trigger("browserSessionChanged", {
    threadId: live.viewer.browser.threadId,
  });
  await screen.findByText("Browser view unavailable");
  expect(seenBeforeReport).toBe(0);
  const reports = [...live.errors.reports];
  expect(reports).toStrictEqual([
    expect.objectContaining({
      context: expect.objectContaining({
        contexts: expect.objectContaining({
          browser_http: { code: "CONFLICT", status: 409 },
          browser_recovery: { outcome: "terminal", phase: "acquisition" },
          browser_viewer: { kind: "protocol", transient: false },
        }),
      }),
    }),
  ]);
  image.release();
  missing = false;
  await userEvent.click(screen.getByText("Reconnect", { selector: "button" }));
  await expectStreamingAt(primary.url);
  await write(live, "o");
  expect(live.errors.reports).toStrictEqual(reports);
});

test("browser-response-deadlines-023 Returning to another chat keeps its picture and sends typing to its own page after the former picture is released", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const live = await online(context);
  const priorPicture = live.cdp.holdTargetFrames(primary.targetId);
  live.cdp.disconnect({ code: 1006 });
  await screen.findByText("Reconnecting…");
  live.time(1000);
  await priorPicture.received;
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");
  const threadId = "64000000-0000-4000-a000-000000000113";
  const browser = {
    ...live.viewer.browser,
    threadId,
    window: {
      instanceId: "64200000-0000-4000-a000-000000000113",
      primaryWindowId: foreign.windowId,
    },
  };
  const opened = context.mocks.deferred<void>();
  context.mocks.api(browserContract.get, ({ params, respond }) => {
    expect(params.threadId).toBe(threadId);
    if (!opened.settled()) {
      opened.resolve();
    }
    return respond(200, {
      browser,
      viewer: { ...live.viewer, browser, cdpUrl: endpoint },
    });
  });
  const secondHeartbeat = context.mocks.deferred<void>();
  context.mocks.api(browserContract.leaseByThread, async ({ respond }) => {
    await secondHeartbeat.promise;
    return respond(200, { browser });
  });
  history.pushState({}, "", "/browsers/" + threadId);
  window.dispatchEvent(new PopStateEvent("popstate"));
  await opened.promise;
  await screen.findByText("Viewing paused");
  visibility.changeTo("visible");
  await expectStreamingAt(foreign.url);

  const canvas = screen.getByRole<HTMLCanvasElement>("img", {
    name: "Live browser view",
  });
  const surface = canvas.getContext("2d");
  if (!surface) {
    throw new Error("The destination viewer has no canvas");
  }
  let displayed = 0;
  vi.spyOn(surface, "drawImage").mockImplementation((source) => {
    displayed = (source as ImageBitmap).width;
  });
  vi.spyOn(surface, "clearRect").mockImplementation(() => {
    displayed = 0;
  });
  live.cdp.frame("AAAA", live.cdp.pageSession(foreign.targetId), 1263);
  await waitFor(() => {
    expect(displayed).toBe(1263);
  });
  priorPicture.release("AAAA", 2, 1171);
  await write(live, "b", foreign.targetId);
  expect(canvas).toBeInTheDocument();
  expect(displayed).toBe(1263);
  expect(pageTab(foreign.title)).toHaveAttribute("aria-selected", "true");
});
