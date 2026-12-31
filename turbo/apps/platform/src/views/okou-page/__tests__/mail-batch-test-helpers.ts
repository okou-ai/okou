import { mockReview } from "./chat-action-fixture.ts";
import {
  mailContract,
  type MailDraft,
} from "@okouai/api-contracts/contracts/mail";
import { mailReviewDraftSchema } from "@okouai/api-contracts/validators/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  mailDraftBatchSchema,
  type MailDraftBatch,
} from "@okouai/core/mail-draft-batch";
import { fireEvent, waitFor, within } from "@testing-library/react";
import { state } from "ccstate";
import { expect } from "vitest";

import { queryAllByRoleFast } from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";

export const MAIL_BATCH_TIMESTAMP = "2026-12-02T08:00:00.000Z";
export const MAIL_BATCH_STAFF_ORG_ID = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";
export const MAIL_BATCH_OWNER_ID = "user_3EWY21Oe3f15kfs3yYmbGgDb3NV";

export function batchMailPageFixture(
  userId = MAIL_BATCH_OWNER_ID,
  orgId = MAIL_BATCH_STAFF_ORG_ID,
) {
  return {
    // The batch fixtures mock direct mail writes. Gmail approval tests opt in separately.
    featureSwitches: {
      [FeatureSwitchKey.GoogleOAuthRemediation]: false,
      // Closing a batch must end its lifetime in the teardown and recovery tests.
      [FeatureSwitchKey.WorkspaceMode]: false,
    },
    auth: {
      user: { id: userId, fullName: "Test User" },
      organization: {
        activeOrg: { id: orgId, name: "Test workspace" },
        memberships: [{ id: orgId }],
      },
    },
  };
}

export function batchMailId(number: number): string {
  return `a0000000-0000-4000-a000-${String(number).padStart(12, "0")}`;
}

export function singleMailUrl(context: TestContext, id: string): string {
  return (
    "https://app.okou.ai" +
    mockReview(
      context,
      { actionType: "email.review", arguments: { draftId: id } },
      id,
    )
  );
}

/** This case's stored batches by ID, as `okou mail batch-send` creates them. */
const storedBatches$ = state<ReadonlyMap<string, MailDraftBatch>>(new Map());

function storeBatch(
  context: TestContext,
  batchId: string,
  batch: MailDraftBatch,
): void {
  context.store.set(storedBatches$, (current) => {
    return new Map(current).set(batchId, batch);
  });
}

/** One stable ID per normalized membership and title, like a stored batch. */
function storedBatchId(batch: MailDraftBatch): string {
  const key = JSON.stringify([batch.mailDraftIds, batch.title]);
  let hex = "";
  for (let seed = 0; seed < 4; seed += 1) {
    let hash = 0x81_1c_9d_c5 ^ seed;
    for (let index = 0; index < key.length; index += 1) {
      hash = Math.imul(hash ^ key.charCodeAt(index), 0x01_00_01_93) >>> 0;
    }
    hex += hash.toString(16).padStart(8, "0");
  }
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-4${hex.slice(13, 16)}-a${hex.slice(17, 20)}-${hex.slice(20, 32)}`;
}

export function createStoredBatch(
  context: TestContext,
  ids: readonly string[],
  title?: string,
): string {
  const batch = mailDraftBatchSchema.parse({ mailDraftIds: ids, title });
  const batchId = storedBatchId(batch);
  storeBatch(context, batchId, batch);
  return batchId;
}

/** Stores the batch and returns the short review path the CLI would print. */
export function batchMailPath(
  context: TestContext,
  ids: readonly string[],
  title?: string,
): string {
  const batchId = createStoredBatch(context, ids, title);
  return mockReview(
    context,
    {
      actionType: "email.review",
      arguments: { batchId },
    },
    batchId,
  );
}

export function batchMailUrl(
  context: TestContext,
  ids: readonly string[],
  title?: string,
): string {
  return `https://app.okou.ai${batchMailPath(context, ids, title)}`;
}

export function batchMailRefPath(batchId: string): string {
  return `/mail/drafts/batch?batch=${batchId}`;
}

export function batchMailRefUrl(context: TestContext, batchId: string): string {
  return (
    "https://app.okou.ai" +
    mockReview(
      context,
      { actionType: "email.review", arguments: { batchId } },
      batchId,
    )
  );
}

/**
 * API-owned batch reads. Like the API, each read reports every member's
 * current provider and status from `drafts`, and null for a missing member.
 */
