import { gmailAction$, completeGmailAction$ } from "../services/gmail-actions";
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
import {
  gmailAttachmentAccount$,
  readApprovedGmailAttachments$,
} from "../services/mail-draft.service";
import { rejectSuspendedOrg$ } from "../services/org-suspension.service";

const route = webFilesContract.continueWithGmailAttachments;
const params$ = pathParamsOf(route);
const receipt = alias(chatEvents, "gmail_attachment_receipt");

const body$ = bodyResultOf(route);

const ownerAuth = {
  accept: ["session"],
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

const attachmentRequest$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const { orgId, userId } = auth;
    const { threadId, sourceEventId } = get(params$);
    const policy = await set(gmailReviewPolicy$, { orgId, userId }, signal);
    if (!policy.reviewed) {
      return null;
    }
    // The same card on two devices must produce one input, even after a lost response.
    const inputEventId = gmailAttachmentInputId(threadId, sourceEventId);
    const action = await set(gmailAction$, threadId, sourceEventId, signal);
    signal.throwIfAborted();
    if (action?.request.actionType === "gmail.attachment") {
      return {
        orgId,
        userId,
        threadId,
        sourceEventId,
        inputEventId,
        linkMcpAccount: policy.reviewed,
        card: { ...action.request.arguments, originalUrl: action.url },
        submitted: action.row.outcome === "approved",
        action: action.row,
      };
    }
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
    if (!card) {
      return null;
    }
    return {
      orgId,
      userId,
      threadId,
      sourceEventId,
      card,
      inputEventId,
      linkMcpAccount: policy.reviewed,
      submitted: !!source.accepted,
    };
  },
);

function unavailableRequest() {
  return notFound("This Gmail attachment request is unavailable");
}

const attachmentAccess$ = command(async ({ set }, signal: AbortSignal) => {
  const request = await set(attachmentRequest$, signal);
  if (!request) {
    return unavailableRequest();
  }
  if (request.submitted) {
    return { status: 200 as const, body: { kind: "submitted" as const } };
  }
  const account = await set(gmailAttachmentAccount$, request, signal);
  if (account.kind === "unavailable") {
    return conflict("Check the original Gmail account and Chat permissions");
  }
  return {
    status: 200 as const,
    body: account.kind === "connect" ? account : { kind: "ready" as const },
  };
});

const continueWithAttachments$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const approval = await get(body$);
    signal.throwIfAborted();
    if (!approval.ok) {
      return approval.response;
    }
    const request = await set(attachmentRequest$, signal);
    if (!request || request.card.originalUrl !== approval.data.sourceUrl) {
      return unavailableRequest();
    }
    const auth = get(organizationAuthContext$);
    const { orgId, userId, threadId, sourceEventId, card, inputEventId } =
      request;
    if (request.submitted) {
      return { status: 201 as const, body: { threadId } };
    }
    const suspended = await set(rejectSuspendedOrg$, orgId, signal);
    if (suspended) {
      return suspended;
    }
    const account = await set(gmailAttachmentAccount$, request, signal);
    signal.throwIfAborted();
    // An OAuth callback can confirm a grant, never select the mailbox.
    const authorized = approval.data.authorizedConnectionId;
    if (
      account.kind === "unavailable" ||
      (authorized &&
        (account.kind !== "ok" ||
          account.connection.connectorId !== authorized))
    ) {
      return conflict("Connect and allow Gmail for the requested account");
    }
    if (account.kind === "connect") {
      return { status: 200 as const, body: account };
    }
    const result = await set(
      readApprovedGmailAttachments$,
      { orgId, userId, card, connection: account.connection },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "connect") {
      return { status: 200 as const, body: result };
    }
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
    if (request.action) {
      const ok = await set(
        completeGmailAction$,
        request.action,
        {
          id: inputEventId,
          message: {
            version: 1,
            parts: [{ type: "text", text }, ...runAttachments],
          },
        },
        signal,
      );
      return ok
        ? { status: 201 as const, body: { threadId } }
        : conflict("Gmail approval changed");
    }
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
    route: webFilesContract.gmailAttachmentAccess,
    handler: authRoute(ownerAuth, attachmentAccess$),
  },
  {
    route,
    handler: authRoute(ownerAuth, continueWithAttachments$),
  },
];
