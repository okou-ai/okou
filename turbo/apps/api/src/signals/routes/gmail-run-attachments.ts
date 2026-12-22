import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import {
  gmailAttachmentInputId,
  gmailAttachmentRequest,
} from "@okouai/api-contracts/validators/gmail-attachments";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { conflict, notFound, providerUnavailable } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { db$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import { canonicalChatEventContent } from "../services/canonical-chat-event-read.service";
import { sendNormalEvent$ } from "../services/chat-events.command";
import { chatThreadOrganizationCondition } from "../services/chat-thread-organization.service";
import { gmailReviewPolicy$ } from "../services/gmail-reviewed-send.service";
import { stageGmailRunAttachments$ } from "../services/gmail-run-attachment.service";
import { readApprovedGmailAttachments$ } from "../services/mail-draft.service";
import { rejectSuspendedOrg$ } from "../services/org-suspension.service";

const route = webFilesContract.continueWithGmailAttachments;
const params$ = pathParamsOf(route);
const receipt = alias(chatEvents, "gmail_attachment_receipt");

const body$ = bodyResultOf(route);

const continueWithAttachments$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const { orgId, userId } = auth;
    const { threadId, sourceEventId } = get(params$);
    const unavailable = notFound(
      "This Gmail attachment request is unavailable",
    );
    const approval = await get(body$);
    signal.throwIfAborted();
    if (!approval.ok) {
      return approval.response;
    }
    const policy = await set(gmailReviewPolicy$, { orgId, userId }, signal);
    if (!policy.reviewed) {
      return unavailable;
    }
    // The same card on two devices must produce one input, even after a lost response.
    const inputEventId = gmailAttachmentInputId(threadId, sourceEventId);
    const [source] = await get(db$)
      .select({ content: canonicalChatEventContent(), accepted: receipt.id })
      .from(chatEvents)
      .innerJoin(chatThreads, eq(chatThreads.id, chatEvents.chatThreadId))
      .leftJoin(
        receipt,
        and(
          eq(receipt.id, inputEventId),
          eq(receipt.chatThreadId, chatThreads.id),
          eq(receipt.eventType, "input.prompt"),
        ),
      )
      .where(
        and(
          eq(chatThreads.id, threadId),
          eq(chatThreads.userId, userId),
          chatThreadOrganizationCondition(orgId),
          eq(chatEvents.id, sourceEventId),
          eq(chatEvents.eventType, "output.message"),
        ),
      );
    signal.throwIfAborted();
    const card =
      source?.content && gmailAttachmentRequest(source.content, threadId);
    if (!card || card.originalUrl !== approval.data.sourceUrl) {
      return unavailable;
    }
    if (source.accepted) {
      return { status: 201 as const, body: { threadId } };
    }
    const suspended = await set(rejectSuspendedOrg$, orgId, signal);
    if (suspended) {
      return suspended;
    }
    const result = await set(
      readApprovedGmailAttachments$,
      {
        orgId,
        userId,
        threadId,
        card,
        linkMcpAccount: policy.linkMcpAccount,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "unavailable") {
      return conflict(
        "Check the Gmail account, sender, file names and attachment sizes before trying again",
      );
    }
    if (result.kind === "failed") {
      return providerUnavailable(
        "Could not retrieve the approved Gmail attachments",
      );
    }
    const runAttachments = await set(
      stageGmailRunAttachments$,
      {
        orgId,
        userId,
        chatThreadId: threadId,
        inputEventId,
      },
      result.files,
      signal,
    );
    signal.throwIfAborted();
    const text = "Continue with these Gmail attachments for this run only.";
    return set(
      sendNormalEvent$,
      {
        auth,
        orgId,
        userId,
        runAttachments,
        body: {
          clientEventId: inputEventId,
          threadId,
          prompt: text,
          hasTextContent: true,
          userMessage: {
            version: 1,
            parts: [
              { type: "text", text },
              {
                type: "additional_info",
                text: `Resume the task that requested the files in assistant message ${sourceEventId}. Use the supplied files only for that task.`,
              },
            ],
          },
        },
      },
      signal,
    );
  },
);

export const gmailRunAttachmentRoutes: readonly RouteEntry[] = [
  {
    route,
    handler: authRoute(
      {
        accept: ["session"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
      },
      continueWithAttachments$,
    ),
  },
];
