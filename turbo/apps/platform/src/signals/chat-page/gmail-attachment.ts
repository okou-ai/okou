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
import { apiClient$, type ContractClient } from "../api-client.ts";
import { resetSignal } from "../utils.ts";
import { accept } from "../../lib/accept.ts";
import type { CardInputReceipts } from "./action-callback.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";

export interface GmailAttachmentDescriptor extends GmailAttachmentRequest {
  readonly threadId: string;
  readonly sourceEventId: string;
}

type Status = "ready" | "busy" | "submitted" | "closed";

// One client per thread and Gmail account. Replacing it invalidates the
// metadata reads without starting requests for cards nobody is reading.
export function createGmailAttachmentClient() {
  const current$ = state<ContractClient<typeof webFilesContract> | null>(null);
  const reset$ = resetSignal();
  const setup$ = command(({ get, set }, signal: AbortSignal) => {
    set(
      current$,
      get(apiClient$)(webFilesContract, undefined, set(reset$, signal)),
    );
  });
  const client$ = computed((get) => {
    const client = get(current$);
    if (!client) {
      throw new Error("Gmail attachment access requires a chat");
    }
    return client;
  });
  return { client$, setup$ };
}

type AttachmentClient = ReturnType<
  typeof createGmailAttachmentClient
>["client$"];

function createGmailAttachmentRequest(
  { threadId, sourceEventId, originalUrl }: GmailAttachmentDescriptor,
  receipts$: CardInputReceipts,
  connectors: ThreadConnectorSignals,
  client$: AttachmentClient,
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
    const response = await accept(
      get(client$).gmailAttachmentAccess({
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
  client$: AttachmentClient,
) {
  const { sender, filenames } = descriptor;
  const { receipt$, access$, oauth$, submit$, refreshAccess$ } =
    createGmailAttachmentRequest(descriptor, receipts$, connectors, client$);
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
      set(localStatus$, "closed");
    }
  });

  const continue$ = command(
    async ({ get, set }, retryCheck: boolean, signal: AbortSignal) => {
      if (retryCheck) {
        set(refreshAccess$);
      }
      const access = await get(access$);
      signal.throwIfAborted();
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
      set(localStatus$, "busy");
      const outcome = await set(continue$, retryCheck, signal).finally(() => {
        set(localStatus$, "ready");
      });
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
  client$: AttachmentClient,
) {
  return createCardSignalsRegistry<
    GmailAttachmentDescriptor,
    GmailAttachmentSignals
  >(
    (descriptor) => {
      return descriptor.sourceEventId + "/" + descriptor.originalUrl;
    },
    (descriptor) => {
      return createGmailAttachmentSignals(
        descriptor,
        receipts$,
        connectors,
        client$,
      );
    },
  );
}
