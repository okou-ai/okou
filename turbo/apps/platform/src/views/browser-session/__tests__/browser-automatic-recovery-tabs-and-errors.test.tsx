import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { click } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { productIllustration } from "../../../lib/product-illustrations.ts";
import {
  crashReport,
  expectStreamingAt,
  terminalReport,
} from "./browser-native-page-fixture.ts";
import {
  closeOther,
  crashedSibling,
  duringRetryDelay,
  exhaust,
  foreign,
  newTab,
  online,
  pageTab,
  primary,
  proxy,
  rejectLedgerClose,
  replaceEndpoint,
  sibling,
  write,
  type Endpoint,
  type Live,
} from "./browser-automatic-recovery-test-helpers.ts";

const context = testContext();

async function useEmptyWindow(live: Live) {
  await screen.findByText("No tabs open");
  expect(screen.getByRole("presentation")).toHaveAttribute(
    "src",
    productIllustration("browser-blank", "light").src,
  );
  await waitFor(() => {
    return expect(newTab()).toBeEnabled();
  });
  await userEvent.click(newTab());
  await expectStreamingAt("");
  const owned = live.cdp.targets.filter((t) => {
    return t.windowId === primary.windowId;
  });
  expect(owned).toStrictEqual([
    expect.objectContaining({ url: "about:blank", windowId: 19 }),
  ]);
  expect(
    live.cdp.targets.find((t) => {
      return t.targetId === foreign.targetId;
    }),
  ).toMatchObject(foreign);
}

async function reconnectButton(message: string) {
  const reconnect = await screen.findByText("Reconnect", {
    selector: "button",
  });
  expect(screen.getByRole("status")).toHaveTextContent(message);
  expect(reconnect).toBeEnabled();
  return reconnect;
}

async function reconnectFromError(message: string) {
  click(await reconnectButton(message));
  await expectStreamingAt(primary.url);
}

async function failCapability(live: Live, destination: Endpoint) {
  live.cdp.failNext("Page.enable", "Unavailable page domain", -32_601);
  await replaceEndpoint(context, live, destination);
}

async function failFirstFrame(live: Live, destination: Endpoint) {
  const image = live.cdp.holdTargetFrames(primary.targetId);
  await replaceEndpoint(context, live, destination);
  await image.received;
  image.release("!bad");
}

const unsupported = Object.freeze({
  fail: failCapability,
  message: "The browser does not support this operation.",
  report: terminalReport("unsupported-capability", "acquisition"),
});

const undecodable = Object.freeze({
  fail: failFirstFrame,
  message: "The browser frame could not be decoded.",
  report: terminalReport("frame", "accepted-image"),
});

async function pendingCapabilityReconnect() {
  const live = await online(context);
  await failCapability(live, "replacement");
  const reconnect = await reconnectButton(unsupported.message);
  const requested = context.mocks.deferred<void>();
  const reply = context.mocks.deferred<void>();
  context.mocks.api(browserContract.get, async ({ respond }) => {
    requested.resolve();
    await reply.promise;
    return respond(200, { browser: live.viewer.browser, viewer: live.viewer });
  });
  click(reconnect);
  await requested.promise;
  return { live, reply };
}

test.each([
  ["011", "ready"],
  ["012", "recovering"],
  ["014", "exhausted"],
] as const)(
  "browser-automatic-recovery-%s Pending inventory delays the empty %s window",
  async (_id, state) => {
    const live = await online(context);
    if (state === "recovering") {
      live.cdp.frame("!damaged", live.cdp.pageSession(primary.targetId));
      await screen.findByText("Reconnecting…");
    } else if (state === "exhausted") {
      await exhaust(live);
    }
    const previous = [...live.errors.reports];
    expect(previous).toHaveLength(state === "exhausted" ? 1 : 0);
    const proof = live.cdp.holdNextMembership("created-1");
    live.cdp.duplicate(foreign.targetId);
    await proof.received;
    live.cdp.event("Target.targetDestroyed", { targetId: primary.targetId });
    live.cdp.event("Target.targetDestroyed", { targetId: sibling.targetId });
    await waitFor(() => {
      return expect(newTab()).toBeDisabled();
    });
    expect(proxy()).toBeDisabled();
    expect(screen.queryByText("No tabs open")).toBeNull();
    if (state === "exhausted") {
      await screen.findByText("Connecting to browser…");
    }
    await proof.release();
    await useEmptyWindow(live);
    expect(live.errors.reports).toStrictEqual(previous);
  },
);

