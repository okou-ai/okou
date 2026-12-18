import { createHash, createHmac } from "node:crypto";
import { command, computed } from "ccstate";
import { and, eq } from "drizzle-orm";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  editDraft,
  emptyDraft,
  mergeDraft,
  type DraftContent,
} from "@okouai/core/realtime-draft";
import {
  readStoredDraftMessage,
  type DraftSnapshot,
} from "@okouai/api-contracts/validators/chat-threads";
import type { ChatThreadDraftRequest } from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatThreadDrafts } from "@okouai/db/schema/chat-thread-draft";
import { composerDrafts } from "@okouai/db/schema/composer-draft";
import { organizationAuthContext$ } from "../auth/auth-context";
import { nowDate } from "../../lib/time";
import { env } from "../../lib/env";
import { badRequestMessage, chatThreadNotFound } from "../../lib/error";
import { db$, writeDb$, type ReadonlyDb } from "../external/db";
import { publishChatDatabaseSignal } from "../external/realtime";
import { createUserFeatureSwitchContext } from "./feature-switches.service";
import { persistChatThreadDraft$ } from "./chat-thread-draft-write.service";
import { canWriteProjectReferences } from "./project-reference.service";
import { repairUserMessageText } from "./chat-user-message.service";

const features$ = createUserFeatureSwitchContext(organizationAuthContext$);
export const realtimeDrafts$ = computed(async (get) => {
  return isFeatureEnabled(
    FeatureSwitchKey.RealtimeDrafts,
    await get(features$),
  );
});

interface Target {
  userId: string;
  orgId: string;
  threadId: string | null;
  legacyMemberDraft?: boolean;
}

// Bind the full editor baseline to its authenticated owner and target. Only
// server-created Yjs bytes ever reach the decoder.
function signature(target: Target, snapshot: Omit<DraftSnapshot, "signature">) {
  return createHmac("sha256", env("SECRETS_ENCRYPTION_KEY"))
    .update(
      JSON.stringify([
        "composer-v1",
        target.orgId,
        target.userId,
        target.threadId,
        snapshot.epoch,
        snapshot.revision,
        snapshot.ydoc,
      ]),
    )
    .digest("hex");
}

function signed(
  target: Target,
  epoch: number,
  revision: number,
  bytes: Uint8Array,
): DraftSnapshot {
  const state = {
    epoch,
    revision,
    ydoc: Buffer.from(bytes).toString("base64"),
  };
  return { ...state, signature: signature(target, state) };
}

async function readRow(db: ReadonlyDb, target: Target) {
  if (target.threadId === null) {
    const [draft] = await db
      .select()
      .from(composerDrafts)
      .where(
        and(
          eq(composerDrafts.orgId, target.orgId),
          eq(composerDrafts.userId, target.userId),
        ),
      );
    return { draft };
  }
  const [row] = await db
    .select({ draft: chatThreadDrafts })
    .from(chatThreads)
    .leftJoin(
      chatThreadDrafts,
      and(
        eq(chatThreadDrafts.chatThreadId, chatThreads.id),
        eq(chatThreadDrafts.userId, target.userId),
      ),
    )
    .where(
      and(
        eq(chatThreads.id, target.threadId),
        eq(chatThreads.orgId, target.orgId),
        target.legacyMemberDraft
          ? undefined
          : eq(chatThreads.userId, target.userId),
      ),
    );
  return row;
}

async function readSnapshot(db: ReadonlyDb, target: Target) {
  const row = await readRow(db, target);
  if (!row) {
    return null;
  }
  const draft = row.draft;
  const parts = draft?.draftUserMessage?.parts ?? [];
  const preset = parts.find((part) => {
    return part.type === "suggestion_preset";
  });
  const body = parts.filter((part) => {
    return part.type !== "suggestion_preset";
  });
  const content: DraftContent = {
    draftUserMessage: body.length ? { version: 1, parts: body } : null,
    draftAttachments: draft?.draftAttachments ?? null,
    ...(preset ? { suggestionPreset: preset.preset } : {}),
  };
  // The same legacy row must have the same element identities on every first read.
  const bytes = draft?.draftYdoc
    ? Buffer.from(draft.draftYdoc, "base64")
    : editDraft(emptyDraft(), content, 1);
  return {
    ...content,
    draftUserMessage: readStoredDraftMessage(content.draftUserMessage),
    sync: signed(
      target,
      draft?.draftEpoch ?? 0,
      draft?.draftRevision ?? 0,
      bytes,
    ),
  };
}

export function realtimeDraft(target: Target) {
  return computed((get) => {
    return readSnapshot(get(db$), target);
  });
}

