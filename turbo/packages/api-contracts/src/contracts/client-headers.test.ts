import { describe, expect, it } from "vitest";
import {
  API_ROUTE_HEADER,
  CLIENT_DISTRIBUTION_HEADER,
  CLIENT_FORCE_UPGRADE_STATUS,
  CLIENT_HEADER_NAMES,
  CLIENT_REQUEST_ID_HEADER,
  CLIENT_SESSION_ID_HEADER,
  CLIENT_TYPE_APP,
  CLIENT_TYPE_ANDROID,
  CLIENT_TYPE_CLI,
  CLIENT_TYPE_DESKTOP,
  CLIENT_TYPE_GUEST_AGENT,
  CLIENT_TYPE_HEADER,
  CLIENT_TYPE_IOS,
  CLIENT_TYPE_MITM_ADDON,
  CLIENT_TYPE_RUNNER,
  CLIENT_VERSION_HEADER,
} from "./client-headers";

describe("client header contract", () => {
  it("documents the canonical X-Client-Type wire values", () => {
    expect({
      app: CLIENT_TYPE_APP,
      android: CLIENT_TYPE_ANDROID,
      cli: CLIENT_TYPE_CLI,
      desktop: CLIENT_TYPE_DESKTOP,
      guestAgent: CLIENT_TYPE_GUEST_AGENT,
      ios: CLIENT_TYPE_IOS,
      mitmAddon: CLIENT_TYPE_MITM_ADDON,
      runner: CLIENT_TYPE_RUNNER,
    }).toStrictEqual({
      app: "App",
      android: "Android",
      cli: "CLI",
      desktop: "Desktop",
      guestAgent: "GuestAgent",
      ios: "iOS",
      mitmAddon: "MitmAddon",
      runner: "Runner",
    });
  });

  it("keeps client header names stable for CORS and request logs", () => {
    expect(CLIENT_HEADER_NAMES).toStrictEqual([
      CLIENT_VERSION_HEADER,
      CLIENT_TYPE_HEADER,
      CLIENT_DISTRIBUTION_HEADER,
      CLIENT_SESSION_ID_HEADER,
      CLIENT_REQUEST_ID_HEADER,
      API_ROUTE_HEADER,
    ]);
    expect(CLIENT_HEADER_NAMES).toStrictEqual([
      "X-Client-Version",
      "X-Client-Type",
      "X-Client-Distribution",
      "X-Client-Session-Id",
      "X-Client-Request-Id",
      "X-Okou-API-Route",
    ]);
  });

  it("keeps the force upgrade status stable for app clients", () => {
    expect(CLIENT_FORCE_UPGRADE_STATUS).toBe(426);
  });
});
