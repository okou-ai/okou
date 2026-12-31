import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import {
  click,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { defaultPreferences } from "../../../mocks/handlers/api-user-preferences.ts";
import { project } from "./project-editor-fixtures.ts";
import { installContinuityWorkspace } from "./chat-continuity-test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import sidebarStyles from "./project-row-fixture.css?inline";

const context = testContext();

function mainLinks() {
  return queryAllByRoleFast(
    "link",
    screen.getByLabelText("Chat threads"),
  ).filter((item): item is HTMLAnchorElement => {
    return (
      item instanceof HTMLAnchorElement && item.pathname.startsWith("/chats/")
    );
  });
}

const planning = chatListThread(1, "Planning");
const launch = chatListThread(2, "Launch notes");
const support = chatListThread(3, "Support");
const hiring = chatListThread(4, "Hiring");
const roadmap = chatListThread(5, "Roadmap");

function showRecents(...recentThreadIds: string[]) {
  context.mocks.api(chatThreadsContract.indicators, ({ query, respond }) => {
    return respond(200, {
      threads: {},
      unreadAt: {},
      recentThreadIds:
        query.includeRecents === "true" ? recentThreadIds : undefined,
    });
  });
}

async function visitWorkspace(enabled: boolean) {
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 291,
    threads: [roadmap, hiring, support, launch, planning],
  });
  showRecents(launch.id, planning.id, hiring.id, support.id);
  await setupPage({
    context,
    ...pageOptions,
    path: "/chats/" + planning.id,
    featureSwitches: { [FeatureSwitchKey.ThreadRecents]: enabled },
  });
  await waitFor(() => {
    expect(mainLinks()).toHaveLength(5);
  });
}

function recentOrder(panel: HTMLElement) {
  return queryAllByRoleFast("link", panel).map((item) => {
    return item.getAttribute("href");
  });
}

test("thread-recents-001 The regular chat list has no Recents panel when the beta is off", async () => {
  await visitWorkspace(false);
  expect(screen.queryByRole("region", { name: "Recents" })).toBeNull();
});

test("thread-recents-002 Recents keeps its order on open and moves a newly finished chat to the top", async () => {
  context.mocks.data.userPreferences({ threadRecentsCollapsed: false });
  await visitWorkspace(true);
  const panel = screen.getByRole("region", { name: "Recents" });
  const previous = await findFastControl("link", /Launch notes/u, panel);
  const initial = [
    "/chats/" + launch.id,
    "/chats/" + planning.id,
    "/chats/" + hiring.id,
  ];
  expect(recentOrder(panel)).toStrictEqual(initial);
  previous.focus();
  fireEvent.keyDown(previous, { key: "ArrowDown" });
  expect(previous).toHaveFocus();
  click(previous);
  await waitFor(() => {
    expect(previous).toHaveAttribute("aria-current", "page");
  });
  expect(location.pathname).toBe("/chats/" + launch.id);
  expect(recentOrder(panel)).toStrictEqual(initial);

  showRecents(hiring.id, launch.id, planning.id, support.id);
  context.mocks.ably.trigger("chatIndicatorsChanged", {});
  await waitFor(() => {
    expect(recentOrder(panel)).toStrictEqual([
      "/chats/" + hiring.id,
      "/chats/" + launch.id,
      "/chats/" + planning.id,
    ]);
  });
  expect(mainLinks()[0]?.pathname).toBe("/chats/" + roadmap.id);
});

test("thread-recents-010 The expanded heading and chats share the same row spacing", async () => {
  context.mocks.data.userPreferences({ threadRecentsCollapsed: false });
  await visitWorkspace(true);
  const panel = screen.getByRole("region", { name: "Recents" });
  const header = await findFastControl("button", "Recents", panel);
  await findFastControl("link", /Launch notes/u, panel);
  const sheet = document.createElement("style");
  sheet.textContent = sidebarStyles;
  document.head.append(sheet);
  try {
    for (const stack of [
      header.parentElement!,
      within(panel).getByRole("list"),
    ]) {
      const style = getComputedStyle(stack);
      expect(style.display).toBe("flex");
      expect(style.flexDirection).toBe("column");
      expect(style.gap).toBe("0.25rem");
    }
  } finally {
    sheet.remove();
  }
});

function resizeHandle(panel: HTMLElement) {
  const seam = within(panel).getByRole("separator", { name: "Resize recents" });
  Object.defineProperties(seam, {
    setPointerCapture: { value: vi.fn<(pointerId: number) => void>() },
    hasPointerCapture: {
      value: () => {
        return false;
      },
    },
  });
  return seam;
}

