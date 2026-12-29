export const CLIENT_VERSION_HEADER = "X-Client-Version";
export const CLIENT_TYPE_HEADER = "X-Client-Type";
export const CLIENT_DISTRIBUTION_HEADER = "X-Client-Distribution";
export const CLIENT_SESSION_ID_HEADER = "X-Client-Session-Id";
export const CLIENT_REQUEST_ID_HEADER = "X-Client-Request-Id";
export const CLIENT_FORCE_UPGRADE_STATUS = 426;
// Request only. The initiating app can receive an external browser return
// without moving its web proof cookie or selecting a mobile SDK callback.
export const CONNECTOR_RETURN_HEADER = "X-Okou-Connector-Return";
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
