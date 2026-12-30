import { openWorkspaceChannels } from "./sidebar-account-test-helpers.ts";
import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { click, queryAllByRoleFast } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { openBrowserChat } from "./conversation-browser-fixtures.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
const context = testContext();
function nativeGeometry(budget: number) {
  let surface = 800;
  const rect = HTMLElement.prototype.getBoundingClientRect;
  vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(
    function (this: HTMLElement) {
      if (Object.hasOwn(this.dataset, "browserTabBudget")) {
        return new DOMRect(0, 0, budget, 32);
      }
      if (this.matches('[data-sidebar-layout-owner="panel"]')) {
        return new DOMRect(0, 0, budget === 180 ? 400 : 1000, 680);
      }
      if (
        Object.hasOwn(this.dataset, "browserSurface") ||
        Object.hasOwn(this.dataset, "browserCanvas")
      ) {
        return new DOMRect(0, 0, surface, 600);
      }
      return rect.call(this);
    },
  );
  return (width: number, next = surface) => {
    budget = width;
    surface = next;
    fireEvent.resize(window);
  };
}
function tabs() {
  return queryAllByRoleFast("tab").map((t) => {
    return t.getAttribute("aria-label") ?? t.textContent?.trim();
  });
}
function expectAdmission(n: number, selected: string) {
  const toolbar = document.querySelector("[data-browser-tab-budget]");
  if (!toolbar) {
    throw new Error("Waiting for the browser tab strip");
  }
  const visibleTabs = queryAllByRoleFast("tab", toolbar);
  expect(visibleTabs).toHaveLength(n);
  expect(
    visibleTabs.find((tab) => {
      return (
        (tab.getAttribute("aria-label") ?? tab.textContent?.trim()) === selected
      );
    }),
  ).toHaveAttribute("aria-selected", "true");
}

async function admission(n: number, selected: string) {
  await waitFor(() => {
    expectAdmission(n, selected);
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
  click(
    await screen.findByText("Page 12", {
      selector: '[role="menuitemradio"] *',
    }),
  );
}
function owner(id: string) {
  const el = document.querySelector<HTMLElement>(
    '[data-sidebar-layout-owner="' + id + '"]',
  );
  if (!el) {
    throw new Error("Missing layout owner " + id);
  }
  return el;
}
// Both the drawer and the wide sidebar controls are mounted in the test DOM.
function showWideSidebarButton() {
  return waitFor(() => {
    const button = queryAllByRoleFast("button").find((element) => {
      return (
        element.getAttribute("aria-label") === "Show sidebar" &&
        !element.matches("[data-workspace-drawer-trigger]")
      );
    });
    if (!button) {
      throw new Error("Waiting for the desktop sidebar toggle");
    }
    return button;
  });
}
async function backToChat() {
  act(() => {
    history.back();
  });
  const dialog = await screen.findByRole("dialog", { name: "Settings" });
  act(() => {
    history.back();
  });
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
}
function nativeTransitions() {
  const style = document.createElement("style");
  style.textContent = '[data-sidebar-layout-owner="panel"] { flex-grow: 0; }';
  document.head.append(style);
  context.signal.addEventListener(
    "abort",
    () => {
      return style.remove();
    },
    {
      once: true,
    },
  );
  const finishes = new WeakMap<HTMLElement, () => void>();
  function set(el: HTMLElement, running: boolean) {
    finishes.get(el)?.();
    const finish = context.mocks.deferred<void>();
    finishes.set(el, finish.resolve);
    Object.defineProperty(el, "getAnimations", {
      configurable: true,
      value: () => {
        return running
          ? [
              {
                transitionProperty: "width",
                playState: "running",
                finished: finish.promise,
              },
            ]
          : [];
      },
    });
    const e = new Event(running ? "transitionrun" : "transitionend", {
      bubbles: true,
    });
    Object.defineProperty(e, "propertyName", { value: "width" });
    fireEvent(el, e);
  }
  return set;
}
test("chat-navigation-browser-016 Resizing during a disconnected viewer takes effect on recovery before the tab row widens", async () => {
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
    expectAdmission(12, "Example");
    return readyBrowserInput();
  });
  disconnected = true;
  cdp.setAutoOpen(false);
  cdp.disconnect({ code: 1006, reason: "Reconnect the native browser" });
  await waitFor(() => {
    return expect(field).toBeDisabled();
  });
  resize(240, 916);
  const replacement = await retry.promise;
  replacement.open();
  const resizedViewport = expect.objectContaining({
    method: "Emulation.setDeviceMetricsOverride",
    params: expect.objectContaining({ width: 916, height: 600 }),
  });
  await waitFor(() => {
    expect(cdp.requests).toContainEqual(resizedViewport);
    readyBrowserInput();
    expectAdmission(3, "Example");
  });
  resize(800);
  await admission(12, "Example");
});
test("chat-navigation-browser-012 Narrow Page 12 admission releases after both native width owners finish", async () => {
  const resize = nativeGeometry(180),
    transition = nativeTransitions();
  const { open } = await openBrowserChat(context, "live", false, {
    many: true,
  });
  click(open);
  await waitFor(readyBrowserInput);
  await selectLast();
  await admission(2, "Page 12");
  const hide = await findFastControl("button", "Hide chat list");
  click(hide);
  const show = await findFastControl("button", "Show chat list");
  const panel = owner("panel");
  panel.style.flexGrow = "0";
  transition(panel, true);
  click(show);
  const list = await waitFor(() => {
    return owner("chat-list");
  });
  transition(list, true);
  resize(800);
  await admission(2, "Page 12");
  transition(panel, false);
  await admission(2, "Page 12");
  transition(list, false);
  await admission(12, "Page 12");
  expect(tabs()).toContain("Page 12");
});

