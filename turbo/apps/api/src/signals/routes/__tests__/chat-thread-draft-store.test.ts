import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { randomUUID } from "node:crypto";
import type { input } from "zod";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import {
  chatThreadByIdContract,
  chatThreadDraftContract,
  chatThreadsContract,
  type UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { projectChatContract } from "@okouai/api-contracts/contracts/project-chat";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow, now } from "../../../lib/time";
import { chatEventsRoutes } from "../chat-events";
import { chatThreadRoutes } from "../chat-threads";
import { projectChatRoutes } from "../project-chat";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const sessionHeaders = Object.freeze({ authorization: "Bearer clerk-session" });

interface Member {
  readonly userId: string;
  readonly orgId: string;
}

function newMember(orgId = `org_${randomUUID()}`): Member {
  return { userId: `user_${randomUUID()}`, orgId };
}

function signIn(member: Member): void {
  createRouteMocks(context).clerk.session(member.userId, member.orgId);
}

function textDocument(text: string): UserMessageInputDocument {
  return { version: 1, parts: [{ type: "text", text }] };
}

function threadsClient(member: Member) {
  signIn(member);
  return setupApp({ context, routes: chatThreadRoutes });
}

async function createThread(member: Member): Promise<string> {
  const created = await accept(
    threadsClient(member)(chatThreadsContract).create({
      headers: sessionHeaders,
      body: {},
    }),
    [201],
  );
  return created.body.id;
}

function readDraft(member: Member, threadId: string) {
  return threadsClient(member)(chatThreadDraftContract).readComposer({
    headers: sessionHeaders,
    params: { id: threadId },
  });
}

async function recoverDraft(
  member: Member,
  id: string,
  replacementId?: string,
) {
  const { body } = await accept(
    threadsClient(member)(chatThreadDraftContract).get({
      headers: sessionHeaders,
      params: { id },
      query: { replacementId },
    }),
    [200],
  );
  return body;
}

function saveDraft(
  member: Member,
  threadId: string,
  body: input<typeof chatThreadDraftContract.saveComposer.body>,
) {
  return threadsClient(member)(chatThreadDraftContract).saveComposer({
    headers: sessionHeaders,
    params: { id: threadId },
    body,
  });
}

async function draftTransitions(member: Member, threadId: string) {
  const result = await accept(
    threadsClient(member)(chatThreadsContract).events({
      headers: sessionHeaders,
      query: {},
    }),
    [200],
  );
  return result.body.events
    .filter((event) => {
      return event.chatThreadId === threadId && event.kind === "sort_touched";
    })
    .map((event) => {
      return event.hasDraft;
    });
}

async function draftThreadIds(member: Member): Promise<string[]> {
  const listed = await accept(
    threadsClient(member)(chatThreadsContract).drafts({
      headers: sessionHeaders,
      query: {},
    }),
    [200],
  );
  return listed.body.draftThreadIds;
}

