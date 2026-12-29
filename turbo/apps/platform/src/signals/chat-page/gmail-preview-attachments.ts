import { mailContract } from "@okouai/api-contracts/client/mail";
import type {
  GmailAttachmentConnection,
  MailAttachment,
  MailDraft,
  ReviewedAttachmentFile,
} from "@okouai/api-contracts/contracts/mail";
import { command, computed, state } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import { connectorCatalogItemBySlug } from "../external/connectors.ts";
import {
  connectBuiltinConnectorOAuthAuthCode$,
  getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail,
} from "../okou-page/settings/connectors.ts";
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

const gmail$ = connectorCatalogItemBySlug("gmail");

// Resolve the browser method before offering the button. The next click can
// open OAuth synchronously, without losing the browser's user gesture.
function connectionPrompt(
  gmail: PlatformConnectorCatalogStatusItem | null,
  connection: GmailAttachmentConnection,
  request: Request,
) {
  const method =
    gmail &&
    getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail(gmail);
  if (!method || method.id !== "oauth" || method.grantKind !== "auth-code") {
    return null;
  }
  return {
    request,
    email: connection.email,
    method,
    options: {
      account: connection.account,
      recoveryConnector: gmail,
      connectorLabel: gmail.label,
      connectorIcon: gmail.icon,
    },
  };
}

type Prompt = NonNullable<ReturnType<typeof connectionPrompt>>;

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
  const selected$ = state<
    (Request & { authorizedConnectionId?: string }) | null
  >(null);
  const files$ = state<readonly MailAttachment[] | null>(null);
  const previews$ = state<readonly Preview[]>([]);
  const consent$ = state<Prompt | null>(null);
  const resetLoad$ = resetSignal();

  // Only an explicit selection reads Gmail. OAuth is never started by a read.
  const content$ = computed(async (get) => {
    const selection = get(selected$);
    if (!selection) {
      return null;
    }
    const { messageId, file, authorizedConnectionId } = selection;
    const client = get(apiClient$)(mailContract);
    const options = { params, fetchOptions: { cache: "no-store" as const } };
    const body = { messageId, authorizedConnectionId };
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
    if (result.status === 200) {
      return result.body;
    }
    if (
      result.status === 409 &&
      result.body.connection &&
      !authorizedConnectionId
    ) {
      return connectionPrompt(
        await get(gmail$),
        result.body.connection,
        selection,
      );
    }
    return null;
  });

  const release$ = command(({ get, set }) => {
    set(resetLoad$);
    set(selected$, null);
    set(consent$, null);
    for (const preview of get(previews$)) {
      URL.revokeObjectURL(preview.url);
    }
    set(previews$, []);
    set(files$, null);
  });

  const load$ = command(
    async ({ get, set }, action: Request | Prompt, page: AbortSignal) => {
      page.throwIfAborted();
      const request = "request" in action ? action.request : action;
      const previous = get(selected$)?.messageId;
      if (previous && previous !== request.messageId) {
        set(release$);
      }
      const signal = set(resetLoad$, page);
      let connection;
      if ("request" in action) {
        const { method, options } = action;
        connection = await set(
          connectBuiltinConnectorOAuthAuthCode$,
          { connectorSlug: "gmail", method, options },
          signal,
        );
        signal.throwIfAborted();
        if (!connection) {
          return "cancelled";
        }
        connection.attemptSignal.throwIfAborted();
      }
      set(consent$, null);
      set(selected$, {
        ...request,
        authorizedConnectionId: connection?.connectionId,
      });
      const result = await get(content$);
      signal.throwIfAborted();
      connection?.attemptSignal.throwIfAborted();
      if (!result) {
        return "failed";
      }
      if ("request" in result) {
        set(consent$, result);
      } else if ("attachments" in result) {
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
        prompt: get(consent$),
      };
    }),
    load$,
  };
}
