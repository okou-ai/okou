import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import {
  click,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { project } from "./project-editor-fixtures.ts";
import { installContinuityWorkspace } from "./chat-continuity-test-helpers.ts";
import {
  chatListThread,
  sidebarThreadLinks,
} from "./chat-list-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";

const context = testContext();
const planning = chatListThread(1, "Planning");
const launch = chatListThread(2, "Launch notes");
const support = chatListThread(3, "Support");
const hiring = chatListThread(4, "Hiring");
const roadmap = chatListThread(5, "Roadmap");

async function visitWorkspace(enabled: boolean) {
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 291,
    threads: [roadmap, hiring, support, launch, planning],
  });
  await setupPage({
    context,
    ...pageOptions,
    path: "/chats/" + planning.id,
    featureSwitches: { [FeatureSwitchKey.ThreadRecents]: enabled },
  });
  await waitFor(() => {
    expect(sidebarThreadLinks()).toHaveLength(5);
  });
}

function mainOrder() {
  return sidebarThreadLinks().map((link) => {
    return link.pathname;
  });
}

async function openFromList(thread: typeof planning) {
  const link = sidebarThreadLinks().find((item) => {
    return item.pathname === "/chats/" + thread.id;
  });
  if (!link) {
    throw new Error("Missing chat " + thread.title);
  }
  click(link);
  await waitFor(() => {
    expect(location.pathname).toBe(link.pathname);
  });
}

test("thread-recents-001 The regular chat list has no Recents panel when the beta is off", async () => {
  await visitWorkspace(false);
  expect(screen.queryByRole("region", { name: "Recents" })).toBeNull();
});

test("thread-recents-002 Returning to a recent chat excludes the current chat and leaves the main list in place", async () => {
  await visitWorkspace(true);
  const panel = screen.getByRole("region", { name: "Recents" });
  const original = mainOrder();
  expect(within(panel).getByText("No recently opened chats")).toBeVisible();
  await openFromList(launch);
  await findFastControl("link", /Planning/u, panel);
  await openFromList(support);
  const previous = await findFastControl("link", /Launch notes/u, panel);
  expect(queryAllByRoleFast("link", panel)[0]).toBe(previous);
  previous.focus();
  fireEvent.keyDown(previous, { key: "ArrowDown" });
  expect(previous).toHaveFocus();
  expect(location.pathname).toBe("/chats/" + support.id);
  click(previous);
  await findFastControl("link", /Support/u, panel);
  expect(location.pathname).toBe("/chats/" + launch.id);
  expect(queryFastControl("link", /Launch notes/u, panel)).toBeNull();
  expect(queryAllByRoleFast("link", panel)).toHaveLength(2);
  expect(mainOrder()).toStrictEqual(original);
});

test("thread-recents-003 The divider reveals whole recent rows and restores the default after a double click", async () => {
  await visitWorkspace(true);
  const panel = screen.getByRole("region", { name: "Recents" });
  for (const thread of [launch, support, hiring, roadmap]) {
    await openFromList(thread);
  }
  await findFastControl("link", /Hiring/u, panel);
  expect(queryAllByRoleFast("link", panel)).toHaveLength(3);
  const seam = within(panel).getByRole("separator", { name: "Resize recents" });
  Object.defineProperties(seam, {
    setPointerCapture: { value: vi.fn<(pointerId: number) => void>() },
    hasPointerCapture: {
      value: () => {
        return false;
      },
    },
  });
  fireEvent.pointerDown(seam, { button: 0, pointerId: 12, clientY: 520 });
  fireEvent.pointerUp(seam, { pointerId: 12, clientY: 488 });
  expect(queryAllByRoleFast("link", panel)).toHaveLength(4);
  const header = await findFastControl("button", "Recents", panel);
  click(header);
  expect(queryAllByRoleFast("link", panel)).toHaveLength(0);
  click(header);
  expect(queryAllByRoleFast("link", panel)).toHaveLength(4);
  fireEvent.doubleClick(seam);
  expect(queryAllByRoleFast("link", panel)).toHaveLength(3);
});

test("thread-recents-004 Collapsing Recents gives the virtual list more rows without losing its reading position", async () => {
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
  const viewport = screen.getByLabelText("Chat threads");
  vi.spyOn(viewport, "clientHeight", "get").mockImplementation(() => {
    return header.getAttribute("aria-expanded") === "true" ? 360 : 392;
  });
  viewport.scrollTop = 720;
  fireEvent.scroll(viewport);
  await waitFor(() => {
    expect(sidebarThreadLinks()).toHaveLength(26);
  });
  click(header);
  await waitFor(() => {
    expect(sidebarThreadLinks()).toHaveLength(27);
  });
  expect(viewport.scrollTop).toBe(720);
  click(header);
  await waitFor(() => {
    expect(sidebarThreadLinks()).toHaveLength(26);
  });
  expect(viewport.scrollTop).toBe(720);
});

test("thread-recents-005 A project label identifies a matching title and reopening it respects the folded project", async () => {
  const mobile = project("Mobile");
  const feedback = chatListThread(12, "Beta feedback", {
    projectId: mobile.id,
  });
  const other = chatListThread(13, "Beta feedback");
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 293,
    threads: [feedback, other, planning],
  });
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
    path: "/chats/" + feedback.id,
    featureSwitches: { [FeatureSwitchKey.ThreadRecents]: true },
  });
  const folder = await findFastControl(
    "button",
    "Show or hide chats in Mobile",
  );
  await waitFor(() => {
    expect(folder).toHaveAttribute("aria-expanded", "true");
  });
  click(folder);
  await openFromList(other);
  await openFromList(planning);
  const panel = screen.getByRole("region", { name: "Recents" });
  await waitFor(() => {
    expect(within(panel).getAllByText("Beta feedback")).toHaveLength(2);
  });
  click(await findFastControl("link", /Mobile/u, panel));
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + feedback.id);
  });
  expect(folder).toHaveAttribute("aria-expanded", "false");
});