function mockBatchReads(
  context: TestContext,
  drafts: ReadonlyMap<string, MailDraft>,
): string[] {
  const reads: string[] = [];
  context.mocks.api(mailContract.getBatch, ({ params, respond }) => {
    reads.push(params.batchId);
    const batch = context.store.get(storedBatches$).get(params.batchId);
    if (!batch) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Mail draft batch not found" },
      });
    }
    return respond(200, {
      title: batch.title,
      drafts: batch.mailDraftIds.map((mailDraftId) => {
        const draft = drafts.get(mailDraftId);
        return {
          mailDraftId,
          provider: draft?.provider ?? null,
          status: draft?.status ?? null,
          ...(draft?.bounces?.length ? { bounced: true } : {}),
        };
      }),
    });
  });
  return reads;
}

/** Stores batches under explicit IDs; every read recorded is an HTTP request. */
export function installBatchRefApi(
  context: TestContext,
  initial: Iterable<
    readonly [
      string,
      { readonly mailDraftIds: string[]; readonly title: string },
    ]
  >,
  drafts: ReadonlyMap<string, MailDraft> = new Map(),
) {
  for (const [batchId, batch] of initial) {
    storeBatch(context, batchId, mailDraftBatchSchema.parse(batch));
  }
  return { reads: mockBatchReads(context, drafts) };
}

export function batchGmailDraft(
  number: number,
  overrides: Partial<MailDraft> = {},
): MailDraft {
  return {
    provider: "gmail",
    version: 3,
    gmailDraftId: `gmail-draft-${String(number)}`,
    gmailThreadId: `gmail-thread-${String(number)}`,
    gmailMessageId: `gmail-message-${String(number)}`,
    status: "draft",
    detailAvailable: true,
    from: "studio@example.com",
    to: ["reviewer@example.com"],
    cc: [],
    bcc: [],
    references: [],
    attachments: [],
    subject: `Proposal ${String(number)}`,
    body: `Message contents ${String(number)}`,
    createdAt: MAIL_BATCH_TIMESTAMP,
    updatedAt: MAIL_BATCH_TIMESTAMP,
    ...overrides,
  } as MailDraft;
}

export function batchOutlookDraft(
  number: number,
  overrides: Partial<MailDraft> = {},
): MailDraft {
  return {
    provider: "outlook",
    version: 3,
    outlookMessageId: `outlook-message-${String(number)}`,
    outlookConversationId: `outlook-conversation-${String(number)}`,
    outlookWebLink: `https://outlook.office.com/mail/deeplink/read/${String(number)}`,
    status: "draft",
    detailAvailable: true,
    from: "sales@example.com",
    to: ["partner@example.com"],
    cc: [],
    bcc: [],
    references: [],
    attachments: [],
    subject: `Proposal ${String(number)}`,
    body: `Message contents ${String(number)}`,
    createdAt: MAIL_BATCH_TIMESTAMP,
    updatedAt: MAIL_BATCH_TIMESTAMP,
    ...overrides,
  } as MailDraft;
}

export function mailResponse(id: string, draft: MailDraft) {
  return {
    mailDraftId: id,
    mailDraftUrl: "https://app.okou.ai/actions/" + id,
    mailDraft: draft,
  };
}

type ReviewRead = (
  id: string,
) => MailDraft | undefined | Promise<MailDraft | undefined>;

function mailReviewStream(ids: readonly string[], read: ReviewRead) {
  return new ReadableStream<Uint8Array>({
    async start(controller) {
      const encoder = new TextEncoder();
      await Promise.all(
        ids.map(async (mailDraftId) => {
          const value = await read(mailDraftId);
          const draft = value ? mailReviewDraftSchema.parse(value) : null;
          controller.enqueue(
            encoder.encode(JSON.stringify({ mailDraftId, draft }) + "\n"),
          );
        }),
      );
      controller.close();
    },
  });
}

export function mockMailReviews(context: TestContext, read: ReviewRead) {
  const requests: string[] = [];
  context.mocks.api(mailContract.reviewBatch, ({ params, respond }) => {
    requests.push(params.batchId);
    const batch = context.store.get(storedBatches$).get(params.batchId);
    if (!batch) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Mail draft batch not found" },
      });
    }
    return respond(200, mailReviewStream(batch.mailDraftIds, read));
  });
  return requests;
}

