import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";

import type {
  ChatThreadSnapshotProjection,
  UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  projectsContract,
  type Project,
} from "@okouai/api-contracts/contracts/projects";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { findEnabledButton } from "./chat-run-test-fixtures.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { project } from "./project-editor-fixtures.ts";

const context = testContext();

async function openProjectChat({
  caseId,
  projects,
  chat,
  threads,
}: {
  readonly caseId: number;
  readonly projects: readonly Project[];
  readonly chat: ChatThreadSnapshotProjection & { readonly projectId: string };
  readonly threads: readonly ChatThreadSnapshotProjection[];
}) {
  const workspace = installContinuityWorkspace(context, {
    caseId,
    threads: [chat, ...threads],
  });
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [...projects],
      latestEventId: null,
      latestSeqId: 1,
    });
  });
  await setupPage({
    context,
    path: "/chats/" + chat.id,
    ...workspace.pageOptions,
    auth: {
      ...workspace.pageOptions.auth,
      user: {
        ...workspace.pageOptions.auth.user,
        id: "user_3EWY21Oe3f15kfs3yYmbGgDb3NV",
      },
    },
  });
  return findComposerEditor();
}

function choices(panel: HTMLElement) {
  return queryAllByRoleFast("option", panel);
}

function choiceTitles(panel: HTMLElement) {
  return choices(panel).map((choice) => {
    return choice.querySelector("span")?.textContent?.trim();
  });
}

function planWorkspace(caseId: number) {
  const launch = project("Launch");
  const chat = {
    ...continuityThread(caseId, 1, "Writing desk"),
    projectId: launch.id,
  };
  const threads = ["Plan A", "Team plan"].map((title, index) => {
    return continuityThread(caseId, 9 - index, title);
  });
  return {
    caseId,
    projects: [launch, project("Plan board")],
    chat,
    threads,
  };
}

test("a project chat offers matching projects and chats without loading an artifact directory", async () => {
  const editor = await openProjectChat(planWorkspace(952));
  await fill(editor, "@plan");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  expect(choiceTitles(panel)).toStrictEqual([
    "Plan board",
    "Plan A",
    "Team plan",
  ]);
});

test("a query with no match keeps the menu open to say so, and Escape dismisses it", async () => {
  const editor = await openProjectChat(planWorkspace(953));
  await fill(editor, "@zzqx");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  await expect(within(panel).findByRole("status")).resolves.toHaveTextContent(
    "No results found",
  );
  expect(choices(panel)).toHaveLength(0);
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByTestId("chat-thread-suggestion-menu")).toBeNull();
  });
  expect(editor).toHaveTextContent("@zzqx");
});

test("moving the pointer over a row selects it, so Enter takes the highlighted row", async () => {
  const workspace = planWorkspace(954);
  const chat = workspace.threads[0]!;
  const editor = await openProjectChat(workspace);
  await fill(editor, "@plan");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  await waitFor(() => {
    expect(choiceTitles(panel)).toContain("Plan A");
  });
  const rows = choices(panel);
  const chatRow = rows[choiceTitles(panel).indexOf("Plan A")]!;
  expect(rows[0]).toHaveAttribute("aria-selected", "true");
  fireEvent.mouseMove(chatRow);
  await waitFor(() => {
    expect(chatRow).toHaveAttribute("aria-selected", "true");
  });
  expect(
    choices(panel).filter((row) => {
      return row.getAttribute("aria-selected") === "true";
    }),
  ).toHaveLength(1);
  await userEvent.setup({ delay: null }).keyboard("{Enter}");
  await waitFor(() => {
    expect(editor.querySelector("[data-chat-thread-mention]")).toHaveAttribute(
      "data-chat-thread-mention",
      chat.id,
    );
  });
});

test("the mention menu keeps three matches per source and ranks title prefixes first", async () => {
  const launch = project("Launch");
  const chat = {
    ...continuityThread(951, 1, "Writing desk"),
    projectId: launch.id,
  };
  const threads = [
    "Floor planning",
    "Plan A",
    "Team plan",
    "Plan B",
    "Plan C",
    "Plan D",
  ].map((title, index) => {
    return continuityThread(951, 9 - index, title);
  });
  const editor = await openProjectChat({
    caseId: 951,
    projects: [launch, project("Annual plan"), project("Plan board")],
    chat,
    threads,
  });
  await fill(editor, "@plan");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  await waitFor(() => {
    expect(choiceTitles(panel)).toStrictEqual([
      "Plan board",
      "Plan A",
      "Plan B",
      "Plan C",
      "Annual plan",
    ]);
  });
});

test("shared computers rank alongside personal computers in the mention menu and send their device identity", async () => {
  const workspace = planWorkspace(957);
  const devices = [
    { displayName: "Plan shared Mac", kind: "desktop" as const },
    { displayName: "Team plan Mac", kind: "desktop" as const },
    { displayName: "Plan laptop", kind: "standalone" as const },
    { displayName: "Plan Pixel", kind: "android" as const },
    { displayName: "Plan desktop", kind: "desktop" as const },
    { displayName: "Plan fourth", kind: "desktop" as const },
  ].map(({ displayName, kind }) => {
    const id = crypto.randomUUID();
    return {
      id,
      displayName,
      sharedWithMe: displayName === "Plan shared Mac",
      accessAllowed: false,
      accessExpiresAt: null,
      connections: [
        {
          id,
          displayName,
          kind,
          lastSeenAt: null,
        },
      ],
    };
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices });
  });
  const sent = context.mocks.deferred<{ userMessage?: UserMessageDocument }>();
  mockChatLifecycle(context, {
    threadId: workspace.chat.id,
    onSendRequest(body) {
      sent.resolve(body);
    },
  });
  const editor = await openProjectChat({
    ...workspace,
    projects: [
      ...workspace.projects,
      project("Plan teams"),
      project("Plan backlog"),
    ],
  });
  await fill(editor, "Check @pLaN");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  await waitFor(() => {
    expect(choiceTitles(panel).slice(3)).toStrictEqual([
      "Plan A",
      "Plan shared Mac",
      "Plan laptop",
      "Plan Pixel",
      "Team plan",
    ]);
  });
  click(within(panel).getByText("Plan shared Mac"));
  const chip = await findFastControl("button", "Plan shared Mac", editor);
  click(chip);
  await screen.findByText("Remove reference");
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  click(await findEnabledButton("Send"));
  expect((await sent.promise).userMessage?.parts).toContainEqual({
    type: "remote_device",
    deviceId: devices[0]?.id,
    nameSnapshot: "Plan shared Mac",
  });
});
