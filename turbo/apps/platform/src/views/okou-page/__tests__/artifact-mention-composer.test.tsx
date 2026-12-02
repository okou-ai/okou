import { artifactMentionCandidatesContract } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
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
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { project } from "./project-editor-fixtures.ts";

const context = testContext();

test("the existing mention menu disambiguates artifacts and keyboard selection preserves IME and the catalog identity", async () => {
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
  const workspace = installContinuityWorkspace(context, {
    caseId: 949,
    threads: [chat, finance, sales],
  });
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [collection],
      latestEventId: null,
      latestSeqId: 1,
    });
  });
  context.mocks.api(artifactMentionCandidatesContract.list, ({ respond }) => {
    return respond(200, {
      projectId: collection.id,
      artifacts: candidates,
      nextCursor: null,
    });
  });
  await setupPage({
    context,
    path: "/chats/" + chat.id,
    ...workspace.pageOptions,
    featureSwitches: { [FeatureSwitchKey.ProjectArtifactMentions]: true },
  });
  const editor = await findComposerEditor(),
    user = userEvent.setup({ delay: null });
  await fill(editor, "Review @quarterly");
  const panel = await screen.findByTestId("chat-thread-suggestion-menu");
  await within(panel).findByText("Finance review");
  expect(within(panel).getByText("Sales review")).toBeInTheDocument();
  expect(within(panel).getByText("Artifacts")).toBeInTheDocument();
  const choices = queryAllByRoleFast("button", panel);
  expect(choices).toHaveLength(2);
  const salesRow = within(panel).getByText("Sales review").closest("button");
  if (!salesRow) {
    throw new Error("The source Chat must identify an artifact choice");
  }
  const salesIndex = choices.indexOf(salesRow);
  fireEvent.compositionStart(editor);
  fireEvent.keyDown(editor, {
    key: "Enter",
    isComposing: true,
    keyCode: 229,
  });
  expect(editor).toHaveTextContent("Review @quarterly");
  expect(sent.settled()).toBeFalsy();
  fireEvent.compositionEnd(editor);
  await user.keyboard("{ArrowDown}".repeat(salesIndex) + "{Tab}");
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
