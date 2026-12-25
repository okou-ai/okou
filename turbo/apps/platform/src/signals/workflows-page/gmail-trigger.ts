import { command, computed, state } from "ccstate";
import type {
  GmailTriggerMailbox,
  GmailTriggerQuery,
} from "@okouai/api-contracts/contracts/workflows";
import { workflowAutomationsContract } from "@okouai/api-contracts/client/workflows";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import { onRef, resetSignal } from "../utils.ts";
import { connectorCatalogItemBySlug } from "../external/connectors.ts";
import {
  connectBuiltinConnectorOAuthAuthCode$,
  getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail,
} from "../okou-page/settings/connectors.ts";

const gmail$ = connectorCatalogItemBySlug("gmail");
export const gmailOAuth$ = computed(async (get) => {
  return oauthDetails(await get(gmail$));
});

function oauthDetails(connector: PlatformConnectorCatalogStatusItem | null) {
  if (!connector) {
    return null;
  }
  const method =
    getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail(connector);
  if (method?.id !== "oauth" || method.grantKind !== "auth-code") {
    return null;
  }
  return {
    method,
    connectorLabel: connector.label,
    connectorIcon: connector.icon,
  };
}

export interface GmailSelection {
  readonly mailbox: GmailTriggerMailbox | null;
  readonly oauth: ReturnType<typeof oauthDetails>;
}

const target$ = state<string | null>(null);
export const gmailEnableTarget$ = computed((get) => {
  return get(target$);
});
export const selectGmailEnable$ = command(({ set }, id: string | null) => {
  set(target$, id);
});

export interface GmailOptions {
  readonly mailboxes: readonly GmailTriggerMailbox[];
  readonly oauth: GmailSelection["oauth"];
}

const loadOptions$ = command(
  async ({ get }, signal: AbortSignal): Promise<GmailOptions> => {
    const client = get(apiClient$)(workflowAutomationsContract);
    const result = await accept(
      client.gmailMailboxes({ fetchOptions: { cache: "no-store", signal } }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    const { mailboxes } = result.body;
    const needsAuth =
      !mailboxes.length ||
      mailboxes.some((item) => {
        return item.action !== "use";
      });
    const oauth = needsAuth ? await get(gmailOAuth$) : null;
    signal.throwIfAborted();
    return { mailboxes, oauth };
  },
);

function mailboxForm() {
  const options$ = state<Promise<GmailOptions> | null>(null);
  const selectedId$ = state<string | null>(null);
  const reset$ = resetSignal();
  const mount$ = onRef(
    command(({ set }, _el: HTMLDivElement, signal: AbortSignal) => {
      set(options$, set(loadOptions$, signal));
      signal.addEventListener(
        "abort",
        () => {
          set(options$, null);
          set(selectedId$, null);
          set(reset$);
        },
        { once: true },
      );
    }),
  );
  const authorize$ = gmailAuthorization(reset$);
  return {
    mount$,
    options$: computed((get) => {
      return get(options$);
    }),
    selectedId$: computed((get) => {
      return get(selectedId$);
    }),
    selectMailbox$: command(({ set }, id: string) => {
      set(selectedId$, id);
    }),
    authorize$,
  };
}

export const newGmailTrigger = mailboxForm();
export const enableGmailTrigger = mailboxForm();

export function gmailAuthorization(reset$ = resetSignal()) {
  return command(
    async (
      { set },
      selection: GmailSelection,
      page: AbortSignal,
    ): Promise<GmailTriggerQuery | null> => {
      const { mailbox, oauth } = selection;
      if (mailbox?.action === "use") {
        return { gmailSourceId: mailbox.id, gmailConnectionId: mailbox.id };
      }
      if (!oauth) {
        return null;
      }
      const signal = set(reset$, page);
      const connected = await set(
        connectBuiltinConnectorOAuthAuthCode$,
        {
          connectorSlug: "gmail",
          method: oauth.method,
          options: {
            connectorIcon: oauth.connectorIcon,
            connectorLabel: oauth.connectorLabel,
            account:
              mailbox?.action === "reconnect"
                ? { intent: "reconnect", connectionId: mailbox.id }
                : { intent: "add" },
          },
        },
        signal,
      );
      signal.throwIfAborted();
      if (!connected) {
        return null;
      }
      connected.attemptSignal.throwIfAborted();
      return {
        gmailSourceId: mailbox?.id,
        gmailConnectionId: connected.connectionId,
      };
    },
  );
}
