// @vitest-environment-options {"url":"https://app.okou.ai"}
import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { initSentry } from "../../../lib/sentry.ts";
import userEvent from "@testing-library/user-event";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { act, fireEvent, screen, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  arrangeNativePage,
  crashReport,
  expectStreamingAt,
} from "../../browser-session/__tests__/browser-native-page-fixture.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

const context = testContext();

async function openBrowser(from: "card" | "menu") {
  const { cdp, viewer } = arrangeNativePage(context);
  context.mocks.api(browserContract.open, ({ respond }) => {
    return respond(200, { browser: viewer.browser, viewer });
  });
  context.mocks.api(browserContract.takeOver, ({ respond }) => {
    return respond(200, {});
  });
  context.mocks.api(browserContract.close, ({ respond }) => {
    return respond(200, {});
  });
  const threadId = viewer.browser.threadId;
  mockChatLifecycle(context, {
    threadId,
    chatEvents: [
      {
        content: "[Browser](" + viewer.browser.viewerUrl + ")",
        role: "assistant",
        createdAt: "2026-08-01T10:00:01Z",
      },
    ],
  });
  const errors = context.mocks.sentry();
  await setupPage({
    context,
    path: "/chats/" + threadId,
    host: "app.okou.ai",
    featureSwitches: {
      [FeatureSwitchKey.CloudBrowserPanel]: true,
      [FeatureSwitchKey.WorkspaceMode]: from === "menu",
    },
  });
  if (from === "menu") {
    click(await findFastControl("button", "More actions"));
    const item = await waitFor(() => {
      const match = queryAllByRoleFast("menuitemradio").find((el) => {
        return /Open .*browser/i.test(el.textContent ?? "");
      });
      if (!match) {
        throw new Error("Expected Open browser menu item");
      }
      return match;
    });
    click(item);
  } else {
    click(await findFastControl("button", /Open .*browser/i));
  }
  await expectStreamingAt("https://example.com");
  return { cdp, errors };
}

async function sidebar() {
  const session = await openBrowser("card");
  return {
    ...session,
    close: await findFastControl("button", "Close cloud browser"),
  };
}

test("The cloud browser offers only the toggle and keeps the live view across folds", async () => {
  const { cdp } = await openBrowser("menu");
  expect(queryFastControl("button", "Close cloud browser")).toBeNull();
  const view = screen.getByRole("img", { name: "Live browser view" });
  const name = "Toggle right panel";
  click(await findFastControl("button", name));
  await waitFor(() => {
    expect(view).not.toBeVisible();
  });
  click(await findFastControl("button", name));
  await waitFor(() => {
    expect(view).toBeVisible();
  });
  expect(cdp.activeConnections()).toBe(1);
  expect(queryFastControl("button", "Close cloud browser")).toBeNull();
});

test("chat-browser-shutdown-004 closing the sidebar releases the button on its original capture", async () => {
  const { cdp, errors, close } = await sidebar();
  const image = screen.getByRole("img", {
    name: "Live browser view",
  }) as HTMLCanvasElement;
  vi.spyOn(image, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 800, 600),
  );
  await userEvent.pointer({
    target: image,
    keys: "[MouseLeft>]",
    coords: { clientX: 200, clientY: 225 },
  });
  await waitFor(() => {
    return expect(cdp.inputForTarget("example-page").at(-1)?.params?.type).toBe(
      "mousePressed",
    );
  });
  const release = cdp.holdNext("Input.dispatchMouseEvent");
  click(close);
  await release.received;
  expect(screen.queryByLabelText("Remote browser input")).toBeNull();
  expect(cdp.activeConnections()).toBe(1);
  await release.release();
  await waitFor(() => {
    return expect(cdp.activeConnections()).toBe(0);
  });
  expect(cdp.inputForTarget("example-page").at(-1)?.params?.type).toBe(
    "mouseReleased",
  );
  expect(errors.reports).toStrictEqual([]);
});

