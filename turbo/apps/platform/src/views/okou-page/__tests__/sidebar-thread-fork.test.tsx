import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import type { CapturedChatSend } from "./chat-capability-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { textContinuityDraft } from "./chat-continuity-test-helpers.ts";
import {
  chatListThread,
  installChatListStream,
} from "./chat-list-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { findEnabledButton } from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { project } from "./project-editor-fixtures.ts";
import { openThreadMenu } from "./sidebar-test-helpers.tsx";

const context = testContext();
const staffOrgId = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";
const title = "Plan [v2]";

function auth(orgId: string) {
  return {
    user: { id: "fork-tester", fullName: "Test member" },
    organization: {
      activeOrg: { id: orgId, name: "Test workspace" },
      memberships: [{ id: orgId }],
    },
  };
}

test.each(["Home", "Project"] as const)(
  "Fork opens the %s composer for the selected chat and sends its reference only on submission",
  async (destination) => {
    const launch = project("Launch");
    const projectId = destination === "Project" ? launch.id : null;
    const source = chatListThread(14, title, { projectId });
    const current = chatListThread(15, "Other plans", { projectId: launch.id });
    const sent = context.mocks.deferred<CapturedChatSend>();
    const created = context.mocks.deferred<{
      id: string;
      projectId: string | null;
    }>();
    mockChatLifecycle(context, {
      threadId: current.id,
      onSendRequest: sent.resolve,
    });
    installChatListStream(context, { caseId: 14, snapshot: [source, current] });
    context.mocks.api(projectsContract.snapshot, ({ respond }) => {
      return respond(200, {
        projects: [launch],
        latestEventId: null,
        latestSeqId: 0,
      });
    });
    context.mocks.api(chatThreadsContract.create, ({ body, respond }) => {
      const id = body.clientThreadId!;
      created.resolve({ id, projectId: body.projectId ?? null });
      return respond(201, {
        id,
        title: null,
        projectId: body.projectId ?? null,
        createdAt: launch.createdAt,
        selectedModel: null,
        serviceTier: null,
      });
    });
    context.mocks.api(composerDraftContract.get, ({ respond }) => {
      return respond(200, textContinuityDraft("Existing notes."));
    });
    await setupPage({
      context,
      auth: auth(staffOrgId),
      path: projectId ? "/chats/" + current.id : "/projects/" + launch.id,
    });
    await findFastControl("link", title);
    openThreadMenu(title);
    click(await screen.findByText("Fork", { exact: true }));
    await waitFor(() => {
      expect(location.pathname).toBe(
        projectId ? "/projects/" + launch.id : "/",
      );
      const composer = screen.getByRole("textbox", { name: "Message" });
      expect(
        composer.querySelector(`[data-chat-thread-mention="${source.id}"]`),
      ).toHaveTextContent(title);
      expect(composer).toHaveTextContent("Existing notes.");
      expect(composer).toHaveFocus();
    });
    await expect(
      findFastControl("button", projectId ? "Launch" : "Project"),
    ).resolves.toBeEnabled();
    expect(created.settled()).toBeFalsy();
    expect(sent.settled()).toBeFalsy();
    await userEvent.setup({ delay: null }).keyboard("Explore the risks.");
    click(await findEnabledButton("Send"));
    const newThread = await created.promise;
    expect(newThread.projectId).toBe(projectId);
    expect(newThread.id).not.toBe(source.id);
    const message = await sent.promise;
    expect(message.threadId ?? message.clientThreadId).toBe(newThread.id);
    expect(message.userMessage?.parts).toStrictEqual(
      expect.arrayContaining([
        { type: "chat_thread", threadId: source.id, titleSnapshot: title },
        { type: "text", text: expect.stringContaining("Explore the risks.") },
      ]),
    );
  },
);

function composerLines(composer: HTMLElement): string[] {
  return [...composer.querySelectorAll("p")].map((line) => {
    return line.textContent.trim();
  });
}

test("Fork places its reference above an existing draft once and marks it landed", async () => {
  const launch = project("Launch");
  const source = chatListThread(16, title, { projectId: null });
  mockChatLifecycle(context);
  installChatListStream(context, { caseId: 16, snapshot: [source] });
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [launch],
      latestEventId: null,
      latestSeqId: 0,
    });
  });
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, textContinuityDraft("Existing notes."));
  });
  await setupPage({
    context,
    auth: auth(staffOrgId),
    path: "/projects/" + launch.id,
  });
  await findFastControl("link", title);

  for (const attempt of ["first", "repeated"]) {
    openThreadMenu(title);
    click(await screen.findByText("Fork", { exact: true }));
    await waitFor(() => {
      const composer = screen.getByRole("textbox", { name: "Message" });
      const references = composer.querySelectorAll(
        `[data-chat-thread-mention="${source.id}"]`,
      );
      expect({ attempt, count: references.length }).toStrictEqual({
        attempt,
        count: 1,
      });
      expect(composerLines(composer)).toStrictEqual([title, "Existing notes."]);
      expect(references[0]).toHaveAttribute("data-landed");
    });
  }
});

