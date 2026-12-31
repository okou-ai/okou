import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import type { ConnectedConnectors } from "@okouai/api-contracts/contracts/connected-connectors";
import {
  CALLBACK_PROMPT_GUIDANCE,
  connectorSetupLink,
  printConnectorSetup,
  connectorActionCallbackAvailable,
} from "./action-url";
import {
  printCallbackTurnInstruction,
  printLinkInstruction,
} from "../shared/action-link-instruction";
import {
  connectorHasSavedAccounts,
  type ConnectorDiscoveryDefinition,
} from "./discovery";
import type { ConnectorAccountInspectionResult } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorAccountCliLabel } from "./account-label";
import type { RunConnectorAccountLookup } from "./run-account-context";

export type ConnectorSearchAction = { readonly label: string } & (
  | { readonly supportsCallback: false }
  | {
      readonly supportsCallback: true;
      readonly selector: string;
      readonly connectionId?: string;
    }
);

type ActionConnector = Pick<
  ConnectorDiscoveryDefinition,
  "kind" | "slug" | "label"
> & {
  readonly integrationManaged?: boolean;
};

function hasDirectCustomSlug(connector: ActionConnector): boolean {
  return (
    connector.kind === "custom" &&
    connector.integrationManaged === true &&
    connector.slug.startsWith("_")
  );
}

function accountSettingsAction(
  connector: ActionConnector,
): ConnectorSearchAction {
  if (hasDirectCustomSlug(connector)) {
    return {
      label: `Reconnect ${connector.label}`,
      selector: connector.slug,
      supportsCallback: true,
    };
  }
  return {
    label: `Review ${connector.label} accounts`,
    supportsCallback: false,
  };
}

function connectAction(connector: ActionConnector): ConnectorSearchAction {
  if (connector.kind === "custom") {
    return hasDirectCustomSlug(connector)
      ? {
          label: `Connect ${connector.label}`,
          selector: connector.slug,
          supportsCallback: true,
        }
      : accountSettingsAction(connector);
  }
  return {
    label: `Connect ${connector.label}`,
    selector: connector.slug,
    supportsCallback: true,
  };
}

function reconnectAction(
  label: string,
  account: Extract<ConnectorAccountInspectionResult, { kind: "available" }>,
): ConnectorSearchAction {
  const selector =
    account.target.kind === "builtin"
      ? account.target.connectorSlug
      : `custom:${account.target.customConnectorId}`;
  return {
    label: `Reconnect ${label} (${connectorAccountCliLabel(account)})`,
    selector,
    connectionId: account.connectionId,
    supportsCallback: true,
  };
}

export function runConnectorSearchAction(
  connector: ActionConnector,
  lookup: RunConnectorAccountLookup,
): ConnectorSearchAction | null {
  switch (lookup.state) {
    case "available":
      if (lookup.metadata.connectionStatus !== "reconnect-required") {
        return null;
      }
      if (
        lookup.metadata.target.kind === "custom" &&
        !lookup.metadata.supportsReconnectCard
      ) {
        return accountSettingsAction(connector);
      }
      return reconnectAction(connector.label, lookup.metadata);
    case "not-admitted":
      return lookup.chatReconnectAccount
        ? reconnectAction(connector.label, lookup.chatReconnectAccount)
        : connectAction(connector);
    case "metadata-unavailable":
    case "context-unavailable":
      return accountSettingsAction(connector);
  }
}

export function currentConnectorSearchAction(
  connector: ConnectorDiscoveryDefinition,
  directory: ConnectedConnectors,
): ConnectorSearchAction {
  return connectorHasSavedAccounts(connector, directory)
    ? accountSettingsAction(connector)
    : connectAction(connector);
}

export async function connectorSearchActionLinks(args: {
  readonly actions: readonly ConnectorSearchAction[];
  readonly origin: string;
  readonly approval?: ApprovalPresentation;
  readonly callbackPrompt: string | undefined;
}) {
  return Promise.all(
    args.actions.map(async (action) => {
      if (args.callbackPrompt !== undefined && !action.supportsCallback) {
        throw new Error(
          "This connector needs an account or access review in Connectors settings, which does not support --callback-prompt.",
        );
      }
      const setup = action.supportsCallback
        ? await connectorSetupLink(
            args.origin,
            action.selector,
            action.connectionId,
            args.callbackPrompt,
            args.approval,
          )
        : { url: new URL("/connectors", args.origin).toString() };
      return {
        label: action.label,
        ...setup,
        supportsCallback: action.supportsCallback,
      };
    }),
  );
}

export async function printConnectorSearchGuidance(args: {
  readonly actions: readonly ConnectorSearchAction[];
  readonly origin: string;
  readonly runBound: boolean;
  readonly approval?: ApprovalPresentation;
  readonly callbackPrompt: string | undefined;
}): Promise<void> {
  if (args.actions.length === 0) {
    return;
  }
  const links = await connectorSearchActionLinks(args);

  console.log("");
  console.log("Connection context:");
  console.log(
    "These services are supported by Okou. When a service is needed for the user's task, use the actions below to open account setup in Okou. The user completes sign-in there; credentials stay out of chat and private files can remain private.",
  );
  if (args.runBound) {
    console.log(
      "Run okou connector account list <slug> --json to inspect this Chat's accounts. Switch an enabled account with okou connector account switch. For a disabled account, use okou connector account switch-request to get owner approval.",
    );
  }
  for (const link of links) {
    printConnectorSetup(link.label, link);
  }

  if (args.callbackPrompt !== undefined) {
    printCallbackTurnInstruction(
      "The connection is pending until the user completes it.",
    );
  } else if (
    connectorActionCallbackAvailable() &&
    args.actions.some((action) => {
      return action.supportsCallback;
    })
  ) {
    console.log(
      `Replace the callback placeholder with the task and next step in the user's voice. Request one action per turn. ${CALLBACK_PROMPT_GUIDANCE}`,
    );
  } else if (
    links.some((link) => {
      return Boolean(link.url);
    })
  ) {
    printLinkInstruction();
  }
}