describe("thread drafts", () => {
  it("chat-thread-draft-store-001 saves, replaces and clears a draft with its attachment and preset", async () => {
    const owner = newMember();
    const threadId = await createThread(owner);

    await expect(readDraft(owner, threadId)).resolves.toMatchObject({
      status: 200,
      body: { draftUserMessage: null, draftAttachments: null },
    });
    await expect(draftThreadIds(owner)).resolves.not.toContain(threadId);

    const attachment = {
      id: randomUUID(),
      url: "https://cdn.example.test/artifacts/brief.pdf",
      filename: "brief.pdf",
      contentType: "application/pdf",
      size: 2048,
    };
    const suggestionPreset = {
      suggestion_id: randomUUID(),
      impression_id: randomUUID(),
      option_id: "outline",
      option_position: 2,
    };
    await accept(
      saveDraft(owner, threadId, {
        draftUserMessage: textDocument("Summarize the attached brief"),
        draftAttachments: [attachment],
        suggestionPreset,
      }),
      [204],
    );
    const saved = await accept(readDraft(owner, threadId), [200]);

    expect(saved.body).toStrictEqual({
      draftUserMessage: textDocument("Summarize the attached brief"),
      draftAttachments: [attachment],
      suggestionPreset,
    });
    await expect(draftThreadIds(owner)).resolves.toContain(threadId);

    await accept(
      saveDraft(owner, threadId, {
        draftUserMessage: textDocument("Just the text now"),
      }),
      [204],
    );
    const replaced = await accept(readDraft(owner, threadId), [200]);

    expect(replaced.body).toStrictEqual({
      draftUserMessage: textDocument("Just the text now"),
      draftAttachments: null,
    });

    await accept(saveDraft(owner, threadId, { draftUserMessage: null }), [204]);
    const cleared = await accept(readDraft(owner, threadId), [200]);

    expect(cleared.body).toStrictEqual({
      draftUserMessage: null,
      draftAttachments: null,
    });
    await expect(draftThreadIds(owner)).resolves.not.toContain(threadId);
    await expect(draftTransitions(owner, threadId)).resolves.toStrictEqual([
      true,
      false,
    ]);
  });

  it("round-trips computer spans in project chat drafts without binding matching plain text", async () => {
    const owner = newMember();
    const id = await createThread(owner);
    const project = setupApp({ context, routes: projectChatRoutes })(
      projectChatContract,
    );
    const request = { headers: sessionHeaders, params: { id } };
    const text = "@" + "a".repeat(119) + "🚀";
    const profile = { profileId: randomUUID(), name: "Work 🚀" };
    const span = {
      type: "text" as const,
      text,
      remoteDeviceId: randomUUID(),
      chromeProfiles: [profile],
    };
    const body: input<typeof projectChatContract.saveDraft.body> = {
      draftUserMessage: {
        version: 1,
        parts: [
          span,
          { type: "text", text },
          {
            type: "feedback",
            quote: "Review",
            note: [
              { type: "text", text: "@Mac", remoteDeviceId: randomUUID() },
            ],
          },
        ],
      },
      draftAttachments: null,
    };

    await accept(project.saveDraft({ ...request, body }), [204]);
    expect((await accept(project.draft(request), [200])).body).toStrictEqual(
      body,
    );

    for (const part of [
      { ...span, text: text + "x" },
      { ...span, text: "@Mac\0" },
      {
        type: "feedback" as const,
        quote: "Review",
        note: [
          { ...span, chromeProfiles: [{ ...profile, name: "Work\uD800" }] },
        ],
      },
    ]) {
      await accept(
        project.saveDraft({
          ...request,
          body: { ...body, draftUserMessage: { version: 1, parts: [part] } },
        }),
        [400],
      );
    }
    expect((await accept(readDraft(owner, id), [200])).body).toStrictEqual(
      body,
    );
  });

  it("chat-thread-draft-store-004 keeps drafts separate per thread and per member", async () => {
    const owner = newMember();
    const peer = newMember(owner.orgId);
    const clearedThreadId = await createThread(owner);
    const savedThreadId = await createThread(owner);

    await accept(
      saveDraft(owner, clearedThreadId, { draftUserMessage: null }),
      [204],
    );
    await accept(
      saveDraft(owner, savedThreadId, {
        draftUserMessage: textDocument("Owner's private note"),
      }),
      [204],
    );

    // A legacy peer can save a private draft without changing the owner's list.
    await accept(
      threadsClient(peer)(chatThreadByIdContract).patch({
        headers: sessionHeaders,
        params: { id: clearedThreadId },
        body: { draftUserMessage: textDocument("Peer note") },
      }),
      [204],
    );
    await expect(
      draftTransitions(owner, clearedThreadId),
    ).resolves.toStrictEqual([]);
    await expect(
      draftTransitions(peer, clearedThreadId),
    ).resolves.toStrictEqual([]);
    await expect(readDraft(owner, clearedThreadId)).resolves.toMatchObject({
      status: 200,
      body: { draftUserMessage: null, draftAttachments: null },
    });
    await expect(draftThreadIds(peer)).resolves.not.toContain(savedThreadId);
    await expect(readDraft(peer, savedThreadId)).resolves.toMatchObject({
      status: 404,
    });
    await expect(readDraft(owner, randomUUID())).resolves.toMatchObject({
      status: 404,
    });
  });

  it("chat-thread-draft-store-006 hides another member's private thread from draft writes", async () => {
    const owner = newMember();
    const peer = newMember(owner.orgId);
    const threadId = await createThread(owner);
    await accept(
      saveDraft(owner, threadId, {
        draftUserMessage: textDocument("Original owner draft"),
      }),
      [204],
    );

    await expect(
      saveDraft(peer, threadId, {
        draftUserMessage: textDocument("Peer overwrite"),
      }),
    ).resolves.toMatchObject({ status: 404 });
    await expect(
      saveDraft(peer, threadId, { draftUserMessage: null }),
    ).resolves.toMatchObject({ status: 404 });

    const ownerDraft = await accept(readDraft(owner, threadId), [200]);

    expect(ownerDraft.body.draftUserMessage).toStrictEqual(
      textDocument("Original owner draft"),
    );
  });

  it("chat-thread-draft-store-008 removes the draft together with its deleted thread", async () => {
    const owner = newMember();
    const threadId = await createThread(owner);
    await accept(
      saveDraft(owner, threadId, {
        draftUserMessage: textDocument("Draft before deletion"),
      }),
      [204],
    );
    await expect(draftThreadIds(owner)).resolves.toContain(threadId);

    await accept(
      threadsClient(owner)(chatThreadByIdContract).delete({
        headers: sessionHeaders,
        params: { id: threadId },
      }),
      [204],
    );

    const read = await readDraft(owner, threadId);
    const lateSave = await saveDraft(owner, threadId, {
      draftUserMessage: textDocument("Late draft"),
    });
    const clear = await saveDraft(owner, threadId, { draftUserMessage: null });

    expect(read).toMatchObject({
      status: 404,
      body: { error: { code: "CHAT_THREAD_NOT_FOUND" } },
    });
    expect(lateSave).toMatchObject({
      status: 404,
      body: { error: { code: "CHAT_THREAD_NOT_FOUND" } },
    });
    expect(clear.status).toBe(404);
    await expect(draftThreadIds(owner)).resolves.not.toContain(threadId);
  });
});

