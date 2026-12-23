import { mailContract } from "@okouai/api-contracts/client/mail";
import type {
  GmailAttachmentConnection,
  MailAttachment,
  ReviewedAttachmentFile,
} from "@okouai/api-contracts/contracts/mail";
import { command, state } from "ccstate";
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
import { onRef, resetSignal } from "../utils.ts";

interface Request {
  readonly messageId: string;
  readonly file?: ReviewedAttachmentFile;
}

interface Preview {
  readonly attachment: MailAttachment;
  readonly url: string;
  readonly text$: TextPreviewComputed;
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
      connectorLabel: gmail.label,
      connectorIcon: gmail.icon,
    },
  };
}

export function createGmailPreviewAttachments(mailDraftId: string) {
  const params = { mailDraftId };
  const resetLoad$ = resetSignal();
  const files$ = state<readonly MailAttachment[] | null>(null);
  const previews$ = state<readonly Preview[]>([]);
  const selected$ = state<Request | null>(null);
  const mount$ = onRef(
    command(({ get, set }, _element: HTMLDivElement, signal: AbortSignal) => {
      signal.addEventListener(
        "abort",
        () => {
          for (const preview of get(previews$)) {
            URL.revokeObjectURL(preview.url);
          }
          set(previews$, []);
          set(files$, null);
          set(selected$, null);
          set(resetLoad$);
        },
        { once: true },
      );
    }),
  );

  const request$ = command(
    async (
      { get, set },
      request: Request,
      authorizedConnectionId: string | undefined,
      signal: AbortSignal,
    ) => {
      const client = get(apiClient$)(mailContract);
      const { messageId, file } = request;
      const options = {
        params,
        fetchOptions: { signal, cache: "no-store" as const },
      };
      const body = { messageId, authorizedConnectionId };
      const result = file
        ? await accept(
            client.getReviewedGmailAttachment({
              ...options,
              body: { ...body, file },
            }),
            [200, 404, 409, 503],
            signal,
            { showErrorToast: false },
          )
        : await accept(
            client.listReviewedGmailAttachments({ ...options, body }),
            [200, 404, 409, 503],
            signal,
            { showErrorToast: false },
          );
      signal.throwIfAborted();
      if (result.status !== 200) {
        if (
          result.status === 409 &&
          result.body.connection &&
          !authorizedConnectionId
        ) {
          const prompt = connectionPrompt(
            await get(gmail$),
            result.body.connection,
            request,
          );
          signal.throwIfAborted();
          if (prompt) {
            return { kind: "connect", prompt } as const;
          }
        }
        return { kind: "failed" } as const;
      }
      if ("attachments" in result.body) {
        set(files$, result.body.attachments);
      } else if (file) {
        const blob = result.body;
        const preview = {
          attachment: { ...file, contentType: blob.type, size: blob.size },
          text$: createTextPreviewComputedFromBlob(blob),
          url: URL.createObjectURL(blob),
        };
        set(previews$, [...get(previews$), preview]);
      }
      return { kind: "done" } as const;
    },
  );

  type Prompt = NonNullable<ReturnType<typeof connectionPrompt>>;
  const perform$ = command(
    async ({ set }, action: Request | Prompt, signal: AbortSignal) => {
      if (!("request" in action)) {
        return set(request$, action, undefined, signal);
      }
      const { method, options, request } = action;
      const connected = await set(
        connectBuiltinConnectorOAuthAuthCode$,
        { connectorSlug: "gmail", method, options },
        signal,
      );
      signal.throwIfAborted();
      if (!connected) {
        return { kind: "connect", prompt: action } as const;
      }
      connected.attemptSignal.throwIfAborted();
      return set(
        request$,
        request,
        connected.connectionId,
        connected.attemptSignal,
      );
    },
  );

  const load$ = command(
    async ({ get, set }, action: Request | Prompt, page: AbortSignal) => {
      if (get(selected$)) {
        return;
      }
      const signal = set(resetLoad$, page);
      signal.throwIfAborted();
      set(selected$, "request" in action ? action.request : action);
      return await set(perform$, action, signal).finally(() => {
        if (!signal.aborted) {
          set(selected$, null);
        }
      });
    },
  );

  return { mount$, files$, previews$, selected$, load$ };
}
