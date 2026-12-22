import { webFilesContract } from "@okouai/api-contracts/client/web-files";
import {
  gmailAttachmentInputId,
  type GmailAttachmentRequest,
} from "@okouai/api-contracts/validators/gmail-attachments";
import { command, computed, state } from "ccstate";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import type { CardInputReceipts } from "./action-callback.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";

export interface GmailAttachmentDescriptor extends GmailAttachmentRequest {
  readonly threadId: string;
  readonly sourceEventId: string;
}

type Status = "ready" | "busy" | "submitted" | "closed";

function createGmailAttachmentSignals(
  {
    threadId,
    sourceEventId,
    originalUrl,
    sender,
    filenames,
  }: GmailAttachmentDescriptor,
  receipts$: CardInputReceipts,
) {
  const id = gmailAttachmentInputId(threadId, sourceEventId);
  const localStatus$ = state<Status>("ready");
  const status$ = computed((get): Status => {
    const receipt = get(receipts$).get(id);
    if (receipt) {
      return receipt === "sent" ? "submitted" : "closed";
    }
    return get(localStatus$);
  });

  const cancel$ = command(({ get, set }) => {
    if (get(status$) === "ready") {
      set(localStatus$, "closed");
    }
  });

  const approve$ = command(async ({ get, set }, signal: AbortSignal) => {
    if (get(status$) !== "ready") {
      return;
    }
    signal.throwIfAborted();
    set(localStatus$, "busy");
    const result = await accept(
      get(apiClient$)(webFilesContract).continueWithGmailAttachments({
        params: { threadId, sourceEventId },
        body: { decision: "allow_once", sourceUrl: originalUrl },
        fetchOptions: { signal },
      }),
      [201, 404, 409],
      signal,
      { showErrorToast: false },
    ).finally(() => {
      set(localStatus$, "ready");
    });
    signal.throwIfAborted();
    if (result.status !== 201) {
      return "unavailable";
    }
    set(localStatus$, "submitted");
    return "submitted";
  });
  return { sender, filenames, status$, cancel$, approve$ };
}

export type GmailAttachmentSignals = ReturnType<
  typeof createGmailAttachmentSignals
>;

export function createGmailAttachmentRegistry(receipts$: CardInputReceipts) {
  return createCardSignalsRegistry<
    GmailAttachmentDescriptor,
    GmailAttachmentSignals
  >(
    (descriptor) => {
      return descriptor.sourceEventId + "/" + descriptor.originalUrl;
    },
    (descriptor) => {
      return createGmailAttachmentSignals(descriptor, receipts$);
    },
  );
}
