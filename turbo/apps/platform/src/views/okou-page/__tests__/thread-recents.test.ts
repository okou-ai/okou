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
import { chatListThread } from "./chat-list-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";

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
    expect(mainLinks()).toHaveLength(5);
  });
}

function mainOrder() {
  return mainLinks().map((link) => {
    return link.pathname;
  });
}

async function openFromList(thread: typeof planning) {
  const link = mainLinks().find((item) => {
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

test("a full Recents store does not prevent opening a chat or recording later visits", async () => {
  const storage = new Storage();
  vi.spyOn(window, "localStorage", "get").mockReturnValue(storage);
  const write = storage.setItem.bind(storage);
  const rejected = context.mocks.deferred<void>();
  vi.spyOn(storage, "setItem").mockImplementation((key, value) => {
    if (key.startsWith("okou_thread-recents:") && !rejected.settled()) {
      rejected.resolve();
      throw new DOMException("Storage is full", "QuotaExceededError");
    }
    write(key, value);
  });
  await visitWorkspace(true);
  expect(rejected.settled()).toBeTruthy();
  const panel = screen.getByRole("region", { name: "Recents" });
  await openFromList(launch);
  await openFromList(support);
  await expect(
    findFastControl("link", /Launch notes/u, panel),
  ).resolves.toBeInTheDocument();
});

test("thread-recents-002 Returning to a recent chat excludes the current chat and leaves the main list in place", async () => {
  await visitWorkspace(true);
  const panel = screen.getByRole("region", { name: "Recents" });
  const original = mainOrder();
  expect(
    within(panel).getByText("No recently opened chats"),
  ).toBeInTheDocument();
  await openFromList(launch);
  await findFastControl("link", /Planning/u, panel);
  await openFromList(support);
  const previous = await findFastControl("link", /Launch notes/u, panel);
  expect(queryAllByRoleFast("link", panel)[0]).toHaveAttribute(
    "href",
    "/chats/" + launch.id,
  );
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
  fireEvent.pointerUp(seam, { pointerId: 12, clientY: 484 });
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

async function filterChats(name: string) {
  click(await findFastControl("button", "Open chat list menu"));
  const menu = await screen.findByRole("menu");
  click(within(menu).getByText(name));
}

test("thread-recents-006 Filters can switch the main chat without changing recent rows or dropping archived chats", async () => {
  const quiet = chatListThread(6, "Quiet task", { muted: true });
  const shipped = chatListThread(7, "Shipped", { archived: true });
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 294,
    threads: [shipped, quiet, planning, launch],
  });
  await setupPage({
    context,
    ...pageOptions,
    path: "/chats/" + shipped.id,
    featureSwitches: { [FeatureSwitchKey.ThreadRecents]: true },
  });
  const panel = screen.getByRole("region", { name: "Recents" });
  await findFastControl(
    "link",
    /Quiet task/u,
    screen.getByLabelText("Chat threads"),
  );
  await openFromList(quiet);
  await findFastControl("link", "Shipped", panel);
  await openFromList(planning);
  const muted = await findFastControl("link", /Quiet task Muted/u, panel);
  const links = () => {
    return queryAllByRoleFast("link", panel).map((item) => {
      return item.getAttribute("href");
    });
  };
  const initial = ["/chats/" + quiet.id, "/chats/" + shipped.id];
  expect(links()).toStrictEqual(initial);
  expect(muted).toHaveAccessibleName("Quiet task Muted");
  expect(
    within(panel).getByTestId("chat-thread-state-indicator"),
  ).toBeInTheDocument();
  expect(within(panel).getAllByTestId("chat-thread-menu-trigger")).toHaveLength(
    2,
  );
  await filterChats("Muted");
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + quiet.id);
    expect(mainOrder()).toStrictEqual(["/chats/" + quiet.id]);
    expect(muted).toHaveAttribute("aria-current", "page");
  });
  expect(links()).toStrictEqual(initial);
  await filterChats("Unread");
  await waitFor(() => {
    expect(mainOrder()).toHaveLength(0);
  });
  expect(links()).toStrictEqual(initial);
  await filterChats("All");
  await waitFor(() => {
    expect(mainOrder()).toHaveLength(4);
  });
  expect(links()).toStrictEqual(initial);
  await filterChats("Unarchived");
  await waitFor(() => {
    expect(mainOrder()).toHaveLength(3);
  });
  expect(links()).toStrictEqual(initial);
});

test("thread-recents-007 Double-clicking one copy opens just one inline editor", async () => {
  await visitWorkspace(true);
  await openFromList(launch);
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
