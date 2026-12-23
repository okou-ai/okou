import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { randomUUID } from "node:crypto";
import type { input } from "zod";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { composerDraftRoutes } from "../composer-draft";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

interface Member {
  readonly userId: string;
  readonly orgId: string;
}

function newMember(orgId = `org_${randomUUID()}`): Member {
  return { userId: `user_${randomUUID()}`, orgId };
}

function drafts(member: Member) {
  createRouteMocks(context).clerk.session(member.userId, member.orgId);
  return setupApp({ context, routes: composerDraftRoutes })(
    composerDraftContract,
  );
}

function readDraft(member: Member) {
  return accept(drafts(member).get({ headers }), [200]);
}

function saveDraft(
  member: Member,
  body: input<typeof composerDraftContract.patch.body>,
) {
  return drafts(member).patch({ headers, body });
}

function textDocument(text: string): UserMessageInputDocument {
  return { version: 1, parts: [{ type: "text", text }] };
}

test("composer-draft-002 stores, replaces and clears the member's composer draft", async () => {
  const member = newMember();
  const fileId = randomUUID();
  const clipId = randomUUID();
  const attachment = {
    id: fileId,
    url: "https://cdn.example.test/artifacts/plan.pdf",
    filename: "plan.pdf",
    contentType: "application/pdf",
    size: 4096,
  };
  const filePart = {
    type: "file" as const,
    fileId,
    filenameSnapshot: "plan.pdf",
    contentType: "application/pdf",
  };
  const feedbackParts = [
    {
      type: "feedback" as const,
      quote: "the earlier answer",
      note: [{ type: "text" as const, text: "Shorter please" }],
      eventId: randomUUID(),
      range: { start: 0, end: 10 },
    },
    {
      type: "feedback" as const,
      quote: "slide two",
      note: [{ type: "text" as const, text: "Use a chart" }],
      source: {
        type: "artifact" as const,
        fileId: randomUUID(),
        filenameSnapshot: "deck.pptx",
        artifactId: randomUUID(),
      },
    },
    {
      type: "feedback" as const,
      quote: "Dear team",
      note: [{ type: "text" as const, text: "Warmer greeting" }],
      source: {
        type: "mail" as const,
        id: randomUUID(),
        status: "sent" as const,
        sentId: randomUUID(),
      },
    },
  ];
  const document: UserMessageInputDocument = {
    version: 1,
    parts: [
      filePart,
      { type: "voice", clips: [{ fileId: clipId }] },
      { type: "text", text: "Review the plan" },
      ...feedbackParts,
    ],
  };

  await accept(
    saveDraft(member, {
      draftUserMessage: document,
      draftAttachments: [attachment],
    }),
    [204],
  );

  const ordinary = await readDraft(member);
  expect(ordinary.body).toStrictEqual({
    draftUserMessage: document,
    draftAttachments: [attachment],
  });

  await accept(
    saveDraft(member, { draftUserMessage: textDocument("Just text now") }),
    [204],
  );
  const replaced = await readDraft(member);
  expect(replaced.body).toStrictEqual({
    draftUserMessage: textDocument("Just text now"),
    draftAttachments: null,
  });

  await accept(saveDraft(member, { draftUserMessage: null }), [204]);
  const cleared = await readDraft(member);
  expect(cleared.body).toStrictEqual({
    draftUserMessage: null,
    draftAttachments: null,
  });
});

test("composer-draft-003 rejects attachments without a message and keeps the saved draft", async () => {
  const member = newMember();
  await accept(
    saveDraft(member, { draftUserMessage: textDocument("Keep me") }),
    [204],
  );

  await accept(
    saveDraft(member, {
      draftUserMessage: null,
      draftAttachments: [
        {
          id: randomUUID(),
          url: "https://cdn.example.test/artifacts/photo.png",
          filename: "photo.png",
          contentType: "image/png",
          size: 512,
        },
      ],
    }),
    [400],
  );

  const readback = await readDraft(member);
  expect(readback.body).toStrictEqual({
    draftUserMessage: textDocument("Keep me"),
    draftAttachments: null,
  });
});

test("composer-draft-005 keeps each member's draft private within one workspace", async () => {
  const first = newMember();
  const second = newMember(first.orgId);
  await accept(
    saveDraft(first, { draftUserMessage: textDocument("First member draft") }),
    [204],
  );

  const initial = await readDraft(second);
  expect(initial.body).toStrictEqual({
    draftUserMessage: null,
    draftAttachments: null,
  });

  await accept(
    saveDraft(second, {
      draftUserMessage: textDocument("Second member draft"),
    }),
    [204],
  );

  const firstRead = await readDraft(first);
  const secondRead = await readDraft(second);
  expect(firstRead.body).toStrictEqual({
    draftUserMessage: textDocument("First member draft"),
    draftAttachments: null,
  });
  expect(secondRead.body).toStrictEqual({
    draftUserMessage: textDocument("Second member draft"),
    draftAttachments: null,
  });
});

test("draft reads expose the computer label and identity in text spans and feedback notes", async () => {
  const member = newMember();
  const deviceId = randomUUID();
  const reference = {
    type: "remote_device" as const,
    deviceId,
    nameSnapshot: "Studio Mac",
  };
  await accept(
    saveDraft(member, {
      draftUserMessage: {
        version: 1,
        parts: [
          reference,
          { type: "text", text: " Check storage" },
          { type: "feedback", quote: "disk report", note: [reference] },
        ],
      },
      draftAttachments: null,
    }),
    [204],
  );
  const text = { type: "text", text: "@Studio Mac", remoteDeviceId: deviceId };
  expect((await readDraft(member)).body.draftUserMessage?.parts).toStrictEqual([
    text,
    { type: "text", text: " Check storage" },
    { type: "feedback", quote: "disk report", note: [text] },
  ]);
});

