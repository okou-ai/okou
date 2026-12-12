import { suggestionContextPart } from "@okouai/api-contracts/contracts/suggestion-context";
import { workflowsCollectionContract } from "@okouai/api-contracts/contracts/workflows";
import { installCorrespondence } from "./correspondence-test-fixtures.ts";
import userEvent from "@testing-library/user-event";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  continuityAttachment,
  continuityDraft,
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { findEnabledButton } from "./chat-run-test-fixtures.ts";
import {
  composerWorkflow,
  findComposerEditor,
} from "./chat-composer-test-helpers.ts";
import {
  parseChatClipboardPayload,
  readClipboardItemText,
  readSingleRichClipboardWrite,
} from "./chat-clipboard-test-helpers.ts";

const context = testContext();

async function openDraft(
  caseId: number,
  parts: Parameters<typeof continuityDraft>[0],
  attachments: Parameters<typeof continuityDraft>[1] = [],
) {
  const chat = continuityThread(caseId, 2, "Copy review");
  const sent = context.mocks.deferred<{
    prompt: string;
    userMessage?: UserMessageDocument;
  }>();
  mockChatLifecycle(context, {
    threadId: chat.id,
    onSendRequest: (body) => {
      return sent.resolve(body);
    },
  });
  const draft = continuityDraft(parts, attachments);
  const workspace = installContinuityWorkspace(context, {
    caseId,
    threads: [chat],
    drafts: new Map([[chat.id, draft]]),
  });
  await setupPage({
    context,
    path: "/chats/" + chat.id,
    ...workspace.pageOptions,
  });
  return {
    threadId: chat.id,
    editor: await findComposerEditor(),
    async saveAgain() {
      const extra = continuityAttachment(caseId, 9, "scratch.txt");
      context.mocks.upload.success(extra);
      const input = document.querySelector<HTMLInputElement>(
        "input[type=file][multiple]",
      )!;
      await userEvent.upload(
        input,
        new File(["scratch"], extra.filename, { type: "text/plain" }),
      );
      const remove = await findEnabledButton("Remove scratch.txt");
      await waitFor(() => {
        return expect(
          workspace.draftPatches.at(-1)?.draftUserMessage?.parts,
        ).toContainEqual(
          expect.objectContaining({ type: "file", fileId: extra.id }),
        );
      });
      click(remove);
      await waitFor(() => {
        return expect(
          workspace.draftPatches.at(-1)?.draftUserMessage,
        ).toStrictEqual({ version: 1, parts });
      });
    },
    async send() {
      click(await findEnabledButton("Send"));
      const message = await sent.promise;
      await waitFor(() => {
        return expect(
          workspace.draftPatches.at(-1)?.draftUserMessage,
        ).toBeNull();
      });
      return message;
    },
  };
}
test("user-message-document-008 Sending the annotated drawing preserves the original image and its marked region", async () => {
  const original = continuityAttachment(784, 1, "entrance.png", "image/png");
  const annotations = {
    marks: [
      {
        id: "east-entry",
        shape: "box" as const,
        rect: { x: 0.22, y: 0.18, width: 0.32, height: 0.4 },
        ink: "#A81A3A",
        note: "Widen entrance",
      },
    ],
  };
  const file = {
    ...original,
    annotations,
    annotatedFileId: continuityAttachment(784, 2, "marked.png").id,
  };
  const part = {
    type: "file",
    fileId: file.id,
    filenameSnapshot: file.filename,
    contentType: file.contentType,
    annotations,
    annotatedFileId: file.annotatedFileId,
  } as const;
  const draft = await openDraft(784, [part], [file]);
  await expect(findEnabledButton("Remove entrance.png")).resolves.toBeVisible();
  expect((await draft.send()).userMessage?.parts).toContainEqual(part);
});

