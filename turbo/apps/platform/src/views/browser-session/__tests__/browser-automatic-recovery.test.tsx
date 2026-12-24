import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { act, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import type { BrowserTarget } from "../../../__tests__/browser-cdp-fixture.ts";
import { click } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { initSentry } from "../../../lib/sentry.ts";
import { mockMonotonicNow } from "../../../lib/time.ts";
import {
  arrangeNativePage,
  crashReport,
  expectStreamingAt,
  terminalReport,
} from "./browser-native-page-fixture.ts";

const context = testContext();
const primary = Object.freeze({
  targetId: "ledger",
  title: "Ledger",
  url: "https://ledger.example/",
  windowId: 19,
});
const sibling = Object.freeze({
  targetId: "map",
  title: "Other",
  url: "https://other.example",
  windowId: 19,
});
const foreign = Object.freeze({
  targetId: "unowned",
  title: "Foreign",
  url: "https://foreign.example/",
  windowId: 20,
});
const endpoint = "wss://cdp.example.test/replacement";
function proxy() {
  return screen.getByLabelText("Remote browser input");
}
function newTab() {
  return screen.getByLabelText("New tab", {
    selector: "button[data-browser-new-tab]",
  });
}
function clock() {
  let base = 0;
  let start = performance.now();
  let speed = 0;
  mockMonotonicNow(() => {
    return base + (performance.now() - start) * speed;
  }, context.signal);
  return (value: number, rate = 0) => {
    base = value;
    start = performance.now();
    speed = rate;
  };
}
async function online(
  targets: readonly BrowserTarget[] = [primary, sibling, foreign],
  options?: { readonly announceNewTargets?: boolean },
) {
  const time = clock();
  const errors = context.mocks.sentry();
  const session = arrangeNativePage(
    context,
    { targets, endpointAliases: [endpoint], ...options },
    19,
  );
  await session.openPage();
  await expectStreamingAt(primary.url);
  return { ...session, errors, time };
}
type Live = Awaited<ReturnType<typeof online>>;
async function nextImage(live: Live, failures: number) {
  const { cdp } = live;
  let next = cdp.holdTargetFrames(primary.targetId);
  cdp.frame("!invalid", cdp.pageSession(primary.targetId));
  await screen.findByText("Reconnecting…");
  live.time(0, 32);
  await next.received;
  for (let failed = 1; failed < failures; failed++) {
    next.release("!invalid");
    next = cdp.holdTargetFrames(primary.targetId);
    await next.received;
  }
  expect(proxy()).toBeDisabled();
  return next;
}
function refresh(live: Live, result: "same" | "suspended" | "replacement") {
  const arrived = context.mocks.deferred<void>();
  const reply = context.mocks.deferred<void>();
  const { viewer } = live;
  let pending = true;
  context.mocks.api(browserContract.get, async ({ respond }) => {
    if (pending) {
      pending = false;
      arrived.resolve();
      await reply.promise;
    }
    if (result === "suspended") {
      const { window: _window, ...browser } = viewer.browser;
      return respond(200, {
        browser: {
          ...browser,
          status: "suspended",
          idleExpiresAt: null,
          suspendedAt: "2026-08-01T11:00:00.000Z",
          suspensionReason: "idle",
        },
        viewer: null,
      });
    }
    return respond(200, {
      browser: viewer.browser,
      viewer:
        result === "replacement" ? { ...viewer, cdpUrl: endpoint } : viewer,
    });
  });
  context.mocks.ably.trigger("browserSessionChanged", {
    threadId: viewer.browser.threadId,
  });
  return { arrived: arrived.promise, release: reply.resolve };
}
async function write(
  live: Live,
  letter: string,
  target: string = primary.targetId,
) {
  await userEvent.type(proxy(), letter);
  await waitFor(() => {
    return expect(live.cdp.inputForTarget(target)).toContainEqual(
      expect.objectContaining({
        params: expect.objectContaining({ text: letter }),
      }),
    );
  });
  for (const other of live.cdp.targets.filter((t) => {
    return t.targetId !== target;
  })) {
    expect(live.cdp.inputForTarget(other.targetId)).not.toContainEqual(
      expect.objectContaining({
        params: expect.objectContaining({ text: letter }),
      }),
    );
  }
}
test("browser-automatic-recovery-001 A confirmed Ledger image survives same-binding revalidation and a second failure", async () => {
  const live = await online();
  const image = await nextImage(live, 1);
  const descriptor = refresh(live, "same");
  await descriptor.arrived;
  image.release();
  expect(proxy()).toBeDisabled();
  await descriptor.release();
  await expectStreamingAt(primary.url);
  await write(live, "a");
  const another = live.cdp.holdTargetFrames(primary.targetId);
  live.cdp.frame("!later", live.cdp.pageSession(primary.targetId));
  await another.received;
  another.release();
  await expectStreamingAt(primary.url);
  expect(live.cdp.connections()).toBe(1);
  expect(live.errors.reports).toStrictEqual([]);
});
test("browser-automatic-recovery-005 A suspended descriptor retires the recovering viewer", async () => {
  const live = await online();
  const image = await nextImage(live, 1);
  const descriptor = refresh(live, "suspended");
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
    const live = await online();
    const current = await nextImage(live, failures);
    const descriptor = refresh(live, "replacement");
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
function exhausted(live: Live) {
  return live.errors.reports.filter((report) => {
    return JSON.stringify(report.context).includes('"outcome":"exhausted"');
  });
}
test("browser-automatic-recovery-003 The original deadline expires while the success descriptor is pending", async () => {
  const live = await online();
  const image = await nextImage(live, 3);
  live.time(179_000);
  const descriptor = refresh(live, "same");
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

async function exhaust(live: Live) {
  const final = await nextImage(live, 3);
  final.release("!last");
  await waitFor(() => {
    return expect(exhausted(live)).toHaveLength(1);
  });
  expect(proxy()).toBeDisabled();
  return [...live.errors.reports];
}
async function useEmptyWindow(live: Live) {
  await screen.findByText("No tabs open");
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
test.each([
  ["011", "ready"],
  ["012", "recovering"],
  ["014", "exhausted"],
] as const)(
  "browser-automatic-recovery-%s Pending inventory delays the empty %s window",
  async (_id, state) => {
    const live = await online();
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
  const live = await online();
  const previous = await exhaust(live);
  live.cdp.event("Target.targetDestroyed", { targetId: primary.targetId });
  live.cdp.event("Target.targetDestroyed", { targetId: sibling.targetId });
  await useEmptyWindow(live);
  expect(live.errors.reports).toStrictEqual(previous);
});
test("browser-automatic-recovery-017 Other's capability failure has its own report and rejected page action", async () => {
  const live = await online();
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

function pageTab(title: string) {
  return screen.getByLabelText(title, { selector: '[role="tab"]' });
}
test("browser-automatic-recovery-021 A new blank tab accepts the keystroke after Ledger leaves the window", async () => {
  const live = await online();
  const creating = live.cdp.holdNextNative("createTab");
  await userEvent.click(newTab());
  await creating.received;
  live.cdp.frame("!missing", live.cdp.pageSession(primary.targetId));
  await screen.findByText("Reconnecting…");
  live.time(0, 8);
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
  const live = await online();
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
test("browser-automatic-recovery-069 A replaced native worker restores Other in its own window", async () => {
  const live = await online();
  await userEvent.click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  const proof = live.cdp.holdNextMembership(sibling.targetId);
  live.cdp.resetWorker();
  live.time(0, 8);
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
  const live = await online();
  const reported = await exhaust(live);
  const retry = screen.getByText("Retry live image", { selector: "button" });
  expect(retry).toBeEnabled();
  await userEvent.click(retry);
  await expectStreamingAt(primary.url);
  await write(live, "i");
  expect(live.cdp.connections()).toBe(1);
  expect(live.errors.reports).toStrictEqual(reported);
});
async function duringRetryDelay() {
  const live = await online();
  const { cdp } = live;
  cdp.frame("!invalid", cdp.pageSession(primary.targetId));
  await screen.findByText("Reconnecting…");
  return live;
}
async function crashDuringRetryDelay() {
  const live = await duringRetryDelay();
  live.cdp.crash(primary.targetId, "session");
  const reload = await screen.findByText("Reload", { selector: "button" });
  expect(reload).toBeDisabled();
  return live;
}
test("browser-automatic-recovery-085 Selecting Other cancels a pending frame retry without reporting failure", async () => {
  const live = await duringRetryDelay();
  click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  expect(live.errors.reports).toStrictEqual([]);
});
test("browser-automatic-recovery-086 Selecting Other during backoff preserves a confirmed crash on Ledger", async () => {
  const live = await crashDuringRetryDelay();
  click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  expect(live.errors.reports).toMatchObject([crashReport]);
});
async function closeOther() {
  click(screen.getByLabelText("Close Other"));
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Other")).toBeNull();
  });
}
async function rejectLedgerClose(live: Live) {
  live.cdp.failNext("Target.closeTarget", "Tab is busy");
  click(screen.getByLabelText("Close Ledger"));
  await screen.findByText(/The browser action could not be completed/);
}
test("browser-automatic-recovery-102 Closing Other during a retry delay lets Ledger recover automatically", async () => {
  const live = await duringRetryDelay();
  await closeOther();
  expect(screen.getByText("Reconnecting…")).toBeVisible();
  live.time(1000);
  await expectStreamingAt(primary.url);
  await write(live, "k");
  expect(live.cdp.connections()).toBe(1);
  expect(live.errors.reports).toStrictEqual([]);
});
test("browser-automatic-recovery-103 A rejected close keeps Ledger's manual image retry in progress", async () => {
  const live = await online();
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
  const live = await online();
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
const notes = Object.freeze({
  targetId: "notes",
  title: "Notes",
  url: "https://notes.example",
  windowId: primary.windowId,
});
async function closingCrashedTab(tab: BrowserTarget) {
  const live = await online([primary, sibling, notes]);
  click(pageTab(tab.title));
  await expectStreamingAt(tab.url);
  live.cdp.crash(primary.targetId, "none");
  live.cdp.crash(tab.targetId, "both");
  await screen.findByText("Reload", { selector: "button" });
  const close = live.cdp.holdClose(tab.targetId);
  click(screen.getByLabelText(`Close ${tab.title}`));
  await close.received;
  return { live, close };
}
async function expectSuccessor(live: Live, tab: BrowserTarget) {
  await expectStreamingAt(tab.url);
  expect(pageTab(tab.title)).toHaveAttribute("aria-selected", "true");
  await write(live, "s", tab.targetId);
  expect(live.cdp.requests).not.toContainEqual(
    expect.objectContaining({ method: "Page.reload" }),
  );
  expect(live.errors.reports).toMatchObject([crashReport]);
}
test("browser-automatic-recovery-105 Closing Other while hidden resumes on Notes to its right", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const { live, close } = await closingCrashedTab(sibling);
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");
  await close.release();
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Other")).toBeNull();
  });
  visibility.changeTo("visible");
  await expectSuccessor(live, notes);
});
function preparedBlank(live: Live) {
  const blank = live.cdp.targets.find((target) => {
    return target.url === "about:blank";
  });
  if (!blank) {
    throw new Error("Missing prepared blank");
  }
  return blank;
}
async function resumeAfterReplacementNavigation() {
  const visibility = context.mocks.browser.visibilityState("visible");
  const live = await online([primary, foreign]);
  initSentry();
  const preparation = live.cdp.holdNext("Page.navigate");
  click(screen.getByLabelText("Close Ledger"));
  await preparation.received;
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");
  await act(async () => {
    await preparation.release();
  });
  visibility.changeTo("visible");
  await expectStreamingAt(primary.url);
  expect(pageTab("New tab")).toHaveAttribute("aria-selected", "false");
  expect(live.errors.reports).toStrictEqual([]);
  expect(
    screen.queryByText(/The browser action could not be completed/),
  ).toBeNull();
  return live;
}
test("A paused last-tab close keeps Ledger and lets a fresh close use the prepared blank", async () => {
  const live = await resumeAfterReplacementNavigation();
  click(screen.getByLabelText("Close Ledger"));
  await expectStreamingAt("");
  expect(live.cdp.targets).toStrictEqual([
    foreign,
    expect.objectContaining({ url: "about:blank", windowId: primary.windowId }),
  ]);
});
test("A fresh close keeps Ledger when CDP removes the prepared blank during the membership check", async () => {
  const live = await resumeAfterReplacementNavigation();
  const blank = preparedBlank(live);
  const membership = live.cdp.holdNextMembership(primary.targetId);
  click(screen.getByLabelText("Close Ledger"));
  await membership.received;
  live.cdp.event("Target.targetDestroyed", { targetId: blank.targetId });
  await waitFor(() => {
    expect(screen.queryByLabelText("Close New tab")).toBeNull();
  });
  await act(async () => {
    await membership.release();
  });
  expect(screen.getByLabelText("Close Ledger")).toBeEnabled();
  expect(live.cdp.targets).toStrictEqual([primary, foreign]);
  live.cdp.nativeEvent("tab-removed", blank);
  await expectStreamingAt(primary.url);
  await write(live, "x");
  expect(live.errors.reports).toStrictEqual([]);
});
async function holdReplacementCreation() {
  const live = await online([primary, foreign]);
  initSentry();
  const creation = live.cdp.holdNextNative("createTab");
  click(screen.getByLabelText("Close Ledger"));
  await creation.received;
  return { live, creation };
}
test("A viewer replacement during a last-tab close removes only the marked blank", async () => {
  const { live, creation } = await holdReplacementCreation();
  const descriptor = await refreshWhileStreaming(live, "replacement");
  await creation.release();
  await waitFor(() => {
    expect(live.cdp.targets).toStrictEqual([primary, foreign]);
  });
  await descriptor.release();
  await expectStreamingAt(primary.url);
  await write(live, "x");
  expect(live.errors.reports).toStrictEqual([]);
});
test("A late native receipt after revalidation cleans up the marked replacement and keeps Ledger", async () => {
  const { live, creation } = await holdReplacementCreation();
  const descriptor = await refreshWhileStreaming(live, "same");
  await descriptor.release();
  await expectStreamingAt(primary.url);
  await write(live, "x");
  await act(async () => {
    await creation.release();
  });
  await waitFor(() => {
    expect(screen.getByLabelText("Close Ledger")).toBeEnabled();
  });
  expect(live.cdp.targets).toStrictEqual([primary, foreign]);
  expect(live.errors.reports).toStrictEqual([]);
});
async function closeBeforeReplacementAnnouncement() {
  const live = await online([primary], { announceNewTargets: false });
  const { cdp } = live;
  initSentry();
  const scan = cdp.holdNext("Target.getTargets");
  click(screen.getByLabelText("Close Ledger"));
  await scan.received;
  await act(async () => {
    await scan.release({ targetInfos: [{ ...primary, type: "page" }] });
  });
  const created = cdp.targets[1];
  if (!created) {
    throw new Error("Missing replacement tab");
  }
  return { live, created };
}
async function restoreTabControl(
  live: Live,
  change: "resume" | "revalidation",
) {
  if (change === "resume") {
    const visibility = context.mocks.browser.visibilityState("visible");
    visibility.changeTo("hidden");
    await screen.findByText("Viewing paused");
    visibility.changeTo("visible");
  } else {
    const descriptor = await refreshWhileStreaming(live, "same");
    await descriptor.release();
  }
  await expectStreamingAt(primary.url);
  await write(live, "x");
}
test.each(["resume", "revalidation"] as const)(
  "Closing Ledger after %s keeps Other while its cancelled close check is pending",
  async (change) => {
    const live = await online();
    initSentry();
    const check = live.cdp.holdNextMembership(sibling.targetId);
    click(screen.getByLabelText("Close Other"));
    await check.received;
    await restoreTabControl(live, change);
    click(screen.getByLabelText("Close Ledger"));
    await expectStreamingAt(sibling.url);
    await act(async () => {
      await check.release();
    });
    await write(live, "y", sibling.targetId);
    expect(live.cdp.targets).toStrictEqual([sibling, foreign]);
    expect(live.errors.reports).toStrictEqual([]);
  },
);
test("A close sent before pause still needs a replacement when Ledger closes on resume", async () => {
  const live = await online();
  initSentry();
  const close = live.cdp.holdClose(sibling.targetId);
  click(screen.getByLabelText("Close Other"));
  await close.received;
  await restoreTabControl(live, "resume");
  click(screen.getByLabelText("Close Ledger"));
  await expectStreamingAt("");
  const blank = preparedBlank(live);
  await act(async () => {
    await close.release();
  });
  await write(live, "y", blank.targetId);
  expect(live.cdp.targets).toStrictEqual([foreign, blank]);
  expect(live.errors.reports).toStrictEqual([]);
});
test.each(["resume", "revalidation"] as const)(
  "Ledger is usable after %s without waiting for the replacement announcement",
  async (change) => {
    const { live } = await closeBeforeReplacementAnnouncement();
    await restoreTabControl(live, change);
    await waitFor(() => {
      expect(screen.getByLabelText("Close Ledger")).toBeEnabled();
    });
    expect(live.cdp.targets).toStrictEqual([primary]);
    expect(live.errors.reports).toStrictEqual([]);
  },
);
test("A close reports a replacement that disappears before CDP identifies it", async () => {
  const {
    live: { cdp, errors },
    created,
  } = await closeBeforeReplacementAnnouncement();
  await act(() => {
    cdp.event("Target.targetDestroyed", { targetId: created.targetId });
    cdp.nativeEvent("tab-removed", created);
  });
  await screen.findByText(/The browser action could not be completed/);
  await expectStreamingAt(primary.url);
  expect(screen.getByLabelText("Close Ledger")).toBeEnabled();
  expect(errors.reports).toMatchObject([{ type: "exception" }]);
  click(screen.getByLabelText("Close Ledger"));
  await expectStreamingAt("");
  expect(cdp.targets).toStrictEqual([
    expect.objectContaining({ url: "about:blank", windowId: primary.windowId }),
  ]);
});
async function holdReplacementLookup() {
  const live = await online([primary, foreign]);
  initSentry();
  const preparation = live.cdp.holdNext("Page.navigate");
  click(screen.getByLabelText("Close Ledger"));
  await preparation.received;
  const refresh = live.cdp.holdNextNative("getWindow");
  await preparation.release();
  await refresh.received;
  const blank = preparedBlank(live);
  const lookup = live.cdp.holdNextMembership(blank.targetId);
  await refresh.release();
  await lookup.received;
  return { live, blank, lookup };
}
async function holdReplacementRecheck() {
  const { live, blank, lookup } = await holdReplacementLookup();
  const retry = live.cdp.holdNextMembership(blank.targetId);
  await lookup.releaseFailure("Window lookup failed");
  await retry.received;
  return { live, blank, lookup: retry };
}
test.each([
  ["refresh", holdReplacementLookup],
  ["recheck", holdReplacementRecheck],
] as const)(
  "A last-tab close keeps Ledger when the prepared blank moves to another window during %s",
  async (_phase, hold) => {
    const { live, blank, lookup } = await hold();
    const moved = { ...blank, windowId: foreign.windowId };
    await act(async () => {
      live.cdp.move(blank.targetId, foreign.windowId);
      await lookup.release();
    });
    await waitFor(() => {
      expect(screen.getByLabelText("Close Ledger")).toBeEnabled();
    });
    expect(live.cdp.targets).toStrictEqual([primary, foreign, moved]);
    await expectStreamingAt(primary.url);
    await write(live, "x");
    expect(live.errors.reports).toStrictEqual([]);
  },
);
test("A temporary replacement lookup failure keeps the prepared blank usable", async () => {
  const { live, blank, lookup } = await holdReplacementLookup();
  await lookup.releaseFailure("Window lookup failed");
  await expectStreamingAt("");
  expect(live.cdp.targets).toStrictEqual([foreign, blank]);
  await write(live, "x", blank.targetId);
  expect(live.errors.reports).toStrictEqual([]);
});
test.each(["resume", "revalidation"] as const)(
  "A delayed replacement lookup cannot close Ledger after %s restores control",
  async (change) => {
    const { live, blank, lookup } = await holdReplacementRecheck();
    await restoreTabControl(live, change);
    await act(async () => {
      await lookup.release();
    });
    expect(live.cdp.targets).toStrictEqual([primary, foreign, blank]);
    await waitFor(() => {
      expect(screen.getByLabelText("Close Ledger")).toBeEnabled();
    });
    expect(live.errors.reports).toStrictEqual([]);

    click(screen.getByLabelText("Close Ledger"));
    await expectStreamingAt("");
    expect(live.cdp.targets).toStrictEqual([foreign, blank]);
  },
);
test("A repeated replacement lookup failure leaves Ledger usable and a fresh close uses the same blank", async () => {
  const { live, blank, lookup } = await holdReplacementRecheck();
  await lookup.releaseFailure("Window lookup failed");
  await screen.findByText(/The browser action could not be completed/);
  await expectStreamingAt(primary.url);
  expect(screen.getByLabelText("Close Ledger")).toBeEnabled();
  expect(screen.queryByLabelText("Close New tab")).toBeNull();
  expect(live.cdp.targets).toStrictEqual([primary, foreign, blank]);
  expect(live.errors.reports).toMatchObject([{ type: "exception" }]);
  await write(live, "x");

  click(screen.getByLabelText("Close Ledger"));
  await expectStreamingAt("");
  expect(live.cdp.targets).toStrictEqual([foreign, blank]);
  await write(live, "y", blank.targetId);
});
test("A failed last-tab replacement reports the failure and leaves Ledger usable", async () => {
  const live = await online([primary]);
  initSentry();
  live.cdp.failNext("Page.navigate", "Navigation failed");
  click(screen.getByLabelText("Close Ledger"));
  await screen.findByText(/The browser action could not be completed/);
  await expectStreamingAt(primary.url);
  expect(live.cdp.targets).toStrictEqual([primary]);
  expect(live.errors.reports).toMatchObject([{ type: "exception" }]);
});
test("browser-automatic-recovery-106 Closing the last tab during revalidation keeps its left neighbor before destruction", async () => {
  const { live, close } = await closingCrashedTab(notes);
  const descriptor = refresh(live, "same");
  await descriptor.arrived;
  await screen.findByText("Connecting to browser…");
  live.cdp.acknowledgeNextCloseBeforeDestruction();
  await close.release();
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Notes")).toBeNull();
  });
  await descriptor.release();
  await expectStreamingAt(sibling.url);
  live.cdp.event("Target.targetDestroyed", { targetId: notes.targetId });
  await expectSuccessor(live, sibling);
});
async function pendingLedgerReload() {
  const live = await online();
  live.cdp.crash(primary.targetId, "both");
  const reply = live.cdp.holdNext("Page.reload", primary.targetId);
  click(await screen.findByText("Reload", { selector: "button" }));
  await reply.received;
  return { live, reply };
}
async function expectReloadedLedger(live: Live) {
  await expectStreamingAt(primary.url);
  await write(live, "r");
  expect(
    live.cdp.requests.filter((request) => {
      return request.method === "Page.reload";
    }),
  ).toHaveLength(1);
  expect(live.errors.reports).toMatchObject([crashReport]);
}
test("browser-automatic-recovery-109 A successful Reload while hidden restores Ledger on return", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const { live, reply } = await pendingLedgerReload();
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");
  const reload = live.cdp.requests.find((request) => {
    return request.method === "Page.reload";
  });
  await reply.release();
  await waitFor(() => {
    expect(live.cdp.detached).toContain(reload?.sessionId);
  });
  expect(proxy()).toBeDisabled();
  visibility.changeTo("visible");
  await expectReloadedLedger(live);
});
test("browser-automatic-recovery-110 Confirming the same connection keeps Reload pending until the browser replies", async () => {
  const { live, reply } = await pendingLedgerReload();
  const descriptor = refresh(live, "same");
  await descriptor.arrived;
  await screen.findByText("Connecting to browser…");
  await descriptor.release();
  const reload = await screen.findByText("Reload", { selector: "button" });
  expect(reload).toBeDisabled();
  await reply.release();
  await expectReloadedLedger(live);
});
test("browser-automatic-recovery-111 Other can recover before Ledger's delayed Reload reply", async () => {
  const { live, reply } = await pendingLedgerReload();
  click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  live.cdp.crash(sibling.targetId, "both");
  const reload = await screen.findByText("Reload", { selector: "button" });
  await waitFor(() => {
    expect(reload).toBeEnabled();
  });
  click(reload);
  await expectStreamingAt(sibling.url);
  await reply.release();
  await write(live, "s", sibling.targetId);
  expect(live.errors.reports).toMatchObject([crashReport, crashReport]);
});
async function waitForReloadAfterDelay(live: Live) {
  const reload = screen.getByText("Reload", { selector: "button" });
  expect(reload).toBeDisabled();
  live.time(1000);
  await waitFor(() => {
    expect(reload).toBeEnabled();
  });
  expect(live.errors.reports).toMatchObject([crashReport]);
  return reload;
}
test("browser-automatic-recovery-083 Closing Other during a retry delay preserves one crash report for Ledger", async () => {
  const live = await crashDuringRetryDelay();
  await closeOther();
  click(await waitForReloadAfterDelay(live));
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toMatchObject([crashReport]);
});
test("browser-automatic-recovery-084 A rejected close during a retry delay preserves one crash report for Ledger", async () => {
  const live = await crashDuringRetryDelay();
  await rejectLedgerClose(live);
  click(await waitForReloadAfterDelay(live));
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toMatchObject([crashReport]);
});
test("browser-automatic-recovery-082 A tab crash during the final retry delay takes precedence over the earlier frame failure at the deadline", async () => {
  const live = await online();
  const image = await nextImage(live, 2);
  live.time(179_000);
  const stop = live.cdp.holdNext("Page.stopScreencast");
  image.release("!invalid");
  await act(async () => {
    await stop.release();
  });
  live.cdp.crash(primary.targetId, "session");
  const reload = await screen.findByText("Reload", { selector: "button" });
  expect(reload).toBeDisabled();

  live.time(180_001);
  await waitFor(() => {
    expect(reload).toBeEnabled();
  });
  expect(screen.getByRole("status")).not.toHaveTextContent(
    "The browser frame could not be decoded.",
  );
  click(reload);
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toMatchObject([crashReport]);
});
test("browser-automatic-recovery-076 Releasing Retry live image after a crash leaves Reload waiting for a new click", async () => {
  const live = await online();
  const reported = await exhaust(live);
  const user = userEvent.setup();
  const retry = screen.getByText("Retry live image", { selector: "button" });
  expect(retry).toBeEnabled();
  const imageError = "The browser frame could not be decoded.";
  expect(screen.getByRole("alert")).toHaveTextContent(imageError);
  await user.pointer({ target: retry, keys: "[MouseLeft>]" });
  live.cdp.crash(primary.targetId, "session");
  await user.pointer({
    target: await screen.findByText("Reload", { selector: "button" }),
    keys: "[/MouseLeft]",
  });
  const reload = screen.getByText("Reload", { selector: "button" });
  expect(reload).toBeEnabled();
  expect(screen.getByRole("status")).not.toHaveTextContent(imageError);
  expect(live.errors.reports).toMatchObject([...reported, crashReport]);
  await user.click(reload);
  await expectStreamingAt(primary.url);
});
test("browser-automatic-recovery-077 A crash survives a background endpoint change and switching connection mode starts a new attempt", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const live = await online();
  live.cdp.crash(primary.targetId, "session");
  await screen.findByText("Reload", { selector: "button" });
  expect(live.errors.reports).toMatchObject([crashReport]);

  const descriptor = refresh(live, "replacement");
  await descriptor.arrived;
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");
  const refreshed = live.cdp.holdNext(
    "Target.attachToTarget",
    primary.targetId,
  );
  visibility.changeTo("visible");
  await descriptor.release();
  await refreshed.received;
  await refreshed.release();
  await screen.findByText("Reload", { selector: "button" });
  expect(live.errors.reports).toMatchObject([crashReport]);

  click(screen.getByLabelText("Browser settings"));
  click(await screen.findByText("Connection mode"));
  const attach = live.cdp.holdNext("Target.attachToTarget", primary.targetId);
  click(await screen.findByText("Separate image connection"));
  await attach.received;
  await attach.release();
  click(await screen.findByText("Reload", { selector: "button" }));
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toMatchObject([crashReport, crashReport]);
});
async function crashedSibling() {
  const live = await online();
  click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  live.cdp.crash(sibling.targetId, "session");
  await screen.findByText("Reload", { selector: "button" });
  expect(live.errors.reports).toMatchObject([crashReport]);
  return live;
}
type Endpoint = "replacement" | "same";
async function replaceEndpoint(
  live: Live,
  destination: Endpoint = "replacement",
) {
  const descriptor = refresh(live, destination);
  await descriptor.arrived;
  await waitFor(() => {
    expect(screen.queryByText("Reconnect", { selector: "button" })).toBeNull();
  });
  await descriptor.release();
}
test("browser-automatic-recovery-078 A replacement endpoint that selects a different crashed tab reports each tab once", async () => {
  const live = await crashedSibling();
  live.cdp.crash(primary.targetId, "none");
  await replaceEndpoint(live);
  await waitFor(() => {
    expect(pageTab(primary.title)).toHaveAttribute("aria-selected", "true");
  });
  click(await screen.findByText("Reload", { selector: "button" }));
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toMatchObject([crashReport, crashReport]);
});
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
  await replaceEndpoint(live, destination);
}
async function failFirstFrame(live: Live, destination: Endpoint) {
  const image = live.cdp.holdTargetFrames(primary.targetId);
  await replaceEndpoint(live, destination);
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
test("browser-automatic-recovery-079 A crash on Other does not hide a missing browser capability on the new endpoint", async () => {
  const live = await crashedSibling();
  await failCapability(live, "replacement");
  await reconnectFromError(unsupported.message);
  expect(live.errors.reports).toMatchObject([crashReport, unsupported.report]);
});
test("browser-automatic-recovery-080 A failed first frame on Ledger replaces the crash on Other", async () => {
  const live = await crashedSibling();
  await failFirstFrame(live, "replacement");
  await reconnectFromError(undecodable.message);
  expect(live.errors.reports).toMatchObject([crashReport, undecodable.report]);
});
test("browser-automatic-recovery-087 A missing capability replaces an exhausted frame failure", async () => {
  const live = await online();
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
        await replaceEndpoint(live, destination);
      },
      message: unsupported.message,
      report: terminalReport("unsupported-capability", "screencast-start"),
    },
  },
])(
  "browser-automatic-recovery-$id Alternating endpoint failures show the latest error and report each kind and phase once",
  async ({ first, second }) => {
    const live = await crashedSibling();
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
  const live = await online();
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

const reclaimReport = terminalReport("protocol", "acquisition");
async function crashBeforeReclaim() {
  const live = await online();
  live.cdp.crash(primary.targetId, "both");
  await screen.findByText("Reload", { selector: "button" });
  expect(live.errors.reports).toMatchObject([crashReport]);

  context.mocks.api(browserContract.get, ({ respond }) => {
    return respond(409, {
      error: { code: "BROWSER_RECLAIMING", message: "Browser is reclaiming" },
    });
  });
  context.mocks.ably.trigger("browserSessionChanged", {
    threadId: live.viewer.browser.threadId,
  });
  await screen.findByText("Reconnect", { selector: "button" });
  expect(live.errors.reports).toMatchObject([crashReport, reclaimReport]);
  return live;
}

test.each([
  { id: "107", instance: "same", reports: [crashReport, reclaimReport] },
  {
    id: "108",
    instance: "new",
    reports: [crashReport, reclaimReport, crashReport],
  },
])(
  "browser-automatic-recovery-$id After a window conflict, Ledger reappears crashed on the $instance browser instance",
  async ({ instance, reports }) => {
    const { viewer, errors } = await crashBeforeReclaim();
    const browser =
      instance === "same"
        ? viewer.browser
        : {
            ...viewer.browser,
            window: {
              instanceId: crypto.randomUUID(),
              primaryWindowId: primary.windowId,
            },
          };
    context.mocks.api(browserContract.get, ({ respond }) => {
      return respond(200, { browser, viewer: { ...viewer, browser } });
    });
    context.mocks.api(browserContract.leaseByThread, ({ respond }) => {
      return respond(200, { browser });
    });
    context.mocks.ably.trigger("browserSessionChanged", {
      threadId: browser.threadId,
    });
    const reload = await screen.findByText("Reload", { selector: "button" });
    expect(errors.reports).toMatchObject(reports);
    click(reload);
    await expectStreamingAt(primary.url);
    expect(errors.reports).toMatchObject(reports);
  },
);

test("browser-automatic-recovery-090 Disconnecting after exhaustion replaces the error without renewing retries", async () => {
  const live = await online();
  const reported = await exhaust(live);
  live.time(20_000);
  live.cdp.disconnect({ code: 1006 });
  await screen.findByText("Browser disconnected");
  expect(screen.getByRole("status")).not.toHaveTextContent(undecodable.message);
  const reconnect = screen.getByText("Reconnect", { selector: "button" });
  expect(reconnect).toBeEnabled();
  click(reconnect);
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toStrictEqual(reported);
});
async function disconnectAfterCrash(live: Live) {
  live.cdp.disconnect({ code: 1006 });
  await reconnectCrashedTab(live);
}
async function reconnectCrashedTab(live: Live) {
  await screen.findByText("Browser disconnected");
  expect(live.cdp.connections()).toBe(1);
  expect(screen.getByRole("status")).not.toHaveTextContent(
    "Browser view unavailable",
  );
  const reconnect = screen.getByText("Reconnect", { selector: "button" });
  expect(reconnect).toBeEnabled();
  expect(live.errors.reports).toMatchObject([crashReport]);

  click(reconnect);
  click(await screen.findByText("Reload", { selector: "button" }));
  await expectStreamingAt(primary.url);
}
test("browser-automatic-recovery-081 Disconnecting after a crash shows the current error and waits for manual reconnect", async () => {
  const live = await online();
  live.cdp.crash(primary.targetId, "session");
  await screen.findByText("Reload", { selector: "button" });
  await disconnectAfterCrash(live);
  expect(live.errors.reports).toMatchObject([crashReport, crashReport]);
});
test("browser-automatic-recovery-093 A confirmed crash stops the pending retry even if the connection then drops", async () => {
  const live = await crashDuringRetryDelay();
  live.time(1000);
  await disconnectAfterCrash(live);
  expect(live.errors.reports).toMatchObject([crashReport, crashReport]);
});
test("browser-automatic-recovery-094 Closing another tab cannot renew retries for the crashed tab", async () => {
  const live = await crashDuringRetryDelay();
  await closeOther();
  await waitForReloadAfterDelay(live);
  await disconnectAfterCrash(live);
  expect(live.errors.reports).toMatchObject([crashReport, crashReport]);
});
test("browser-automatic-recovery-095 A rejected close cannot renew retries for the crashed tab", async () => {
  const live = await online();
  live.cdp.crash(primary.targetId, "session");
  await screen.findByText("Reload", { selector: "button" });
  await rejectLedgerClose(live);
  await disconnectAfterCrash(live);
  expect(live.errors.reports).toMatchObject([crashReport, crashReport]);
});
async function refreshWhileStreaming(live: Live, destination: Endpoint) {
  const descriptor = refresh(live, destination);
  await descriptor.arrived;
  await waitFor(() => {
    expect(proxy()).toBeDisabled();
  });
  return descriptor;
}
test("browser-automatic-recovery-096 Disconnecting during revalidation preserves a confirmed crash without starting a retry", async () => {
  const live = await online();
  const descriptor = await refreshWhileStreaming(live, "same");
  live.cdp.crash(primary.targetId, "session");
  live.cdp.disconnect({ code: 1006 });
  await descriptor.release();
  await reconnectCrashedTab(live);
  expect(live.errors.reports).toMatchObject([crashReport, crashReport]);
});
test("browser-automatic-recovery-097 A replacement endpoint selecting Ledger preserves Other's crash during revalidation", async () => {
  const live = await online();
  click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  const descriptor = await refreshWhileStreaming(live, "replacement");
  live.cdp.crash(sibling.targetId, "session");
  await descriptor.release();
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toMatchObject([crashReport]);
});
test("browser-automatic-recovery-098 Reconnecting on foreground return keeps one report for the retained crash", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const live = await online();
  live.cdp.crash(primary.targetId, "session");
  await screen.findByText("Reload", { selector: "button" });
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");
  live.cdp.disconnect({ code: 1006 });
  visibility.changeTo("visible");
  live.time(0, 16);
  const reload = await screen.findByText("Reload", { selector: "button" });
  await waitFor(() => {
    expect(reload).toBeEnabled();
  });
  expect(live.cdp.connections()).toBe(2);
  click(reload);
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toMatchObject([crashReport]);
});
test("browser-automatic-recovery-099 A transient disconnect during revalidation can retry after the same endpoint is confirmed", async () => {
  const live = await online();
  const descriptor = await refreshWhileStreaming(live, "same");
  live.cdp.disconnect({ code: 1006 });
  await descriptor.release();
  await screen.findByText("Reconnecting…");
  live.time(0, 16);
  await expectStreamingAt(primary.url);
  expect(live.cdp.connections()).toBe(2);
  expect(live.errors.reports).toStrictEqual([]);
});
async function pendingCapabilityReconnect() {
  const live = await online();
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
test("browser-automatic-recovery-100 A refresh superseding Reconnect leaves the original capability error reported once", async () => {
  const { live, reply } = await pendingCapabilityReconnect();
  await replaceEndpoint(live, "same");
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
  const live = await online();
  live.cdp.event("Target.targetDestroyed", { targetId: primary.targetId });
  live.cdp.event("Target.targetDestroyed", { targetId: sibling.targetId });
  live.cdp.disconnect({ code: 1006 });
  live.time(0, 8);
  await screen.findByText("Reconnecting…");
  await screen.findByText("No tabs open");
  await waitFor(() => {
    return expect(newTab()).toBeEnabled();
  });
  expect(
    screen.queryByLabelText(foreign.title, { selector: '[role="tab"]' }),
  ).toBeNull();
  expect(live.cdp.targets).toStrictEqual([foreign]);
});
test("browser-automatic-recovery-033 Two transient descriptor errors recover the selected tab in the assigned window", async () => {
  const live = await online();
  await userEvent.click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  const errors = vi.spyOn(console, "error");
  const failures: (503 | 500)[] = [503, 500];
  const success = context.mocks.deferred<void>();
  const pending = context.mocks.deferred<void>();
  context.mocks.api(browserContract.get, async ({ respond }) => {
    const status = failures.shift();
    if (status !== undefined) {
      return respond(status, {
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
  live.time(0, 32);
  await pending.promise;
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
    const live = await online();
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
    const live = await online();
    const oldSession = live.cdp.pageSession(primary.targetId);
    const original = await nextImage(live, 3);
    live.time(65_000);
    expect(exhausted(live)).toHaveLength(0);
    live.time(expired ? 179_000 : 69_000);
    const binding = refresh(live, "replacement");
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
  const live = await online();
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
  live.time(0, 32);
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

async function recoveringBrowser() {
  const live = await online();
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
  live.time(0, 16);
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

test("browser-automatic-recovery-022 The explicitly selected page keeps input after a recovering creation and admits the next blank", async () => {
  const live = await online();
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

async function interruptSharedImageRecovery() {
  const live = await online();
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
  live.cdp.disconnect({ code: 1006 }, 0);
  live.time(141_000, 8);
  await replacement.received;
  return { live, initial, replacement };
}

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
  const live = await online();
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
  const changing = refresh(live, "replacement");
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
  const live = await online();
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
  const live = await online();
  const priorPicture = live.cdp.holdTargetFrames(primary.targetId);
  live.cdp.disconnect({ code: 1006 });
  await screen.findByText("Reconnecting…");
  live.time(0, 32);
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
  context.mocks.api(browserContract.leaseByThread, ({ respond }) => {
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