/** API-owned mail state; every write recorded here is an actual HTTP action. */
export function installBatchMailApi(
  context: TestContext,
  initial: Iterable<readonly [string, MailDraft]>,
) {
  const drafts = new Map(initial);
  const reads: string[] = [];
  const sends: string[] = [];
  const discards: string[] = [];

  context.mocks.api(mailContract.getDraft, ({ params, respond }) => {
    const id = params.mailDraftId.toLowerCase();
    reads.push(id);
    const draft = drafts.get(id);
    if (!draft) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Mail draft not found" },
      });
    }
    return respond(200, mailResponse(id, draft));
  });
  context.mocks.api(mailContract.sendDraft, ({ params, respond }) => {
    const id = params.mailDraftId;
    sends.push(id);
    const draft = drafts.get(id);
    if (!draft) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Mail draft not found" },
      });
    }
    const sent: MailDraft = {
      ...draft,
      status: "sent",
      sentAt: MAIL_BATCH_TIMESTAMP,
    };
    drafts.set(id, sent);
    return respond(200, mailResponse(id, sent));
  });
  context.mocks.api(mailContract.sendDrafts, ({ body, respond }) => {
    const results = body.mailDraftIds.map((id) => {
      sends.push(id);
      const draft = drafts.get(id);
      if (!draft || draft.status !== "draft") {
        return { mailDraftId: id, outcome: "skipped" as const };
      }
      const sent: MailDraft = {
        ...draft,
        status: "sent",
        sentAt: MAIL_BATCH_TIMESTAMP,
      };
      drafts.set(id, sent);
      return {
        mailDraftId: id,
        outcome: "sent" as const,
        mailDraft: sent,
      };
    });
    return respond(200, { results });
  });
  context.mocks.api(mailContract.deleteDraft, ({ params, respond }) => {
    discards.push(params.mailDraftId);
    drafts.delete(params.mailDraftId);
    return respond(204);
  });

  const reviews = mockMailReviews(context, (id) => {
    return drafts.get(id);
  });
  const batchReads = mockBatchReads(context, drafts);

  return { drafts, reads, reviews, sends, discards, batchReads };
}

export function mailButton(
  name: string | RegExp,
  container: ParentNode = document.body,
): HTMLElement | null {
  return (
    queryAllByRoleFast("button", container).find((candidate) => {
      const label = candidate.getAttribute("aria-label");
      const text = candidate.textContent?.replace(/\s+/gu, " ").trim() ?? "";
      return typeof name === "string"
        ? label === name || text === name
        : name.test(label ?? text);
    }) ?? null
  );
}

export async function findMailButton(
  name: string | RegExp,
  container: ParentNode = document.body,
): Promise<HTMLElement> {
  return await waitFor(() => {
    const button = mailButton(name, container);
    if (!button) {
      throw new Error(`Expected mail button ${String(name)}`);
    }
    return button;
  });
}

/** The batch footer exposes exactly one selection-driven send action. */
export async function findBatchSendButton(
  panel: HTMLElement,
  name: string,
): Promise<HTMLElement> {
  return await waitFor(() => {
    const footer = panel.querySelector("footer");
    expect(footer).not.toBeNull();
    expect(queryAllByRoleFast("button", footer!)).toHaveLength(1);
    const button = mailButton(name, footer!);
    if (!button) {
      throw new Error(`Expected batch send button ${name}`);
    }
    return button;
  });
}

export function scrollBatchList(panel: HTMLElement, end = true): void {
  const viewport = within(panel).getByTestId("mail-draft-batch-scroll");
  Object.defineProperties(viewport, {
    clientHeight: { configurable: true, value: 400 },
    scrollHeight: {
      configurable: true,
      get: () => {
        return (
          within(viewport).getAllByTestId("mail-draft-batch-row").length * 56
        );
      },
    },
  });
  viewport.scrollTop = end ? viewport.scrollHeight - viewport.clientHeight : 0;
  fireEvent.scroll(viewport);
}

export function batchRow(panel: HTMLElement, id: string): HTMLElement {
  const row = within(panel)
    .getAllByTestId("mail-draft-batch-row")
    .find((candidate) => {
      return candidate.dataset.mailDraftId === id;
    });
  if (!row) {
    throw new Error(`Expected batch row ${id}`);
  }
  return row;
}

export async function findBatchStatus(
  panel: HTMLElement,
  id: string,
  status: string,
): Promise<HTMLElement> {
  return await waitFor(() => {
    // The confirmation dialog makes the panel inert while per-row progress still renders.
    const badge = within(batchRow(panel, id)).getByRole("status", {
      hidden: true,
    });
    expect(badge.textContent?.trim()).toBe(status);
    return badge;
  });
}

export function expectMailActionBlocked(
  name: string,
  container: ParentNode,
): void {
  const button = mailButton(name, container);
  if (button) {
    expect(button).toBeDisabled();
  }
}

export function expectSelectionBlocked(
  row: HTMLElement,
  subject: string,
): void {
  const selection = within(row).queryByRole("checkbox", {
    name: `Select ${subject}`,
  });
  if (selection) {
    expect(selection).toHaveAttribute("aria-disabled", "true");
    expect(selection).not.toBeChecked();
  }
}
