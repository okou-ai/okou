import { command, computed, state } from "ccstate";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import type {
  GmailTriggerMailbox,
  GmailTriggerQuery,
} from "@okouai/api-contracts/contracts/workflows";
import { workflowAutomationsContract } from "@okouai/api-contracts/client/workflows";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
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
    connector,
    connectorLabel: connector.label,
    connectorIcon: connector.icon,
  };
}

export interface GmailSelection {
  readonly mailbox: GmailTriggerMailbox | null;
  readonly oauth: ReturnType<typeof oauthDetails>;
}

interface GmailEnableTarget {
  readonly automationId: string;
  readonly surface: string;
}
const target$ = state<GmailEnableTarget | null>(null);
export const gmailEnableTarget$ = computed((get) => {
  return get(target$);
});
export const selectGmailEnable$ = command(
  ({ set }, target: GmailEnableTarget | null) => {
    if (target) {
      set(enableGmailTrigger.open$);
    }
    set(target$, target);
  },
);

export const closeGmailEnable$ = command(({ get, set }, surface: string) => {
  if (get(target$)?.surface === surface) {
    set(target$, null);
  }
});

export interface GmailOptions {
  readonly mailboxes: readonly GmailTriggerMailbox[];
  readonly oauth: GmailSelection["oauth"];
}

function mailboxForm() {
  const reload$ = state(0);
  const options$ = computed(async (get): Promise<GmailOptions | null> => {
    if (
      !(await get(featureSwitches$))[FeatureSwitchKey.GoogleOAuthRemediation]
    ) {
      return null;
    }
    get(reload$);
    const client = get(apiClient$)(workflowAutomationsContract);
    const result = await accept(
      client.gmailMailboxes({ fetchOptions: { cache: "no-store" } }),
      [200],
    );

    const { mailboxes } = result.body;
    const needsAuth =
      !mailboxes.length ||
      mailboxes.some((item) => {
        return item.action !== "use";
      });
    const oauth = needsAuth ? await get(gmailOAuth$) : null;

    return { mailboxes, oauth };
  });
  const selectedId$ = state<string | null>(null);
  return {
    options$,
    open$: command(({ set }) => {
      set(selectedId$, null);
      set(reload$, (n) => {
        return n + 1;
      });
    }),
    selectedId$: computed((get) => {
      return get(selectedId$);
    }),
    selectMailbox$: command(({ set }, id: string) => {
      set(selectedId$, id);
    }),
  };
}

export const newGmailTrigger = mailboxForm();
export const enableGmailTrigger = mailboxForm();

export const authorizeGmail$ = command(
  async (
    { set },
    selection: GmailSelection,
    signal: AbortSignal,
  ): Promise<GmailTriggerQuery | null> => {
    const { mailbox, oauth } = selection;
    if (mailbox?.action === "use") {
      return { gmailSourceId: mailbox.id, gmailConnectionId: mailbox.id };
    }
    if (!oauth) {
      return null;
    }
    const connected = await set(
      connectBuiltinConnectorOAuthAuthCode$,
      {
        connectorSlug: "gmail",
        method: oauth.method,
        options: {
          recoveryConnector: oauth.connector,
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
