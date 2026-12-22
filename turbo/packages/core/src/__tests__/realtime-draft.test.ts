import { expect, it } from "vitest";
import type { UserMessageInputPart } from "@okouai/api-contracts/contracts/chat-threads";
import {
  editDraft,
  emptyDraft,
  mergeDraft,
  type DraftContent,
} from "../realtime-draft";

const artifact = {
  type: "artifact" as const,
  artifactId: "11111111-1111-4111-8111-111111111111",
  titleSnapshot: "Report",
};
const file = {
  type: "file" as const,
  fileId: "plan",
  filenameSnapshot: "plan.pdf",
  contentType: "application/pdf",
};
const edit = { type: "text" as const, text: "!" };

function draft(...parts: UserMessageInputPart[]): DraftContent {
  const files = parts.filter((part) => {
    return part.type === "file";
  });
  return {
    draftUserMessage: parts.length ? { version: 1, parts } : null,
    draftAttachments: files.length
      ? files.map((part) => {
          return {
            id: part.fileId,
            filename: part.filenameSnapshot,
            contentType: part.contentType,
            size: 8,
            url: "/artifacts/" + part.fileId,
          };
        })
      : null,
  };
}

function concurrent(
  base: DraftContent,
  left: DraftContent,
  right: DraftContent,
) {
  const initial = editDraft(emptyDraft(), base, 1);
  const a = editDraft(initial, left, 2);
  const b = editDraft(initial, right, 3);
  const merged = mergeDraft(a, b);
  expect(mergeDraft(b, a).content).toStrictEqual(merged.content);
  return merged;
}

it("keeps a native upload and a Web edit when Android removes the reference", () => {
  const { content } = concurrent(
    draft(artifact, file),
    draft(file),
    draft(file, artifact, edit),
  );
  expect(content).toStrictEqual(draft(edit, file));
});

it("keeps the Web upload and Android edit when Web removes the reference", () => {
  const { content } = concurrent(
    draft(file, artifact),
    draft(artifact, edit, file),
    draft(file),
  );
  expect(content).toStrictEqual(draft(file, edit));
});

it("retains only the surviving upload and its metadata across a body edit", () => {
  const another = { ...file, fileId: "second" };
  const { content } = concurrent(
    draft(file, artifact, another),
    draft(artifact, edit, file, another),
    draft(another, artifact),
  );
  expect(content).toStrictEqual(draft(artifact, edit, another));
});

const prefix = { type: "text" as const, text: "See 👋 " };
const quote = {
  type: "feedback" as const,
  quote: "Source",
  note: [prefix, artifact],
};

it("recognizes the same rich content after JSONB reorders object fields", () => {
  const stored = {
    note: [
      {
        titleSnapshot: artifact.titleSnapshot,
        type: artifact.type,
        artifactId: artifact.artifactId,
      },
    ],
    type: quote.type,
    quote: quote.quote,
    range: { end: 6, start: 0 },
    eventId: artifact.artifactId,
  };
  const sourced = {
    ...quote,
    eventId: stored.eventId,
    range: { start: 0, end: 6 },
  };
  const { content } = concurrent(
    draft(stored),
    draft({ ...sourced, note: [] }),
    draft({ ...sourced, note: [artifact, edit] }),
  );
  expect(content).toStrictEqual(draft({ ...sourced, note: [edit] }));
});

it("leaves an upload between edits even if both clients group their uploads", () => {
  const { content } = concurrent(
    draft(artifact, file, prefix),
    draft(prefix, file),
    draft(file, artifact, { ...prefix, text: prefix.text + "!" }),
  );
  expect(content).toStrictEqual(
    draft(file, { ...prefix, text: prefix.text + "!" }),
  );
});

it("preserves a concurrent deletion between two large pastes", () => {
  const paste = { ...prefix, text: "👋".repeat(800) };
  const { content } = concurrent(
    draft(prefix, artifact, edit),
    draft({ ...prefix, text: prefix.text + "!" }),
    draft(paste, artifact, paste),
  );
  expect(content).toStrictEqual(
    draft({ ...paste, text: paste.text + paste.text }),
  );
});

it("keeps a concurrent edit at the far end of a large paste", () => {
  const paste = "x".repeat(800);
  const { content } = concurrent(
    draft(prefix, artifact),
    draft({ ...prefix, text: paste + prefix.text }, artifact),
    draft({ ...prefix, text: "See 🐝 " }, artifact),
  );
  expect(content).toStrictEqual(
    draft({ ...prefix, text: paste + "See 🐝 " }, artifact),
  );
});

it("keeps files together when an upload and more text arrive in one save", () => {
  const initial = editDraft(emptyDraft(), draft(artifact), 1);
  const saved = editDraft(initial, draft(file, artifact, edit), 2);
  expect(mergeDraft(initial, saved).content).toStrictEqual(
    draft(artifact, edit, file),
  );
});

it("keeps the source and both edits through successive saves and a replay", () => {
  const sourced = {
    ...quote,
    eventId: artifact.artifactId,
    range: { start: 0, end: 6 },
  };
  const initial = editDraft(emptyDraft(), draft(sourced), 1);
  const updated = { ...sourced, note: [artifact] };
  const saved = editDraft(initial, draft(updated), 2);
  const remove = editDraft(saved, draft({ ...updated, note: [] }), 3);
  const type = editDraft(
    saved,
    draft({ ...updated, note: [artifact, edit] }),
    4,
  );
  const merged = mergeDraft(remove, type);
  const expected = draft({ ...sourced, note: [edit] });
  expect(merged.content).toStrictEqual(expected);
  expect(mergeDraft(merged.bytes, type).content).toStrictEqual(expected);
});

it("merges edits inside one quote and keeps the next edit on the merged note", () => {
  const { content, bytes } = concurrent(
    draft(quote),
    draft({ ...quote, note: [prefix] }),
    draft({ ...quote, note: [...quote.note, edit] }),
  );
  const merged = { ...quote, note: [{ ...prefix, text: "See 👋 !" }] };
  expect(content).toStrictEqual(draft(merged));
  const next = draft({ ...merged, note: [...merged.note, artifact] });
  expect(mergeDraft(bytes, editDraft(bytes, next, 4)).content).toStrictEqual(
    next,
  );
});

it("keeps repeated quotes independent when one is removed during a note edit", () => {
  const second = { ...quote, note: [edit] };
  const updated = { ...second, note: [edit, artifact] };
  const { content } = concurrent(
    draft(prefix, quote, second, edit),
    draft(edit, second, prefix),
    draft(prefix, quote, updated, edit),
  );
  expect(content).toStrictEqual(draft(edit, updated, prefix));
});

it("edits a note independently of adding a different quote", () => {
  const another = { ...quote, quote: "A different source" };
  const { content } = concurrent(
    draft(quote),
    draft({ ...quote, note: [prefix] }, another),
    draft({ ...quote, note: [...quote.note, edit] }),
  );
  expect(content).toStrictEqual(
    draft({ ...quote, note: [{ ...prefix, text: "See 👋 !" }] }, another),
  );
});

it("removing a quote also removes a concurrent note edit", () => {
  const { content } = concurrent(
    draft(quote),
    draft(),
    draft({ ...quote, note: [...quote.note, edit] }),
  );
  expect(content).toStrictEqual(draft());
});
