import { requestChatAction } from "../../lib/api/domains/chat-actions";
import { uuid } from "zod";
import type { ConnectorCheckPolicy } from "@okouai/api-contracts/contracts/connector-check";
import {
  isIntegrationManagedCustomConnector,
  type CustomConnectorResponse,
} from "@okouai/api-contracts/contracts/custom-connectors";

export async function managedCustomConnectorLandingAction(
  connector: CustomConnectorResponse,
  _platformOrigin: string,
): Promise<{ readonly label: string; readonly url: string } | null> {
  if (!isIntegrationManagedCustomConnector(connector)) return null;
  const url = await requestChatAction({
    actionType: "connector.connect",
    arguments: {
      connectorSlug: connector.connectedAccountId
        ? "custom:" + connector.id
        : connector.slug,
      connectionId: connector.connectedAccountId ?? undefined,
    },
  });
  return {
    label: connector.connectedAccountId
      ? `Reconnect ${connector.displayName}`
      : `Connect ${connector.displayName}`,
    url,
  };
}

export function customUnknownEndpointPolicyGuidance(
  policy: ConnectorCheckPolicy,
): string {
  switch (policy.outcome) {
    case "allow":
      return "The permission check allows this request. No additional permission approval is needed. This does not verify credentials or upstream API success.";
    case "deny":
      return "The unknown endpoint policy denies this request.";
    case "ask":
      return "The unknown endpoint policy blocks this request.";
    case "unavailable":
      return "Permission policy is unavailable, so permission status cannot be determined.";
  }
}

export function customConnectorIdFromSelector(
  selector: string | undefined,
): string | undefined {
  if (!selector?.startsWith("custom:")) {
    return undefined;
  }
  const id = uuid().safeParse(selector.slice("custom:".length));
  if (!id.success) {
    throw new Error(
      "Custom connector selectors must use custom:<uuid>. Run okou connector custom list to find the connector ID.",
    );
  }
  return id.data;
}

export function customConnectorSettingsGuidance(
  customConnectorId: string,
  platformOrigin: string,
  permission?: string,
): string {
  const url = new URL("/connectors", platformOrigin).toString();
  const steps =
    permission === undefined
      ? "Review its saved accounts and Chat allowance. Reconnect or select an available account as needed."
      : permission === "__unknown__"
        ? "There is no custom unknown-endpoint approval control. Use okou connector check to inspect policy.outcome. Only deny/ask outcomes need an administrator to review the connector's routing and permission definition. An allow outcome needs no additional permission approval; unavailable means the permission status could not be determined."
        : "Open the custom connector's access settings and review Permissions for your Okou.";
  return `Custom connector ${customConnectorId} uses the existing connector settings flow, not a builtin permission approval link.\nOpen [Connectors](${url}) and select this custom connector. ${steps}`;
}
