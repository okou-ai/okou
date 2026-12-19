import {
  builtinConnectorOauthStartContract,
  builtinConnectorOpenIdStartContract,
} from "../contracts/connectors";
import type { ClientResponseTransform } from "./types";

// Surface: old iOS app -> new API (docs/fallback.md Section 7).
// Installed iOS builds and the frozen submitted iOS build bind
// POST /api/connectors/:connectorSlug/oauth/start and /openid/start with
// nativeAppAuthorization.provider restricted to
// "strava" | "tiktok" | "dropbox" | "spotify". Real iOS calls never request
// Android Google native authorization, so omitting provider: "google" preserves
// their exact contract without affecting iOS behavior. Remove these transforms,
// route mounts, `ios.ts` entries, and tests once the enforced iOS App Store
// floor (and any pinned `ios-submission/build.json`) excludes older builds
// (#57544).
function omitGoogleNativeAppAuthorization(body: unknown): unknown {
  const parsed =
    builtinConnectorOauthStartContract.start.responses[200].parse(body);
  if (parsed.nativeAppAuthorization?.provider === "google") {
    const { nativeAppAuthorization: _omitted, ...rest } = parsed;
    return rest;
  }
  return parsed;
}

export const connectorOauthStartIosTransforms: readonly ClientResponseTransform[] =
  [
    {
      client: "ios",
      method: builtinConnectorOauthStartContract.start.method,
      path: builtinConnectorOauthStartContract.start.path,
      status: 200,
      maxVersion: null,
      since: "#57546",
      transform: omitGoogleNativeAppAuthorization,
    },
  ];

export const connectorOpenIdStartIosTransforms: readonly ClientResponseTransform[] =
  [
    {
      client: "ios",
      method: builtinConnectorOpenIdStartContract.start.method,
      path: builtinConnectorOpenIdStartContract.start.path,
      status: 200,
      maxVersion: null,
      since: "#57546",
      transform: omitGoogleNativeAppAuthorization,
    },
  ];