test("chat-browser-shutdown-003 a rejected Shift release preserves the protocol reason after the sidebar disconnects", async () => {
  initSentry();
  const { close, cdp, errors } = await sidebar();
  const user = userEvent.setup({ delay: null });
  await user.click(screen.getByLabelText("Remote browser input"));
  await user.keyboard("{Shift>}");
  await waitFor(() => {
    expect(cdp.inputForTarget("example-page").at(-1)?.params?.key).toBe(
      "Shift",
    );
  });
  cdp.failNext(
    "Input.dispatchKeyEvent",
    "Shift release denied by browser",
    -32_001,
  );
  cdp.holdNext("Page.stopScreencast");
  click(close);
  await waitFor(() => {
    expect(cdp.activeConnections()).toBe(0);
  });
  await expect(
    screen.findByRole("textbox", { name: "Message" }),
  ).resolves.toBeEnabled();
  await waitFor(() => {
    const cleanup = errors.reports.find((report) => {
      return (
        report.type === "exception" &&
        report.error instanceof Error &&
        report.error.message === "Original input cleanup is unconfirmed."
      );
    });
    const messages: string[] = [];
    let fault: unknown =
      cleanup?.type === "exception" ? cleanup.error : undefined;
    while (fault instanceof Error && fault.cause instanceof Error) {
      messages.push(fault.message);
      fault = fault.cause;
    }
    expect(messages).toContain("Original input retirement failed.");
    expect(messages).toContain(
      "Original cleanup receipt failed: Input.dispatchKeyEvent (CDP -32001).",
    );
    expect(fault).toMatchObject({
      code: -32_001,
      request: { method: "Input.dispatchKeyEvent", code: -32_001 },
    });
  });
});

async function crashedSidebar() {
  const { cdp, close, errors } = await sidebar();
  cdp.crash("example-page", "both");
  const reload = await screen.findByText("Reload", { selector: "button" });
  expect(errors.reports).toMatchObject([crashReport]);
  return { cdp, close, reload, reports: errors.reports };
}

test("chat-browser-shutdown-006 A reopened sidebar reports a retained crash only when the new viewer confirms it", async () => {
  const { cdp, close, reports } = await crashedSidebar();
  click(close);
  const attach = cdp.holdNext("Target.attachToTarget", "example-page");
  click(await findFastControl("button", /Open .*browser/i));
  await attach.received;
  expect(reports).toMatchObject([crashReport]);

  await attach.release();
  const reload = await screen.findByText("Reload", { selector: "button" });
  expect(reports).toMatchObject([crashReport, crashReport]);
  click(reload);
  await expectStreamingAt("https://example.com");
});

test("chat-browser-shutdown-007 Closing during Reload and reopening a healthy tab keeps one crash report", async () => {
  const { cdp, close, reports, reload } = await crashedSidebar();
  const reply = cdp.holdNext("Page.reload", "example-page");
  click(reload);
  await reply.received;
  click(close);
  click(await findFastControl("button", /Open .*browser/i));
  await reply.release();
  await expectStreamingAt("https://example.com");
  expect(
    cdp.requests.filter((request) => {
      return request.method === "Page.reload";
    }),
  ).toHaveLength(1);
  expect(reports).toMatchObject([crashReport]);
});

test("The prior browser releases Shift before the reopened viewer sends typing on its new connection", async () => {
  const { cdp, close, errors } = await sidebar();
  const user = userEvent.setup({ delay: null });
  await user.click(screen.getByLabelText("Remote browser input"));
  await user.keyboard("{Shift>}");
  const held = await waitFor(() => {
    const request = [...cdp.requests].reverse().find((r) => {
      return r.method === "Input.dispatchKeyEvent" && r.params?.key === "Shift";
    });
    expect(request?.params?.type).toMatch(/keyDown/i);
    return request!;
  });
  const keyup = cdp.holdNext("Input.dispatchKeyEvent");
  click(close);
  await keyup.received;
  click(await findFastControl("button", /Open .*browser/i));
  const field = await screen.findByLabelText("Remote browser input");
  expect(field).toBeDisabled();
  await keyup.release();
  await waitFor(() => {
    expect(field).toBeEnabled();
  });
  await user.click(field);
  await user.keyboard("q");
  await waitFor(() => {
    const events = cdp.requests;
    expect(events).toContainEqual(
      expect.objectContaining({
        connectionId: held.connectionId,
        params: expect.objectContaining({ key: "Shift", type: "keyUp" }),
      }),
    );
    const q = [...events].reverse().find((r) => {
      return r.params?.key === "q" || r.params?.text === "q";
    });
    expect(q?.params?.key ?? q?.params?.text).toBe("q");
    expect(q?.connectionId).toBeDefined();
    expect(q?.connectionId).not.toBe(held.connectionId);
  });
  expect(errors.reports).toStrictEqual([]);
});

