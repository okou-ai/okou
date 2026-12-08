import {
  mailContract,
  type MailDraft,
} from "@okouai/api-contracts/contracts/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, waitFor, within } from "@testing-library/react";
import { expect } from "vitest";

import { queryAllByRoleFast } from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";

export const MAIL_BATCH_TIMESTAMP = "2026-12-02T08:00:00.000Z";
export const MAIL_BATCH_STAFF_ORG_ID = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";
export const MAIL_BATCH_OWNER_ID = "user_3EWY21Oe3f15kfs3yYmbGgDb3NV";

export function batchMailPageFixture(
  enabled = true,
  userId = MAIL_BATCH_OWNER_ID,
  orgId = MAIL_BATCH_STAFF_ORG_ID,
) {
  return {
    auth: {
      user: { id: userId, fullName: "Test User" },
      organization: {
        activeOrg: { id: orgId, name: "Test workspace" },
        memberships: [{ id: orgId }],
      },
    },
    featureSwitches: { [FeatureSwitchKey.MailBatchSend]: enabled },
  };
}

export function batchMailId(number: number): string {
  return `a0000000-0000-4000-a000-${String(number).padStart(12, "0")}`;
}

export function singleMailUrl(id: string): string {
  return `https://app.okou.ai/mail/drafts/${id}`;
}

export function batchMailPath(ids: readonly string[], title?: string): string {
  const query = new URLSearchParams({ ids: ids.join(",") });
  if (title !== undefined) {
    query.set("title", title);
  }
  return `/mail/drafts/batch?${query.toString()}`;
}

export function batchMailUrl(ids: readonly string[], title?: string): string {
  return `https://app.okou.ai${batchMailPath(ids, title)}`;
}

export function batchMailRefPath(batchId: string): string {
  return `/mail/drafts/batch?batch=${batchId}`;
}

export function batchMailRefUrl(batchId: string): string {
  return `https://app.okou.ai${batchMailRefPath(batchId)}`;
}

/** API-owned stored batches; every read recorded here is an HTTP request. */
export function installBatchRefApi(
  context: TestContext,
  initial: Iterable<
    readonly [
      string,
      { readonly mailDraftIds: string[]; readonly title: string },
    ]
  >,
) {
  const batches = new Map(initial);
  const reads: string[] = [];
  context.mocks.api(mailContract.getBatch, ({ params, respond }) => {
    reads.push(params.batchId);
    const batch = batches.get(params.batchId);
    if (!batch) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Mail draft batch not found" },
      });
    }
    return respond(200, batch);
  });
  return { reads };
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
    mailDraftUrl: singleMailUrl(id),
    mailDraft: draft,
  };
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
  context.mocks.api(mailContract.deleteDraft, ({ params, respond }) => {
    discards.push(params.mailDraftId);
    drafts.delete(params.mailDraftId);
    return respond(204);
  });

  return { drafts, reads, sends, discards };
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
