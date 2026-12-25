import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { act, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import type { BrowserTarget } from "../../../__tests__/browser-cdp-fixture.ts";
import { click } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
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
  nextImage,
  online,
  pageTab,
  primary,
  proxy,
  refresh,
  refreshWhileStreaming,
  rejectLedgerClose,
  replaceEndpoint,
  sibling,
  write,
  type Live,
} from "./browser-automatic-recovery-test-helpers.ts";

const context = testContext();

const notes = Object.freeze({
  targetId: "notes",
  title: "Notes",
  url: "https://notes.example",
  windowId: primary.windowId,
});

const reclaimReport = terminalReport("protocol", "acquisition");

async function crashDuringRetryDelay() {
  const live = await duringRetryDelay(context);
  live.cdp.crash(primary.targetId, "session");
  const reload = await screen.findByText("Reload", { selector: "button" });
  expect(reload).toBeDisabled();
  return live;
}

async function closingCrashedTab(tab: BrowserTarget) {
  const live = await online(context, [primary, sibling, notes]);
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

async function pendingLedgerReload() {
  const live = await online(context);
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

async function crashBeforeReclaim() {
  const live = await online(context);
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

async function disconnectAfterCrash(live: Live) {
  live.cdp.disconnect({ code: 1006 });
  await reconnectCrashedTab(live);
}

test("browser-automatic-recovery-086 Selecting Other during backoff preserves a confirmed crash on Ledger", async () => {
  const live = await crashDuringRetryDelay();
  click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  expect(live.errors.reports).toMatchObject([crashReport]);
});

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

test("browser-automatic-recovery-106 Closing the last tab during revalidation keeps its left neighbor before destruction", async () => {
  const { live, close } = await closingCrashedTab(notes);
  const descriptor = refresh(context, live, "same");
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
  const descriptor = refresh(context, live, "same");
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
  const live = await online(context);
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
  const live = await online(context);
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
  const live = await online(context);
  live.cdp.crash(primary.targetId, "session");
  await screen.findByText("Reload", { selector: "button" });
  expect(live.errors.reports).toMatchObject([crashReport]);

  const descriptor = refresh(context, live, "replacement");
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

test("browser-automatic-recovery-078 A replacement endpoint that selects a different crashed tab reports each tab once", async () => {
  const live = await crashedSibling(context);
  live.cdp.crash(primary.targetId, "none");
  await replaceEndpoint(context, live);
  await waitFor(() => {
    expect(pageTab(primary.title)).toHaveAttribute("aria-selected", "true");
  });
  click(await screen.findByText("Reload", { selector: "button" }));
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toMatchObject([crashReport, crashReport]);
});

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
    const heartbeat = context.mocks.deferred<void>();
    context.mocks.api(browserContract.leaseByThread, async ({ respond }) => {
      await heartbeat.promise;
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

test("browser-automatic-recovery-081 Disconnecting after a crash shows the current error and waits for manual reconnect", async () => {
  const live = await online(context);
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
  const live = await online(context);
  live.cdp.crash(primary.targetId, "session");
  await screen.findByText("Reload", { selector: "button" });
  await rejectLedgerClose(live);
  await disconnectAfterCrash(live);
  expect(live.errors.reports).toMatchObject([crashReport, crashReport]);
});

test("browser-automatic-recovery-096 Disconnecting during revalidation preserves a confirmed crash without starting a retry", async () => {
  const live = await online(context);
  const descriptor = await refreshWhileStreaming(context, live, "same");
  live.cdp.crash(primary.targetId, "session");
  live.cdp.disconnect({ code: 1006 });
  await descriptor.release();
  await reconnectCrashedTab(live);
  expect(live.errors.reports).toMatchObject([crashReport, crashReport]);
});

test("browser-automatic-recovery-097 A replacement endpoint selecting Ledger preserves Other's crash during revalidation", async () => {
  const live = await online(context);
  click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  const descriptor = await refreshWhileStreaming(context, live, "replacement");
  live.cdp.crash(sibling.targetId, "session");
  await descriptor.release();
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toMatchObject([crashReport]);
});

test("browser-automatic-recovery-098 Reconnecting on foreground return keeps one report for the retained crash", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const live = await online(context);
  live.cdp.crash(primary.targetId, "session");
  await screen.findByText("Reload", { selector: "button" });
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");
  live.cdp.disconnect({ code: 1006 });
  visibility.changeTo("visible");
  await screen.findByText("Reconnecting…");
  live.time(1000);
  const reload = await screen.findByText("Reload", { selector: "button" });
  await waitFor(() => {
    expect(reload).toBeEnabled();
  });
  expect(live.cdp.connections()).toBe(2);
  click(reload);
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toMatchObject([crashReport]);
});