test("Hiding and restoring the open browser sidebar keeps typing on the original transport", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const { cdp } = await sidebar();
  const user = userEvent.setup({ delay: null });
  const field = await screen.findByLabelText("Remote browser input");
  await user.click(field);
  await user.keyboard("{Shift>}");
  const down = await waitFor(() => {
    const event = cdp.requests.find((r) => {
      return r.params?.key === "Shift";
    });
    expect(event?.params?.type).toMatch(/keyDown/i);
    return event!;
  });
  const release = cdp.holdNext("Input.dispatchKeyEvent");
  visibility.changeTo("hidden");
  await release.received;
  visibility.changeTo("visible");
  expect(field).toBeDisabled();
  await release.release();
  await waitFor(() => {
    return expect(field).toBeEnabled();
  });
  await user.click(field);
  await user.keyboard("{/Shift}w");
  await waitFor(() => {
    const typed = cdp.requests.find((r) => {
      return r.params?.text === "w" || r.params?.key === "w";
    });
    expect(typed?.connectionId).toBe(down.connectionId);
  });
});

test("Closing the sidebar with an unacknowledged neutral hover disconnects cleanly and allows immediate reopen without replay", async () => {
  initSentry();
  const { cdp, errors, close } = await sidebar();
  const image = screen.getByRole("img", {
    name: "Live browser view",
  }) as HTMLCanvasElement;
  vi.spyOn(image, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 800, 600),
  );
  const hover = cdp.holdNext("Input.dispatchMouseEvent");
  fireEvent.pointerMove(image, {
    pointerType: "mouse",
    pointerId: 1,
    buttons: 0,
    clientX: 320,
    clientY: 180,
  });
  await hover.received;
  const originalHover = [...cdp.requests].reverse().find((r) => {
    return (
      r.method === "Input.dispatchMouseEvent" && r.params?.type === "mouseMoved"
    );
  });
  expect(originalHover?.params).toMatchObject({
    type: "mouseMoved",
    button: "none",
    buttons: 0,
    modifiers: 0,
  });
  await act(() => {
    click(close);
    return Promise.resolve();
  });
  expect(cdp.activeConnections()).toBe(0);
  await act(() => {
    return hover.release();
  });
  click(await findFastControl("button", /Open .*browser/i));
  const field = await screen.findByLabelText("Remote browser input");
  await waitFor(() => {
    return expect(field).toBeEnabled();
  });
  const user = userEvent.setup({ delay: null });
  await user.click(field);
  await user.keyboard("k");
  await waitFor(() => {
    const typed = [...cdp.requests].reverse().find((r) => {
      return r.params?.key === "k" || r.params?.text === "k";
    });
    expect(typed?.connectionId).toBeDefined();
    expect(typed?.connectionId).not.toBe(originalHover?.connectionId);
  });
  expect(
    cdp.requests.filter((r) => {
      return (
        r.connectionId !== originalHover?.connectionId &&
        r.method === "Input.dispatchMouseEvent" &&
        r.params?.type === "mouseMoved"
      );
    }),
  ).toStrictEqual([]);
  expect(errors.reports).toStrictEqual([]);
});

test("Closing the sidebar with both a pending neutral hover and a held Shift key still drains the Shift release", async () => {
  initSentry();
  const { cdp, errors, close } = await sidebar();
  const image = screen.getByRole("img", {
    name: "Live browser view",
  }) as HTMLCanvasElement;
  vi.spyOn(image, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 800, 600),
  );
  const user = userEvent.setup({ delay: null });
  await user.click(screen.getByLabelText("Remote browser input"));
  await user.keyboard("{Shift>}");
  const down = await waitFor(() => {
    const request = [...cdp.requests].reverse().find((r) => {
      return r.method === "Input.dispatchKeyEvent" && r.params?.key === "Shift";
    });
    expect(request?.params?.type).toMatch(/keyDown/i);
    return request!;
  });
  const hover = cdp.holdNext("Input.dispatchMouseEvent");
  fireEvent.pointerMove(image, {
    pointerType: "mouse",
    pointerId: 1,
    buttons: 0,
    clientX: 320,
    clientY: 180,
  });
  await hover.received;
  expect(cdp.inputForTarget("example-page").at(-1)?.params).toMatchObject({
    type: "mouseMoved",
    button: "none",
    buttons: 0,
    modifiers: 0,
  });
  const keyup = cdp.holdNext("Input.dispatchKeyEvent");
  click(close);
  await keyup.received;
  expect(cdp.activeConnections()).toBe(1);
  await act(async () => {
    await keyup.release();
  });
  expect(cdp.activeConnections()).toBe(0);
  await act(() => {
    return hover.release();
  });
  expect(cdp.requests).toContainEqual(
    expect.objectContaining({
      connectionId: down.connectionId,
      method: "Input.dispatchKeyEvent",
      params: expect.objectContaining({ key: "Shift", type: "keyUp" }),
    }),
  );
  expect(errors.reports).toStrictEqual([]);
});

