import { randomUUID } from "node:crypto";

import {
  chatThreadDraftContract,
  type PersistedAttachment,
  type UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  CLIENT_TYPE_ANDROID,
  CLIENT_TYPE_IOS,
  CLIENT_TYPE_HEADER,
  CLIENT_VERSION_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import { presentationPreferenceContextPart } from "@okouai/api-contracts/contracts/presentation-preference-context";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { chatThreadDraftGetRoutes } from "../chat-threads-draft-get";
import { createBddApi } from "./helpers/api-bdd";
import {
  createChatFilesBddApi,
  persistedAttachment,
} from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const runs = createRunsApi(context);

const malformedText = 'Keep "quotes", \\ and 👒; replace \udc52 and \ud83d.';
const repairedText = String.raw`Keep "quotes", \ and 👒; replace � and �.`;

interface DraftFixture {
  readonly actor: ReturnType<typeof bdd.user>;
  readonly threadId: string;
}

async function createDraftFixture(): Promise<DraftFixture> {
  const actor = bdd.user();
  const thread = await chat.createThread(actor, {
    title: `Draft ${randomUUID()}`,
  });
  return { actor, threadId: thread.id };
}

async function sendWithoutCredits(fixture: DraftFixture): Promise<void> {
  const sent = await chat.requestSendEvent(
    fixture.actor,
    {
      threadId: fixture.threadId,
      prompt: "Send the saved draft",
      clientEventId: randomUUID(),
    },
    [201],
  );
  if (sent.status !== 201) {
    throw new Error("Expected a no-credit message send");
  }
}

function draftDocument(text: string): UserMessageInputDocument {
  return { version: 1, parts: [{ type: "text", text }] };
}

function imageMessage(
  image: PersistedAttachment,
  text: string,
): UserMessageInputDocument {
  return {
    version: 1,
    parts: [
      {
        type: "file",
        fileId: image.id,
        filenameSnapshot: image.filename,
        contentType: image.contentType,
      },
      { type: "text", text },
    ],
  };
}

function draftBody(text: string) {
  return { draftUserMessage: draftDocument(text), draftAttachments: null };
}

function draftAttachment(): PersistedAttachment {
  return {
    id: "attachment-1",
    url: "https://files.example.com/attachment-1",
    filename: "notes.txt",
    contentType: "text/plain",
    size: 12,
  };
}

async function servedDraftText(fixture: DraftFixture): Promise<string | null> {
  const draft = await chat.readThreadDraft(fixture.actor, fixture.threadId);
  if (draft.draftUserMessage === null) {
    return null;
  }
  const [part] = draft.draftUserMessage.parts;
  if (part === undefined || part.type !== "text") {
    throw new Error("Expected a single text draft part");
  }
  return part.text;
}

function listedDraftIds(fixture: DraftFixture): Promise<readonly string[]> {
  return chat.listThreadDrafts(fixture.actor);
}

describe("thread drafts", () => {
  it("saves, replaces and clears the document and its attachments", async () => {
    const fixture = await createDraftFixture();
    await expect(servedDraftText(fixture)).resolves.toBeNull();
    await expect(listedDraftIds(fixture)).resolves.not.toContain(
      fixture.threadId,
    );

    const preset = {
      suggestion_id: randomUUID(),
      impression_id: randomUUID(),
      option_id: "review",
      option_position: 2,
    };
    await chat.patchThread(fixture.actor, fixture.threadId, {
      suggestionPreset: preset,
      draftUserMessage: draftDocument("first draft"),
      draftAttachments: [draftAttachment()],
    });
    const saved = await chat.readThreadDraft(fixture.actor, fixture.threadId);
    expect(saved.suggestionPreset).toStrictEqual(preset);
    expect(saved.draftUserMessage).toStrictEqual(draftDocument("first draft"));
    expect(saved.draftAttachments).toStrictEqual([draftAttachment()]);
    await expect(listedDraftIds(fixture)).resolves.toContain(fixture.threadId);

    await chat.patchThread(
      fixture.actor,
      fixture.threadId,
      draftBody("second draft"),
    );
    const replaced = await chat.readThreadDraft(
      fixture.actor,
      fixture.threadId,
    );
    expect(replaced.draftUserMessage).toStrictEqual(
      draftDocument("second draft"),
    );
    expect(replaced.suggestionPreset).toBeUndefined();
    expect(replaced.draftAttachments).toBeNull();

    await chat.patchThread(fixture.actor, fixture.threadId, {
      draftUserMessage: null,
      draftAttachments: null,
    });
    await expect(servedDraftText(fixture)).resolves.toBeNull();
    await expect(listedDraftIds(fixture)).resolves.not.toContain(
      fixture.threadId,
    );
  });

  it("keeps artifact-only drafts readable on every installed native draft route", async () => {
    const { actor, threadId } = await createDraftFixture();
    const draftUserMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        { type: "artifact", artifactId: randomUUID(), titleSnapshot: "Brief" },
      ],
    };
    const suggestionPreset = {
      suggestion_id: randomUUID(),
      impression_id: randomUUID(),
      option_id: "review",
      option_position: 1,
    };
    await chat.patchThread(actor, threadId, {
      suggestionPreset,
      draftUserMessage,
      draftAttachments: null,
    });
    const drafts = setupApp({ context, routes: chatThreadDraftGetRoutes })(
      chatThreadDraftContract,
    );
    for (const [client, version, readers] of [
      [CLIENT_TYPE_IOS, "0.73.0", [drafts.get, drafts.readComposer]],
      [CLIENT_TYPE_ANDROID, "0.83.2", [drafts.get]],
    ] as const) {
      for (const read of readers) {
        const response = await accept(
          read({
            headers: { authorization: "Bearer clerk-session" },
            extraHeaders: {
              [CLIENT_TYPE_HEADER]: client,
              [CLIENT_VERSION_HEADER]: version,
            },
            params: { id: threadId },
          }),
          [200],
        );
        expect(response.body).toStrictEqual({
          suggestionPreset,
          draftUserMessage: {
            version: 1,
            parts: [{ type: "text", text: "[Artifact: Brief]" }],
          },
          draftAttachments: null,
        });
      }
    }
    await expect(chat.readThreadDraft(actor, threadId)).resolves.toStrictEqual({
      suggestionPreset,
      draftUserMessage,
      draftAttachments: null,
    });
  });

  it("round-trips artifact quote snapshots without requiring an attachment", async () => {
    const { actor, threadId } = await createDraftFixture();
    const draftUserMessage: UserMessageInputDocument = {
      version: 1,
      parts: [
        {
          type: "feedback",
          quote: "Quoted before the file was renamed",
          note: [{ type: "text", text: "Clarify this paragraph" }],
          source: {
            type: "artifact",
            fileId: randomUUID(),
            filenameSnapshot: "original-name.md",
          },
        },
      ],
    };
    await chat.patchThread(actor, threadId, {
      draftUserMessage,
      draftAttachments: null,
    });
    await expect(chat.readThreadDraft(actor, threadId)).resolves.toStrictEqual({
      draftUserMessage,
      draftAttachments: null,
    });
    await expect(listedDraftIds({ actor, threadId })).resolves.toContain(
      threadId,
    );
  });

  it("saves rich draft edits containing unpaired surrogates", async () => {
    const { actor, threadId } = await createDraftFixture();
    const image = persistedAttachment(
      randomUUID(),
      "image.png",
      "image/png",
      23,
    );

    await chat.patchThread(actor, threadId, draftBody("earlier draft"));
    await chat.patchThread(actor, threadId, {
      draftUserMessage: imageMessage(image, malformedText),
      draftAttachments: [image],
    });

    await expect(chat.readThreadDraft(actor, threadId)).resolves.toStrictEqual({
      draftUserMessage: imageMessage(image, repairedText),
      draftAttachments: [image],
    });
  });

  it("keeps drafts separate per thread and per user", async () => {
    const fixture = await createDraftFixture();
    const sibling = await chat.createThread(fixture.actor, {
      title: `Sibling ${randomUUID()}`,
    });
    await chat.patchThread(fixture.actor, sibling.id, {
      draftUserMessage: null,
      draftAttachments: null,
    });
    await chat.patchThread(fixture.actor, fixture.threadId, draftBody("mine"));

    await expect(
      chat.readThreadDraft(fixture.actor, sibling.id),
    ).resolves.toStrictEqual({
      draftUserMessage: null,
      draftAttachments: null,
    });
    const foreign = bdd.user({ orgId: fixture.actor.orgId });
    await expect(chat.listThreadDrafts(foreign)).resolves.not.toContain(
      fixture.threadId,
    );
    await chat.requestReadThreadDraft(foreign, fixture.threadId, [404]);
    await chat.requestReadThreadDraft(fixture.actor, randomUUID(), [404]);
  });

  it("isolates drafts between the same user's workspaces", async () => {
    const fixture = await createDraftFixture();
    const other = bdd.user({ userId: fixture.actor.userId });
    await chat.patchThread(fixture.actor, fixture.threadId, draftBody("owned"));
    await chat.patchThread(
      other,
      fixture.threadId,
      draftBody("wrong workspace"),
      404,
    );
    await chat.patchThread(
      other,
      fixture.threadId,
      { draftUserMessage: null, draftAttachments: null },
      404,
    );
    await expect(chat.listThreadDrafts(other)).resolves.not.toContain(
      fixture.threadId,
    );
    await chat.requestReadThreadDraft(other, fixture.threadId, [404]);
    await expect(servedDraftText(fixture)).resolves.toBe("owned");
  });

  it("returns the same miss for another owner's private thread as for a deleted thread", async () => {
    const fixture = await createDraftFixture();
    await chat.patchThread(fixture.actor, fixture.threadId, draftBody("owned"));
    const peer = bdd.user({ orgId: fixture.actor.orgId });
    await chat.patchThread(peer, fixture.threadId, draftBody("not mine"), 404);
    await chat.patchThread(
      peer,
      fixture.threadId,
      { draftUserMessage: null, draftAttachments: null },
      404,
    );
    await expect(servedDraftText(fixture)).resolves.toBe("owned");
  });

  it("preserves installed clients' member drafts and empty responses on the original routes", async () => {
    const { actor, threadId } = await createDraftFixture();
    const legacy = chat.legacyThreadDraft(actor, threadId);
    const peer = chat.legacyThreadDraft(
      bdd.user({ orgId: actor.orgId }),
      threadId,
    );
    const empty = { draftUserMessage: null, draftAttachments: null };
    await legacy.save(draftBody("owner draft"));
    await expect(chat.readThreadDraft(actor, threadId)).resolves.toStrictEqual(
      draftBody("owner draft"),
    );
    await peer.save(draftBody("peer draft"));
    await expect(peer.read()).resolves.toStrictEqual(draftBody("peer draft"));
    await expect(legacy.read()).resolves.toStrictEqual(
      draftBody("owner draft"),
    );
    await chat.patchThread(actor, threadId, empty);
    await expect(legacy.read()).resolves.toStrictEqual(empty);
    await chat.deleteThread(actor, threadId);
    await legacy.save(draftBody("late save"));
    await expect(legacy.read()).resolves.toStrictEqual(empty);
    await legacy.save(empty);
  });

  it("removes the draft with the thread it belongs to", async () => {
    const fixture = await createDraftFixture();
    await chat.patchThread(
      fixture.actor,
      fixture.threadId,
      draftBody("deleted draft"),
    );
    await expect(listedDraftIds(fixture)).resolves.toContain(fixture.threadId);

    await chat.deleteThread(fixture.actor, fixture.threadId);
    await expect(
      chat.requestReadThreadDraft(fixture.actor, fixture.threadId, [404]),
    ).resolves.toMatchObject({
      body: { error: { code: "CHAT_THREAD_NOT_FOUND" } },
    });
    await expect(
      chat.patchThread(
        fixture.actor,
        fixture.threadId,
        draftBody("late save"),
        404,
      ),
    ).resolves.toMatchObject({
      body: { error: { code: "CHAT_THREAD_NOT_FOUND" } },
    });
    await chat.patchThread(
      fixture.actor,
      fixture.threadId,
      { draftUserMessage: null, draftAttachments: null },
      404,
    );

    await expect(listedDraftIds(fixture)).resolves.not.toContain(
      fixture.threadId,
    );
  });
});