test("browser-automatic-recovery-013 The local empty window accepts a new tab after exhaustion", async () => {
  const live = await online(context);
  const previous = await exhaust(live);
  live.cdp.event("Target.targetDestroyed", { targetId: primary.targetId });
  live.cdp.event("Target.targetDestroyed", { targetId: sibling.targetId });
  await useEmptyWindow(live);
  expect(live.errors.reports).toStrictEqual(previous);
});

test("browser-automatic-recovery-017 Other's capability failure has its own report and rejected page action", async () => {
  const live = await online(context);
  const previous = await exhaust(live);
  const consoleErrors = vi.spyOn(console, "error");
  live.cdp.failNext("Page.enable", "Unavailable page domain", -32_601);
  await userEvent.click(pageTab(sibling.title));
  await screen.findByText("Browser view unavailable");
  await waitFor(() => {
    return expect(consoleErrors.mock.calls).toContainEqual(
      expect.arrayContaining([
        expect.stringContaining("Detached promise rejected"),
        expect.objectContaining({
          request: expect.objectContaining({
            method: "Page.enable",
            code: -32_601,
          }),
        }),
      ]),
    );
  });
  expect(live.errors.reports).toStrictEqual([
    ...previous,
    expect.objectContaining({
      context: expect.objectContaining({
        tags: expect.objectContaining({ browser_event: "recovery-stopped" }),
        contexts: expect.objectContaining({
          browser_recovery: { outcome: "terminal", phase: "acquisition" },
        }),
      }),
      error: expect.objectContaining({
        request: expect.objectContaining({
          method: "Page.enable",
          code: -32_601,
        }),
      }),
    }),
  ]);
  const reports = [...live.errors.reports];
  const reconnect = screen.getByText("Reconnect", { selector: "button" });
  await waitFor(() => {
    return expect(reconnect).toBeEnabled();
  });
  await userEvent.click(reconnect);
  await expectStreamingAt(sibling.url);
  expect(live.errors.reports).toStrictEqual(reports);
});

test("browser-automatic-recovery-021 A new blank tab accepts the keystroke after Ledger leaves the window", async () => {
  const live = await online(context);
  const creating = live.cdp.holdNextNative("createTab");
  await userEvent.click(newTab());
  await creating.received;
  live.cdp.frame("!missing", live.cdp.pageSession(primary.targetId));
  await screen.findByText("Reconnecting…");
  live.time(1000);
  live.cdp.move(primary.targetId, foreign.windowId);
  await creating.release();
  await expectStreamingAt("");
  const owned = live.cdp.targets.find((t) => {
    return t.windowId === primary.windowId && t.url === "about:blank";
  });
  if (!owned) {
    throw new Error("Missing blank tab in the assigned browser window");
  }
  await write(live, "b", owned.targetId);
  expect(live.errors.reports).toStrictEqual([]);
});

test("browser-automatic-recovery-038 Selecting Other clears Ledger's picture while its first frame is withheld", async () => {
  const live = await online(context);
  const canvas = screen.getByRole<HTMLCanvasElement>("img", {
    name: "Live browser view",
  });
  const drawing = canvas.getContext("2d");
  if (!drawing) {
    throw new Error("Missing canvas context");
  }
  const clear = vi.spyOn(drawing, "clearRect");
  const image = live.cdp.holdTargetFrames(sibling.targetId);
  await userEvent.click(pageTab(sibling.title));
  await image.received;
  expect(proxy()).toBeDisabled();
  expect(clear).toHaveBeenCalledWith(0, 0, canvas.width, canvas.height);
  expect(canvas).toHaveAttribute("aria-hidden", "true");
  expect(screen.queryByRole("img", { name: "Live browser view" })).toBeNull();
  image.release();
  await expectStreamingAt(sibling.url);
});

