import { webFilesContract } from "@okouai/api-contracts/client/web-files";
import {
  GMAIL_ATTACHMENT_MAX_BYTES,
  GMAIL_ATTACHMENT_MAX_FILES,
  gmailAttachmentInputId,
} from "@okouai/api-contracts/validators/gmail-attachments";
import { command, computed, state } from "ccstate";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import type { CardInputReceipts } from "./action-callback.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";

export interface GmailAttachmentDescriptor {
  readonly threadId: string;
  readonly sourceEventId: string;
  readonly originalUrl: string;
}

type Status = "ready" | "invalid" | "busy" | "submitted" | "closed";

function createGmailAttachmentSignals(
  { threadId, sourceEventId }: GmailAttachmentDescriptor,
  receipts$: CardInputReceipts,
) {
  const id = gmailAttachmentInputId(threadId, sourceEventId);
  const files$ = state<readonly { id: string; file: File }[]>([]);
  const localStatus$ = state<Status>("ready");
  const status$ = computed((get): Status => {
    const receipt = get(receipts$).get(id);
    if (receipt) {
      return receipt === "sent" ? "submitted" : "closed";
    }
    return get(localStatus$);
  });
  const editable$ = computed((get) => {
    const status = get(status$);
    return status === "ready" || status === "invalid";
  });

  // Local selection never enters the composer, its saved drafts or the file library.
  const select$ = command(({ get, set }, files: readonly File[]) => {
    if (!get(editable$)) {
      return;
    }
    const valid =
      files.length <= GMAIL_ATTACHMENT_MAX_FILES &&
      files.every((file) => {
        return file.size > 0;
      }) &&
      files.reduce((sum, file) => {
        return sum + file.size;
      }, 0) <= GMAIL_ATTACHMENT_MAX_BYTES;
    set(
      files$,
      valid
        ? files.map((file) => {
            return { id: crypto.randomUUID(), file };
          })
        : [],
    );
    set(localStatus$, valid ? "ready" : "invalid");
  });

  const remove$ = command(({ get, set }, id: string) => {
    if (get(editable$)) {
      set(
        files$,
        get(files$).filter((item) => {
          return item.id !== id;
        }),
      );
    }
  });

  const approve$ = command(async ({ get, set }, signal: AbortSignal) => {
    const files = get(files$);
    if (!get(editable$) || !files.length) {
      return;
    }
    signal.throwIfAborted();
    set(localStatus$, "busy");
    const body = new FormData();
    body.append("decision", "allow_once");
    for (const { file } of files) {
      body.append("file", file);
    }
    await accept(
      get(apiClient$)(webFilesContract).continueWithGmailAttachments({
        params: { threadId, sourceEventId },
        body,
        fetchOptions: { signal },
      }),
      [201],
      signal,
    ).finally(() => {
      set(localStatus$, "ready");
    });
    signal.throwIfAborted();
    set(files$, []);
    set(localStatus$, "submitted");
  });
  return { files$, status$, select$, remove$, approve$ };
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
      return descriptor.sourceEventId;
    },
    (descriptor) => {
      return createGmailAttachmentSignals(descriptor, receipts$);
    },
  );
}
