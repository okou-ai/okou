import { command, computed, state, type Computed } from "ccstate";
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
import { resetSignal } from "../utils.ts";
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
  set(enableGmailTrigger.reset$);
  set(target$, id);
});

export interface GmailOptions {
  readonly mailboxes: readonly GmailTriggerMailbox[];
  readonly oauth: GmailSelection["oauth"];
}

export function createGmailTriggerForm(active$: Computed<boolean>) {
  const reload$ = state(0);
  const options$ = computed(async (get): Promise<GmailOptions | null> => {
    if (
      !get(active$) ||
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
  const resetAuthorization$ = resetSignal();
  const authorize$ = gmailAuthorization(resetAuthorization$);
  return {
    options$,
    reset$: command(({ set }) => {
      set(resetAuthorization$);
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
    authorize$,
  };
}

export const enableGmailTrigger = createGmailTriggerForm(
  computed((get) => {
    return get(gmailEnableTarget$) !== null;
  }),
);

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
