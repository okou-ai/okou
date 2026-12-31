import { chatActionsContract } from "@okouai/api-contracts/client/chat-actions";
import { webFilesContract } from "@okouai/api-contracts/client/web-files";
import type { GmailAttachmentRequest } from "@okouai/api-contracts/validators/gmail-attachments";
import { command, computed, state } from "ccstate";
import {
  connectBuiltinConnectorOAuthAuthCode$,
  getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail,
} from "../okou-page/settings/connectors.ts";
import type { ThreadConnectorSignals } from "./thread-connector-signals.ts";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";

export interface GmailAttachmentDescriptor extends GmailAttachmentRequest {
  readonly threadId: string;
  readonly sourceEventId: string;
}

type Status = "ready" | "submitted" | "cancelled";

function createGmailAttachmentRequest(
  { threadId, sourceEventId }: GmailAttachmentDescriptor,
  connectors: ThreadConnectorSignals,
) {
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
    async (
      { get },
      authorizedConnectionId: string | undefined,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      const result = await accept(
        get(apiClient$)(chatActionsContract).decide({
          params: { actionId: sourceEventId },
          body: { choice: "continue", authorizedConnectionId },
          fetchOptions: { signal },
        }),
        [200, 404, 409],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();
      if (
        result.status === 409 &&
        result.body.error.code === "GMAIL_CONNECTION_REQUIRED"
      ) {
        return "connect" as const;
      }
      return result.status === 200 &&
        result.body.actionId === sourceEventId &&
        result.body.threadId === threadId &&
        result.body.request.actionType === "gmail.attachment" &&
        result.body.status === "approved" &&
        result.body.continued
        ? ("submitted" as const)
        : ("unavailable" as const);
    },
  );

  return {
    access$,
    oauth$,
    submit$,
    refreshAccess$,
  };
}

export function createGmailAttachmentSignals(
  descriptor: GmailAttachmentDescriptor,
  connectors: ThreadConnectorSignals,
) {
  const { sender, filenames } = descriptor;
  const { access$, oauth$, submit$, refreshAccess$ } =
    createGmailAttachmentRequest(descriptor, connectors);
  const localStatus$ = state<Status>("ready");
  const status$ = computed((get): Status => {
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
      let check = get(access$);
      let access = await check;
      signal.throwIfAborted();
      if (check !== get(access$)) {
        return "cancelled";
      }
      if (access.kind === "submitted") {
        return "submitted";
      }
      if (access.kind === "unavailable") {
        return "unavailable";
      }
      if (access.kind === "ready") {
        const initial = await set(submit$, undefined, signal);
        signal.throwIfAborted();
        if (initial !== "connect") {
          return initial;
        }
        // A provider rejection can invalidate a previously ready grant.
        // Re-read the exact account before asking for consent.
        if (check !== get(access$)) {
          return "cancelled";
        }
        set(refreshAccess$);
        check = get(access$);
        access = await check;
        signal.throwIfAborted();
        if (check !== get(access$)) {
          return "cancelled";
        }
        if (access.kind !== "connect") {
          return access.kind === "submitted" ? "submitted" : "unavailable";
        }
      }
      const oauth = await get(oauth$);
      signal.throwIfAborted();
      if (check !== get(access$)) {
        return "cancelled";
      }
      if (!oauth) {
        return "unavailable";
      }
      const result = await set(
        connectBuiltinConnectorOAuthAuthCode$,
        {
          connectorSlug: "gmail",
          method: oauth.method,
          options: {
            account: access.account,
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
      const resumed = await set(
        submit$,
        result.connectionId,
        result.attemptSignal,
      );
      signal.throwIfAborted();
      result.attemptSignal.throwIfAborted();
      // Do not prompt again if the grant is wrong or still insufficient.
      return resumed === "submitted" ? "submitted" : "unavailable";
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
