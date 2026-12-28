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

type GmailSlug = NonNullable<GmailTriggerMailbox["connectorSlug"]>;

function connectorOAuth(slug: GmailSlug) {
  const connector$ = connectorCatalogItemBySlug(slug);
  return computed(async (get) => {
    const details = oauthDetails(await get(connector$));
    return details && { ...details, slug };
  });
}

const mcpOAuth$ = connectorOAuth("google-gmail-mcp");
const classicOAuth$ = connectorOAuth("gmail");

export function gmailAuthorization(mailboxes: readonly GmailTriggerMailbox[]) {
  // An empty picker starts a first connection. Reauthorize only the
  // connection the server identified, including legacy Gmail watches.
  const reconnect = mailboxes.filter((box) => {
    return box.action === "reconnect";
  });
  return {
    mcp:
      !mailboxes.length ||
      reconnect.some((box) => {
        return box.connectorSlug === "google-gmail-mcp";
      })
        ? mcpOAuth$
        : null,
    classic: reconnect.some((box) => {
      return box.connectorSlug !== "google-gmail-mcp";
    })
      ? classicOAuth$
      : null,
  };
}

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
  readonly oauth:
    (NonNullable<ReturnType<typeof oauthDetails>> & { slug: GmailSlug }) | null;
}

const target$ = state<{ readonly automationId: string } | null>(null);
export const gmailEnableTarget$ = computed((get) => {
  return get(target$);
});
export const selectGmailEnable$ = command(({ set }, id: string | null) => {
  if (id !== null) {
    set(enableGmailTrigger.open$);
  }
  set(target$, id === null ? null : { automationId: id });
});

export interface GmailOptions {
  readonly mailboxes: readonly GmailTriggerMailbox[];
  readonly mcp: GmailSelection["oauth"];
  readonly classic: GmailSelection["oauth"];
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
    const { mcp, classic } = gmailAuthorization(mailboxes);
    return {
      mailboxes,
      mcp: mcp && (await get(mcp)),
      classic: classic && (await get(classic)),
    };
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
    if (!oauth || mailbox?.action === "add") {
      return null;
    }
    const connected = await set(
      connectBuiltinConnectorOAuthAuthCode$,
      {
        connectorSlug: oauth.slug,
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
    if (!connected || (mailbox && mailbox.id !== connected.connectionId)) {
      return null;
    }
    connected.attemptSignal.throwIfAborted();
    return {
      gmailSourceId: mailbox?.id,
      gmailConnectionId: connected.connectionId,
    };
  },
);
