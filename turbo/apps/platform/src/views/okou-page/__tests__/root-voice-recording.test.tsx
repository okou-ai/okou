import { artifactReferencePath } from "@okouai/api-contracts/contracts/artifact-references";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { mockPrivateUrlSequence } from "./chat-attachment-test-helpers.ts";
import { installContinuityWorkspace } from "./chat-continuity-test-helpers.ts";
import {
  chatListThread,
  sidebarThreadTitles,
} from "./chat-list-test-helpers.ts";
import {
  mockSidebarThreadStory,
  threadLinkByTitle,
} from "./sidebar-test-helpers.tsx";

const context = testContext();
const RELEASE_TITLE = "Release plan";
const INCIDENT_TITLE = "Incident notes";
const release = chatListThread(81, RELEASE_TITLE);
const incident = chatListThread(82, INCIDENT_TITLE);
const sideChatQuery = `?pnl_type=chat&pnl_threadId=${incident.id}`;

vi.hoisted(() => {
  window.location.href = "https://app.okou.ai/";
});

function queryControl(
  name: string,
  container?: HTMLElement,
): HTMLElement | undefined {
  return queryAllByRoleFast("button", container).find((button) => {
    return (
      (button.getAttribute("aria-label") ?? button.textContent?.trim()) === name
    );
  });
}

async function findEnabledControl(
  name: string,
  container?: HTMLElement,
): Promise<HTMLElement> {
  return await waitFor(() => {
    const control = queryControl(name, container);
    expect(control).toBeEnabled();
    return control as HTMLElement;
  });
}

function railLink(label: string): HTMLElement {
  const rail = screen.getByTestId("labeled-nav-rail");
  const link = queryAllByRoleFast("link", rail).find((candidate) => {
    return candidate.getAttribute("aria-label") === label;
  });
  if (!link) {
    throw new Error(`Expected rail link named "${label}"`);
  }
  return link;
}

function mockVoiceUpload(
  fileId: string,
  options?: {
    readonly uploadGate?: Promise<void>;
  },
) {
  const uploadUrl = `https://storage.example.test/${fileId}`;
  const filename = "Voice recording.wav";
  const url = new URL(artifactReferencePath(fileId, filename), location.origin)
    .href;
  context.mocks.api(uploadsContract.preparePrivate, ({ body, respond }) => {
    return respond(200, {
      id: fileId,
      filename,
      url,
      contentType: body.contentType,
      size: body.size,
      uploadUrl,
      uploadHeaders: {},
    });
  });
  context.mocks.http.put(uploadUrl, async () => {
    if (options?.uploadGate) {
      await options.uploadGate;
    }
    return new HttpResponse(null, { status: 200 });
  });
  context.mocks.api(uploadsContract.complete, ({ body, respond }) => {
    return respond(200, {
      id: body.id,
      filename,
      url,
      contentType: "audio/wav",
      size: 54,
    });
  });
  mockPrivateUrlSequence(context, {
    [fileId]: [`https://private-files.example/${fileId}.wav`],
  });
}

async function openRootRecordingWorkspace(
  path: string,
  options?: {
    readonly caseId?: number;
    readonly rootRecording?: boolean;
  },
) {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  const threads = [release, incident];
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: options?.caseId ?? 901,
    threads,
  });
  mockSidebarThreadStory(context, threads);
  await setupPage({
    context,
    ...pageOptions,
    path,
    featureSwitches: {
      [FeatureSwitchKey.RootRecording]: options?.rootRecording ?? true,
    },
  });
}

async function waitForSidebarThreads() {
  await waitFor(() => {
    expect(sidebarThreadTitles()).toContain(RELEASE_TITLE);
  });
}

function voicePartsOf(
  userMessage:
    { readonly parts: readonly { readonly type: string }[] } | undefined,
) {
  return (userMessage?.parts ?? []).filter((part) => {
    return part.type === "voice";
  });
}

function pressVoiceShortcut() {
  fireEvent.keyDown(document, {
    key: "E",
    code: "KeyE",
    ctrlKey: true,
    shiftKey: true,
  });
}

