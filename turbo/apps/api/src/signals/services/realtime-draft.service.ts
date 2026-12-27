import { createHash, createHmac } from "node:crypto";
import { command, computed } from "ccstate";
import { and, eq, getTableColumns } from "drizzle-orm";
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
  type DraftReplacement,
  type DraftSnapshot,
} from "@okouai/api-contracts/validators/chat-threads";
import type { ThreadComposerDraftRequest } from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatThreadDrafts } from "@okouai/db/schema/chat-thread-draft";
import { composerDrafts } from "@okouai/db/schema/composer-draft";
import { organizationAuthContext$ } from "../auth/auth-context";
import { nowDate } from "../../lib/time";
import { env } from "../../lib/env";
import { badRequestMessage, chatThreadNotFound } from "../../lib/error";
import { db$, writeDb$, type ReadonlyDb } from "../external/db";
import { publishChatDatabaseSignal$ } from "../external/realtime";
import { createUserFeatureSwitchContext } from "./feature-switches.service";
import {
  draftReplacementWithoutSync,
  findReplacement,
  recordReplacement,
} from "./chat-thread-draft-receipts";
import { persistChatThreadDraft$ } from "./chat-thread-draft-write.service";
import { repairUserMessageText } from "./chat-user-message.service";
import { iosDraftReadSignature$ } from "./ios-composer-draft.service";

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

type ReceiptRead = "recover" | "supersede";

async function readRow(
  db: ReadonlyDb,
  target: Target,
  receiptRead?: ReceiptRead,
) {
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
    return { draft, receipts: null };
  }
  // Do not fetch a second Y.Doc for ordinary reads or compare-and-swap attempts.
  const { draftReplacement, ...draft } = getTableColumns(chatThreadDrafts);
  const receipts =
    receiptRead === "recover" ? draftReplacement : draftReplacementWithoutSync;
  const [row] = await db
    .select({ draft, ...(receiptRead ? { receipts } : {}) })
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

async function readSnapshot(
  db: ReadonlyDb,
  target: Target,
  receiptRead?: ReceiptRead,
) {
  const row = await readRow(db, target, receiptRead);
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
    receipts: row.receipts,
    draftUserMessage: readStoredDraftMessage(content.draftUserMessage),
    sync: signed(
      target,
      draft?.draftEpoch ?? 0,
      draft?.draftRevision ?? 0,
      bytes,
    ),
  };
}

export function realtimeDraft(target: Target, replacementId?: string) {
  return computed(async (get) => {
    const current = await readSnapshot(
      get(db$),
      target,
      replacementId ? "recover" : undefined,
    );
    if (!current) {
      return null;
    }
    const { receipts, ...draft } = current;
    const replacement = findReplacement(receipts, replacementId);
    return replacement ? { ...draft, replacement } : draft;
  });
}

function editBranch(body: ThreadComposerDraftRequest, base: DraftSnapshot) {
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
  return editDraft(Buffer.from(base.ydoc, "base64"), content, writer);
}

export const commitDraft$ = command(
  (
    { get, set },
    location: Pick<Target, "threadId" | "legacyMemberDraft">,
    body: ThreadComposerDraftRequest,
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const target = { ...location, userId: auth.userId, orgId: auth.orgId };
    const base = body.sync;
    if (!base || signature(target, base) !== base.signature) {
      return badRequestMessage("Reload the draft before editing");
    }
    const sent = body.sent === true || body.sent === "ifUnchanged";
    if (sent && body.draftUserMessage !== null) {
      return badRequestMessage(
        "A send receipt must not contain a replacement draft",
      );
    }
    return set(
      writeDraft$,
      target,
      {
        kind: "sync",
        epoch: base.epoch,
        branch: sent ? emptyDraft() : editBranch(body, base),
        sent,
        replacement: body.replacement ?? null,
        expectedSignature:
          typeof body.sent === "string" ? base.signature : undefined,
      },
      signal,
    );
  },
);