test("Closing the sidebar with an unacknowledged drag move still waits for the drag receipt before closing", async () => {
  initSentry();
  const { cdp, errors, close } = await sidebar();
  const image = screen.getByRole("img", {
    name: "Live browser view",
  }) as HTMLCanvasElement;
  vi.spyOn(image, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 800, 600),
  );
  const press = {
    pointerType: "mouse",
    pointerId: 1,
    button: 0,
    buttons: 1,
    clientX: 200,
    clientY: 225,
    detail: 1,
  };
  fireEvent.pointerDown(image, press);
  fireEvent.mouseDown(image, press);
  await waitFor(() => {
    return expect(cdp.inputForTarget("example-page").at(-1)?.params?.type).toBe(
      "mousePressed",
    );
  });
  const drag = cdp.holdNext("Input.dispatchMouseEvent");
  fireEvent.pointerMove(image, {
    pointerType: "mouse",
    pointerId: 1,
    buttons: 1,
    clientX: 360,
    clientY: 225,
  });
  await drag.received;
  expect(cdp.inputForTarget("example-page").at(-1)?.params).toMatchObject({
    type: "mouseMoved",
    buttons: 1,
  });
  const release = cdp.holdNext("Input.dispatchMouseEvent");
  click(close);
  await release.received;
  expect(cdp.inputForTarget("example-page").at(-1)?.params?.type).toBe(
    "mouseReleased",
  );
  await act(async () => {
    await release.release();
  });
  expect(cdp.activeConnections()).toBe(1);
  await act(async () => {
    await drag.release();
  });
  expect(cdp.activeConnections()).toBe(0);
  expect(errors.reports).toStrictEqual([]);
});

test("Closing the sidebar with an unacknowledged modified hover still waits for its receipt before closing", async () => {
  initSentry();
  const { cdp, errors, close } = await sidebar();
  const image = screen.getByRole("img", {
    name: "Live browser view",
  }) as HTMLCanvasElement;
  vi.spyOn(image, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 800, 600),
  );
  const modifiedHover = cdp.holdNext("Input.dispatchMouseEvent");
  fireEvent.pointerMove(image, {
    pointerType: "mouse",
    pointerId: 1,
    buttons: 0,
    shiftKey: true,
    clientX: 360,
    clientY: 225,
  });
  await modifiedHover.received;
  expect(cdp.inputForTarget("example-page").at(-1)?.params).toMatchObject({
    type: "mouseMoved",
    button: "none",
    buttons: 0,
    modifiers: 8,
  });
  await act(() => {
    click(close);
    return Promise.resolve();
  });
  expect(cdp.activeConnections()).toBe(1);
  await act(async () => {
    await modifiedHover.release();
  });
  expect(cdp.activeConnections()).toBe(0);
  expect(errors.reports).toStrictEqual([]);
});

test("chat-browser-shutdown-005 fullscreen keeps the live session and consumes Escape before remote input", async () => {
  const { cdp, close } = await sidebar();
  const user = userEvent.setup({ delay: null });
  const view = screen.getByRole("img", { name: "Live browser view" });
  const enter = await findFastControl("button", "Enter fullscreen");
  await user.click(enter);
  await user.click(await findFastControl("button", "Exit fullscreen"));
  await user.click(enter);
  const input = screen.getByLabelText("Remote browser input");
  await user.click(input);
  await user.keyboard("{Escape}");
  await expect(findFastControl("button", "Enter fullscreen")).resolves.toBe(
    enter,
  );
  expect(screen.getByRole("img", { name: "Live browser view" })).toBe(view);
  expect(cdp.activeConnections()).toBe(1);
  expect(
    cdp.inputForTarget("example-page").some((event) => {
      return event.params?.key === "Escape";
    }),
  ).toBeFalsy();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(cdp.inputForTarget("example-page").at(-1)?.params?.key).toBe(
      "Escape",
    );
  });
  click(close);
});

test("Escape cancels a local address edit without leaving browser fullscreen", async () => {
  const { close } = await sidebar();
  const user = userEvent.setup({ delay: null });
  await user.click(await findFastControl("button", "Enter fullscreen"));
  const address = screen.getByLabelText("Address");
  await user.click(address);
  fireEvent.change(address, { target: { value: "unfinished.example" } });
  expect(address).toHaveValue("unfinished.example");
  await user.keyboard("{Escape}");
  expect(address).toHaveValue("https://example.com");
  await user.click(await findFastControl("button", "Exit fullscreen"));
  click(close);
});
