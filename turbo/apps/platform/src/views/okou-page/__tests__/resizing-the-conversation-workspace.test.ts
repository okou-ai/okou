import { serveArtifactDirectory } from "../../../mocks/artifact-snapshot.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import {
  artifact,
  findArtifactAction,
} from "../../artifacts-page/__tests__/artifact-catalog-test-helpers.ts";
import { fileArtifactDetail } from "./chat-navigation-artifact-test-helpers.ts";
import { cleanup, fireEvent, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect, vi } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { installPlatformLifecycle } from "../../../test/platform-lifecycle.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  findNamedMenuItem,
  mockAttachmentChat,
  ATTACHMENT_THREAD_ID,
} from "./chat-attachment-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
const context = testContext(),
  pointerId = 21;

async function workspace(width: number, workspaceMode = false) {
  const runtime = createTestRuntime(context, {
    preserveStorageOnDispose: true,
  });
  installPlatformLifecycle(runtime.signal);
  mockAttachmentChat(runtime);
  runtime.mocks.browser.matchMedia((q) => {
    return q.includes("min-width");
  });
  await setupPage({
    context: runtime,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: workspaceMode },
  });
  const user = userEvent.setup({ delay: null });
  async function openPanel(action: string) {
    await user.click(await findFastControl("button", "More actions"));
    const menu = await screen.findByRole("menu");
    await user.click(await findNamedMenuItem(action, menu));
  }
  await openPanel("Open browser");
  const panel = await screen.findByRole("separator", {
      name: "Resize sidebar",
    }),
    list = await screen.findByRole("separator", { name: "Resize chat list" });
  vi.spyOn(panel.parentElement!, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, width, 900),
  );
  const frame = panel.closest<HTMLElement>(
    '[style*="--chat-thread-sidebar-width"]',
  )!;
  return {
    panel,
    list,
    user,
    openPanel,
    share: () => {
      return frame.style.getPropertyValue("--chat-thread-sidebar-width");
    },
    unload: () => {
      cleanup();
      vi.mocked(history.replaceState).mockRestore();
      runtime.dispose();
    },
  };
}
function capture(el: HTMLElement) {
  let owned: number | null = null;
  Object.defineProperties(el, {
    setPointerCapture: {
      configurable: true,
      value: (id: number) => {
        owned = id;
      },
    },
    hasPointerCapture: {
      configurable: true,
      value: (id: number) => {
        return owned === id;
      },
    },
    releasePointerCapture: {
      configurable: true,
      value: () => {
        owned = null;
      },
    },
  });
}
function pointer(
  el: HTMLElement,
  kind: "pointerdown" | "pointerup" | "pointermove" | "pointercancel",
  clientX: number,
) {
  fireEvent(
    el,
    new PointerEvent(kind, {
      bubbles: true,
      cancelable: true,
      pointerId,
      isPrimary: true,
      pointerType: "mouse",
      button: 0,
      buttons: kind === "pointerup" || kind === "pointercancel" ? 0 : 1,
      clientX,
    }),
  );
}
const overlay = () => {
    return document.querySelector("[data-chat-thread-sidebar-resize-mask]");
  },
  listOverlay = () => {
    return document.querySelector("[data-chat-list-resize-mask]");
  };