describe("sends and drafts", () => {
  it("chat-thread-draft-store-010 keeps the saved draft after a send until the client clears it", async () => {
    const owner = newMember();
    const threadId = await createThread(owner);
    const attachment = {
      id: randomUUID(),
      url: "https://cdn.example.test/artifacts/notes.txt",
      filename: "notes.txt",
      contentType: "text/plain",
      size: 12,
    };
    await accept(
      saveDraft(owner, threadId, {
        draftUserMessage: textDocument("Unsent follow-up"),
        draftAttachments: [attachment],
      }),
      [204],
    );

    signIn(owner);
    await accept(
      setupApp({ context, routes: chatEventsRoutes })(chatEventsContract).send({
        headers: sessionHeaders,
        body: {
          threadId,
          prompt: "Hello there",
          hasTextContent: true,
          clientEventId: randomUUID(),
          userMessage: textDocument("Hello there"),
        },
      }),
      [201],
    );
    const afterSend = await accept(readDraft(owner, threadId), [200]);

    expect(afterSend.body.draftUserMessage).toStrictEqual(
      textDocument("Unsent follow-up"),
    );

    await accept(saveDraft(owner, threadId, { draftUserMessage: null }), [204]);
    const cleared = await accept(readDraft(owner, threadId), [200]);

    expect(cleared.body).toStrictEqual({
      draftUserMessage: null,
      draftAttachments: null,
    });
    await expect(draftThreadIds(owner)).resolves.not.toContain(threadId);
  });
});

