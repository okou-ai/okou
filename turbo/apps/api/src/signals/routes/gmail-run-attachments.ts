import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import {
  gmailAttachmentInputId,
  hasGmailAttachmentRequest,
  GMAIL_ATTACHMENT_MAX_BYTES as MAX_BYTES,
  GMAIL_ATTACHMENT_MAX_FILES as MAX_FILES,
} from "@okouai/api-contracts/validators/gmail-attachments";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { badRequestMessage, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$ } from "../context/hono";
import { pathParamsOf } from "../context/request";
import { db$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import { canonicalChatEventContent } from "../services/canonical-chat-event-read.service";
import { sendNormalEvent$ } from "../services/chat-events.command";
import { chatThreadOrganizationCondition } from "../services/chat-thread-organization.service";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import { stageGmailRunAttachments$ } from "../services/gmail-run-attachment.service";
import { workspaceMcpOnly } from "../services/google-workspace-access";
import { rejectSuspendedOrg$ } from "../services/org-suspension.service";
import { settle } from "../utils";

const route = webFilesContract.continueWithGmailAttachments;
const params$ = pathParamsOf(route);
const receipt = alias(chatEvents, "gmail_attachment_receipt");

function approvedFiles(form: FormData): File[] | null {
  const files = form.getAll("file");
  if (
    form.getAll("decision").length !== 1 ||
    form.get("decision") !== "allow_once" ||
    !files.length ||
    files.length > MAX_FILES
  ) {
    return null;
  }
  let total = 0;
  const approved: File[] = [];
  for (const file of files) {
    if (
      typeof file === "string" ||
      !file.size ||
      !file.name.trim() ||
      file.name.length > 255 ||
      /[\p{Cc}\p{Cs}\\/]/u.test(file.name)
    ) {
      return null;
    }
    total += file.size;
    if (total > MAX_BYTES) {
      return null;
    }
    approved.push(file);
  }
  return approved;
}

const continueWithAttachments$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const { orgId, userId } = auth;
    const { threadId, sourceEventId } = get(params$);
    const unavailable = notFound(
      "This Gmail attachment request is unavailable",
    );
    const features = await set(
      loadUserFeatureSwitchContext$,
      orgId,
      userId,
      signal,
    );
    if (!workspaceMcpOnly(features)) {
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
    if (
      !source?.content ||
      !hasGmailAttachmentRequest(source.content, threadId)
    ) {
      return unavailable;
    }
    if (source.accepted) {
      return { status: 201 as const, body: { threadId } };
    }
    const suspended = await set(rejectSuspendedOrg$, orgId, signal);
    if (suspended) {
      return suspended;
    }
    const request = get(request$).raw;
    if (Number(request.headers.get("content-length")) > MAX_BYTES + 65_536) {
      return badRequestMessage("Gmail attachments exceed 25 MB");
    }
    const form = await settle(request.formData(), signal);
    signal.throwIfAborted();
    if (!form.ok) {
      if (form.error instanceof TypeError) {
        return badRequestMessage("Invalid attachment upload");
      }
      throw form.error;
    }
    const files = approvedFiles(form.value);
    if (!files) {
      return badRequestMessage("Approve 1 to 10 files up to 25 MB in total");
    }
    const runAttachments = await set(
      stageGmailRunAttachments$,
      {
        orgId,
        userId,
        chatThreadId: threadId,
        inputEventId,
      },
      files,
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
        requiredCapability: "chat-event:write",
      },
      continueWithAttachments$,
    ),
  },
];