describe("sends and drafts", () => {
  it("publishes a rich send containing unpaired surrogates", async () => {
    const { actor, threadId } = await createDraftFixture();
    await runs.ensurePersonalSubscriptionModel(actor);
    const image = persistedAttachment(
      randomUUID(),
      "image.png",
      "image/png",
      23,
    );
    chat.mockCompletedUploadObject(actor, image.id, image.filename, image.size);
    const clientEventId = randomUUID();

    await chat.requestSendEvent(
      actor,
      {
        threadId,
        clientEventId,
        prompt: malformedText,
        userMessage: imageMessage(image, malformedText),
      },
      [201],
    );

    const { events } = await chat.listThreadEvents(actor, threadId);
    const stored = events.find((event) => {
      return event.id === clientEventId;
    });
    expect(stored).toMatchObject({
      eventType: "input.prompt",
      userMessage: {
        version: 1,
        parts: [
          ...imageMessage(image, repairedText).parts,
          presentationPreferenceContextPart({ format: null }),
        ],
      },
    });
  });

  it("leaves the saved draft for the client to clear when a message is sent", async () => {
    const fixture = await createDraftFixture();
    await runs.ensurePersonalSubscriptionModel(fixture.actor);
    await chat.patchThread(fixture.actor, fixture.threadId, {
      draftUserMessage: draftDocument("saved before send"),
      draftAttachments: [draftAttachment()],
    });

    // The web client clears its draft with its own PATCH alongside the send;
    // the send itself does not touch `chat_thread_drafts`.
    await sendWithoutCredits(fixture);

    await expect(servedDraftText(fixture)).resolves.toBe("saved before send");
    await chat.patchThread(fixture.actor, fixture.threadId, {
      draftUserMessage: null,
      draftAttachments: null,
    });
    await expect(servedDraftText(fixture)).resolves.toBeNull();
    await expect(listedDraftIds(fixture)).resolves.not.toContain(
      fixture.threadId,
    );
  });
});