test("recording follows the focused composer across split chat and shows the minimal floating bubble only when unfocused", async () => {
  const stopped = vi.fn<() => void>();
  context.mocks.browser.voiceInput({ rms: 0.2, onTrackStop: stopped });
  await openRootRecordingWorkspace(`/chats/${release.id}${sideChatQuery}`, {
    caseId: 901,
  });
  await waitForSidebarThreads();

  const editors = await waitFor(() => {
    const boxes = screen.getAllByRole("textbox", { name: "Message" });
    expect(boxes.length).toBeGreaterThanOrEqual(2);
    return boxes;
  });
  const mainComposer = editors[0]!.closest<HTMLElement>(
    '[data-slot="chat-composer-card"]',
  );
  const panelComposer = editors[1]!.closest<HTMLElement>(
    '[data-slot="chat-composer-card"]',
  );
  if (!mainComposer || !panelComposer) {
    throw new Error("Expected both main and panel composer containers");
  }

  click(await findEnabledControl("Voice input", mainComposer));
  await findEnabledControl("Send recording", mainComposer);
  expect(document.querySelector("[data-root-voice-bubble]")).toBeNull();

  // Moving focus to the side chat moves the live tray without stopping the mic.
  fireEvent.focusIn(editors[1]!);
  await findEnabledControl("Send recording", panelComposer);
  expect(queryControl("Send recording", mainComposer)).toBeUndefined();
  expect(document.querySelector("[data-root-voice-bubble]")).toBeNull();
  expect(stopped).not.toHaveBeenCalled();

  // Blurring out of every composer surfaces the floating bubble without stopping capture.
  fireEvent.focusOut(editors[1]!, { relatedTarget: document.body });
  await waitFor(() => {
    expect(
      document.querySelector("[data-root-voice-bubble]"),
    ).toBeInTheDocument();
  });
  const bubble = document.querySelector<HTMLElement>(
    "[data-root-voice-bubble]",
  )!;
  expect(within(bubble).getByLabelText("Discard recording")).toBeEnabled();
  expect(within(bubble).getByLabelText("Back")).toBeEnabled();
  expect(queryControl("Send recording", panelComposer)).toBeUndefined();
  expect(stopped).not.toHaveBeenCalled();

  // Discarding from the floating bubble stops the mic and clears the bubble.
  click(within(bubble).getByLabelText("Discard recording"));
  await waitFor(() => {
    expect(document.querySelector("[data-root-voice-bubble]")).toBeNull();
  });
  expect(stopped).toHaveBeenCalledOnce();
});

test("clicking Back on the floating bubble returns to and focuses the last thread without auto-sending", async () => {
  const stopped = vi.fn<() => void>();
  const sentRequests: unknown[] = [];
  context.mocks.browser.voiceInput({ rms: 0.2, onTrackStop: stopped });
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sentRequests.push(body);
    return respond(200, {
      eventId: crypto.randomUUID(),
      seqId: 1,
      threadId: body.threadId ?? release.id,
      runId: crypto.randomUUID(),
    });
  });
  await openRootRecordingWorkspace(`/chats/${release.id}`, { caseId: 902 });
  await waitForSidebarThreads();

  click(await findEnabledControl("Voice input"));
  await findEnabledControl("Send recording");

  // Navigate to Workflows (no composer mounted): recording stays active in floating bubble.
  click(railLink("Workflows"));
  await screen.findByRole("heading", { name: "Workflows" });
  expect(window.location.pathname).toBe("/workflows");
  await waitFor(() => {
    expect(
      document.querySelector("[data-root-voice-bubble]"),
    ).toBeInTheDocument();
  });
  expect(stopped).not.toHaveBeenCalled();

  // Clicking Back navigates back to the last thread and focuses its composer without sending.
  const bubble = document.querySelector<HTMLElement>(
    "[data-root-voice-bubble]",
  )!;
  click(within(bubble).getByLabelText("Back"));
  await waitFor(() => {
    expect(window.location.pathname).toBe(`/chats/${release.id}`);
  });
  await findEnabledControl("Send recording");
  expect(document.querySelector("[data-root-voice-bubble]")).toBeNull();
  expect(stopped).not.toHaveBeenCalled();
  expect(sentRequests).toStrictEqual([]);
});

test("global shortcut starts recording before a composer is open and delivers when a new chat is focused", async () => {
  const fileId = "b0000000-0000-4000-a000-000000000911";
  const sentMessages: unknown[] = [];
  context.mocks.browser.voiceInput({ rms: 0.2 });
  mockVoiceUpload(fileId);
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sentMessages.push(voicePartsOf(body.userMessage));
    return respond(200, {
      eventId: crypto.randomUUID(),
      seqId: 1,
      threadId: body.clientThreadId ?? crypto.randomUUID(),
      runId: crypto.randomUUID(),
    });
  });
  await openRootRecordingWorkspace("/workflows", { caseId: 903 });
  await screen.findByRole("heading", { name: "Workflows" });

  pressVoiceShortcut();
  await waitFor(() => {
    expect(
      document.querySelector("[data-root-voice-bubble]"),
    ).toBeInTheDocument();
  });

  // Open a new chat and focus its composer: the tray attaches inline.
  fireEvent.keyDown(document, {
    key: "O",
    code: "KeyO",
    shiftKey: true,
    ctrlKey: true,
  });
  const editor = await screen.findByRole("textbox", { name: "Message" });
  fireEvent.focusIn(editor);
  const send = await findEnabledControl("Send recording");
  expect(document.querySelector("[data-root-voice-bubble]")).toBeNull();

  click(send);
  await waitFor(() => {
    expect(sentMessages).toStrictEqual([
      [{ type: "voice", clips: [{ fileId }] }],
    ]);
  });
});

