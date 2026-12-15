import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  artifactMentionCandidatesContract,
  type ArtifactMentionCandidate,
} from "@okouai/api-contracts/contracts/artifact-mention-candidates";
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
  artifacts,
  candidatesReady,
  computers = false,
}: {
  readonly computers?: boolean;
  readonly caseId: number;
  readonly projects: readonly Project[];
  readonly chat: ChatThreadSnapshotProjection & { readonly projectId: string };
  readonly threads: readonly ChatThreadSnapshotProjection[];
  readonly artifacts: readonly ArtifactMentionCandidate[];
  /** Holds the artifact candidates response until it settles. */
  readonly candidatesReady?: Promise<void>;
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
  context.mocks.api(
    artifactMentionCandidatesContract.list,
    async ({ respond }) => {
      await candidatesReady;
      return respond(200, {
        projectId: chat.projectId,
        artifacts: [...artifacts],
        nextCursor: null,
      });
    },
  );
  await setupPage({
    context,
    path: "/chats/" + chat.id,
    ...workspace.pageOptions,
    featureSwitches: { [FeatureSwitchKey.Computers]: computers },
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

/** Each row's own title; an artifact row also names its source chat after it. */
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
  const artifacts = ["Plan deck", "Site plan"].map((title) => {
    return {
      id: crypto.randomUUID(),
      title,
      kind: "presentation" as const,
      sourceChatThread: { id: chat.id, title: chat.title },
    };
  });
  return {
    caseId,
    projects: [launch, project("Plan board")],
    chat,
    threads,
    artifacts,
  };
}

test("project and chat rows show while the Project's artifacts load, and the artifacts take the placeholder's place", async () => {
  const candidates = context.mocks.deferred<undefined>();
  const workspace = planWorkspace(952);
  const editor = await openProjectChat({
    ...workspace,
    candidatesReady: candidates.promise.then(() => {}),
  });
  await fill(editor, "@plan");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  await waitFor(() => {
    expect(choiceTitles(panel)).toStrictEqual([
      "Plan board",
      "Plan A",
      "Team plan",
    ]);
  });
  expect(
    within(panel).getByTestId("chat-thread-suggestion-loading"),
  ).toBeInTheDocument();
  candidates.resolve(undefined);
  await waitFor(() => {
    expect(choiceTitles(panel)).toStrictEqual([
      "Plan board",
      "Plan A",
      "Plan deck",
      "Team plan",
      "Site plan",
    ]);
  });
  expect(
    within(panel).queryByTestId("chat-thread-suggestion-loading"),
  ).toBeNull();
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
  const deck = workspace.artifacts[0]!;
  const editor = await openProjectChat(workspace);
  await fill(editor, "@plan");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  await waitFor(() => {
    expect(choiceTitles(panel)).toContain("Plan deck");
  });
  const rows = choices(panel);
  const deckRow = rows[choiceTitles(panel).indexOf("Plan deck")]!;
  expect(rows[0]).toHaveAttribute("aria-selected", "true");
  fireEvent.mouseMove(deckRow);
  await waitFor(() => {
    expect(deckRow).toHaveAttribute("aria-selected", "true");
  });
  expect(
    choices(panel).filter((row) => {
      return row.getAttribute("aria-selected") === "true";
    }),
  ).toHaveLength(1);
  await userEvent.setup({ delay: null }).keyboard("{Enter}");
  await waitFor(() => {
    expect(editor.querySelector("[data-artifact-mention]")).toHaveAttribute(
      "data-artifact-mention",
      deck.id,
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
  const artifacts = [
    "Quarterly plan",
    "Plan deck",
    "Site plan",
    "Budget plan",
  ].map((title) => {
    return {
      id: crypto.randomUUID(),
      title,
      kind: "presentation" as const,
      sourceChatThread: { id: chat.id, title: chat.title },
    };
  });
  const editor = await openProjectChat({
    caseId: 951,
    projects: [launch, project("Annual plan"), project("Plan board")],
    chat,
    threads,
    artifacts,
  });
  await fill(editor, "@plan");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  await waitFor(() => {
    expect(choiceTitles(panel)).toStrictEqual([
      "Plan board",
      "Plan A",
      "Plan B",
      "Plan C",
      "Plan deck",
      "Annual plan",
      "Quarterly plan",
      "Site plan",
    ]);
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
    sales = {
      ...continuityThread(949, 4, "Sales review"),
      projectId: collection.id,
    };
  const selectedArtifactId = "1fd54e26-aef8-4f63-9fbc-850860c58106";
  const candidates = [
    {
      id: "68e0d6c8-f4fd-47d9-b136-960cb63fa15e",
      title: "Quarterly chart",
      kind: "presentation" as const,
      sourceChatThread: {
        id: finance.id,
        title: finance.title,
      },
    },
    {
      id: selectedArtifactId,
      title: "Quarterly chart",
      kind: "presentation" as const,
      sourceChatThread: {
        id: sales.id,
        title: sales.title,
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
  const editor = await openProjectChat({
      caseId: 949,
      projects: [collection],
      chat,
      threads: [finance, sales],
      artifacts: candidates,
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

test("shared computers rank alongside personal computers in the nine-row mention menu and send their device identity", async () => {
  const workspace = planWorkspace(957);
  const devices = [
    "Plan shared Mac",
    "Team plan Mac",
    "Plan laptop",
    "Plan server",
    "Plan desktop",
    "Plan fourth",
  ].map((displayName) => {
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
          kind: "desktop" as const,
          sshDependencyIds: [],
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
    computers: true,
  });
  await fill(editor, "Check @pLaN");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  await waitFor(() => {
    expect(choiceTitles(panel).slice(3)).toStrictEqual([
      "Plan A",
      "Plan shared Mac",
      "Plan laptop",
      "Plan server",
      "Plan deck",
      "Team plan",
    ]);
  });
  await click(within(panel).getByText("Plan shared Mac"));
  const chip = await findFastControl("button", "Plan shared Mac", editor);
  await click(chip);
  await screen.findByText("Remove reference");
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  await click(await findEnabledButton("Send"));
  expect((await sent.promise).userMessage?.parts).toContainEqual({
    type: "remote_device",
    deviceId: devices[0]?.id,
    nameSnapshot: "Plan shared Mac",
  });
});