test("browser-automatic-recovery-085 Selecting Other cancels a pending frame retry without reporting failure", async () => {
  const live = await duringRetryDelay(context);
  click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  expect(live.errors.reports).toStrictEqual([]);
});

test("browser-automatic-recovery-102 Closing Other during a retry delay lets Ledger recover automatically", async () => {
  const live = await duringRetryDelay(context);
  await closeOther();
  expect(screen.getByText("Reconnecting…")).toBeVisible();
  live.time(1000);
  await expectStreamingAt(primary.url);
  await write(live, "k");
  expect(live.cdp.connections()).toBe(1);
  expect(live.errors.reports).toStrictEqual([]);
});

test("browser-automatic-recovery-103 A rejected close keeps Ledger's manual image retry in progress", async () => {
  const live = await online(context);
  const reported = await exhaust(live);
  const image = live.cdp.holdTargetFrames(primary.targetId);
  click(screen.getByText("Retry live image", { selector: "button" }));
  await image.received;
  await rejectLedgerClose(live);
  image.release();
  await expectStreamingAt(primary.url);
  await write(live, "m");
  expect(live.cdp.connections()).toBe(1);
  expect(live.errors.reports).toStrictEqual(reported);
});

test("browser-automatic-recovery-104 Closing Ledger after image retries run out makes Other usable before the close reply", async () => {
  const live = await online(context);
  const reported = await exhaust(live);
  const reply = live.cdp.holdNext("Target.closeTarget", primary.targetId);
  click(screen.getByLabelText("Close Ledger"));
  await reply.received;
  await expectStreamingAt(sibling.url);
  expect(screen.queryByText("Retry live image")).toBeNull();
  await reply.release();
  await write(live, "r", sibling.targetId);
  expect(live.errors.reports).toStrictEqual(reported);
});

test("browser-automatic-recovery-079 A crash on Other does not hide a missing browser capability on the new endpoint", async () => {
  const live = await crashedSibling(context);
  await failCapability(live, "replacement");
  await reconnectFromError(unsupported.message);
  expect(live.errors.reports).toMatchObject([crashReport, unsupported.report]);
});

test("browser-automatic-recovery-080 A failed first frame on Ledger replaces the crash on Other", async () => {
  const live = await crashedSibling(context);
  await failFirstFrame(live, "replacement");
  await reconnectFromError(undecodable.message);
  expect(live.errors.reports).toMatchObject([crashReport, undecodable.report]);
});

test("browser-automatic-recovery-087 A missing capability replaces an exhausted frame failure", async () => {
  const live = await online(context);
  const reported = await exhaust(live);
  await failCapability(live, "replacement");
  await reconnectFromError(unsupported.message);
  expect(live.errors.reports).toMatchObject([...reported, unsupported.report]);
});

test.each([
  { id: "088", first: unsupported, second: undecodable },
  { id: "089", first: undecodable, second: unsupported },
  {
    id: "091",
    first: unsupported,
    second: {
      fail: async (live: Live, destination: Endpoint) => {
        live.cdp.failNext(
          "Page.startScreencast",
          "Unavailable screencast",
          -32_601,
        );
        await replaceEndpoint(context, live, destination);
      },
      message: unsupported.message,
      report: terminalReport("unsupported-capability", "screencast-start"),
    },
  },
])(
  "browser-automatic-recovery-$id Alternating endpoint failures show the latest error and report each kind and phase once",
  async ({ first, second }) => {
    const live = await crashedSibling(context);
    await first.fail(live, "replacement");
    await reconnectButton(first.message);
    await second.fail(live, "same");
    await reconnectButton(second.message);
    await first.fail(live, "replacement");
    await reconnectFromError(first.message);
    expect(live.errors.reports).toMatchObject([
      crashReport,
      first.report,
      second.report,
    ]);
  },
);