function syncDraft(
  member: Member,
  body: input<typeof composerDraftContract.patch.body>,
) {
  return drafts(member).sync({ headers, body });
}

test("realtime composer merges edits from the same rich draft and fences pre-send snapshots", async () => {
  const member = newMember();
  await accept(
    saveDraft(member, { draftUserMessage: textDocument("明天🍵开会") }),
    [204],
  );
  await updateFeatureSwitchesForUser(context, member, { realtimeDrafts: true });
  const first = (await readDraft(member)).body.sync;
  expect(first).toBeDefined();
  const write = (text: string) => {
    return accept(
      syncDraft(member, { sync: first, draftUserMessage: textDocument(text) }),
      [200],
    );
  };
  const saved = (await write("明天🍵一起开会")).body.sync;
  expect(context.mocks.ably.publish).toHaveBeenCalledWith("draftChanged:new", {
    epoch: saved.epoch,
    revision: saved.revision,
    signature: saved.signature,
  });
  await write("明天🍵开会吗？");
  await write("明天🍵开会吗？");
  const merged = (await readDraft(member)).body;
  expect(merged.draftUserMessage).toStrictEqual(
    textDocument("明天🍵一起开会吗？"),
  );
  await accept(
    syncDraft(member, { sync: merged.sync, draftUserMessage: null }),
    [200],
  );
  const cleared = (await readDraft(member)).body;
  expect(context.mocks.ably.publish).toHaveBeenCalledWith("draftChanged:new", {
    epoch: cleared.sync?.epoch,
    revision: cleared.sync?.revision,
    signature: cleared.sync?.signature,
  });
  expect(cleared.draftUserMessage).toBeNull();
  expect(cleared.sync?.epoch).toBe(first?.epoch);
  await write("明天🍵开会，补充");
  expect((await readDraft(member)).body.draftUserMessage).toStrictEqual(
    textDocument("，补充"),
  );
  await accept(
    syncDraft(member, {
      sync: cleared.sync,
      draftUserMessage: null,
      sent: true,
    }),
    [200],
  );
  context.mocks.ably.publish.mockClear();
  await write("stale");
  const reset = (await readDraft(member)).body;
  expect(context.mocks.ably.publish).toHaveBeenCalledWith("draftChanged:new", {
    epoch: reset.sync?.epoch,
    revision: reset.sync?.revision,
    signature: reset.sync?.signature,
  });
  expect(reset.draftUserMessage).toBeNull();
  expect(reset.sync?.epoch).toBe(1);
  expect(reset.sync?.ydoc).toBe("AAA=");
});

test("realtime composer merges a note from a saved draft across upload layouts and a retry", async () => {
  const member = newMember();
  const attachment = {
    id: randomUUID(),
    url: "https://cdn.example.test/artifacts/plan.pdf",
    filename: "plan.pdf",
    contentType: "application/pdf",
    size: 4096,
  };
  const file = {
    type: "file" as const,
    fileId: attachment.id,
    filenameSnapshot: attachment.filename,
    contentType: attachment.contentType,
  };
  const artifact = {
    type: "artifact" as const,
    artifactId: randomUUID(),
    titleSnapshot: "Plan",
  };
  const quote = {
    type: "feedback" as const,
    quote: "Source",
    eventId: randomUUID(),
    range: { start: 0, end: 6 },
    note: [artifact],
  };
  const draftAttachments = [attachment];
  await accept(
    saveDraft(member, {
      draftUserMessage: { version: 1, parts: [quote, file] },
      draftAttachments,
    }),
    [204],
  );
  await updateFeatureSwitchesForUser(context, member, { realtimeDrafts: true });
  const { sync } = (await readDraft(member)).body;
  const write = (parts: UserMessageInputDocument["parts"]) => {
    return accept(
      syncDraft(member, {
        sync,
        draftUserMessage: { version: 1, parts },
        draftAttachments,
      }),
      [200],
    );
  };
  const text = { type: "text" as const, text: "!" };
  const typed = { ...quote, note: [artifact, text] };
  await write([{ ...quote, note: [] }, file]);
  await write([file, typed]);
  await write([file, typed]);
  const saved = (await readDraft(member)).body;
  expect(saved.draftUserMessage).toStrictEqual({
    version: 1,
    parts: [{ ...quote, note: [text] }, file],
  });
  expect(saved.draftAttachments).toStrictEqual(draftAttachments);
});

test("an alpha draft cannot be overwritten through the legacy or another member's baseline", async () => {
  const alice = newMember();
  const bob = newMember(alice.orgId);
  await updateFeatureSwitchesForUser(context, alice, { realtimeDrafts: true });
  const sync = (await readDraft(alice)).body.sync;
  await updateFeatureSwitchesForUser(context, bob, { realtimeDrafts: true });
  await accept(
    syncDraft(bob, { sync, draftUserMessage: textDocument("foreign") }),
    [400],
  );
  await accept(
    saveDraft(bob, { draftUserMessage: textDocument("legacy") }),
    [400],
  );
  expect((await readDraft(bob)).body.draftUserMessage).toBeNull();
});