function syncDraft(
  member: Member,
  threadId: string,
  body: input<typeof chatThreadDraftContract.syncComposer.body>,
) {
  return threadsClient(member)(chatThreadDraftContract).syncComposer({
    headers: sessionHeaders,
    params: { id: threadId },
    body,
  });
}

test("concurrent thread edits retain inline references, attachment metadata and the private draft indicator", async () => {
  const member = newMember();
  const id = await createThread(member);
  const other = await createThread(member);
  await updateFeatureSwitchesForUser(context, member, { realtimeDrafts: true });
  const initial = (await accept(readDraft(member, id), [200])).body;
  const attachment = {
    id: randomUUID(),
    url: "https://cdn.example.test/one.pdf",
    filename: "one.pdf",
    size: 12,
    contentType: "application/pdf",
  };
  const file = {
    type: "file" as const,
    fileId: attachment.id,
    filenameSnapshot: attachment.filename,
    contentType: attachment.contentType,
  };
  const reference = {
    type: "chat_thread" as const,
    threadId: other,
    titleSnapshot: "Other",
  };
  const left = syncDraft(member, id, {
    sync: initial.sync,
    draftUserMessage: { version: 1, parts: [reference, file] },
    draftAttachments: [attachment],
  });
  const right = syncDraft(member, id, {
    sync: initial.sync,
    draftUserMessage: textDocument("hello"),
  });
  await Promise.all([accept(left, [200]), accept(right, [200])]);
  const view = (await accept(readDraft(member, id), [200])).body;
  expect(context.mocks.ably.publish).toHaveBeenCalledWith(
    "draftChanged:" + id,
    {
      epoch: view.sync?.epoch,
      revision: view.sync?.revision,
      signature: view.sync?.signature,
    },
  );
  expect(view.draftUserMessage?.parts).toStrictEqual(
    expect.arrayContaining([reference, file, { type: "text", text: "hello" }]),
  );
  expect(view.draftAttachments).toStrictEqual([attachment]);
  await expect(draftThreadIds(member)).resolves.toContain(id);
  await accept(
    syncDraft(member, other, { sync: view.sync, draftUserMessage: null }),
    [400],
  );
  await accept(
    syncDraft(member, id, { sync: view.sync, draftUserMessage: null }),
    [200],
  );
  await expect(draftThreadIds(member)).resolves.not.toContain(id);
  expect((await accept(readDraft(member, id), [200])).body.sync?.epoch).toBe(0);
  await expect(draftTransitions(member, id)).resolves.toStrictEqual([
    true,
    false,
  ]);
});

test("an independent follow-up cannot merge away a completed edit of the rejected draft", async () => {
  const member = newMember();
  const id = await createThread(member);
  await updateFeatureSwitchesForUser(context, member, { realtimeDrafts: true });
  const initial = (await accept(readDraft(member, id), [200])).body;
  const original = await accept(
    syncDraft(member, id, {
      sync: initial.sync,
      draftUserMessage: textDocument("ABC"),
    }),
    [200],
  );
  const remote = await accept(
    syncDraft(member, id, {
      sync: original.body.sync,
      draftUserMessage: textDocument("B"),
    }),
    [200],
  );
  const replacement = { id: randomUUID(), revision: 1 };
  const stale = await accept(
    syncDraft(member, id, {
      sync: original.body.sync,
      sent: "replaceIfUnchanged",
      replacement,
      draftUserMessage: textDocument("C"),
    }),
    [200],
  );
  expect(stale.body).toStrictEqual({ sync: remote.body.sync, refresh: true });
  const current = await recoverDraft(member, id, replacement.id);
  expect(current.draftUserMessage).toStrictEqual(textDocument("B"));
  expect(current.sync).toStrictEqual(remote.body.sync);
  expect(current.replacement).toBeUndefined();
  await expect(draftThreadIds(member)).resolves.toContain(id);
  await expect(draftTransitions(member, id)).resolves.toStrictEqual([true]);
});