test("browser-automatic-recovery-092 Repeated capability failures count once across refreshes and again after manual Reconnect", async () => {
  const live = await online(context);
  await failCapability(live, "replacement");
  await reconnectButton(unsupported.message);
  await failCapability(live, "same");
  const reconnect = await reconnectButton(unsupported.message);
  expect(live.errors.reports).toMatchObject([unsupported.report]);

  live.cdp.failNext("Page.enable", "Unavailable page domain", -32_601);
  click(reconnect);
  await waitFor(() => {
    expect(live.errors.reports).toHaveLength(2);
  });
  await reconnectFromError(unsupported.message);
  expect(live.errors.reports).toMatchObject([
    unsupported.report,
    unsupported.report,
  ]);
});

test("browser-automatic-recovery-090 Disconnecting after exhaustion replaces the error without renewing retries", async () => {
  const live = await online(context);
  const reported = await exhaust(live);
  live.time(20_000);
  live.cdp.disconnect({ code: 1006 });
  await screen.findByText("Browser disconnected");
  expect(screen.getByRole("presentation")).toHaveAttribute(
    "src",
    productIllustration("browser-disconnected", "light").src,
  );
  expect(screen.getByRole("status")).not.toHaveTextContent(undecodable.message);
  const reconnect = screen.getByText("Reconnect", { selector: "button" });
  expect(reconnect).toBeEnabled();
  click(reconnect);
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toStrictEqual(reported);
});

test("browser-automatic-recovery-100 A refresh superseding Reconnect leaves the original capability error reported once", async () => {
  const { live, reply } = await pendingCapabilityReconnect();
  await replaceEndpoint(context, live, "same");
  reply.resolve();
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toMatchObject([unsupported.report]);
});

test("browser-automatic-recovery-101 Resuming a pending Reconnect reports a second capability failure only after it occurs", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const { live, reply } = await pendingCapabilityReconnect();
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");
  visibility.changeTo("visible");
  await screen.findByText("Connecting to browser…");
  expect(live.errors.reports).toMatchObject([unsupported.report]);

  live.cdp.failNext("Page.enable", "Unavailable page domain", -32_601);
  reply.resolve();
  await reconnectButton(unsupported.message);
  expect(live.errors.reports).toMatchObject([
    unsupported.report,
    unsupported.report,
  ]);
});

test("browser-automatic-recovery-073 An empty reconnected window offers New tab and excludes Foreign", async () => {
  const live = await online(context);
  live.cdp.event("Target.targetDestroyed", { targetId: primary.targetId });
  live.cdp.event("Target.targetDestroyed", { targetId: sibling.targetId });
  live.cdp.disconnect({ code: 1006 });
  await screen.findByText("Reconnecting…");
  live.time(1000);
  await screen.findByText("No tabs open");
  await waitFor(() => {
    return expect(newTab()).toBeEnabled();
  });
  expect(
    screen.queryByLabelText(foreign.title, { selector: '[role="tab"]' }),
  ).toBeNull();
  expect(live.cdp.targets).toStrictEqual([foreign]);
});

test("browser-automatic-recovery-022 The explicitly selected page keeps input after a recovering creation and admits the next blank", async () => {
  const live = await online(context);
  const creation = live.cdp.holdNextNative("createTab");
  await userEvent.click(newTab());
  await creation.received;
  const originalBlank = live.cdp.targets.find((target) => {
    return target.targetId.startsWith("created-");
  });
  expect(originalBlank).toBeDefined();
  const repaint = live.cdp.holdTargetFrames(primary.targetId);
  live.cdp.frame("!truncated", live.cdp.pageSession(primary.targetId));
  await screen.findByText("Reconnecting…");
  live.time(1000);
  await repaint.received;
  await userEvent.click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  await write(live, "s", sibling.targetId);
  await creation.release();
  repaint.release();
  await waitFor(() => {
    return expect(newTab()).toBeEnabled();
  });
  expect(pageTab(sibling.title)).toHaveAttribute("aria-selected", "true");
  await write(live, "l", sibling.targetId);
  await userEvent.click(newTab());
  await expectStreamingAt("");
  const freshBlank = live.cdp.targets.find((target) => {
    return (
      target.url === "about:blank" &&
      target.windowId === primary.windowId &&
      target.targetId !== originalBlank?.targetId
    );
  });
  expect(freshBlank).toBeDefined();
  await write(live, "b", freshBlank!.targetId);
  expect(live.errors.reports).toStrictEqual([]);
});