test("Fork highlights the merged draft while its save is still pending", async () => {
  const source = chatListThread(17, title, { projectId: null });
  const other = chatListThread(18, "Other plans");
  const load = context.mocks.deferred<void>();
  let saving = false;
  const save = context.mocks.deferred<void>();
  mockChatLifecycle(context, { threadId: other.id });
  installChatListStream(context, { caseId: 17, snapshot: [source, other] });
  context.mocks.api(composerDraftContract.get, async ({ respond }) => {
    await load.promise;
    return respond(200, textContinuityDraft("Existing notes."));
  });
  context.mocks.api(composerDraftContract.patch, async ({ respond }) => {
    saving = true;
    await save.promise;
    return respond(204);
  });
  await setupPage({
    context,
    auth: auth(staffOrgId),
    path: "/chats/" + other.id,
    featureSwitches: { [FeatureSwitchKey.RealtimeDrafts]: false },
  });
  await findFastControl("link", title);
  openThreadMenu(title);
  click(await screen.findByText("Fork", { exact: true }));
  await waitFor(() => {
    expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
      title,
    );
  });
  load.resolve();

  await waitFor(() => {
    const editor = screen.getByRole("textbox", { name: "Message" });
    expect(composerLines(editor)).toStrictEqual([title, "Existing notes."]);
    expect(editor.querySelector("[data-chat-thread-mention]")).toHaveAttribute(
      "data-landed",
    );
    expect(saving).toBeTruthy();
  });
  save.resolve();
});

test("Leaving a pending fork keeps the reference in the draft without highlighting it on a later visit", async () => {
  const source = chatListThread(19, title);
  const other = chatListThread(20, "Other plans");
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  const delivered = context.mocks.deferred<void>();
  mockChatLifecycle(context, { threadId: other.id });
  installChatListStream(context, { caseId: 19, snapshot: [source, other] });
  context.mocks.api(composerDraftContract.get, async ({ request, respond }) => {
    if (!started.settled()) {
      started.resolve(request.signal);
      await release.promise;
      delivered.resolve();
      return respond(200, textContinuityDraft("Old notes."));
    }
    return respond(200, textContinuityDraft("Current notes."));
  });
  await setupPage({
    context,
    auth: auth(staffOrgId),
    path: "/chats/" + other.id,
  });
  await findFastControl("link", title);
  openThreadMenu(title);
  click(await screen.findByText("Fork", { exact: true }));
  const first = await started.promise;
  await waitFor(() => {
    const editor = screen.getByRole("textbox", { name: "Message" });
    expect(editor).toHaveTextContent(title);
    expect(
      editor.querySelector("[data-chat-thread-mention]"),
    ).not.toHaveAttribute("data-landed");
  });
  click(await findFastControl("link", "Other plans"));
  await waitFor(() => {
    expect(document.title).toContain("Other plans");
    expect(first.aborted).toBeTruthy();
  });
  click(await findFastControl("link", /^New chat/));
  await waitFor(() => {
    expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
      "Current notes.",
    );
  });
  release.resolve();
  await delivered.promise;
  const editor = await findComposerEditor();
  const chip = editor.querySelector("[data-chat-thread-mention]");
  expect(chip).toHaveTextContent(title);
  expect(chip).not.toHaveAttribute("data-landed");
  expect(editor).not.toHaveTextContent("Old notes.");
});

test("Fork opens the composer from the mobile chat list for an untitled chat", async () => {
  context.mocks.browser.matchMedia((query) => {
    return (
      query === "(pointer: coarse)" || query === "(display-mode: standalone)"
    );
  });
  const source = chatListThread(18, "", { title: null });
  installChatListStream(context, { caseId: 18, snapshot: [source] });
  await setupPage({ context, path: "/", auth: auth(staffOrgId) });
  const list = await screen.findByLabelText("Chat threads");
  click(await within(list).findByLabelText("Open chat menu"));
  click(await screen.findByText("Fork", { exact: true }));
  const editor = await findComposerEditor();
  expect(
    editor.querySelector(`[data-chat-thread-mention="${source.id}"]`),
  ).toHaveTextContent("New chat");
});