test("switching threads after clicking Send finishes uploading under rootSignal and keeps Sending state on the original thread", async () => {
  const fileId = "b0000000-0000-4000-a000-000000000912";
  const uploadGate = context.mocks.deferred<void>();
  const delivered: { threadId?: string; voiceParts: unknown[] }[] = [];
  context.mocks.browser.voiceInput({ rms: 0.2 });
  mockVoiceUpload(fileId, { uploadGate: uploadGate.promise });
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    delivered.push({
      threadId: body.threadId,
      voiceParts: voicePartsOf(body.userMessage),
    });
    return respond(200, {
      eventId: crypto.randomUUID(),
      seqId: 2,
      threadId: body.threadId ?? release.id,
      runId: crypto.randomUUID(),
    });
  });
  await openRootRecordingWorkspace(`/chats/${release.id}`, { caseId: 904 });
  await waitForSidebarThreads();

  click(await findEnabledControl("Voice input"));
  click(await findEnabledControl("Send recording"));
  await screen.findByText("Sending recording…");

  // Switch to another thread while the upload is still in flight.
  click(threadLinkByTitle(INCIDENT_TITLE));
  await waitFor(() => {
    expect(window.location.pathname).toBe(`/chats/${incident.id}`);
  });
  expect(screen.queryByText("Sending recording…")).toBeNull();
  expect(screen.queryByText("Your recording is saved.")).toBeNull();

  // Returning to the original thread mid-upload still shows Sending recording…
  click(threadLinkByTitle(RELEASE_TITLE));
  await waitFor(() => {
    expect(window.location.pathname).toBe(`/chats/${release.id}`);
  });
  await screen.findByText("Sending recording…");

  // Switch away again, then complete the upload: Thread A receives the message.
  click(threadLinkByTitle(INCIDENT_TITLE));
  await waitFor(() => {
    expect(window.location.pathname).toBe(`/chats/${incident.id}`);
  });
  uploadGate.resolve();
  await waitFor(() => {
    expect(delivered).toStrictEqual([
      {
        threadId: release.id,
        voiceParts: [{ type: "voice", clips: [{ fileId }] }],
      },
    ]);
  });
  expect(window.location.pathname).toBe(`/chats/${incident.id}`);
});

test("sending a voice recording from Home after navigating away completes without yanking navigation", async () => {
  const fileId = "b0000000-0000-4000-a000-000000000913";
  const uploadGate = context.mocks.deferred<void>();
  const delivered: unknown[] = [];
  context.mocks.browser.voiceInput({ rms: 0.2 });
  mockVoiceUpload(fileId, { uploadGate: uploadGate.promise });
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    delivered.push(voicePartsOf(body.userMessage));
    return respond(200, {
      eventId: crypto.randomUUID(),
      seqId: 1,
      threadId: body.clientThreadId ?? crypto.randomUUID(),
      runId: crypto.randomUUID(),
    });
  });
  await openRootRecordingWorkspace("/", { caseId: 905 });
  await waitForSidebarThreads();

  click(await findEnabledControl("Voice input"));
  click(await findEnabledControl("Send recording"));
  await screen.findByText("Sending recording…");

  // Navigate to an existing thread before the upload completes.
  click(threadLinkByTitle(RELEASE_TITLE));
  await waitFor(() => {
    expect(window.location.pathname).toBe(`/chats/${release.id}`);
  });

  uploadGate.resolve();
  await waitFor(() => {
    expect(delivered).toStrictEqual([[{ type: "voice", clips: [{ fileId }] }]]);
  });
  expect(window.location.pathname).toBe(`/chats/${release.id}`);
});

test("global root recording shortcut stays inactive when rootRecording is disabled", async () => {
  const capture = vi.fn<() => void>();
  context.mocks.browser.voiceInput({ rms: 0.2, onPcmCapture: capture });
  await openRootRecordingWorkspace("/workflows", {
    caseId: 906,
    rootRecording: false,
  });
  await screen.findByRole("heading", { name: "Workflows" });

  pressVoiceShortcut();
  expect(document.querySelector("[data-root-voice-bubble]")).toBeNull();
  expect(capture).not.toHaveBeenCalled();
});