test.each([
  ["panel", false],
  ["chat-list", false],
  ["panel", true],
  ["chat-list", true],
] as const)(
  "Returning from Channels waits for both widths when %s finishes first (remote active notification: %s)",
  async (firstOwner, reportsActivePage) => {
    const resize = nativeGeometry(180);
    const motion = nativeTransitions();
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
    click(
      await findFastControl(
        "button",
        "Keep panel open when switching chats or pages",
      ),
    );
    await selectLast();
    await admission(2, "Page 12");
    click(await findFastControl("button", "Hide sidebar"));
    const show = await showWideSidebarButton();
    const old = owner("panel");
    old.style.flexGrow = "0";
    motion(old, true);
    click(show);
    const leavingList = await waitFor(() => {
      return owner("chat-list");
    });
    motion(leavingList, true);
    await openWorkspaceChannels();
    await waitFor(() => {
      expect(location.pathname).toBe("/works");
      expect(owner("panel")).toBe(old);
    });
    await expect(
      findFastControl("button", "Hide sidebar"),
    ).resolves.toBeInTheDocument();
    await backToChat();
    await findFastControl("button", /Open .*browser/i);
    await waitFor(() => {
      expectAdmission(2, "Page 12");
      expect(readyBrowserInput()).toBe(input);
    });
    expect(requests).toStrictEqual({ viewer: 1, open: 0 });
    const list = owner("chat-list");
    motion(list, true);
    const restored = owner("panel");
    expect(restored).toBe(old);
    const expected = reportsActivePage ? "Example" : "Page 12";
    if (reportsActivePage) {
      cdp.event("BrowserUse.activeTargetChanged", { targetId: "review-page" });
      await admission(2, expected);
    }
    motion(restored, true);
    resize(800);
    await admission(2, expected);
    const first = firstOwner === "panel" ? restored : list;
    const last = firstOwner === "panel" ? list : restored;
    motion(first, false);
    await admission(2, expected);
    motion(last, false);
    await admission(12, expected);
    await expect(findFastControl("tab", "Page 12")).resolves.toHaveAttribute(
      "aria-selected",
      String(!reportsActivePage),
    );
    click(await findFastControl("tab", "Page 12"));
    await admission(12, "Page 12");
  },
);

test.each(["panel", "chat-list"] as const)(
  "chat-navigation-browser-011 a closed viewer reopens and selects Page 12 again before the %s motion finishes first",
  async (first) => {
    const setWidth = nativeGeometry(180);
    const setMotion = nativeTransitions();
    const chat = await openBrowserChat(context, "live", false, {
      many: true,
      workspaceMode: true,
    });
    click(chat.open);
    const originalInput = await waitFor(readyBrowserInput);
    click(
      await findFastControl(
        "button",
        "Keep panel open when switching chats or pages",
      ),
    );
    await selectLast();
    await admission(2, "Page 12");

    const leaving = owner("panel");
    leaving.style.flexGrow = "0";
    click(await findFastControl("button", "Hide sidebar"));
    const showList = await showWideSidebarButton();
    const paintRequested = context.mocks.deferred<void>();
    const paint = vi
      .spyOn(window, "requestAnimationFrame")
      .mockImplementationOnce(() => {
        paintRequested.resolve();
        return 0;
      });
    click(showList);
    await paintRequested.promise;
    paint.mockRestore();
    setMotion(leaving, true);
    setMotion(owner("chat-list"), true);
    await openWorkspaceChannels();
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
    await admission(2, "Example");
    const reopened = await waitFor(readyBrowserInput);
    expect(reopened).not.toBe(originalInput);
    await backToChat();
    await findFastControl("button", /Open .*browser/i);
    expect(readyBrowserInput()).toBe(reopened);
    const list = owner("chat-list");
    setMotion(list, true);
    const returning = owner("panel");
    expect(chat.requests.open).toBe(1);
    setMotion(returning, true);
    await selectLast();
    setWidth(800);
    await admission(2, "Page 12");
    const owners =
      first === "panel"
        ? ([returning, list] as const)
        : ([list, returning] as const);
    setMotion(owners[0], false);
    await admission(2, "Page 12");
    setMotion(owners[1], false);
    await admission(12, "Page 12");
    expect(screen.getByLabelText("Address")).toHaveValue(
      "https://page12.example",
    );
  },
);

test("Native tab activation and a provider active-target report have different selection authority after returning", async () => {
  nativeGeometry(800);
  const { open, cdp } = await openBrowserChat(context, "live", false, {
    many: true,
    workspaceMode: true,
  });
  click(open);
  await waitFor(readyBrowserInput);
  click(
    await findFastControl(
      "button",
      "Keep panel open when switching chats or pages",
    ),
  );
  click(await findFastControl("tab", "Page 12"));
  await admission(12, "Page 12");
  await openWorkspaceChannels();
  await waitFor(() => {
    return expect(location.pathname).toBe("/works");
  });
  await backToChat();
  await findFastControl("button", /Open .*browser/i);
  await waitFor(() => {
    expectAdmission(12, "Page 12");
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
  await admission(13, "Page 12");
  cdp.event("BrowserUse.activeTargetChanged", { targetId: target.targetId });
  await admission(13, "Example");
  expect(screen.getByLabelText("Address")).toHaveValue(target.url);
});
