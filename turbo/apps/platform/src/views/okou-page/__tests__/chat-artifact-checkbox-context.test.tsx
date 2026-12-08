import {
  chatEventsContract,
  type UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  artifactFile,
  ATTACHMENT_RUN_ID,
  ATTACHMENT_THREAD_ID,
  findNamedButton,
  findNamedLink,
  getNamedButton,
  mockAttachmentChat,
} from "./chat-attachment-test-helpers.ts";

const context = testContext();
const file = artifactFile("contacts.html", {
  id: "contacts-source-file",
  artifactId: "c0000000-0000-4000-a000-000000000081",
  contentType: "text/html",
});
const REQUEST = {
  type: "okou:artifact-context:add",
  version: 1,
  requestId: "selection-1",
  interaction: "checkbox",
  selection: {
    label: "Story project · 2 contacts",
    context: { projectId: "stories", sheetId: "source-sheet" },
    items: [
      { id: "person-1", label: "Robin", data: { email: "robin@example.com" } },
      { id: "person-2", label: "Sam", data: { email: "sam@example.com" } },
    ],
  },
} as const;

async function openPreview(enabled = true, owned = true) {
  const windowFor = context.mocks.browser.iframeWindows();
  const sent: { prompt?: string; userMessage?: UserMessageDocument }[] = [];
  mockAttachmentChat(context, {
    artifacts: [file],
    chatEvents: [
      {
        role: "assistant",
        content: `[Open contacts](${file.url})`,
        createdAt: "2026-03-11T08:30:00Z",
        runId: ATTACHMENT_RUN_ID,
        runEventId: "contacts",
        sequenceNumber: 1,
      },
    ],
  });
  if (!owned) {
    context.mocks.api(artifactReferencesContract.byUrl, ({ respond }) => {
      return respond(200, {
        url: file.url,
        filename: file.filename,
        contentType: file.contentType,
        size: file.size,
        preview: { kind: "html", pageUrl: file.url },
      });
    });
  }
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent.push(body);
    return respond(201, {
      threadId: ATTACHMENT_THREAD_ID,
      createdAt: "2026-03-11T09:00:00Z",
    });
  });
  await setupPage({
    context,
    path: `/chats/${ATTACHMENT_THREAD_ID}`,
    featureSwitches: { [FeatureSwitchKey.ArtifactCheckboxContext]: enabled },
  });
  click(await findNamedLink("Open contacts"));
  const frame = await screen.findByTestId<HTMLIFrameElement>(
    "artifact-sidebar-body-html",
  );
  const peer = windowFor(frame);
  const delivery = vi.spyOn(peer, "postMessage");
  const origin = new URL(frame.src).origin;
  const message = (data: unknown) => {
    context.mocks.browser.message(data, { source: peer, origin });
  };
  return { frame, peer, delivery, message, sent, origin };
}

test("Checkbox context preserves typed text, deduplicates, can be removed, and only sends with the composer", async () => {
  const preview = await openPreview();
  preview.message({ type: "okou:artifact-context:hello", version: 1 });
  expect(preview.delivery).toHaveBeenCalledWith(
    { type: "okou:artifact-context:ready", version: 1 },
    preview.origin,
  );
  const editor = await screen.findByRole("textbox", { name: "Message" });
  await userEvent
    .setup({ delay: null })
    .type(editor, "Draft a story for these contacts.");
  preview.message(REQUEST);
  await waitFor(() => {
    expect(editor).toHaveTextContent(REQUEST.selection.label);
  });
  expect(editor).toHaveTextContent("Draft a story for these contacts.");
  expect(preview.sent).toHaveLength(0);
  expect(preview.delivery).toHaveBeenLastCalledWith(
    {
      type: "okou:artifact-context:result",
      version: 1,
      requestId: REQUEST.requestId,
      accepted: true,
    },
    preview.origin,
  );
  preview.message({ ...REQUEST, requestId: "repeat" });
  expect(editor.textContent?.split(REQUEST.selection.label)).toHaveLength(3);
  // The label appears once in the summary and once inside the JSON quote.
  click(getNamedButton("Remove feedback", editor));
  await waitFor(() => {
    expect(editor).not.toHaveTextContent(REQUEST.selection.label);
  });
  expect(editor).toHaveTextContent("Draft a story for these contacts.");
  preview.message({ ...REQUEST, requestId: "add-again" });
  await waitFor(() => {
    expect(getNamedButton("Send")).toBeEnabled();
  });
  click(getNamedButton("Send"));
  await waitFor(() => {
    expect(preview.sent).toHaveLength(1);
  });
  expect(preview.sent[0]?.prompt).toContain(
    "Draft a story for these contacts.",
  );
  const part = preview.sent[0]?.userMessage?.parts.find((item) => {
    return item.type === "feedback";
  });
  expect(part).toMatchObject({
    type: "feedback",
    source: {
      type: "artifact",
      fileId: file.id,
      artifactId: file.artifactId,
      filenameSnapshot: file.filename,
    },
  });
  if (part?.type !== "feedback") {
    throw new Error("Expected the submitted selection quote");
  }
  expect(part.quote).toContain('"projectId":"stories"');
  expect(part.quote).toContain('"id":"person-1"');
  expect(part.quote).toContain('"id":"person-2"');
});