test("an uncontested replacement is saved once and remains editable in the same epoch", async () => {
  const member = newMember();
  const id = await createThread(member);
  await updateFeatureSwitchesForUser(context, member, { realtimeDrafts: true });
  const initial = (await accept(readDraft(member, id), [200])).body;
  const original = await accept(
    syncDraft(member, id, {
      sync: initial.sync,
      draftUserMessage: textDocument("Original"),
    }),
    [200],
  );
  const replacement = {
    sync: original.body.sync,
    sent: "replaceIfUnchanged" as const,
    replacement: { id: randomUUID(), revision: 7 },
    draftUserMessage: textDocument("ABC"),
  };
  const saved = await accept(syncDraft(member, id, replacement), [200]);
  expect(saved.body.refresh).toBeFalsy();
  expect(saved.body.sync.epoch).toBe(original.body.sync.epoch);
  const replay = await accept(syncDraft(member, id, replacement), [200]);
  expect(replay.body).toStrictEqual({ sync: saved.body.sync, refresh: true });
  const current = await recoverDraft(member, id, replacement.replacement.id);
  expect(current.draftUserMessage).toStrictEqual(replacement.draftUserMessage);
  expect(current.sync).toStrictEqual(saved.body.sync);
  expect(current.replacement).toStrictEqual({
    ...replacement.replacement,
    sync: saved.body.sync,
  });

  // Both editors saw ABC. Their ordinary edits should keep both deletions.
  for (const text of ["AB", "BC"]) {
    await accept(
      syncDraft(member, id, {
        sync: current.sync,
        sent: false,
        draftUserMessage: textDocument(text),
      }),
      [200],
    );
  }
  const merged = await recoverDraft(member, id, replacement.replacement.id);
  expect(merged.draftUserMessage).toStrictEqual(textDocument("B"));
  expect(merged.replacement).toStrictEqual(current.replacement);
  expect(merged.sync).not.toStrictEqual(current.sync);
  await expect(draftTransitions(member, id)).resolves.toStrictEqual([true]);
});

test("erasure preserves the merge base and delivery retains only the saved edit identity", async () => {
  const member = newMember();
  const id = await createThread(member);
  await updateFeatureSwitchesForUser(context, member, { realtimeDrafts: true });
  const { sync } = await recoverDraft(member, id);
  const replacement = { id: randomUUID(), revision: 3 };
  const saved = await accept(
    syncDraft(member, id, {
      sync,
      sent: "replaceIfUnchanged",
      replacement,
      draftUserMessage: textDocument("C"),
    }),
    [200],
  );
  const other = await recoverDraft(member, id);
  expect(other.replacement).toBeUndefined();
  expect(
    (await recoverDraft(member, id, randomUUID())).replacement,
  ).toBeUndefined();
  expect(
    (await accept(readDraft(member, id), [200])).body.replacement,
  ).toBeUndefined();
  await accept(
    syncDraft(member, id, { sync: other.sync, draftUserMessage: null }),
    [200],
  );
  const erased = await recoverDraft(member, id, replacement.id);
  expect(erased.draftUserMessage).toBeNull();
  expect(erased.replacement).toStrictEqual({
    ...replacement,
    sync: saved.body.sync,
  });
  await expect(draftThreadIds(member)).resolves.not.toContain(id);

  // Android can continue its own edit against C after another device removed C.
  await accept(
    syncDraft(member, id, {
      sync: erased.replacement?.sync,
      draftUserMessage: textDocument("CD"),
    }),
    [200],
  );
  const updated = await recoverDraft(member, id, replacement.id);
  expect(updated.draftUserMessage).toStrictEqual(textDocument("D"));
  expect(updated.replacement).toStrictEqual(erased.replacement);
  await accept(
    syncDraft(member, id, {
      sync: updated.sync,
      sent: "ifUnchanged",
      draftUserMessage: null,
    }),
    [200],
  );
  const reset = await recoverDraft(member, id, replacement.id);
  expect(reset.draftUserMessage).toBeNull();
  expect(reset.replacement).toStrictEqual(replacement);
  await accept(
    syncDraft(member, id, {
      sync: reset.sync,
      draftUserMessage: textDocument("B"),
    }),
    [200],
  );
  const next = await recoverDraft(member, id, replacement.id);
  expect(next.draftUserMessage).toStrictEqual(textDocument("B"));
  expect(next.replacement).toStrictEqual(replacement);
  expect((await recoverDraft(member, id)).replacement).toBeUndefined();
});