function editBranch(body: ChatThreadDraftRequest, base: DraftSnapshot) {
  const content: DraftContent = {
    draftUserMessage: body.draftUserMessage
      ? repairUserMessageText(body.draftUserMessage)
      : null,
    draftAttachments: body.draftAttachments ?? null,
    ...(body.suggestionPreset
      ? { suggestionPreset: body.suggestionPreset }
      : {}),
  };
  // Replaying the same request must reuse its element IDs even after a lost response.
  const writer = createHash("sha256")
    .update(base.signature)
    .update(JSON.stringify(content))
    .digest()
    .readUInt32BE(0);
  return body.sent
    ? emptyDraft()
    : editDraft(Buffer.from(base.ydoc, "base64"), content, writer);
}

// A late send receipt must not erase another editor's newer draft.
function superseded(
  base: DraftSnapshot,
  current: DraftSnapshot,
  sent?: boolean,
) {
  return (
    base.epoch !== current.epoch || (sent && base.revision !== current.revision)
  );
}

export const commitDraft$ = command(
  async (
    { get, set },
    location: Pick<Target, "threadId" | "legacyMemberDraft">,
    body: ChatThreadDraftRequest,
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const target = { ...location, userId: auth.userId, orgId: auth.orgId };
    const base = body.sync;
    if (!base || signature(target, base) !== base.signature) {
      return badRequestMessage("Reload the draft before editing");
    }
    if (body.sent && body.draftUserMessage !== null) {
      return badRequestMessage(
        "A send receipt must not contain a replacement draft",
      );
    }
    const branch = editBranch(body, base);
    const db = set(writeDb$);
    // Compare-and-swap the projection and its full document in the same row.
    // Only a competing commit requires another merge.
    for (;;) {
      signal.throwIfAborted();
      const current = await readSnapshot(db, target);
      signal.throwIfAborted();
      if (!current) {
        return chatThreadNotFound();
      }
      const { epoch, revision, ydoc } = current.sync;
      if (superseded(base, current.sync, body.sent)) {
        await publishChatDatabaseSignal(
          target,
          "draftChanged:" + (target.threadId ?? "new"),
          current,
        );
        signal.throwIfAborted();
        return {
          status: 200 as const,
          body: { sync: current.sync, refresh: true },
        };
      }
      const merged = mergeDraft(
        body.sent ? emptyDraft() : Buffer.from(ydoc, "base64"),
        branch,
      );
      if (!canWriteProjectReferences(auth, merged.content.draftUserMessage)) {
        return badRequestMessage("Projects unavailable");
      }
      const sync = signed(
        target,
        body.sent ? epoch + 1 : epoch,
        revision + 1,
        merged.bytes,
      );
      const fields = {
        draftEpoch: sync.epoch,
        draftRevision: sync.revision,
        draftYdoc: sync.ydoc,
      };
      const { draftUserMessage, draftAttachments, suggestionPreset } =
        merged.content;
      signal.throwIfAborted();
      if (target.threadId !== null) {
        const saved = await set(
          persistChatThreadDraft$,
          {
            ...target,
            chatThreadId: target.threadId,
            draftUserMessage: draftUserMessage ?? { version: 1, parts: [] },
            draftAttachments: draftAttachments ?? null,
            suggestionPreset,
            snapshot: fields,
          },
          signal,
        );
        if (!saved) {
          continue;
        }
      } else {
        const values = {
          ...fields,
          draftUserMessage,
          draftAttachments,
          updatedAt: nowDate(),
        };
        const result = await db
          .insert(composerDrafts)
          .values({ ...values, userId: target.userId, orgId: target.orgId })
          .onConflictDoUpdate({
            target: [composerDrafts.userId, composerDrafts.orgId],
            set: values,
            setWhere: eq(composerDrafts.draftRevision, revision),
          });
        signal.throwIfAborted();
        if (!result.rowCount) {
          continue;
        }
      }
      const payload = {
        ...merged.content,
        draftUserMessage: readStoredDraftMessage(draftUserMessage),
        sync,
      };
      await publishChatDatabaseSignal(
        target,
        "draftChanged:" + (target.threadId ?? "new"),
        payload,
      );
      signal.throwIfAborted();
      // When a concurrent edit merged, the typing device still has its own
      // branch on screen. Keep that baseline until it installs the merged view.
      const local = signed(target, sync.epoch, sync.revision, branch);
      return {
        status: 200 as const,
        body: { sync: local, refresh: local.ydoc !== sync.ydoc },
      };
    }
  },
);