test("A selection must come from the preview's exact window and origin", async () => {
  const preview = await openPreview();
  context.mocks.browser.message(REQUEST, {
    source: preview.peer,
    origin: "https://unrelated.example.com",
  });
  context.mocks.browser.message(REQUEST, {
    source: context.mocks.browser.authWindow(),
    origin: preview.origin,
  });
  context.mocks.browser.message(REQUEST, {
    source: null,
    origin: preview.origin,
  });
  expect(preview.delivery).not.toHaveBeenCalled();
  const editor = await screen.findByRole("textbox", { name: "Message" });
  expect(editor).not.toHaveTextContent(REQUEST.selection.label);
  preview.message(REQUEST);
  await waitFor(() => {
    expect(editor).toHaveTextContent(REQUEST.selection.label);
  });
});

test("Only bounded nonempty checkbox selections are accepted", async () => {
  const preview = await openPreview();
  const invalidSelections = [
    { ...REQUEST, interaction: "text-selection" },
    { ...REQUEST, interaction: "row-click" },
    { ...REQUEST, selection: { ...REQUEST.selection, items: [] } },
    {
      ...REQUEST,
      selection: {
        ...REQUEST.selection,
        items: Array.from({ length: 101 }, () => {
          return REQUEST.selection.items[0];
        }),
      },
    },
    {
      ...REQUEST,
      selection: {
        ...REQUEST.selection,
        context: { text: "x".repeat(33_000) },
      },
    },
    { ...REQUEST, source: { fileId: "forged-source" } },
  ];
  for (const invalid of invalidSelections) {
    preview.message(invalid);
    expect(preview.delivery).toHaveBeenLastCalledWith(
      expect.objectContaining({ accepted: false }),
      preview.origin,
    );
  }
  const cyclic = {
    ...REQUEST,
    selection: { ...REQUEST.selection, context: {} },
  };
  cyclic.selection.context = cyclic;
  preview.message(cyclic);
  const editor = await screen.findByRole("textbox", { name: "Message" });
  expect(editor).not.toHaveTextContent(REQUEST.selection.label);
  expect(preview.sent).toHaveLength(0);
});

test("A disabled bridge neither advertises support nor changes the composer", async () => {
  const preview = await openPreview(false);
  preview.message({ type: "okou:artifact-context:hello", version: 1 });
  preview.message(REQUEST);
  expect(preview.delivery).not.toHaveBeenCalled();
  await expect(
    screen.findByRole("textbox", { name: "Message" }),
  ).resolves.not.toHaveTextContent(REQUEST.selection.label);
});

test("A shared preview without owned provenance cannot write to the composer", async () => {
  const preview = await openPreview(true, false);
  preview.message({ type: "okou:artifact-context:hello", version: 1 });
  preview.message(REQUEST);
  expect(preview.delivery).not.toHaveBeenCalled();
  await expect(
    screen.findByRole("textbox", { name: "Message" }),
  ).resolves.not.toHaveTextContent(REQUEST.selection.label);
});

test("Closing a preview revokes its ability to add context", async () => {
  const preview = await openPreview();
  preview.message({ type: "okou:artifact-context:hello", version: 1 });
  expect(preview.delivery).toHaveBeenCalledTimes(1);
  const sidebar = await screen.findByTestId("artifact-sidebar");
  click(await findNamedButton("Close artifact", sidebar));
  await waitFor(() => {
    expect(preview.frame).not.toBeInTheDocument();
  });
  preview.message(REQUEST);
  expect(preview.delivery).toHaveBeenCalledTimes(1);
  await expect(
    screen.findByRole("textbox", { name: "Message" }),
  ).resolves.not.toHaveTextContent(REQUEST.selection.label);
});

test("Leaving the conversation does not let the old preview write into a new chat", async () => {
  const preview = await openPreview();
  click(screen.getByText("New chat", { selector: "a span" }));
  await waitFor(() => {
    expect(location.pathname).toBe("/");
  });
  preview.message(REQUEST);
  expect(preview.delivery).not.toHaveBeenCalled();
  await expect(
    screen.findByRole("textbox", { name: "Message" }),
  ).resolves.not.toHaveTextContent(REQUEST.selection.label);
});