test("unified-chat-workspace-001 Keyboard changes the visible workspace divider width and Enter restores its default share", async () => {
  const { panel, user, share } = await workspace(1440);
  expect(share()).toContain("55%");
  panel.focus();
  await user.keyboard("{ArrowLeft}");
  await waitFor(() => {
    return expect(share()).toContain("808px");
  });
  await user.keyboard("{End}");
  await waitFor(() => {
    return expect(share()).toContain("1020px");
  });
  await user.keyboard("{Enter}");
  await waitFor(() => {
    return expect(share()).toContain("55%");
  });
});
test("unified-chat-workspace-002 Switching panels preserves the default and dragged widths until double-click resets the divider", async () => {
  const { panel, user, openPanel, share } = await workspace(1440);
  expect(share()).toContain("55%");
  await openPanel("Automations");
  await screen.findByRole("complementary", { name: "Automations" });
  expect(share()).toContain("55%");

  capture(panel);
  pointer(panel, "pointerdown", 648);
  pointer(panel, "pointermove", 900);
  pointer(panel, "pointerup", 900);
  await waitFor(() => {
    expect(share()).toContain("540px");
  });

  await openPanel("Open browser");
  await screen.findByRole("complementary", { name: "Cloud browser" });
  expect(share()).toContain("540px");
  await user.dblClick(panel);
  await waitFor(() => {
    return expect(share()).toContain("55%");
  });
});
test("unified-chat-workspace-003 The conversation list folds at its minimum and reopens only after the return threshold", async () => {
  const { panel, list } = await workspace(1000);
  expect(list).toHaveAttribute("aria-valuenow", "300");
  capture(panel);
  pointer(panel, "pointerdown", 450);
  expect(panel.hasPointerCapture(pointerId)).toBeTruthy();
  expect(overlay()).toBeInTheDocument();
  for (const [x, shown] of [
    [380, 260],
    [360, 240],
    [359, 0],
    [374, 0],
    [375, 0],
    [376, 256],
    [385, 265],
  ] as const) {
    pointer(panel, "pointermove", x);
    await waitFor(() => {
      return expect(list).toHaveAttribute("aria-valuenow", String(shown));
    });
  }
  pointer(panel, "pointerup", 385);
  expect(overlay()).toBeNull();
  expect(panel.hasPointerCapture(pointerId)).toBeFalsy();
});
test("unified-chat-workspace-005 Reopening a folded chat list after reload restores both pointer-release widths and preserves the grab offset", async () => {
  const first = await workspace(1440);
  expect(first.share()).toContain("55%");
  expect(first.list).toHaveAttribute("aria-valuenow", "300");
  capture(first.list);
  capture(first.panel);
  pointer(first.list, "pointerdown", 307);
  pointer(first.list, "pointermove", 341);
  await waitFor(() => {
    return expect(first.list).toHaveAttribute("aria-valuenow", "334");
  });
  pointer(first.list, "pointerup", 355);
  await waitFor(() => {
    return expect(first.list).toHaveAttribute("aria-valuenow", "348");
  });
  pointer(first.panel, "pointerdown", 660);
  pointer(first.panel, "pointermove", 864);
  pointer(first.panel, "pointerup", 808);
  await waitFor(() => {
    return expect(first.share()).toContain("632px");
  });
  await first.user.click(await findFastControl("button", "Hide chat list"));
  await waitFor(() => {
    return expect(first.list).toHaveAttribute("aria-valuenow", "0");
  });
  first.unload();
  const next = await workspace(1440);
  expect(next.list).toHaveAttribute("aria-valuenow", "0");
  await next.user.click(await findFastControl("button", "Show chat list"));
  await waitFor(() => {
    return expect(next.list).toHaveAttribute("aria-valuenow", "348");
  });
  expect(next.share()).toContain("632px");
});
test("unified-chat-workspace-006 Cancellation and window blur release both dividers and preserve their last visible widths across reload", async () => {
  const first = await workspace(1440);
  expect(first.share()).toContain("55%");
  expect(first.list).toHaveAttribute("aria-valuenow", "300");
  capture(first.list);
  capture(first.panel);
  pointer(first.list, "pointerdown", 310);
  expect(first.list.hasPointerCapture(pointerId)).toBeTruthy();
  expect(listOverlay()).toBeInTheDocument();
  pointer(first.list, "pointermove", 350);
  pointer(first.list, "pointercancel", 420);
  expect(first.list.hasPointerCapture(pointerId)).toBeFalsy();
  expect(listOverlay()).toBeNull();
  pointer(first.list, "pointermove", 440);
  await waitFor(() => {
    return expect(first.list).toHaveAttribute("aria-valuenow", "340");
  });
  pointer(first.panel, "pointerdown", 790);
  expect(first.panel.hasPointerCapture(pointerId)).toBeTruthy();
  expect(overlay()).toBeInTheDocument();
  pointer(first.panel, "pointermove", 840);
  fireEvent(window, new Event("blur"));
  expect(first.panel.hasPointerCapture(pointerId)).toBeFalsy();
  expect(overlay()).toBeNull();
  pointer(first.panel, "pointerup", 650);
  await waitFor(() => {
    return expect(first.share()).toContain("600px");
  });
  first.unload();
  const next = await workspace(1440);
  expect(next.list).toHaveAttribute("aria-valuenow", "340");
  expect(next.share()).toContain("600px");
});