test("user-message-document-011 Templates embedded in the draft and in quoted feedback reach the run in order", async () => {
  const deck = {
    type: "template",
    titleSnapshot: "Pitch deck",
    template: {
      type: "presentation",
      selection: { templateId: "investor-review" },
    },
  } as const;
  const paper = {
    type: "template",
    titleSnapshot: "Paper cut",
    template: {
      type: "illustration",
      selection: { illustrationStyleId: "paper-cut" },
    },
  } as const;
  const parts: UserMessageDocument["parts"] = [
    { type: "text", text: "Prepare " },
    deck,
    { type: "text", text: "with " },
    paper,
    {
      type: "feedback",
      quote: "Market overview",
      note: [{ type: "text", text: "Redraw using " }, paper],
    },
  ];
  const draft = await openDraft(785, parts);
  expect(draft.editor.textContent).toMatch(
    /Prepare.*Pitch deck.*with.*Paper cut.*Market overview.*Redraw using.*Paper cut/su,
  );
  await draft.saveAgain();
  const sent = await draft.send();
  expect(sent.userMessage?.parts).toStrictEqual([
    ...parts,
    expect.objectContaining({ type: "model" }),
  ]);
  expect(sent.prompt).toMatch(
    /Prepare.*Pitch deck.*with.*Paper cut.*Market overview.*Redraw using.*Paper cut/su,
  );
});

test("user-message-document-017 The editor and outgoing prompt keep both mentions of the same project", async () => {
  const project = {
    type: "project",
    projectId: "b23111c2-7834-40b3-a3b1-a2c344c61a42",
    nameSnapshot: "Campus renewal",
  } as const;
  const parts: UserMessageDocument["parts"] = [
    { type: "text", text: "Revisit " },
    project,
    { type: "feedback", quote: "Landscaping", note: [project] },
  ];
  const draft = await openDraft(786, parts);
  expect(draft.editor.textContent).toMatch(
    /Campus renewal.*Landscaping.*Campus renewal/su,
  );
  await draft.saveAgain();
  const sent = await draft.send();
  expect(sent.userMessage?.parts).toStrictEqual([
    ...parts,
    expect.objectContaining({ type: "model" }),
  ]);
  expect(sent.prompt.split("/projects/" + project.projectId)).toHaveLength(3);
});

test("artifact mentions survive draft restoration, repeated references and feedback notes", async () => {
  const artifact = {
    type: "artifact",
    artifactId: "f18f2830-dff3-47ae-9046-551d85533aba",
    titleSnapshot: "Quarterly review",
  } as const;
  const parts: UserMessageDocument["parts"] = [
    { type: "text", text: "Compare " },
    artifact,
    { type: "text", text: " against " },
    artifact,
    {
      type: "feedback",
      quote: "Updated forecast",
      note: [{ type: "text", text: "Keep " }, artifact],
    },
  ];
  const draft = await openDraft(947, parts);
  expect(draft.editor.textContent).toMatch(
    /Compare Quarterly review against Quarterly review.*Updated forecast.*Keep Quarterly review/su,
  );
  await draft.saveAgain();
  const sent = await draft.send();
  expect(sent.userMessage?.parts).toStrictEqual([
    ...parts,
    expect.objectContaining({ type: "model" }),
  ]);
  expect(sent.prompt.split(artifact.titleSnapshot)).toHaveLength(4);
});

test.each([
  [950, "Roadmap @Copy", false],
  [951, "Roadmap /workflow", true],
] as const)(
  "artifact labels are opaque to query scanning in restored draft %i",
  async (caseId, title, inFeedback) => {
    context.mocks.api(workflowsCollectionContract.composer, ({ respond }) => {
      return respond(200, [composerWorkflow("workflow", null)]);
    });
    const artifact = {
      type: "artifact",
      artifactId: "427d91aa-d8fa-45fc-a07e-48fd9b211696",
      titleSnapshot: title,
    } as const;
    const draft = await openDraft(
      caseId,
      inFeedback
        ? [{ type: "feedback", quote: "Forecast", note: [artifact] }]
        : [artifact],
    );
    const user = userEvent.setup({ delay: null });
    await user.click(draft.editor);
    const atom = draft.editor.querySelector("[data-artifact-mention]");
    const paragraph = atom?.parentElement;
    if (!atom || !paragraph) {
      throw new Error("The restored artifact must remain an inline node");
    }
    window
      .getSelection()
      ?.collapse(paragraph, Array.from(paragraph.childNodes).indexOf(atom) + 1);
    fireEvent(document, new Event("selectionchange"));
    await user.keyboard("x{Backspace}");
    expect(
      draft.editor.querySelector("[data-artifact-mention]"),
    ).toHaveTextContent(title);
    expect(screen.queryByTestId("chat-thread-suggestion-menu")).toBeNull();
    expect(screen.queryByTestId("slash-workflow-menu")).toBeNull();
    await user.keyboard(" @Copy");
    await screen.findByTestId("chat-thread-suggestion-menu");
    await user.keyboard("{Enter}");
    await waitFor(() => {
      expect(
        draft.editor.querySelector("[data-chat-thread-mention]"),
      ).toHaveTextContent("Copy review");
    });
    expect(
      draft.editor.querySelector("[data-artifact-mention]"),
    ).toHaveTextContent(title);
  },
);