test("equal replacements keep the winning writer, including on an explicit erase", async () => {
  const member = newMember();
  const id = await createThread(member);
  await updateFeatureSwitchesForUser(context, member, { realtimeDrafts: true });
  const { sync } = (await accept(readDraft(member, id), [200])).body;
  const replacement = { id: randomUUID(), revision: 1 };
  const draft = { sync, draftUserMessage: textDocument("C") };
  const guarded = { ...draft, sent: "replaceIfUnchanged" as const };
  await accept(syncDraft(member, id, guarded), [400]);
  await accept(syncDraft(member, id, { ...draft, replacement }), [400]);
  const saved = await accept(
    syncDraft(member, id, { ...guarded, replacement }),
    [200],
  );
  const stale = await accept(
    syncDraft(member, id, {
      ...guarded,
      replacement: { id: randomUUID(), revision: 1 },
    }),
    [200],
  );
  expect(stale.body).toStrictEqual({ sync: saved.body.sync, refresh: true });
  const current = await recoverDraft(member, id, replacement.id);
  expect(current.replacement).toStrictEqual({
    ...replacement,
    sync: saved.body.sync,
  });
  expect(current.sync).toStrictEqual(saved.body.sync);

  const erase = { id: randomUUID(), revision: 2 };
  await accept(
    syncDraft(member, id, {
      sync: current.sync,
      sent: "replaceIfUnchanged",
      replacement: erase,
      draftUserMessage: null,
    }),
    [200],
  );
  const cleared = await recoverDraft(member, id, erase.id);
  expect(cleared.draftUserMessage).toBeNull();
  expect(cleared.replacement).toStrictEqual({ ...erase, sync: cleared.sync });
  expect(
    (await recoverDraft(member, id, replacement.id)).replacement,
  ).toStrictEqual(replacement);
  await expect(draftThreadIds(member)).resolves.not.toContain(id);
});

test("a lost save is still acknowledged after other replacements and deliveries", async () => {
  const member = newMember();
  const id = await createThread(member);
  await updateFeatureSwitchesForUser(context, member, { realtimeDrafts: true });
  const first = { id: randomUUID(), revision: 7 };
  const second = { id: randomUUID(), revision: 2 };
  const third = { id: randomUUID(), revision: 4 };
  const start = now();
  const day = 24 * 60 * 60 * 1000;
  mockNow(start);
  let { sync } = await recoverDraft(member, id);
  async function replace(text: string, replacement: typeof first) {
    const { body } = await accept(
      syncDraft(member, id, {
        sync,
        sent: "replaceIfUnchanged",
        replacement,
        draftUserMessage: textDocument(text),
      }),
      [200],
    );
    expect(body.refresh).toBeFalsy();
    sync = body.sync;
  }
  async function deliver() {
    const { body } = await accept(
      syncDraft(member, id, {
        sync,
        sent: "ifUnchanged",
        draftUserMessage: null,
      }),
      [200],
    );
    expect(body.refresh).toBeFalsy();
    sync = body.sync;
  }

  await replace("C", first);
  await deliver();
  mockNow(start + day);
  await replace("X", second);
  mockNow(start + 2 * day);
  await replace("B", third);
  const latest = await recoverDraft(member, id);
  expect(latest.draftUserMessage).toStrictEqual(textDocument("B"));
  expect(latest.replacement).toBeUndefined();
  for (const receipt of [first, second, { ...third, sync }]) {
    await expect(recoverDraft(member, id, receipt.id)).resolves.toStrictEqual({
      ...latest,
      replacement: receipt,
    });
  }

  await deliver();
  mockNow(start + 31 * day - 1);
  const cleared = await recoverDraft(member, id, first.id);
  expect(cleared.draftUserMessage).toBeNull();
  expect(cleared.replacement).toStrictEqual(first);
  await expect(draftThreadIds(member)).resolves.not.toContain(id);

  // Retention starts at supersession. Later writes cannot extend it.
  mockNow(start + 31 * day);
  expect(
    (await recoverDraft(member, id, first.id)).replacement,
  ).toBeUndefined();
  expect((await recoverDraft(member, id, second.id)).replacement).toStrictEqual(
    second,
  );
  expect((await recoverDraft(member, id, third.id)).replacement).toStrictEqual(
    third,
  );
});

