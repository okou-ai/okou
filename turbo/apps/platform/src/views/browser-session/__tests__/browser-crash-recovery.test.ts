import type { Event as SentryEvent } from "@sentry/react";
import { screen, fireEvent, act, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { initSentry } from "../../../lib/sentry.ts";
import { click, queryAllByRoleFast } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import type { SentryMock } from "../../../test/mocks/sentry-behavior.ts";
import {
  expectStreamingAt,
  crashReport,
  browserTab,
  arrangeNativePage,
} from "./browser-native-page-fixture.ts";
import {
  scopedViewer,
  firstUrl,
  input,
} from "./scoped-browser-transport-fixtures.ts";
import {
  online,
  primary,
  replaceEndpoint,
} from "./browser-automatic-recovery-test-helpers.ts";

interface BrowserRecord {
  name: string;
  "attributes.custom": Record<string, unknown>;
}
const records = vi.hoisted(() => {
  return [] as BrowserRecord[];
});
vi.mock("@axiomhq/js", () => {
  return {
    Axiom: class {
      ingest(_dataset: string, batch: BrowserRecord[]) {
        records.push(...batch);
      }
    },
  };
});
function events(name: string) {
  return records
    .filter((record) => {
      return record.name === name;
    })
    .map((record) => {
      return record["attributes.custom"];
    });
}
function reloadOutcomes() {
  return events("browser.crash.reload").map((attrs) => {
    return attrs["okou.client.outcome"];
  });
}

const context = testContext();
const reload = () => {
  return screen.getByText("Reload", { selector: "button" });
};
async function navigate(url: string) {
  const field = screen.getByLabelText("Address");
  fireEvent.change(field, { target: { value: url } });
  fireEvent.submit(field.closest("form")!);
  await expectStreamingAt(url);
}
async function reloadAfterDecode(split: boolean) {
  const v = scopedViewer(context);
  await v.start(split);
  const { cdp } = v;
  const old = cdp.requests
      .filter((r) => {
        return r.method === "Page.startScreencast";
      })
      .at(-1)!.sessionId!,
    windowConnection = v.control();
  const decoding = context.mocks.deferred<void>(),
    releaseDecode = context.mocks.deferred<void>(),
    retired = context.mocks.deferred<void>();
  const decode = globalThis.createImageBitmap.bind(globalThis);
  vi.spyOn(globalThis, "createImageBitmap").mockImplementationOnce(
    async (source: ImageBitmapSource) => {
      const image = await decode(source);
      vi.spyOn(image, "close").mockImplementation(() => {
        return retired.resolve();
      });
      decoding.resolve();
      await releaseDecode.promise;
      return image;
    },
  );
  expect(cdp.frame("AQID", old)).toBeTruthy();
  await decoding.promise;
  cdp.event("Inspector.targetCrashed", {}, old);
  await screen.findByText("Browser view unavailable");
  expect(input()).toBeDisabled();
  releaseDecode.resolve();
  await retired.promise;
  expect(reload()).toBeEnabled();
  expect(input()).toBeDisabled();
  const receipt = cdp.holdNext("Page.reload");
  click(reload());
  await receipt.received;
  expect(input()).toBeDisabled();
  await receipt.release();
  await expectStreamingAt(firstUrl);
  expect(browserTab("Other")).toBeEnabled();
  expect(v.control()).toBe(windowConnection);
  return { v, cdp, old };
}
test("browser-page-crash-001 Reload resets the crashed tab and a retired session's late crash notification leaves it usable", async () => {
  const { cdp, old } = await reloadAfterDecode(false);
  act(() => {
    cdp.event("Inspector.targetCrashed", {}, old);
  });
  expect(input()).toBeEnabled();
  expect(screen.queryByText("Browser view unavailable")).toBeNull();
});
test("browser-page-crash-003 A crash on the separate image channel stays unavailable through stale decode and Reload restores navigation", async () => {
  const { v, cdp } = await reloadAfterDecode(true);
  const next = "https://example.com/after-reload";
  await navigate(next);
  expect(
    cdp.targets.find((t) => {
      return t.targetId === v.first;
    })?.url,
  ).toBe(next);
});

test("browser-page-crash-005 A crash during startup offers only Reload and a late frame tree leaves the tab navigable", async () => {
  const { reports } = context.mocks.sentry();
  const viewer = scopedViewer(context);
  const { cdp, first } = viewer;
  const oldFrame = cdp.holdNext("Page.getFrameTree", first);
  await viewer.openPage();
  await oldFrame.received;
  const connection = [...cdp.requests].reverse().find((request) => {
    return request.method === "Page.getFrameTree";
  })?.connectionId;
  expect(connection).toBeDefined();
  cdp.event("Inspector.targetCrashed", {}, cdp.pageSession(first));
  await screen.findByText("Browser view unavailable");
  expect(input()).toBeDisabled();
  const actions = queryAllByRoleFast("button", screen.getByRole("status"));
  expect(actions).toMatchObject([{ textContent: "Reload" }]);
  click(reload());
  await expectStreamingAt(firstUrl);
  const recovered = "https://survey.example/resumed";
  await navigate(recovered);
  const onRead = vi.fn<() => void>();
  await oldFrame.release(
    {
      frameTree: {
        frame: {
          id: "example-frame",
          loaderId: "retired-loader",
          url: "https://retired.example/old-document",
        },
      },
    },
    onRead,
  );
  expect(onRead).toHaveBeenCalledWith();
  expect(screen.getByLabelText("Address")).toHaveValue(recovered);
  expect(input()).toBeEnabled();
  expect(reports).toMatchObject([crashReport]);
  expect(reports[0]?.context).toMatchObject({
    contexts: { browser_crash: { established: false } },
  });
  expect(
    [...cdp.requests].reverse().find((request) => {
      return (
        request.method === "Page.navigate" && request.params?.url === recovered
      );
    })?.connectionId,
  ).toBe(connection);
});

const first = "example-page";
const other = "other-page";
const crashedTabUrl = "https://example.com";
const otherUrl = "https://other.example";
async function twoTabs() {
  records.length = 0;
  const { cdp, openPage } = arrangeNativePage(context, {
    targets: [
      { targetId: first, title: "Example", url: crashedTabUrl, windowId: 101 },
      { targetId: other, title: "Other", url: otherUrl, windowId: 101 },
    ],
  });
  await openPage(context, {
    VITE_AXIOM_CLIENT_TELEMETRY_TOKEN: "browser-test",
  });
  await expectStreamingAt(crashedTabUrl);
  return cdp;
}
async function navigateTo(
  cdp: Awaited<ReturnType<typeof twoTabs>>,
  targetId: string,
  address: string,
) {
  const field = screen.getByLabelText("Address");
  fireEvent.change(field, { target: { value: address } });
  const form = field.closest("form");
  if (!form) {
    throw new Error("Missing address form");
  }
  fireEvent.submit(form);
  await waitFor(() => {
    expect(
      cdp.targets.find((target) => {
        return target.targetId === targetId;
      })?.url,
    ).toBe(address);
  });
  await expectStreamingAt(address);
}
const tabCrashAddressInput = () => {
  return screen.getByLabelText("Remote browser input");
};
test("browser-page-crash-006 Notifications for a sibling and an unrelated page leave the selected tab navigable on its existing connection", async () => {
  const cdp = await twoTabs();
  const initial = cdp.connections();
  cdp.crash(other, "target");
  cdp.event("Inspector.targetCrashed", {}, "unrelated-session");
  await navigateTo(cdp, first, "https://example.com/continued");
  expect(screen.queryByText("Browser view unavailable")).toBeNull();
  expect(cdp.connections()).toBe(initial);
});
test("browser-page-crash-017 Returning to a crashed tab keeps one report and waits for an explicit Reload", async () => {
  const { reports } = context.mocks.sentry();
  const visibility = context.mocks.browser.visibilityState("visible");
  const cdp = await twoTabs();
  cdp.crash(first, "session");
  await screen.findByText("Browser view unavailable");
  expect(reports).toMatchObject([crashReport]);

  visibility.changeTo("hidden");
  await screen.findByText(/Viewing paused|Browser view paused/i);
  visibility.changeTo("visible");
  await screen.findByText("Browser view unavailable");
  expect(reload()).toBeEnabled();
  expect(cdp.requests).not.toContainEqual(
    expect.objectContaining({ method: "Page.reload" }),
  );
  click(reload());
  await expectStreamingAt(crashedTabUrl);
  expect(reports).toMatchObject([crashReport]);
});
test("browser-page-crash-020 A tab that crashes and closes while paused leaves one report and a usable successor", async () => {
  const { reports } = context.mocks.sentry();
  const visibility = context.mocks.browser.visibilityState("visible");
  const cdp = await twoTabs();
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");

  cdp.crash(first, "session");
  cdp.event("Target.targetDestroyed", { targetId: first });
  visibility.changeTo("visible");
  await expectStreamingAt(otherUrl);
  expect(cdp.connections()).toBe(1);
  expect(cdp.requests).not.toContainEqual(
    expect.objectContaining({ method: "Page.reload" }),
  );
  expect(reports).toMatchObject([crashReport]);
});
test("browser-page-crash-021 Closing a crashed middle tab selects its right neighbor before the close reply", async () => {
  const { reports } = context.mocks.sentry();
  const lastUrl = "https://notes.example";
  const { cdp, openPage } = arrangeNativePage(context, {
    targets: [
      { targetId: first, title: "Example", url: crashedTabUrl, windowId: 101 },
      { targetId: other, title: "Other", url: otherUrl, windowId: 101 },
      { targetId: "notes", title: "Notes", url: lastUrl, windowId: 101 },
    ],
  });
  await openPage();
  await expectStreamingAt(crashedTabUrl);
  click(screen.getByLabelText("Other", { selector: '[role="tab"]' }));
  await expectStreamingAt(otherUrl);
  cdp.crash(other, "both");
  await screen.findByText("Reload", { selector: "button" });

  const reply = cdp.holdNext("Target.closeTarget", other);
  click(screen.getByLabelText("Close Other"));
  await reply.received;
  await expectStreamingAt(lastUrl);
  expect(screen.queryByText("Reload", { selector: "button" })).toBeNull();

  click(screen.getByLabelText("Example", { selector: '[role="tab"]' }));
  await expectStreamingAt(crashedTabUrl);
  await reply.release();
  await navigateTo(cdp, first, "https://example.com/after-close");
  expect(cdp.requests).not.toContainEqual(
    expect.objectContaining({ method: "Page.reload" }),
  );
  expect(reports).toMatchObject([crashReport]);
});
test("browser-page-crash-016 A second crash during Reload has its own report and the next Reload restores the tab", async () => {
  const sentry = context.mocks.sentry();
  const { reports } = sentry;
  initSentry();
  const cdp = await twoTabs();
  cdp.crash(first, "session");
  await screen.findByText("Browser view unavailable");
  expect(reports).toMatchObject([crashReport]);

  const frameTree = cdp.holdNext("Page.getFrameTree", first);
  click(reload());
  await frameTree.received;
  expect(reloadOutcomes()).toStrictEqual(["started"]);
  cdp.crash(first, "session");
  await waitFor(() => {
    expect(reload()).toBeEnabled();
  });

  await frameTree.release();
  click(reload());
  await expectStreamingAt(crashedTabUrl);
  expect(reports).toMatchObject([crashReport, crashReport]);
  expect(reloadOutcomes()).toStrictEqual([
    "started",
    "error",
    "started",
    "success",
  ]);
  const [attempt, failed, retry] = events("browser.crash.reload");
  const firstId = attempt?.["okou.browser.crash_id"];
  const secondId = retry?.["okou.browser.crash_id"];
  expect(secondId).not.toBe(firstId);
  expect(failed?.["okou.browser.next_crash_id"]).toBe(secondId);
  const delivered = await processCrashReports(sentry);
  expect(delivered).toMatchObject([
    { contexts: { browser_crash: { id: firstId } } },
    { contexts: { browser_crash: { id: secondId } } },
    { message: "Unrelated failure" },
  ]);
  for (const event of delivered) {
    expect(event.fingerprint).toBeUndefined();
  }
});

// Page mocks capture exceptions before Sentry's own deduplication. Run those
// exceptions through the installed SDK with an isolated, in-memory transport.
async function processCrashReports({ reports, initializations }: SentryMock) {
  const sdk = await vi.importActual<typeof import("@sentry/react")>(
    import.meta.resolve("@sentry/react"),
  );
  const { integrations, beforeSend } = initializations[0]!.options!;
  const defaults = [sdk.dedupeIntegration()];
  const client = new sdk.BrowserClient({
    dsn: "https://public@example.invalid/1",
    transport() {
      return {
        send() {
          return Promise.resolve({});
        },
        flush() {
          return Promise.resolve(true);
        },
      };
    },
    beforeSend,
    stackParser: sdk.defaultStackParser,
    integrations:
      typeof integrations === "function"
        ? integrations(defaults)
        : [...defaults, ...(integrations ?? [])],
  });
  const delivered: SentryEvent[] = [];
  client.on("beforeSendEvent", (event) => {
    delivered.push(event);
  });
  client.init();
  for (const report of reports) {
    if (
      report.type === "exception" &&
      report.context &&
      "contexts" in report.context
    ) {
      const exception = await client.eventFromException(report.error);
      const { contexts } = report.context;
      client.captureEvent({ ...exception, contexts });
      client.captureEvent({ ...exception, contexts });
    }
  }
  client.captureMessage("Unrelated failure");
  client.captureMessage("Unrelated failure");
  await client.close();
  return delivered;
}

async function reloadWithPendingInput() {
  const { reports } = context.mocks.sentry();
  const cdp = await twoTabs();
  const receipt = cdp.holdNext("Input.insertText", first);
  const field = tabCrashAddressInput();
  field.focus();
  fireEvent.input(field, {
    target: { value: "draft" },
    data: "draft",
    inputType: "insertText",
  });
  await receipt.received;
  cdp.crash(first, "session");
  await screen.findByText("Browser view unavailable");
  click(reload());
  expect(reload()).toBeDisabled();
  const reloads = () => {
    return cdp.requests.filter((request) => {
      return request.method === "Page.reload";
    });
  };
  expect(reloads()).toHaveLength(0);
  return { cdp, receipt, reports, reloads };
}
test("browser-page-crash-018 A failed input receipt requires Reconnect before an explicit Reload can recover the tab", async () => {
  const { cdp, receipt, reports, reloads } = await reloadWithPendingInput();
  await receipt.reject("Text delivery was not acknowledged");
  const reconnect = await screen.findByText("Reconnect", {
    selector: "button",
  });
  await waitFor(() => {
    expect(reconnect).toBeEnabled();
  });
  expect(screen.queryByText("Reload", { selector: "button" })).toBeNull();
  expect(reports).toMatchObject([crashReport]);

  click(reconnect);
  await waitFor(() => {
    expect(reload()).toBeEnabled();
  });
  expect(reloads()).toHaveLength(0);
  click(reload());
  await expectStreamingAt(crashedTabUrl);
  expect(reloads()).toHaveLength(1);
  expect(
    cdp.requests.filter((request) => {
      return request.method === "Input.insertText";
    }),
  ).toHaveLength(1);
  expect(reports).toMatchObject([crashReport, crashReport]);
});
test("browser-page-crash-019 Reload waits for the original input receipt and continues on the same connection", async () => {
  const { cdp, receipt, reports, reloads } = await reloadWithPendingInput();
  await receipt.release();
  await expectStreamingAt(crashedTabUrl);
  expect(cdp.connections()).toBe(1);
  expect(reloads()).toHaveLength(1);
  expect(reports).toMatchObject([crashReport]);
});
async function closeOtherTab() {
  click(screen.getByLabelText("Close Other"));
  await waitFor(() => {
    expect(screen.queryByLabelText("Close Other")).toBeNull();
  });
}
test("browser-page-crash-022 Closing Other while Reload waits for input keeps the original request", async () => {
  const pending = await reloadWithPendingInput();
  await closeOtherTab();
  expect(reload()).toBeDisabled();
  await pending.receipt.release();
  await expectStreamingAt(crashedTabUrl);
  expect(pending.reloads()).toHaveLength(1);
  expect(pending.reports).toMatchObject([crashReport]);
});
async function closeDuringReloadCheck(phase: "before" | "after") {
  const { reports } = context.mocks.sentry();
  const cdp = await twoTabs();
  cdp.crash(first, "both");
  await screen.findByText("Browser view unavailable");
  let check = cdp.holdNextMembership(first);
  click(reload());
  await check.received;
  if (phase === "after") {
    const next = cdp.holdNextMembership(first);
    await check.release();
    await next.received;
    check = next;
  }
  await closeOtherTab();
  expect(reload()).toBeDisabled();
  return { cdp, check, reports };
}
test.each([
  ["024", "before"],
  ["025", "after"],
] as const)(
  "browser-page-crash-%s Closing Other during the window check %s attachment preserves a single Reload",
  async (_id, phase) => {
    const { cdp, check, reports } = await closeDuringReloadCheck(phase);
    await check.release();
    await expectStreamingAt(crashedTabUrl);
    expect(
      cdp.requests.filter((request) => {
        return request.method === "Page.reload";
      }),
    ).toHaveLength(1);
    expect(reports).toMatchObject([crashReport]);
  },
);
test("browser-page-crash-026 Reload cannot use a stale window check when the new check fails", async () => {
  const { cdp, check, reports } = await closeDuringReloadCheck("after");
  const fresh = cdp.holdNextMembership(first);
  await check.release();
  await fresh.received;
  await fresh.releaseFailure();
  await screen.findByText(/The browser action could not be completed/);
  expect(tabCrashAddressInput()).toBeDisabled();
  expect(cdp.requests).not.toContainEqual(
    expect.objectContaining({ method: "Page.reload" }),
  );
  expect(reports).toMatchObject([crashReport]);
});
test("browser-page-crash-023 Closing Other after the browser reloads Example keeps its delayed reply valid", async () => {
  const { reports } = context.mocks.sentry();
  const cdp = await twoTabs();
  cdp.crash(first, "session");
  const reply = cdp.holdNext("Page.reload", first);
  click(await screen.findByText("Reload", { selector: "button" }));
  await reply.received;
  await closeOtherTab();
  expect(reload()).toBeDisabled();
  await reply.release();
  await expectStreamingAt(crashedTabUrl);
  await navigateTo(cdp, first, "https://example.com/after-reload");
  expect(
    cdp.requests.filter((request) => {
      return request.method === "Page.reload";
    }),
  ).toHaveLength(1);
  expect(reports).toMatchObject([crashReport]);
});
test("browser-page-crash-012 The failed Reload belongs to the crashed tab and the sibling can recover independently", async () => {
  const cdp = await twoTabs();
  const opened = cdp.connections();
  cdp.crash(first, "target");
  await screen.findByText("Browser view unavailable");
  cdp.failNext("Page.reload", "Reload declined for Example");
  click(screen.getByText("Reload", { selector: "button" }));
  await screen.findByText(/The browser action could not be completed/);
  expect(reloadOutcomes()).toStrictEqual(["started", "error"]);
  expect(events("browser.target.termination")).toMatchObject([
    {
      "okou.browser.crash_id": events("browser.crash.reload")[0]?.[
        "okou.browser.crash_id"
      ],
      "okou.browser.termination_status": "crashed",
      "okou.browser.error_code": 5,
    },
  ]);
  expect(tabCrashAddressInput()).toBeDisabled();
  click(browserTab("Other")!);
  await expectStreamingAt(otherUrl);
  cdp.crash(other, "target");
  await screen.findByText("Browser view unavailable");
  expect(
    screen.queryByText(/The browser action could not be completed/),
  ).toBeNull();
  click(screen.getByText("Reload", { selector: "button" }));
  await expectStreamingAt(otherUrl);
  await navigateTo(cdp, other, "https://other.example/recovered");
  expect(cdp.connections()).toBe(opened);
  expect(reloadOutcomes()).toStrictEqual([
    "started",
    "error",
    "started",
    "success",
  ]);
});
test("browser-page-crash-010 Releasing an abandoned attachment closes it without disturbing the successor tab", async () => {
  const cdp = await twoTabs();
  const opened = cdp.connections();
  cdp.crash(first, "target");
  await screen.findByText("Browser view unavailable");
  const held = cdp.holdNext("Target.attachToTarget", first);
  click(screen.getByText("Reload", { selector: "button" }));
  const receipt = JSON.parse(await held.received) as {
    result: { sessionId: string };
  };
  click(browserTab("Other")!);
  await expectStreamingAt(otherUrl);
  await held.release();
  await waitFor(() => {
    return expect(cdp.detached).toContain(receipt.result.sessionId);
  });
  expect(browserTab("Other")!).toHaveAttribute("aria-selected", "true");
  await expectStreamingAt(otherUrl);
  expect(reloadOutcomes()).toStrictEqual(["started", "aborted"]);
  expect(
    cdp.requests.filter((r) => {
      return r.method === "Page.reload";
    }),
  ).toStrictEqual([]);
  expect(cdp.connections()).toBe(opened);
});
test("browser-page-crash-015 Rejection of a pending Close keeps the crashed tab unavailable until explicit Reload", async () => {
  const cdp = await twoTabs();
  const before = cdp.connections();
  const pending = cdp.holdClose(first);
  click(screen.getByLabelText("Close Example"));
  await pending.received;
  cdp.crash(first, "session");
  await screen.findByText("Browser view unavailable");
  cdp.failNext("Target.closeTarget", "Tab is busy");
  await pending.release();
  await screen.findByText(/The browser action could not be completed/);
  expect(tabCrashAddressInput()).toBeDisabled();
  expect(screen.getByText("Browser view unavailable")).toBeVisible();
  click(screen.getByText("Reload", { selector: "button" }));
  await expectStreamingAt(crashedTabUrl);
  await navigateTo(cdp, first, "https://example.com/after-close");
  expect(cdp.connections()).toBe(before);
});
test("browser-page-crash-013 Pausing a pending reload abandons its attachment and a fresh request recovers on the same connection", async () => {
  const { reports } = context.mocks.sentry();
  const visibility = context.mocks.browser.visibilityState("visible");
  const cdp = await twoTabs();
  const opened = cdp.connections();
  cdp.crash(first, "target");
  await screen.findByText("Browser view unavailable");
  const held = cdp.holdNext("Target.attachToTarget", first);
  click(screen.getByText("Reload", { selector: "button" }));
  const reply = JSON.parse(await held.received) as {
    result: { sessionId: string };
  };
  visibility.changeTo("hidden");
  await screen.findByText(/Viewing paused|Browser view paused/i);
  visibility.changeTo("visible");
  await screen.findByText("Browser view unavailable");
  await held.release();
  await waitFor(() => {
    expect(cdp.detached).toContain(reply.result.sessionId);
  });
  expect(reports).toMatchObject([crashReport]);
  expect(tabCrashAddressInput()).toBeDisabled();
  expect(
    cdp.requests.filter((item) => {
      return item.method === "Page.reload";
    }),
  ).toStrictEqual([]);
  click(screen.getByText("Reload", { selector: "button" }));
  await expectStreamingAt(crashedTabUrl);
  expect(cdp.connections()).toBe(opened);
  expect(reloadOutcomes()).toStrictEqual([
    "started",
    "aborted",
    "started",
    "success",
  ]);
  const [initial, , retry] = events("browser.crash.reload");
  expect(initial?.["okou.browser.attempt_id"]).not.toBe(
    retry?.["okou.browser.attempt_id"],
  );
});

test("browser-page-crash-027 Late termination evidence joins one crash and a hidden Reload waits for a usable frame", async () => {
  const { reports } = context.mocks.sentry();
  const visibility = context.mocks.browser.visibilityState("visible");
  const cdp = await twoTabs();
  cdp.crash(first, "session");
  await screen.findByText("Browser view unavailable");
  expect(reports).toMatchObject([crashReport]);
  expect(events("browser.target.termination")).toStrictEqual([]);
  const termination = {
    targetId: first,
    status: "oom",
    errorCode: 0,
    detail: "private-page",
  };
  cdp.event("Target.targetCrashed", termination);
  cdp.event("Target.targetCrashed", termination);
  const reply = cdp.holdNext("Page.reload");
  click(reload());
  await reply.received;
  visibility.changeTo("hidden");
  await screen.findByText("Viewing paused");
  await reply.release();
  const session = cdp.requests.find((request) => {
    return request.method === "Page.reload";
  })?.sessionId;
  await waitFor(() => {
    expect(cdp.detached).toContain(session);
  });
  expect(reloadOutcomes()).toStrictEqual(["started"]);
  const frame = cdp.holdTargetFrames(first);
  visibility.changeTo("visible");
  await frame.received;
  expect(reloadOutcomes()).toStrictEqual(["started"]);
  frame.release();
  await expectStreamingAt(crashedTabUrl);
  expect(reloadOutcomes()).toStrictEqual(["started", "success"]);
  const attempts = events("browser.crash.reload");
  const id = attempts[0]?.["okou.browser.crash_id"];
  const attemptId = attempts[0]?.["okou.browser.attempt_id"];
  expect(id).toBeTypeOf("string");
  expect(attemptId).toBeTypeOf("string");
  expect(attempts[1]).toMatchObject({
    "okou.browser.crash_id": id,
    "okou.browser.attempt_id": attemptId,
  });
  expect(reports).toMatchObject([
    {
      context: {
        contexts: {
          browser_crash: {
            id,
            established: true,
            instanceId: "a0000000-0000-4000-a000-000000000872",
            primaryWindowId: 101,
          },
        },
      },
    },
  ]);
  const evidence = events("browser.target.termination");
  expect(evidence).toStrictEqual([
    {
      "okou.client.outcome": "error",
      "okou.client.runtime": "window",
      "okou.browser.crash_id": id,
      "okou.browser.termination_status": "oom",
      "okou.browser.error_code": 0,
    },
  ]);
  expect(JSON.stringify([reports, evidence, attempts])).not.toMatch(
    /private-page|example-page|example\.com|cdp\.example|sessionId|targetId/,
  );
});

test("browser-page-crash-028 A healthy Inspector reply discards stale evidence and arbitrary protocol fields stay private", async () => {
  const { reports } = context.mocks.sentry();
  const cdp = await twoTabs();
  const check = cdp.holdNext("Inspector.enable");
  cdp.event("Target.targetCrashed", {
    targetId: first,
    status: "killed",
    errorCode: 7,
  });
  await check.received;
  await check.release();
  const address = "https://example.com/healthy";
  await navigateTo(cdp, first, address);
  expect(reports).toStrictEqual([]);
  cdp.crash(first, "session");
  await screen.findByText("Browser view unavailable");
  cdp.event("Target.targetCrashed", {
    targetId: other,
    status: "oom",
    errorCode: 1,
  });
  cdp.event("Target.targetCrashed", {
    targetId: first,
    status: "private-page",
    errorCode: 1.5,
  });
  click(reload());
  await expectStreamingAt(address);
  expect(reports).toMatchObject([crashReport]);
  expect(events("browser.target.termination")).toStrictEqual([]);
  expect(
    JSON.stringify([reports, events("browser.crash.reload")]),
  ).not.toContain("private-page");
});

test("browser-page-crash-029 The selected image session can confirm a pending control connection recheck", async () => {
  const { reports } = context.mocks.sentry();
  records.length = 0;
  const viewer = scopedViewer(context);
  await viewer.start(true, {
    VITE_AXIOM_CLIENT_TELEMETRY_TOKEN: "browser-test",
  });
  const { cdp } = viewer;
  const frame = cdp.requests
    .filter((request) => {
      return request.method === "Page.startScreencast";
    })
    .at(-1)!.sessionId!;
  const check = cdp.holdNext("Inspector.enable");
  cdp.event("Target.targetCrashed", {
    targetId: viewer.first,
    status: "crashed",
    errorCode: -9,
  });
  await check.received;
  expect(cdp.detached).not.toContain(frame);
  cdp.event("Inspector.targetCrashed", {}, frame);
  await screen.findByText("Browser view unavailable");
  await check.release();
  expect(reports).toMatchObject([crashReport]);
  expect(events("browser.target.termination")).toMatchObject([
    {
      "okou.browser.termination_status": "crashed",
      "okou.browser.error_code": -9,
    },
  ]);
});

test("browser-page-crash-030 A second exit before the Reload reply cannot explain the original crash", async () => {
  const { reports } = context.mocks.sentry();
  const cdp = await twoTabs();
  cdp.crash(first, "session");
  await screen.findByText("Browser view unavailable");
  const reply = cdp.holdNext("Page.reload", first);
  click(reload());
  await reply.received;
  cdp.crash(first, "target");
  await reply.release();
  await waitFor(() => {
    expect(reports).toMatchObject([crashReport, crashReport]);
    expect(reload()).toBeEnabled();
  });
  expect(reloadOutcomes()).toStrictEqual(["started", "error"]);
  expect(events("browser.target.termination")).toStrictEqual([]);
});

test("browser-page-crash-031 Reload after an endpoint refresh links to the original crash report", async () => {
  records.length = 0;
  const live = await online(context, [primary], {
    VITE_AXIOM_CLIENT_TELEMETRY_TOKEN: "browser-test",
  });
  live.cdp.crash(primary.targetId, "both");
  await screen.findByText("Browser view unavailable");
  const attached = live.cdp.holdNext("Target.attachToTarget", primary.targetId);
  await replaceEndpoint(context, live);
  await attached.received;
  await attached.release();
  const button = await screen.findByText("Reload", { selector: "button" });
  live.cdp.event("Target.targetCrashed", {
    targetId: primary.targetId,
    status: "killed",
    errorCode: 8,
  });
  click(button);
  await expectStreamingAt(primary.url);
  expect(live.errors.reports).toMatchObject([crashReport]);
  expect(reloadOutcomes()).toStrictEqual(["started", "success"]);
  const id = events("browser.crash.reload")[0]?.["okou.browser.crash_id"];
  expect(live.errors.reports[0]?.context).toMatchObject({
    contexts: { browser_crash: { id, established: true } },
  });
  expect(events("browser.target.termination")).toMatchObject([
    { "okou.browser.crash_id": id, "okou.browser.error_code": 5 },
  ]);
});

test("browser-page-crash-032 Late exit evidence during Reload preparation is recorded once without interrupting recovery", async () => {
  const cdp = await twoTabs();
  cdp.crash(first, "session");
  await screen.findByText("Browser view unavailable");
  const attachment = cdp.holdNext("Target.attachToTarget", first);
  click(reload());
  await attachment.received;

  const exit = { targetId: first, status: "crashed", errorCode: 5 };
  cdp.event("Target.targetCrashed", exit);
  cdp.event("Target.targetCrashed", exit);
  await attachment.release();
  await expectStreamingAt(crashedTabUrl);

  expect(reloadOutcomes()).toStrictEqual(["started", "success"]);
  const [attempt] = events("browser.crash.reload");
  expect(events("browser.target.termination")).toMatchObject([
    {
      "okou.browser.crash_id": attempt?.["okou.browser.crash_id"],
      "okou.browser.error_code": 5,
    },
  ]);
});
