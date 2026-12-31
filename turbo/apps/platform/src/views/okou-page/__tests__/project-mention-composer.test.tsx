import {
  artifactSnapshot,
  serveArtifactDirectory,
} from "../../../mocks/artifact-snapshot.ts";
import { artifact } from "../../artifacts-page/__tests__/artifact-catalog-test-helpers.ts";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ArtifactCatalogCategory } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactMentionCandidatesContract } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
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
  rankArtifacts,
}: {
  readonly rankArtifacts?: boolean;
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
    featureSwitches: {
      [FeatureSwitchKey.ArtifactMentionRanking]: rankArtifacts ?? false,
    },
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

test("a project chat offers chats and artifacts without offering the matching project", async () => {
  const pending = context.mocks.deferred<undefined>();
  const workspace = planWorkspace(952);
  context.mocks.api(artifactSyncContract.read, async ({ respond }) => {
    await pending.promise;
    return respond(
      200,
      artifactSnapshot(
        [artifact({ title: "Plan report" })],
        workspace.threads[1]!.id,
      ),
    );
  });
  const editor = await openProjectChat(workspace);
  await fill(editor, "@plan");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  expect(within(panel).getByRole("listbox").children).toHaveLength(2);
  expect(choiceTitles(panel)).toStrictEqual(["Plan A", "Team plan"]);
  pending.resolve(undefined);
  await within(panel).findByText("Plan report");
  expect(choiceTitles(panel)).toStrictEqual([
    "Plan A",
    "Plan report",
    "Team plan",
  ]);
});

test("a query with no match keeps the menu open to say so, and Escape dismisses it", async () => {
  const pending = context.mocks.deferred<undefined>();
  context.mocks.api(artifactSyncContract.read, async ({ respond }) => {
    await pending.promise;
    return respond(200, artifactSnapshot([]));
  });
  const editor = await openProjectChat(planWorkspace(953));
  await fill(editor, "@zzqx");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  expect(within(panel).getByRole("status")).toHaveTextContent("Searching...");
  pending.resolve(undefined);
  await within(panel).findByText("No results found");
  expect(choices(panel)).toHaveLength(0);
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByTestId("chat-thread-suggestion-menu")).toBeNull();
  });
  expect(editor).toHaveTextContent("@zzqx");
});

test("moving the pointer over a row selects it, so Enter takes the highlighted row", async () => {
  const workspace = planWorkspace(954);
  const chat = workspace.threads[1]!;
  const editor = await openProjectChat(workspace);
  await fill(editor, "@plan");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  await waitFor(() => {
    expect(choiceTitles(panel)).toContain("Team plan");
  });
  const rows = choices(panel);
  const chatRow = rows[choiceTitles(panel).indexOf("Team plan")]!;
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
    expect(choiceTitles(panel)).toStrictEqual(["Plan A", "Plan B", "Plan C"]);
  });
});

