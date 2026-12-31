import { mockReview } from "./chat-action-fixture.ts";
import {
  mailContract,
  type MailDraft,
} from "@okouai/api-contracts/contracts/mail";
import { screen, waitFor } from "@testing-library/react";
import { expect } from "vitest";

import { click, queryAllByRoleFast } from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";

export const TIMESTAMP = "2026-08-01T10:00:00.000Z";

export function mailUrl(context: TestContext, id: string): string {
  const draftId = id.toLowerCase();
  const path = mockReview(
    context,
    { actionType: "email.review", arguments: { draftId } },
    draftId,
  );
  return "https://app.okou.ai" + path;
}

export function gmailDraft(overrides: Partial<MailDraft> = {}): MailDraft {
  return {
    provider: "gmail",
    version: 3,
    gmailDraftId: "draft-1",
    gmailThreadId: "thread-1",
    gmailMessageId: "message-1",
    status: "draft",
    detailAvailable: true,
    from: "sender@example.com",
    to: ["reviewer@example.com"],
    cc: [],
    bcc: [],
    references: [],
    attachments: [],
    subject: "Untitled",
    body: "",
    createdAt: TIMESTAMP,
    updatedAt: TIMESTAMP,
    ...overrides,
  } as MailDraft;
}

export function mailCard(label: string): HTMLElement | undefined {
  return queryAllByRoleFast("button").find((candidate) => {
    return candidate.getAttribute("aria-label") === label;
  });
}

export async function openMail(label: string): Promise<HTMLElement> {
  const card = await waitFor(() => {
    const found = mailCard(label);
    if (!found) {
      throw new Error(`Expected the mail card ${label}`);
    }
    return found;
  });
  click(card);
  return await screen.findByTestId("mail-draft-sidebar");
}

export async function closeMail(details: HTMLElement): Promise<void> {
  click(labelledButton("Close email details", details));
  await waitFor(() => {
    expect(details).not.toBeInTheDocument();
  });
}

export function labelledButton(
  label: string,
  container: ParentNode,
): HTMLElement {
  const found = queryAllByRoleFast("button", container).find((candidate) => {
    return candidate.getAttribute("aria-label") === label;
  });
  if (!found) {
    throw new Error(`Expected the ${label} button`);
  }
  return found;
}

export async function confirmMailAction(sending = true) {
  const dialog = await screen.findByRole("dialog", {
    name: sending ? "Send 1 email?" : "Discard this draft?",
  });
  click(action(sending ? "Send" : "Discard", dialog));
}

export function action(name: string, container: ParentNode): HTMLElement {
  const found = queryAllByRoleFast("button", container).find((candidate) => {
    return candidate.textContent?.trim() === name;
  });
  if (!found) {
    throw new Error(`Expected the ${name} action`);
  }
  return found;
}

export function createChatCapabilityMailHelpers(context: TestContext) {
  /** The Gmail drafts the API stores, by mail draft ID. */
  function mockMailDrafts(drafts: Map<string, MailDraft>): void {
    context.mocks.api(mailContract.getDraft, ({ params, respond }) => {
      const id = params.mailDraftId.toLowerCase();
      const draft = drafts.get(id);
      if (!draft) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Mail draft not found" },
        });
      }
      return respond(200, {
        mailDraftId: id,
        mailDraftUrl: "https://app.okou.ai/actions/" + id,
        mailDraft: draft,
      });
    });
  }

  return { mockMailDrafts };
}