test("Widening a catalog preview leaves the conversation list at its original width on return", async () => {
  const summary = artifact({ title: "launch-plan.zip" });
  serveArtifactDirectory(context, [summary]);
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(
      200,
      fileArtifactDetail(summary, {
        filename: summary.title,
        contentType: "application/zip",
        fileId: "a0000000-0000-4000-a000-000000000e99",
        url: "https://files.example.test/launch-plan.zip",
      }),
    );
  });
  await setupPage({ context, path: "/" });
  const list = { name: "Resize chat list" };
  const original = (await screen.findByRole("separator", list)).getAttribute(
    "aria-valuenow",
  );
  const user = userEvent.setup({ delay: null });
  await user.click(await findFastControl("link", "Artifacts"));
  await user.click(await findArtifactAction(summary.title));
  const panel = await screen.findByRole("separator", {
    name: "Resize sidebar",
  });
  expect(screen.queryByRole("separator", list)).toBeNull();
  expect(screen.queryByLabelText("Hide chat list")).toBeNull();
  vi.spyOn(panel.parentElement!, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 1200, 900),
  );
  capture(panel);
  pointer(panel, "pointerdown", 720);
  pointer(panel, "pointermove", 250);
  pointer(panel, "pointerup", 250);
  await waitFor(() => {
    expect(panel).toHaveAttribute("aria-valuenow", "780");
  });
  await user.click(await findFastControl("link", "Okou"));
  await expect(screen.findByRole("separator", list)).resolves.toHaveAttribute(
    "aria-valuenow",
    original,
  );
});

test.each([
  { x: 392, width: "260" },
  { x: 371, width: "0" },
])(
  "Navigation cancels a held sidebar resize with a $width px chat list even when the panel stays open",
  async ({ x, width }) => {
    const { panel, list, user } = await workspace(1000, true);
    const column = screen
      .getByTestId("chat-list-column")
      .closest<HTMLElement>('[data-sidebar-layout-owner="chat-list"]')!;
    vi.spyOn(column, "getBoundingClientRect").mockReturnValue(
      new DOMRect(0, 0, 288, 900),
    );
    capture(panel);
    pointer(panel, "pointerdown", 450);
    pointer(panel, "pointermove", x);
    await waitFor(() => {
      expect(list).toHaveAttribute("aria-valuenow", width);
    });
    expect(panel.hasPointerCapture(pointerId)).toBeTruthy();

    fireEvent.keyDown(document, {
      key: "O",
      code: "KeyO",
      ctrlKey: true,
      shiftKey: true,
    });
    await waitFor(() => {
      expect(location.pathname).toBe("/");
    });
    expect(overlay()).toBeNull();
    expect(panel.hasPointerCapture(pointerId)).toBeFalsy();
    const retained = await screen.findByRole("separator", {
      name: "Resize sidebar",
    });
    expect(retained).not.toHaveAttribute("aria-valuenow");
    pointer(panel, "pointerup", 825);
    retained.focus();
    await user.keyboard("{Home}");
    await waitFor(() => {
      expect(retained).toHaveAttribute("aria-valuenow", "400");
    });

    const restored = await screen.findByRole("separator", {
      name: "Resize chat list",
    });
    expect(restored).toHaveAttribute("aria-valuenow", "288");
  },
);

