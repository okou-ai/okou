import { openWorkspaceFeed } from "./sidebar-account-test-helpers.ts";
import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { click } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { openBrowserChat } from "./conversation-browser-fixtures.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";

const context = testContext();

function nativeGeometry(initialSurface = 800) {
  let surface = initialSurface;
  const rect = HTMLElement.prototype.getBoundingClientRect;
  vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(
    function (this: HTMLElement) {
      if (
        Object.hasOwn(this.dataset, "browserSurface") ||
        Object.hasOwn(this.dataset, "browserCanvas")
      ) {
        return new DOMRect(0, 0, surface, 600);
      }
      return rect.call(this);
    },
  );
  return (next: number) => {
    surface = next;
    fireEvent.resize(window);
  };
}

function expectSelectedTab(count: number, selected: string) {
  const picker = document.querySelector<HTMLElement>(
    "[data-browser-tab-picker]",
  );
  if (!picker) {
    throw new Error("Waiting for the browser tab picker");
  }
  expect(picker).toHaveTextContent(selected);
  expect(picker).toHaveTextContent(String(count));
}

async function selectedTab(count: number, selected: string) {
  await waitFor(() => {
    expectSelectedTab(count, selected);
  });
}

function readyBrowserInput() {
  const surface = document.querySelector<HTMLElement>("[data-browser-surface]");
  if (!surface) {
    throw new Error("Waiting for the browser viewer surface");
  }
  const input = within(surface).getByRole("textbox", {
    name: "Remote browser input",
  });
  expect(input).toBeEnabled();
  return input;
}

async function selectLast() {
  click(await findFastControl("button", "All tabs"));
  click(await findFastControl("button", "Page 12"));
}

async function backToChat() {
  act(() => {
    history.back();
  });
  await findComposerEditor();
}

test("chat-navigation-browser-016 Resizing during a disconnected viewer takes effect on recovery", async () => {
  const retry = context.mocks.deferred<{ open(): void }>();
  let disconnected = false;
  const { open, cdp } = await openBrowserChat(context, "live", false, {
    many: true,
    onConnecting: (_url, socket) => {
      if (disconnected) {
        retry.resolve(socket);
      }
    },
  });
  const resize = nativeGeometry(800);
  click(open);
  const field = await waitFor(() => {
    expectSelectedTab(12, "Example");
    return readyBrowserInput();
  });
  disconnected = true;
  cdp.setAutoOpen(false);
  cdp.disconnect({ code: 1006, reason: "Reconnect the native browser" });
  await waitFor(() => {
    return expect(field).toBeDisabled();
  });
  resize(916);
  const replacement = await retry.promise;
  replacement.open();
  const resizedViewport = expect.objectContaining({
    method: "Emulation.setDeviceMetricsOverride",
    params: expect.objectContaining({ width: 916, height: 600 }),
  });
  await waitFor(() => {
    expect(cdp.requests).toContainEqual(resizedViewport);
    readyBrowserInput();
    expectSelectedTab(12, "Example");
  });
});

test.each([false, true] as const)(
  "Returning from For you preserves the live browser and respects active-target updates (remote active notification: %s)",
  async (reportsActivePage) => {
    nativeGeometry(800);
    const { open, cdp, requests } = await openBrowserChat(
      context,
      "live",
      false,
      {
        many: true,
        workspaceMode: true,
      },
    );
    click(open);
    const input = await waitFor(readyBrowserInput);
    await selectLast();
    await selectedTab(12, "Page 12");
    const feedPath = await openWorkspaceFeed();
    await waitFor(() => {
      expect(location.pathname).toBe(feedPath);
    });
    await backToChat();
    await findFastControl("button", /Open .*browser/i);
    await waitFor(() => {
      expectSelectedTab(12, "Page 12");
      expect(readyBrowserInput()).toBe(input);
    });
    expect(requests).toStrictEqual({ viewer: 1, open: 0 });
    if (reportsActivePage) {
      cdp.event("BrowserUse.activeTargetChanged", { targetId: "review-page" });
      await selectedTab(12, "Example");
      await selectLast();
      await selectedTab(12, "Page 12");
    }
  },
);

test("chat-navigation-browser-011 a closed viewer reopens and selects Page 12 again after navigating back", async () => {
  nativeGeometry(800);
  const chat = await openBrowserChat(context, "live", false, {
    many: true,
    workspaceMode: true,
  });
  click(chat.open);
  const originalInput = await waitFor(readyBrowserInput);
  await selectLast();
  await selectedTab(12, "Page 12");

  await openWorkspaceFeed();
  expect(readyBrowserInput()).toBe(originalInput);
  click(await findFastControl("button", "Close cloud browser"));
  await waitFor(() => {
    expect(originalInput).not.toBeInTheDocument();
    expect(chat.closedThreads).toHaveLength(1);
    expect(location.search).toBe("");
  });
  // Back restores the URL, but the provider session was explicitly closed.
  act(() => {
    history.back();
  });
  const start = await findFastControl("button", "Start browser");
  expect(chat.requests.open).toBe(0);
  click(start);
  await selectedTab(12, "Example");
  const reopened = await waitFor(readyBrowserInput);
  expect(reopened).not.toBe(originalInput);
  await backToChat();
  await findFastControl("button", /Open .*browser/i);
  expect(readyBrowserInput()).toBe(reopened);
  await selectLast();
  await selectedTab(12, "Page 12");
  expect(screen.getByLabelText("Address")).toHaveValue(
    "https://page12.example",
  );
});

test("Native tab activation and a provider active-target report have different selection authority after returning", async () => {
  nativeGeometry(800);
  const { open, cdp } = await openBrowserChat(context, "live", false, {
    many: true,
    workspaceMode: true,
  });
  click(open);
  await waitFor(readyBrowserInput);
  await selectLast();
  await selectedTab(12, "Page 12");
  const feedPath = await openWorkspaceFeed();
  await waitFor(() => {
    return expect(location.pathname).toBe(feedPath);
  });
  await backToChat();
  await findFastControl("button", /Open .*browser/i);
  await waitFor(() => {
    expectSelectedTab(12, "Page 12");
    readyBrowserInput();
  });
  const target = cdp.targets.find((row) => {
    return row.targetId === "review-page";
  });
  if (!target) {
    throw new Error(
      "The original page was absent from the remote target inventory",
    );
  }
  cdp.nativeEvent("tab-activated", target);
  // A subsequent native inventory change marks a completed discovery cycle.
  cdp.duplicate(target.targetId);
  await selectedTab(13, "Page 12");
  cdp.event("BrowserUse.activeTargetChanged", { targetId: target.targetId });
  await selectedTab(13, "Example");
  expect(screen.getByLabelText("Address")).toHaveValue(target.url);
});
