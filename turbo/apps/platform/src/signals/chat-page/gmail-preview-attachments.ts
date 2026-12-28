import { mailContract } from "@okouai/api-contracts/client/mail";
import type {
  MailAttachment,
  MailDraft,
  ReviewedAttachmentFile,
} from "@okouai/api-contracts/contracts/mail";
import { command, computed, state } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  createTextPreviewComputedFromBlob,
  type TextPreviewComputed,
} from "../text-preview.ts";
import { resetSignal } from "../utils.ts";

interface Request {
  readonly messageId: string;
  readonly file?: ReviewedAttachmentFile;
}

interface Preview {
  readonly attachment: MailAttachment;
  readonly url: string;
  readonly text$: TextPreviewComputed;
}

function createPreview(file: ReviewedAttachmentFile, blob: Blob): Preview {
  return {
    attachment: { ...file, contentType: blob.type, size: blob.size },
    text$: createTextPreviewComputedFromBlob(blob),
    url: URL.createObjectURL(blob),
  };
}

export function gmailAttachmentMessageId(draft: MailDraft | null) {
  if (draft?.provider !== "gmail" || draft.gmailReview !== "ready") {
    return undefined;
  }
  return draft.status === "sent"
    ? draft.sentGmailMessageId
    : draft.status === "draft"
      ? draft.gmailMessageId
      : undefined;
}

export function createGmailPreviewAttachments(mailDraftId: string) {
  const params = { mailDraftId };
  const selected$ = state<Request | null>(null);
  const files$ = state<readonly MailAttachment[] | null>(null);
  const previews$ = state<readonly Preview[]>([]);
  const resetLoad$ = resetSignal();

  // Only an explicit selection reads Gmail.
  const content$ = computed(async (get) => {
    const selection = get(selected$);
    if (!selection) {
      return null;
    }
    const { messageId, file } = selection;
    const client = get(apiClient$)(mailContract);
    const options = { params, fetchOptions: { cache: "no-store" as const } };
    const body = { messageId };
    const result = file
      ? await accept(
          client.getReviewedGmailAttachment({
            ...options,
            body: { ...body, file },
          }),
          [200, 404, 409, 503],
          undefined,
          { showErrorToast: false },
        )
      : await accept(
          client.listReviewedGmailAttachments({ ...options, body }),
          [200, 404, 409, 503],
          undefined,
          { showErrorToast: false },
        );
    return result.status === 200 ? result.body : null;
  });

  const release$ = command(({ get, set }) => {
    set(resetLoad$);
    set(selected$, null);
    for (const preview of get(previews$)) {
      URL.revokeObjectURL(preview.url);
    }
    set(previews$, []);
    set(files$, null);
  });

  const load$ = command(
    async ({ get, set }, request: Request, page: AbortSignal) => {
      page.throwIfAborted();
      const previous = get(selected$)?.messageId;
      if (previous && previous !== request.messageId) {
        set(release$);
      }
      const signal = set(resetLoad$, page);
      set(selected$, request);
      const result = await get(content$);
      signal.throwIfAborted();
      if (!result) {
        return "failed";
      }
      if ("attachments" in result) {
        set(files$, result.attachments);
      } else if (request.file) {
        const preview = createPreview(request.file, result);
        set(previews$, [...get(previews$), preview]);
      }
      return "done";
    },
  );

  return {
    release$,
    selection$: computed((get) => {
      const selected = get(selected$);
      if (!selected) {
        return null;
      }
      return {
        messageId: selected.messageId,
        file: selected.file,
        files: get(files$),
        previews: get(previews$),
      };
    }),
    load$,
  };
}