function savedPreferences() {
  const prefs = {
    ...defaultPreferences(),
    timezone: "UTC",
    locale: "en-US" as const,
  };
  context.mocks.api(userPreferencesContract.get, ({ respond }) => {
    return respond(200, prefs);
  });
  return prefs;
}

test("thread-recents-003 Recents starts folded and saves resizing, folding and double-click reset", async () => {
  const prefs = savedPreferences();
  context.mocks.api(userPreferencesContract.update, ({ body, respond }) => {
    Object.assign(prefs, body);
    return respond(200, prefs);
  });
  await visitWorkspace(true);
  const panel = screen.getByRole("region", { name: "Recents" });
  const header = await findFastControl("button", "Recents", panel);
  const seam = resizeHandle(panel);
  expect(header).toHaveAttribute("aria-expanded", "false");
  expect(seam).toHaveAttribute("aria-valuenow", "0");
  expect(recentOrder(panel)).toHaveLength(0);
  click(header);
  await findFastControl("link", /Hiring/u, panel);
  expect(recentOrder(panel)).toHaveLength(3);
  await waitFor(() => {
    expect(prefs).toMatchObject({ threadRecentsCollapsed: false });
  });
  fireEvent.pointerDown(seam, { button: 0, pointerId: 12, clientY: 520 });
  fireEvent.pointerUp(seam, { pointerId: 12, clientY: 484 });
  expect(queryAllByRoleFast("link", panel)).toHaveLength(4);
  await waitFor(() => {
    expect(prefs.threadRecentsExpandedRows).toBe(4);
  });
  click(header);
  expect(queryAllByRoleFast("link", panel)).toHaveLength(0);
  await waitFor(() => {
    expect(prefs).toMatchObject({
      threadRecentsCollapsed: true,
      threadRecentsExpandedRows: 4,
    });
  });
  click(header);
  expect(queryAllByRoleFast("link", panel)).toHaveLength(4);
  fireEvent.doubleClick(seam);
  expect(queryAllByRoleFast("link", panel)).toHaveLength(3);
  await waitFor(() => {
    expect(prefs).toMatchObject({
      threadRecentsCollapsed: false,
      threadRecentsExpandedRows: 3,
    });
  });
});

test("thread-recents-004 Collapsing Recents gives the virtual list more rows without losing its reading position", async () => {
  context.mocks.data.userPreferences({ threadRecentsCollapsed: false });
  const threads = Array.from({ length: 80 }, (_, i) => {
    return chatListThread(i + 1, "History " + (i + 1));
  });
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 292,
    threads,
  });
  await setupPage({
    context,
    ...pageOptions,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ThreadRecents]: true },
  });
  const panel = screen.getByRole("region", { name: "Recents" });
  const header = await findFastControl("button", "Recents", panel);
  expect(within(panel).getByText("No recent chats")).toBeInTheDocument();
  const viewport = screen.getByLabelText("Chat threads");
  vi.spyOn(viewport, "clientHeight", "get").mockImplementation(() => {
    return header.getAttribute("aria-expanded") === "true" ? 360 : 396;
  });
  viewport.scrollTop = 720;
  fireEvent.scroll(viewport);
  await waitFor(() => {
    expect(mainLinks()).toHaveLength(26);
  });
  click(header);
  await waitFor(() => {
    expect(mainLinks()).toHaveLength(27);
  });
  expect(viewport.scrollTop).toBe(720);
  click(header);
  await waitFor(() => {
    expect(mainLinks()).toHaveLength(26);
  });
  expect(viewport.scrollTop).toBe(720);
});

test("thread-recents-005 Recent rows omit project labels and reopen the right chat in a folded project", async () => {
  context.mocks.data.userPreferences({ threadRecentsCollapsed: false });
  const mobile = project("Mobile");
  const feedback = chatListThread(12, "Beta feedback", {
    projectId: mobile.id,
  });
  const other = chatListThread(13, "Beta feedback");
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 293,
    threads: [feedback, other, planning],
  });
  showRecents(other.id, feedback.id);
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [mobile],
      latestEventId: null,
      latestSeqId: 0,
    });
  });
  await setupPage({
    context,
    ...pageOptions,
    path: "/chats/" + planning.id,
    featureSwitches: { [FeatureSwitchKey.ThreadRecents]: true },
  });
  const folder = await findFastControl(
    "button",
    "Show or hide chats in Mobile",
  );
  expect(folder).toHaveAttribute("aria-expanded", "false");
  const panel = screen.getByRole("region", { name: "Recents" });
  await waitFor(() => {
    expect(within(panel).getAllByText("Beta feedback")).toHaveLength(2);
  });
  expect(panel).not.toHaveTextContent("Mobile");
  const recent = queryAllByRoleFast("link", panel).find((link) => {
    return link.getAttribute("href") === "/chats/" + feedback.id;
  });
  if (!recent) {
    throw new Error("Missing recent chat from the folded project");
  }
  click(recent);
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + feedback.id);
  });
  expect(folder).toHaveAttribute("aria-expanded", "false");
});

