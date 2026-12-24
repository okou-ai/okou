import type { GmailApproval } from "@okouai/api-contracts/contracts/mail";
import { mailDraftChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { screen, waitFor, within } from "@testing-library/react";
import { expect } from "vitest";

import { click } from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  batchMailId,
  batchRow,
  findMailButton,
  MAIL_BATCH_OWNER_ID,
  MAIL_BATCH_STAFF_ORG_ID,
  mailButton,
} from "./mail-batch-test-helpers.ts";

export function notifyDraftChanged(context: TestContext, id: string) {
  context.mocks.ably.triggerOnChannel(
    `user-org:${MAIL_BATCH_OWNER_ID}:${MAIL_BATCH_STAFF_ORG_ID}`,
    mailDraftChangedEvent(id),
  );
}

export async function openBatch(card?: HTMLElement): Promise<HTMLElement> {
  const shell =
    card ?? (await screen.findByTestId("mail-draft-batch-card-shell"));
  click(await findMailButton("Review batch emails", shell));
  return await screen.findByTestId("mail-draft-batch-panel");
}

export async function closeBatch(panel: HTMLElement): Promise<void> {
  const close = await waitFor(() => {
    const button = mailButton("Close emails", panel);
    expect(button).toBeEnabled();
    return button!;
  });
  click(close);
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
}

export function selectMail(panel: HTMLElement, number: number): void {
  click(
    within(batchRow(panel, batchMailId(number))).getByRole("checkbox", {
      name: `Select Proposal ${String(number)}`,
    }),
  );
}

export async function sendConfirmation(quantity: number): Promise<HTMLElement> {
  return await screen.findByRole("dialog", {
    name: `Send ${String(quantity)} ${quantity === 1 ? "email" : "emails"}?`,
  });
}

export function gmailApproval(id: string, message: string): GmailApproval {
  return {
    requestId: id,
    payload: {
      v: 1,
      source: "gmail",
      message,
      requestedSchema: {
        type: "object",
        properties: {
          approval_choice: {
            type: "string",
            title: "Send this email?",
            enum: ["ALLOW_ONCE", "ALLOW_AUDIENCE_ALWAYS", "DENY_ONCE"],
            enumNames: [
              "Allow once",
              "Always allow for this recipient",
              "Deny",
            ],
          },
        },
        required: ["approval_choice"],
      },
    },
  };
}