test("copying and pasting an artifact-only message retains its catalog reference and title-only plain text", async () => {
  const artifact = {
    type: "artifact",
    artifactId: "7fa39f39-4010-4fc5-81d5-56b893aee055",
    titleSnapshot: "Launch [final] \\ review",
  } as const;
  const clipboard = context.mocks.browser.clipboardWrite();
  const draft = await openDraft(948, [artifact]);
  expect(draft.editor).toHaveTextContent(artifact.titleSnapshot);
  await draft.send();
  click(await findEnabledButton("Copy message"));
  const copied = await readSingleRichClipboardWrite(clipboard);
  const plain = await readClipboardItemText(copied, "text/plain");
  const html = await readClipboardItemText(copied, "text/html");
  expect(plain).toBe(artifact.titleSnapshot);
  expect(parseChatClipboardPayload(html).userMessage?.parts).toContainEqual(
    artifact,
  );
  const transfer = new DataTransfer();
  transfer.setData("text/plain", plain);
  transfer.setData("text/html", html);
  const user = userEvent.setup({ delay: null });
  await user.click(draft.editor);
  await user.paste(transfer);
  expect(draft.editor).toHaveTextContent(artifact.titleSnapshot);
  await draft.saveAgain();
});

test("user-message-document-012 Saving a restored multiline draft keeps its hard break, blank paragraph and edge spaces", async () => {
  const lines = ["  North wing", "Door schedule  ", "", "Final delivery  "];
  const draft = await openDraft(798, [
    { type: "text", text: lines.join("\n") },
  ]);
  expect(draft.editor.innerHTML).toContain("  North wing");
  expect(draft.editor.textContent).toContain("Final delivery  ");
  await draft.saveAgain();
});

test("Saving and sending a restored draft keeps paragraph breaks on each side of a quote and within its note", async () => {
  const parts: UserMessageDocument["parts"] = [
    { type: "text", text: "Opening remarks\n\n" },
    {
      type: "feedback",
      quote: "Delivery schedule",
      note: [
        { type: "text", text: "Compare with\n\n" },
        {
          type: "artifact",
          artifactId: "a3a13458-393b-4ede-852b-c4a87e9bad3e",
          titleSnapshot: "Original timeline",
        },
        { type: "text", text: "\nbefore signing" },
      ],
    },
    { type: "text", text: "\nConfirm the deadline" },
  ];
  const draft = await openDraft(949, parts);
  expect(draft.editor.textContent).toMatch(
    /Opening remarks.*Delivery schedule.*Compare with.*Original timeline.*before signing.*Confirm the deadline/su,
  );
  await draft.saveAgain();
  const sent = await draft.send();
  expect(sent.userMessage?.parts).toStrictEqual([
    ...parts,
    expect.objectContaining({ type: "model" }),
  ]);
});

test("Sending a draft trims outer whitespace and trailing blank lines while keeping internal breaks and mention spacing", async () => {
  const file = continuityAttachment(797, 1, "notes.txt", "text/plain");
  const filePart = {
    type: "file",
    fileId: file.id,
    filenameSnapshot: file.filename,
    contentType: file.contentType,
  } as const;
  const artifact = {
    type: "artifact",
    artifactId: "9f5e6f8c-5d90-4a8e-9b2a-229df91df7c1",
    titleSnapshot: "Release checklist",
  } as const;
  const draft = await openDraft(
    797,
    [
      filePart,
      { type: "text", text: "\n  Review " },
      artifact,
      { type: "text", text: " before rollout\n\nConfirm metrics  \n\n" },
    ],
    [file],
  );
  await expect(findEnabledButton("Remove notes.txt")).resolves.toBeVisible();
  await draft.saveAgain();
  const sent = await draft.send();
  expect(sent.userMessage?.parts).toStrictEqual([
    filePart,
    { type: "text", text: "Review " },
    artifact,
    { type: "text", text: " before rollout\n\nConfirm metrics" },
    expect.objectContaining({ type: "model" }),
  ]);
  expect(sent.prompt).toBe(
    "Review Release checklist before rollout\n\nConfirm metrics",
  );
});