test("A remounted chat list ignores releases from the previous page during its next drag", async () => {
  const { list } = await workspace(1440);
  const workflows = await findFastControl("link", "Workflows");
  capture(list);
  pointer(list, "pointerdown", 300);
  pointer(list, "pointermove", 357);
  await waitFor(() => {
    expect(list).toHaveAttribute("aria-valuenow", "357");
  });
  click(workflows);
  await screen.findByRole("heading", { name: "Workflows" });
  expect(list.hasPointerCapture(pointerId)).toBeFalsy();
  expect(listOverlay()).toBeNull();

  click(await findFastControl("link", "Okou"));
  const next = await screen.findByRole("separator", {
    name: "Resize chat list",
  });
  expect(next).toHaveAttribute("aria-valuenow", "300");
  capture(next);
  pointer(next, "pointerdown", 300);
  pointer(list, "pointerup", 402);
  expect(next.hasPointerCapture(pointerId)).toBeTruthy();
  expect(listOverlay()).toBeInTheDocument();
  pointer(next, "pointerup", 338);
  await waitFor(() => {
    expect(next).toHaveAttribute("aria-valuenow", "338");
  });
  expect(listOverlay()).toBeNull();
});

test("Dragging the workspace divider near 50% snaps with hysteresis and persists a ratio across sidebar toggles and reload", async () => {
  const first = await workspace(1440, true);
  expect(first.share()).toContain("45.5%");
  capture(first.panel);

  // Move just outside the 10px enter zone (half = 720 -> desired = 708, delta = 12px): stays free px.
  pointer(first.panel, "pointerdown", 780);
  pointer(first.panel, "pointermove", 732);
  await waitFor(() => {
    expect(first.share()).toContain("708px");
  });
  expect(first.panel).not.toHaveAttribute("data-snapped");

  // Move within 10px of 50% (desired = 711, delta = 9px): snaps to 50%.
  pointer(first.panel, "pointermove", 729);
  await waitFor(() => {
    expect(first.share()).toContain("50%");
  });
  expect(first.panel).toHaveAttribute("data-snapped");
  expect(first.panel).toHaveAttribute("aria-valuetext", "50%");

  // Pull back to 15px off center (desired = 705): hysteresis holds 50% until > 18px.
  pointer(first.panel, "pointermove", 735);
  expect(first.share()).toContain("50%");
  expect(first.panel).toHaveAttribute("data-snapped");

  // Pull past 18px (desired = 700, delta = 20px): breaks free to fixed px.
  pointer(first.panel, "pointermove", 740);
  await waitFor(() => {
    expect(first.share()).toContain("700px");
  });
  expect(first.panel).not.toHaveAttribute("data-snapped");

  // Return into the 50% detent and release: persists the 50% ratio.
  pointer(first.panel, "pointermove", 722);
  pointer(first.panel, "pointerup", 722);
  await waitFor(() => {
    expect(first.share()).toContain("50%");
  });
  expect(first.panel).not.toHaveAttribute("data-snapped");
  expect(first.panel).not.toHaveAttribute("aria-valuenow");
  expect(first.panel).toHaveAttribute("aria-valuetext", "50%");

  // Toggling the left sidebar and reloading keeps the 50% ratio intact.
  await first.user.click(await findFastControl("button", "Hide sidebar"));
  await waitFor(() => {
    expect(first.list).toHaveAttribute("aria-valuenow", "0");
  });
  expect(first.share()).toContain("50%");
  first.unload();

  const reloaded = await workspace(1440, true);
  expect(reloaded.share()).toContain("50%");
  expect(reloaded.panel).toHaveAttribute("aria-valuetext", "50%");
  await reloaded.user.click(await findFastControl("button", "Show sidebar"));
  expect(reloaded.share()).toContain("50%");

  // Keyboard stepping from a stored 50% ratio starts from half the container width (720 + 16 = 736px).
  reloaded.panel.focus();
  await reloaded.user.keyboard("{ArrowLeft}");
  await waitFor(() => {
    expect(reloaded.share()).toContain("736px");
  });
  expect(reloaded.panel).toHaveAttribute("aria-valuenow", "736");
  expect(reloaded.panel).not.toHaveAttribute("aria-valuetext");
});