test("thread-recents-006 Recents includes archived results across chat filters", async () => {
  context.mocks.data.userPreferences({ threadRecentsCollapsed: false });
  const shipped = chatListThread(7, "Shipped", { archived: true });
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 294,
    threads: [shipped, planning],
  });
  showRecents(shipped.id, planning.id);
  await setupPage({
    context,
    ...pageOptions,
    path: "/chats/" + planning.id,
    featureSwitches: { [FeatureSwitchKey.ThreadRecents]: true },
  });
  const panel = screen.getByRole("region", { name: "Recents" });
  await findFastControl("link", "Shipped", panel);
  click(await findFastControl("button", "Open chat list menu"));
  click(within(await screen.findByRole("menu")).getByText("Unread"));
  await waitFor(() => {
    expect(mainLinks()).toHaveLength(0);
  });
  expect(recentOrder(panel)).toStrictEqual([
    "/chats/" + shipped.id,
    "/chats/" + planning.id,
  ]);
});

test("thread-recents-007 Double-clicking one copy opens just one inline editor", async () => {
  context.mocks.data.userPreferences({ threadRecentsCollapsed: false });
  await visitWorkspace(true);
  const panel = screen.getByRole("region", { name: "Recents" });
  const row = await findFastControl("link", "Planning", panel);
  fireEvent.doubleClick(row);
  expect(within(panel).getByDisplayValue("Planning")).toHaveFocus();
  expect(screen.getAllByDisplayValue("Planning")).toHaveLength(1);
  fireEvent.keyDown(within(panel).getByDisplayValue("Planning"), {
    key: "Escape",
  });
  expect(screen.queryByDisplayValue("Planning")).toBeNull();
});

test("thread-recents-008 Dragging to zero folds a saved two-row panel without losing its size", async () => {
  const prefs = savedPreferences();
  prefs.threadRecentsCollapsed = false;
  prefs.threadRecentsExpandedRows = 2;
  const folded = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const reopened = context.mocks.deferred<void>();
  context.mocks.api(
    userPreferencesContract.update,
    async ({ body, respond }) => {
      if (body.threadRecentsCollapsed) {
        folded.resolve();
        await release.promise;
      }
      Object.assign(prefs, body);
      if (body.threadRecentsCollapsed === false) {
        reopened.resolve();
      }
      return respond(200, prefs);
    },
  );
  await visitWorkspace(true);
  const panel = screen.getByRole("region", { name: "Recents" });
  const header = await findFastControl("button", "Recents", panel);
  const seam = resizeHandle(panel);
  await waitFor(() => {
    expect(recentOrder(panel)).toHaveLength(2);
  });
  fireEvent.pointerDown(seam, { button: 0, pointerId: 13, clientY: 520 });
  fireEvent.pointerUp(seam, { pointerId: 13, clientY: 592 });
  expect(header).toHaveAttribute("aria-expanded", "false");
  expect(seam).toHaveAttribute("aria-valuenow", "0");
  expect(recentOrder(panel)).toHaveLength(0);
  await folded.promise;
  click(header);
  expect(recentOrder(panel)).toHaveLength(2);
  release.resolve();
  await reopened.promise;
  expect(prefs).toMatchObject({
    threadRecentsCollapsed: false,
    threadRecentsExpandedRows: 2,
  });
});

test("thread-recents-009 Reopening a saved folded panel retains room for a fifth chat", async () => {
  context.mocks.data.userPreferences({
    threadRecentsCollapsed: true,
    threadRecentsExpandedRows: 5,
  });
  await visitWorkspace(true);
  const panel = screen.getByRole("region", { name: "Recents" });
  const header = await findFastControl("button", "Recents", panel);
  expect(header).toHaveAttribute("aria-expanded", "false");
  click(header);
  await waitFor(() => {
    expect(recentOrder(panel)).toHaveLength(4);
  });
  showRecents(roadmap.id, launch.id, planning.id, hiring.id, support.id);
  context.mocks.ably.trigger("chatIndicatorsChanged", {});
  await waitFor(() => {
    expect(recentOrder(panel)).toHaveLength(5);
  });
});