export const patchIosComposerDraft$ = command(
  async (
    { get, set },
    threadId: string | null,
    body: ThreadComposerDraftRequest,
    signal: AbortSignal,
  ) => {
    const readSignature = get(iosDraftReadSignature$);
    if (!readSignature || body.sync !== undefined || body.sent !== undefined) {
      return badRequestMessage("Reload the draft before editing");
    }
    const { userId, orgId } = get(organizationAuthContext$);
    const result = await set(
      writeDraft$,
      { userId, orgId, threadId },
      { kind: "ios", readSignature, body },
      signal,
    );
    return result.status === 200
      ? { status: 204 as const, body: undefined }
      : result;
  },
);

type DraftEdit =
  | {
      kind: "sync";
      epoch: number;
      branch: Uint8Array;
      sent: boolean;
      replacement: DraftReplacement | null;
      expectedSignature: string | undefined;
    }
  | { kind: "ios"; readSignature: string; body: ThreadComposerDraftRequest };

const publishDraftChanged$ = command(
  ({ set }, target: Target, { epoch, revision, signature }: DraftSnapshot) => {
    return set(
      publishChatDatabaseSignal$,
      target,
      "draftChanged:" + (target.threadId ?? "new"),
      {
        epoch,
        revision,
        signature,
      },
    );
  },
);

const writeDraft$ = command(
  async ({ set }, target: Target, edit: DraftEdit, signal: AbortSignal) => {
    const { sent, replacement } =
      edit.kind === "sync" ? edit : { sent: false, replacement: null };
    const db = set(writeDb$);
    // Compare-and-swap the projection and its full document in the same row.
    // Only a competing commit requires another merge.
    for (;;) {
      signal.throwIfAborted();
      const current = await readSnapshot(
        db,
        target,
        replacement ? "supersede" : undefined,
      );
      signal.throwIfAborted();
      if (!current) {
        return chatThreadNotFound();
      }
      const { epoch, revision, ydoc } = current.sync;
      // A PATCH has no merge base of its own. Check the exact read again
      // after a lost compare-and-swap, never rebase a stale replacement.
      if (
        edit.kind === "ios" &&
        edit.readSignature !== current.sync.signature
      ) {
        return badRequestMessage("Reload the draft before editing");
      }
      // Recheck on every lost compare-and-swap. A delivery receipt or an
      // independent replacement cannot consume another edit in the same epoch.
      if (
        edit.kind === "sync" &&
        (edit.epoch !== epoch ||
          (edit.expectedSignature !== undefined &&
            edit.expectedSignature !== current.sync.signature))
      ) {
        await set(publishDraftChanged$, target, current.sync);
        signal.throwIfAborted();
        return {
          status: 200 as const,
          body: { sync: current.sync, refresh: true },
        };
      }
      const branch =
        edit.kind === "sync"
          ? edit.branch
          : editBranch(edit.body, current.sync);
      const merged = mergeDraft(
        sent ? emptyDraft() : Buffer.from(ydoc, "base64"),
        branch,
      );
      const committed = signed(
        target,
        sent ? epoch + 1 : epoch,
        revision + 1,
        merged.bytes,
      );
      const fields = {
        draftEpoch: committed.epoch,
        draftRevision: committed.revision,
        draftYdoc: committed.ydoc,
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
            snapshot: {
              ...fields,
              sent,
              draftReplacement: recordReplacement(
                current.receipts,
                replacement,
                committed,
              ),
            },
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
      // When a concurrent edit merged, the typing device still has its own
      // branch on screen. Keep that baseline until it installs the merged view.
      const refresh = Buffer.compare(branch, merged.bytes) !== 0;
      const local = refresh
        ? signed(target, committed.epoch, committed.revision, branch)
        : committed;
      // Subscribers compare against the committed document, even when the
      // writer's receipt has the same revision but a different branch.
      await set(publishDraftChanged$, target, committed);
      signal.throwIfAborted();
      return {
        status: 200 as const,
        body: { sync: local, refresh },
      };
    }
  },
);
