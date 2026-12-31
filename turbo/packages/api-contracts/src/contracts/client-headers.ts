// Applies only to project and thread feeds. Remove once supported App and
// iOS readers understand deviceId (#56083).
export const DEVICE_FIELDS_HEADER = "X-Okou-Device-Fields";
// Web requests endpoint-specific subscriptions only when an Agent runs on a standalone Node.
export const AGENT_NODE_PRESENCE_HEADER = "x-okou-agent-node-presence";
export const CLIENT_VERSION_HEADER = "X-Client-Version";
export const CLIENT_TYPE_HEADER = "X-Client-Type";
export const CLIENT_DISTRIBUTION_HEADER = "X-Client-Distribution";
export const CLIENT_SESSION_ID_HEADER = "X-Client-Session-Id";
export const CLIENT_REQUEST_ID_HEADER = "X-Client-Request-Id";
export const CLIENT_FORCE_UPGRADE_STATUS = 426;
// Request only. The initiating app can receive an external browser return
// without moving its web proof cookie or selecting a mobile SDK callback.
export const CONNECTOR_RETURN_HEADER = "X-Okou-Connector-Return";
// Lowercase to match Fetch's normalized header names.
export const CONNECTOR_PROXY_TARGET_HEADER = "x-okou-target-url";
export const CONNECTOR_PROXY_FORWARD_PREFIX = "x-okou-forward-";

// Response only. The proxy identifies replies from the provider or Okou.
export const CONNECTOR_PROXY_RESPONSE_SOURCE_HEADER = "X-Okou-Response-Source";

// Response only. The API rejected a session bearer before running the handler.
export const SESSION_TOKEN_EXPIRED_HEADER = "X-Okou-Session-Token-Expired";

// Canonical X-Client-Type wire values emitted by first-party clients.
export const CLIENT_TYPE_APP = "App";
export const CLIENT_TYPE_ANDROID = "Android";
export const CLIENT_TYPE_CLI = "CLI";
export const CLIENT_TYPE_DESKTOP = "Desktop";
export const CLIENT_TYPE_GUEST_AGENT = "GuestAgent";
export const CLIENT_TYPE_IOS = "iOS";
export const CLIENT_TYPE_MITM_ADDON = "MitmAddon";
export const CLIENT_TYPE_RUNNER = "Runner";

export const DESKTOP_PRODUCT_OKOU = "okou";

export const CLIENT_HEADER_NAMES = [
  CLIENT_VERSION_HEADER,
  CLIENT_TYPE_HEADER,
  CLIENT_DISTRIBUTION_HEADER,
  CLIENT_SESSION_ID_HEADER,
  CLIENT_REQUEST_ID_HEADER,
] as const;

// Fetch and CORS preflight both supply normalized, lowercase header names.
export function isConnectorProxyForwardHeader(name: string): boolean {
  if (!name.startsWith(CONNECTOR_PROXY_FORWARD_PREFIX)) {
    return false;
  }
  const header = name.slice(CONNECTOR_PROXY_FORWARD_PREFIX.length);
  return header !== "content-type" && /^[a-z][a-z0-9-]{0,127}$/u.test(header);
}
