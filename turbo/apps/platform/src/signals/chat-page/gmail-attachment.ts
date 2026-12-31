import { webFilesContract } from "@okouai/api-contracts/client/web-files";
import {
  gmailAttachmentInputId,
  type GmailAttachmentRequest,
} from "@okouai/api-contracts/validators/gmail-attachments";
import { command, computed, state } from "ccstate";
import {
  connectBuiltinConnectorOAuthAuthCode$,
  getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail,
} from "../okou-page/settings/connectors.ts";
import type { ThreadConnectorSignals } from "./thread-connector-signals.ts";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import type { CardInputReceipts } from "./action-callback.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";

export interface GmailAttachmentDescriptor extends GmailAttachmentRequest {
  readonly threadId: string;
  readonly sourceEventId: string;
}

type Status = "ready" | "submitted" | "closed" | "cancelled";

function createGmailAttachmentRequest(
  { threadId, sourceEventId, originalUrl }: GmailAttachmentDescriptor,
  receipts$: CardInputReceipts,
  connectors: ThreadConnectorSignals,
) {
  const id = gmailAttachmentInputId(threadId, sourceEventId);
  const receipt$ = computed((get) => {
    return get(receipts$).get(id);
  });
  const params = { threadId, sourceEventId };
  const gmail = connectors.target({ kind: "builtin", connectorSlug: "gmail" });
  const oauth$ = computed(async (get) => {
    const connector = gmail.definition$ && (await get(gmail.definition$));
    const method =
      connector &&
      getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail(connector);
    if (!method || method.id !== "oauth" || method.grantKind !== "auth-code") {
      return null;
    }
    return { method, connector };
  });
  const reload$ = state(0);
  const refreshAccess$ = command(({ set }) => {
    set(reload$, (version) => {
      return version + 1;
    });
  });
  // Check account metadata only. OAuth and transfers require a click.
  const access$ = computed(async (get) => {
    if (get(receipt$)) {
      return { kind: "submitted" } as const;
    }
    get(reload$);
    get(gmail.reload$);
    const response = await accept(
      get(apiClient$)(webFilesContract).gmailAttachmentAccess({
        params,
        fetchOptions: { cache: "no-store" },
      }),
      [200, 404, 409],
      undefined,
      { showErrorToast: false },
    );
    if (
      response.status !== 200 ||
      (response.body.kind === "connect" && !(await get(oauth$)))
    ) {
      return { kind: "unavailable" } as const;
    }
    return response.body;
  });

  const submit$ = command(
    (
      { get },
      authorizedConnectionId: string | undefined,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      return accept(
        get(apiClient$)(webFilesContract).continueWithGmailAttachments({
          params,
          body: {
            decision: "allow_once",
            sourceUrl: originalUrl,
            authorizedConnectionId,
          },
          fetchOptions: { signal },
        }),
        [200, 201, 404, 409],
        signal,
        { showErrorToast: false },
      );
    },
  );

  return {
    receipt$,
    access$,
    oauth$,
    submit$,
    refreshAccess$,
  };
}

function createGmailAttachmentSignals(
  descriptor: GmailAttachmentDescriptor,
  receipts$: CardInputReceipts,
  connectors: ThreadConnectorSignals,
) {
  const { sender, filenames } = descriptor;
  const { receipt$, access$, oauth$, submit$, refreshAccess$ } =
    createGmailAttachmentRequest(descriptor, receipts$, connectors);
  const localStatus$ = state<Status>("ready");
  const status$ = computed((get): Status => {
    const receipt = get(receipt$);
    if (receipt) {
      return receipt === "sent" ? "submitted" : "closed";
    }
    return get(localStatus$);
  });

  const cancel$ = command(({ get, set }) => {
    if (get(status$) === "ready") {
      set(localStatus$, "cancelled");
    }
  });

  const continue$ = command(
    async ({ get, set }, retryCheck: boolean, signal: AbortSignal) => {
      if (retryCheck) {
        set(refreshAccess$);
      }
      const check = get(access$);
      const access = await check;
      signal.throwIfAborted();
      if (check !== get(access$)) {
        return "cancelled";
      }
      if (access.kind === "submitted" || get(receipt$)) {
        return "submitted";
      }
      if (access.kind === "unavailable") {
        return "unavailable";
      }
      let required;
      if (access.kind === "connect") {
        required = access;
      } else {
        const initial = await set(submit$, undefined, signal);
        signal.throwIfAborted();
        if (initial.status !== 200) {
          return initial.status === 201 ? "submitted" : "unavailable";
        }
        // A refresh or the first Gmail read can discover revoked consent.
        required = initial.body;
      }
      const oauth = await get(oauth$);
      signal.throwIfAborted();
      if (check !== get(access$)) {
        return "cancelled";
      }
      if (!oauth || get(receipt$)) {
        return "unavailable";
      }
      const result = await set(
        connectBuiltinConnectorOAuthAuthCode$,
        {
          connectorSlug: "gmail",
          method: oauth.method,
          options: {
            account: required.account,
            recoveryConnector: oauth.connector,
            connectorLabel: oauth.connector.label,
            connectorIcon: oauth.connector.icon,
          },
        },
        signal,
      );
      signal.throwIfAborted();
      if (!result) {
        return "cancelled";
      }
      result.attemptSignal.throwIfAborted();
      if (get(receipt$)) {
        return "submitted";
      }
      const resumed = await set(
        submit$,
        result.connectionId,
        result.attemptSignal,
      );
      signal.throwIfAborted();
      result.attemptSignal.throwIfAborted();
      // Do not prompt again if the grant is wrong or still insufficient.
      return resumed.status === 201 ? "submitted" : "unavailable";
    },
  );

  const approve$ = command(
    async ({ get, set }, retryCheck: boolean, signal: AbortSignal) => {
      if (get(status$) !== "ready") {
        return;
      }
      signal.throwIfAborted();
      const outcome = await set(continue$, retryCheck, signal);
      signal.throwIfAborted();
      if (outcome === "submitted") {
        set(localStatus$, "submitted");
      } else {
        set(refreshAccess$);
      }
      return outcome;
    },
  );
  return {
    sender,
    filenames,
    status$,
    access$,
    cancel$,
    approve$,
  };
}

export type GmailAttachmentSignals = ReturnType<
  typeof createGmailAttachmentSignals
>;

export function createGmailAttachmentRegistry(
  receipts$: CardInputReceipts,
  connectors: ThreadConnectorSignals,
) {
  return createCardSignalsRegistry<
    GmailAttachmentDescriptor,
    GmailAttachmentSignals
  >(
    (descriptor) => {
      return descriptor.sourceEventId + "/" + descriptor.originalUrl;
    },
    (descriptor) => {
      return createGmailAttachmentSignals(descriptor, receipts$, connectors);
    },
  );
}