test("Sending an attachment draft with only whitespace text omits the blank text part", async () => {
  const file = continuityAttachment(796, 1, "capture.png", "image/png");
  const filePart = {
    type: "file",
    fileId: file.id,
    filenameSnapshot: file.filename,
    contentType: file.contentType,
  } as const;
  const draft = await openDraft(
    796,
    [filePart, { type: "text", text: "  \n\n" }],
    [file],
  );
  await expect(findEnabledButton("Remove capture.png")).resolves.toBeVisible();
  const sent = await draft.send();
  expect(sent.userMessage?.parts).toStrictEqual([
    filePart,
    expect.objectContaining({ type: "model" }),
  ]);
});

test("user-message-document-016 A restored suggestion keeps its feedback while the linked message shows its title", async () => {
  const suggestion = suggestionContextPart({
    suggestionId: "1163d0a5-ddcf-4039-89e8-ff57b6978069",
    draftId: "9608fa1a-497b-4f23-a16f-8a8dc28aba35",
    optionId: "custom",
    titleSnapshot: "Renew the lease",
    rationaleSnapshot: "The lease expires next quarter",
    contextVersion: "verified-lease",
    attachmentIds: [],
  });
  const source = "PROPERTY-204";
  const direction = "Compare the two renewal periods";
  const parts: UserMessageDocument["parts"] = [
    { type: "text", text: "Prepare the renewal" },
    suggestion,
    {
      type: "feedback",
      quote: "See annex " + source + " for the revised terms",
      note: [{ type: "text", text: direction }],
    },
  ];
  const draft = await openDraft(799, parts);
  expect(draft.editor.textContent).toContain(direction);
  await draft.saveAgain();
  const sent = await draft.send();
  expect(sent.prompt).toContain(source);
  expect(sent.prompt).toContain(direction);
  const doc = sent.userMessage;
  if (!doc) {
    throw new Error("The sent request omitted the suggestion document");
  }
  const display = await installCorrespondence(context, draft.threadId, () => {
    return doc;
  })();
  expect(display).toContain("Renew the lease");
  expect(display).not.toContain(source);
});

test("The restored briefing retains both files and preserves both conversation references in the submitted deck instructions", async () => {
  const files = [
    continuityAttachment(946, 1, "quarterly.pdf", "application/pdf"),
    continuityAttachment(946, 2, "figures.csv", "text/csv"),
  ];
  const fileParts = files.map((file) => {
    return {
      type: "file" as const,
      fileId: file.id,
      filenameSnapshot: file.filename,
      contentType: file.contentType,
    };
  });
  const parts: UserMessageDocument["parts"] = [
    ...fileParts,
    {
      type: "template",
      titleSnapshot: "Quarterly slides",
      template: {
        type: "presentation",
        selection: { templateId: "quarterly-update" },
      },
    },
    { type: "text", text: "First review\nthen quote " },
    {
      type: "chat_thread",
      threadId: crypto.randomUUID(),
      titleSnapshot: "North notes",
    },
    { type: "text", text: " and " },
    {
      type: "chat_thread",
      threadId: crypto.randomUUID(),
      titleSnapshot: "South notes",
    },
    { type: "text", text: " before sign-off." },
  ];
  const draft = await openDraft(946, parts, files);
  for (const file of files) {
    await expect(
      findEnabledButton("Remove " + file.filename),
    ).resolves.toBeVisible();
  }
  await draft.saveAgain();
  const result = await draft.send();
  expect(result.userMessage?.parts.slice(0, parts.length)).toStrictEqual(parts);
  expect(result.prompt).toMatch(
    /Quarterly slides.*First review\s+then quote.*North notes.*South notes.*before sign-off\./su,
  );
});