test("a delayed delivery clears only the submitted version of a private draft", async () => {
  const member = newMember();
  const id = await createThread(member);
  await updateFeatureSwitchesForUser(context, member, { realtimeDrafts: true });
  const initial = (await accept(readDraft(member, id), [200])).body;
  const document = textDocument("Please check this again");
  const saved = await accept(
    syncDraft(member, id, { sync: initial.sync, draftUserMessage: document }),
    [200],
  );
  const receipt = {
    sync: saved.body.sync,
    draftUserMessage: null,
    sent: "ifUnchanged" as const,
  };
  const newer = await accept(
    syncDraft(member, id, {
      sync: saved.body.sync,
      draftUserMessage: document,
    }),
    [200],
  );
  const stale = await accept(syncDraft(member, id, receipt), [200]);
  expect(stale.body).toStrictEqual({ sync: newer.body.sync, refresh: true });
  expect(
    (await accept(readDraft(member, id), [200])).body.draftUserMessage,
  ).toStrictEqual(document);
  await expect(draftThreadIds(member)).resolves.toContain(id);
  const cleared = await accept(
    syncDraft(member, id, { ...receipt, sync: newer.body.sync }),
    [200],
  );
  expect(cleared.body).toMatchObject({ refresh: false });
  expect(cleared.body.sync.epoch).toBe(newer.body.sync.epoch + 1);
  expect(
    (await accept(readDraft(member, id), [200])).body.draftUserMessage,
  ).toBeNull();
  await expect(draftTransitions(member, id)).resolves.toStrictEqual([
    true,
    false,
  ]);
});

test("a send clears the last autosave and a repeated receipt preserves the next thread draft", async () => {
  const member = newMember();
  const id = await createThread(member);
  await updateFeatureSwitchesForUser(context, member, { realtimeDrafts: true });
  const { sync } = (await accept(readDraft(member, id), [200])).body;
  const receipt = { sync, draftUserMessage: null, sent: true };
  await accept(
    syncDraft(member, id, { sync, draftUserMessage: textDocument("First") }),
    [200],
  );
  const sent = await accept(syncDraft(member, id, receipt), [200]);
  expect(sent.body.sync.epoch).toBe(1);
  await expect(draftThreadIds(member)).resolves.not.toContain(id);

  const next = textDocument("Next");
  await accept(
    syncDraft(member, id, { sync: sent.body.sync, draftUserMessage: next }),
    [200],
  );
  await accept(syncDraft(member, id, receipt), [200]);
  const draft = (await accept(readDraft(member, id), [200])).body;
  expect(draft.draftUserMessage).toStrictEqual(next);
  expect(draft.sync?.epoch).toBe(1);
  await expect(draftTransitions(member, id)).resolves.toStrictEqual([
    true,
    false,
    true,
  ]);
});
