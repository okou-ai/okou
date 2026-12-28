import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { act, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect } from "vitest";
import type { BrowserTarget } from "../../../__tests__/browser-cdp-fixture.ts";
import { click } from "../../../__tests__/page-helper.ts";
import { mockMonotonicNow } from "../../../lib/time.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  arrangeNativePage,
  crashReport,
  expectStreamingAt,
} from "./browser-native-page-fixture.ts";

export const primary = Object.freeze({
  targetId: "ledger",
  title: "Ledger",
  url: "https://ledger.example/",
  windowId: 19,
});

export const sibling = Object.freeze({
  targetId: "map",
  title: "Other",
  url: "https://other.example",
  windowId: 19,
});

export const foreign = Object.freeze({
  targetId: "unowned",
  title: "Foreign",
  url: "https://foreign.example/",
  windowId: 20,
});

export const endpoint = "wss://cdp.example.test/replacement";

export function proxy() {
  return screen.getByLabelText("Remote browser input");
}

export function newTab() {
  return screen.getByLabelText("New tab", {
    selector: "button[data-browser-new-tab]",
  });
}

export function pageTab(title: string) {
  return screen.getByLabelText(title, { selector: '[role="tab"]' });
}

const RETRY_INTERVALS = [1000, 2000, 4000] as const;

function clock(context: TestContext) {
  let current = 0;
  mockMonotonicNow(() => {
    return current;
  }, context.signal);
  return (value: number) => {
    current = value;
  };
}

export async function online(
  context: TestContext,
  targets: readonly BrowserTarget[] = [primary, sibling, foreign],
  env?: Record<string, string>,
) {
  const time = clock(context);
  const errors = context.mocks.sentry();
  const session = arrangeNativePage(
    context,
    { targets, endpointAliases: [endpoint] },
    19,
  );
  await session.openPage(context, env);
  await expectStreamingAt(primary.url);
  return { ...session, errors, time };
}

export type Live = Awaited<ReturnType<typeof online>>;

export async function nextImage(live: Live, failures: number) {
  const { cdp } = live;
  let next = cdp.holdTargetFrames(primary.targetId);
  cdp.frame("!invalid", cdp.pageSession(primary.targetId));
  await screen.findByText("Reconnecting…");
  let elapsed = 0;
  for (let attempt = 0; attempt < failures; attempt++) {
    elapsed += RETRY_INTERVALS[attempt]!;
    await act(async () => {
      live.time(elapsed);
      await next.received;
    });
    if (attempt + 1 < failures) {
      const stop = cdp.holdNext("Page.stopScreencast");
      await act(async () => {
        next.release("!invalid");
        await stop.received;
        await stop.release();
      });
      next = cdp.holdTargetFrames(primary.targetId);
    }
  }
  expect(proxy()).toBeDisabled();
  return next;
}

export function refresh(
  context: TestContext,
  live: Live,
  result: "same" | "suspended" | "replacement",
) {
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

export async function write(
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

export function exhausted(live: Live) {
  return live.errors.reports.filter((report) => {
    return JSON.stringify(report.context).includes('"outcome":"exhausted"');
  });
}

export async function exhaust(live: Live) {
  const final = await nextImage(live, 3);
  final.release("!last");
  await waitFor(() => {
    return expect(exhausted(live)).toHaveLength(1);
  });
  expect(proxy()).toBeDisabled();
  return [...live.errors.reports];
}

export async function duringRetryDelay(context: TestContext) {
  const live = await online(context);
  const { cdp } = live;
  cdp.frame("!invalid", cdp.pageSession(primary.targetId));
  await screen.findByText("Reconnecting…");
  return live;
}

export async function closeOther() {
  click(screen.getByLabelText("Close Other"));
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Other")).toBeNull();
  });
}

export async function rejectLedgerClose(live: Live) {
  live.cdp.failNext("Target.closeTarget", "Tab is busy");
  click(screen.getByLabelText("Close Ledger"));
  await screen.findByText(/The browser action could not be completed/);
}

export async function crashedSibling(context: TestContext) {
  const live = await online(context);
  click(pageTab(sibling.title));
  await expectStreamingAt(sibling.url);
  live.cdp.crash(sibling.targetId, "session");
  await screen.findByText("Reload", { selector: "button" });
  expect(live.errors.reports).toMatchObject([crashReport]);
  return live;
}

export type Endpoint = "replacement" | "same";

export async function replaceEndpoint(
  context: TestContext,
  live: Live,
  destination: Endpoint = "replacement",
) {
  const descriptor = refresh(context, live, destination);
  await descriptor.arrived;
  await waitFor(() => {
    expect(screen.queryByText("Reconnect", { selector: "button" })).toBeNull();
  });
  await descriptor.release();
}

export async function refreshWhileStreaming(
  context: TestContext,
  live: Live,
  destination: Endpoint,
) {
  const descriptor = refresh(context, live, destination);
  await descriptor.arrived;
  await waitFor(() => {
    expect(proxy()).toBeDisabled();
  });
  return descriptor;
}