test("the existing mention menu shows artifact titles and keyboard selection preserves IME and the catalog identity", async () => {
  const collection = project("Launch"),
    chat = {
      ...continuityThread(949, 2, "Writing desk"),
      projectId: collection.id,
    },
    finance = {
      ...continuityThread(949, 3, "Finance review"),
      projectId: collection.id,
    },
    sales = continuityThread(949, 4, "Sales review");
  const selectedArtifactId = "1fd54e26-aef8-4f63-9fbc-850860c58106";
  const candidates = [
    {
      id: "68e0d6c8-f4fd-47d9-b136-960cb63fa15e",
      title: "Quarterly chart",
      sourceChatThread: {
        id: finance.id,
        title: finance.title ?? "",
      },
    },
    {
      id: selectedArtifactId,
      title: "Quarterly chart",
      sourceChatThread: {
        id: sales.id,
        title: sales.title ?? "",
      },
    },
  ];
  const sent = context.mocks.deferred<{
    prompt: string;
    userMessage?: UserMessageDocument;
  }>();
  mockChatLifecycle(context, {
    threadId: chat.id,
    onSendRequest(body) {
      sent.resolve(body);
    },
  });
  serveArtifactDirectory(
    context,
    candidates.map((candidate) => {
      return artifact(candidate);
    }),
  );
  const editor = await openProjectChat({
      caseId: 949,
      projects: [collection],
      chat,
      threads: [finance, sales],
    }),
    user = userEvent.setup({ delay: null });
  await fill(editor, "Review @quarterly");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  await within(panel).findAllByText("Quarterly chart");
  expect(choiceTitles(panel)).toStrictEqual([
    "Quarterly chart",
    "Quarterly chart",
  ]);
  // Same-titled artifacts are told apart by the chat each came from.
  const [financeChoice, salesChoice] = choices(panel);
  expect(financeChoice).toHaveTextContent("Finance review");
  expect(salesChoice).toHaveTextContent("Sales review");
  fireEvent.compositionStart(editor);
  fireEvent.keyDown(editor, {
    key: "Enter",
    isComposing: true,
    keyCode: 229,
  });
  expect(editor).toHaveTextContent("Review @quarterly");
  expect(sent.settled()).toBeFalsy();
  fireEvent.compositionEnd(editor);
  await user.keyboard("{ArrowDown}{Tab}");
  await waitFor(() => {
    expect(editor.querySelector("[data-artifact-mention]")).toHaveAttribute(
      "data-artifact-mention",
      selectedArtifactId,
    );
    expect(screen.queryByTestId("chat-thread-suggestion-menu")).toBeNull();
    expect(editor).toHaveFocus();
  });
  await user.keyboard("after");
  expect(editor).toHaveTextContent("Review Quarterly chart after");
  click(await findEnabledButton("Send"));
  expect((await sent.promise).userMessage?.parts).toContainEqual({
    type: "artifact",
    artifactId: selectedArtifactId,
    titleSnapshot: "Quarterly chart",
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
    expect(choiceTitles(panel)).toStrictEqual([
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

test("artifact suggestions wait for the first personal directory and use visible chats", async () => {
  const pending = context.mocks.deferred<undefined>();
  const workspace = planWorkspace(956);
  const legacy: unknown[] = [];
  context.mocks.api(
    artifactMentionCandidatesContract.search,
    ({ query, respond }) => {
      legacy.push(query);
      return respond(200, { artifacts: [] });
    },
  );
  context.mocks.api(artifactSyncContract.read, async ({ query, respond }) => {
    await pending.promise;
    const photo = {
      id: crypto.randomUUID(),
      title: "Plan photo",
      kind: "image" as const,
      thumbnail: null,
      createdAt: "2026-01-01T00:00:00.000Z",
      updatedAt: "2026-01-01T00:00:00.000Z",
    };
    return respond(200, {
      userId: "user_3EWY21Oe3f15kfs3yYmbGgDb3NV",
      orgId: "chat-list-org-1156",
      throughSeq: 2,
      more: false,
      reset: query.since === undefined,
      upserts:
        query.since === undefined
          ? [
              { artifact: photo, threadId: workspace.threads[1]!.id },
              {
                artifact: {
                  ...photo,
                  id: crypto.randomUUID(),
                  title: "Plan detached",
                },
                threadId: null,
              },
            ]
          : [],
      deletes: [],
    });
  });
  const editor = await openProjectChat(workspace);
  await fill(editor, "@plan");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  await within(panel).findByText("Plan A");
  pending.resolve(undefined);
  await within(panel).findByText("Plan photo");
  expect(choiceTitles(panel)).toStrictEqual([
    "Plan A",
    "Plan photo",
    "Team plan",
  ]);
  expect(legacy).toHaveLength(0);
});

test.each([false, true])(
  "local artifact mentions respect ranking=%s before taking three results",
  async (rankArtifacts) => {
    const workspace = planWorkspace(957);
    const current = workspace.chat;
    const related = { ...workspace.threads[0]!, projectId: current.projectId };
    const other = workspace.threads[1]!;
    function row(
      chat: ChatThreadSnapshotProjection,
      title: string,
      category: ArtifactCatalogCategory,
      day: number,
      updated = day,
    ) {
      return artifact({
        id: crypto.randomUUID(),
        title,
        category,
        sourceChatThread: { id: chat.id, title: chat.title ?? "" },
        createdAt: new Date(Date.UTC(2026, 0, day)).toISOString(),
        updatedAt: new Date(Date.UTC(2026, 0, updated)).toISOString(),
      });
    }
    serveArtifactDirectory(context, [
      row(current, "Weekly brief.md", "document", 1, 6),
      row(current, "Weekly notes.pdf", "document", 2),
      row(related, "Weekly budget.xlsx", "spreadsheet", 3),
      row(other, "Weekly slides.pptx", "presentation", 4),
      row(other, "Brief site", "website", 5),
      row(current, "Weekly chart.png", "image", 7),
      row(current, "Weekly audio.mp3", "audio", 8),
      row(current, "Weekly demo.mp4", "video", 9),
    ]);
    const editor = await openProjectChat({
      ...workspace,
      threads: [related, other],
      rankArtifacts,
    });
    async function expectSuggestions(keyword: string, titles: string[]) {
      await fill(editor, "@" + keyword);
      const panel = await screen.findByTestId("chat-thread-suggestion-menu");
      await waitFor(() => {
        expect(choiceTitles(panel)).toStrictEqual(titles);
      });
    }
    const topThree = rankArtifacts
      ? ["Weekly brief.md", "Weekly notes.pdf", "Weekly budget.xlsx"]
      : ["Weekly demo.mp4", "Weekly audio.mp3", "Weekly chart.png"];
    await expectSuggestions("", [
      "Plan A",
      "Team plan",
      "Writing desk",
      ...topThree,
    ]);
    await expectSuggestions("weekly", topThree);
    await expectSuggestions("BRIEF", ["Brief site", "Weekly brief.md"]);
    await expectSuggestions("slides", ["Weekly slides.pptx"]);
    await userEvent.setup({ delay: null }).keyboard("{Enter}");
    expect(editor).toHaveTextContent("Weekly slides.pptx");
  },
);
