import { createHash, randomBytes } from "node:crypto";
import {
  connectorNativeAppReturnSchema,
  type ConnectorNativeAppReturn,
} from "@okouai/api-contracts/validators/connectors";
import { isGoogleOAuthConnectorSlug } from "@okouai/connectors/auth-providers/oauth/google";
import { connectorHttpsReturn } from "../services/connector-native-return";
import type {
  StoredBuiltinOAuthState,
  StoredCustomConnectorOAuthState,
} from "../services/connector-oauth-state.service";
import type { AuthUrlResult } from "@okouai/connectors/auth-providers/provider-flow-types";

// Strava's public mobile OAuth protocol retains the registered HTTPS callback,
// confidential client, state, scopes and server-owned rotating refresh token.
const STRAVA_IOS_AUTHORIZATION_CONTEXT = JSON.stringify({
  iosConnectorAppAuthorization: "strava-v1",
});
const STRAVA_ANDROID_AUTHORIZATION_CONTEXT = JSON.stringify({
  androidConnectorAppAuthorization: "strava-v1",
});
const ANDROID_GOOGLE_AUTHORIZATION_CONTEXT = JSON.stringify({
  androidGoogleAuthorization: "v1",
});
const GOOGLE_AUTHORIZATION_ENDPOINT =
  "https://accounts.google.com/o/oauth2/v2/auth";
const DROPBOX_AUTHORIZATION_ENDPOINT =
  "https://www.dropbox.com/oauth2/authorize";
const NATIVE_ATTEMPT_HEADER = "X-Okou-Native-Connector-Attempt";
const NATIVE_PLATFORM_HEADER = "X-Okou-Native-Connector-Platform";
const NATIVE_HTTPS_HOST_HEADER = "X-Okou-Native-Connector-Https-Host";

type NativeAppAuthorization =
  | {
      readonly provider: "strava" | "tiktok" | "dropbox" | "spotify";
      readonly callbackUrl?: string;
      readonly exchangeUrl?: string;
    }
  | {
      readonly provider: "google";
      readonly serverClientId: string;
      readonly scopes: readonly string[];
      readonly state: string;
    };

type NativeAuthorizationResult = AuthUrlResult & {
  readonly redirectUri?: string;
  readonly state?: string;
  readonly nativeAppAuthorization?: NativeAppAuthorization;
};

export function connectorNativeAppAuthorization(args: {
  readonly authorization: AuthUrlResult;
  readonly platform: "ios" | "android" | undefined;
  readonly callbackTarget: "app" | undefined;
  readonly connectorSlug: string;
  readonly authMethodId: string;
  readonly nativeAppClientId?: string;
}): NativeAuthorizationResult {
  if (args.authMethodId !== "oauth") {
    return args.authorization;
  }
  if (args.platform === "android") {
    if (isGoogleOAuthConnectorSlug(args.connectorSlug)) {
      return androidGoogleAuthorization(args.authorization);
    }
    if (args.connectorSlug === "strava") {
      return {
        ...args.authorization,
        url: stravaMobileAuthorizationUrl(args.authorization.url),
        oauthContext: STRAVA_ANDROID_AUTHORIZATION_CONTEXT,
        nativeAppAuthorization: { provider: "strava" },
      };
    }
    if (args.connectorSlug === "dropbox") {
      return androidDropboxAuthorization(
        args.authorization,
        args.nativeAppClientId,
      );
    }
    return args.authorization;
  }
  if (args.platform !== "ios" || args.callbackTarget !== "app") {
    return args.authorization;
  }
  if (args.connectorSlug === "strava") {
    return {
      ...args.authorization,
      url: stravaMobileAuthorizationUrl(args.authorization.url),
      oauthContext: STRAVA_IOS_AUTHORIZATION_CONTEXT,
      nativeAppAuthorization: { provider: "strava" },
    };
  }
  const provider = args.connectorSlug;
  if (
    provider !== "tiktok" &&
    provider !== "dropbox" &&
    provider !== "spotify"
  ) {
    return args.authorization;
  }
  return providerAuthorization(
    args.authorization,
    provider,
    args.nativeAppClientId,
  );
}

function androidGoogleAuthorization(
  authorization: AuthUrlResult,
): NativeAuthorizationResult {
  const url = new URL(authorization.url);
  if (url.origin + url.pathname !== GOOGLE_AUTHORIZATION_ENDPOINT) {
    throw new Error("Unexpected Google authorization endpoint");
  }
  const serverClientId = url.searchParams.get("client_id");
  const scopes = (url.searchParams.get("scope") ?? "")
    .trim()
    .split(/\s+/u)
    .filter(Boolean);
  const state = url.searchParams.get("state");
  if (!serverClientId || !state) {
    throw new Error("Missing Google OAuth authorization parameters");
  }
  // Google Play Services AuthorizationClient requires at least one requested
  // scope. Fall back to browser OAuth when a catalog entry declares none.
  if (scopes.length === 0) {
    return authorization;
  }
  return {
    ...authorization,
    // Google Play Services AuthorizationClient issues offline server auth codes
    // that must be exchanged on the server with an empty redirect_uri.
    redirectUri: "",
    oauthContext: ANDROID_GOOGLE_AUTHORIZATION_CONTEXT,
    nativeAppAuthorization: {
      provider: "google",
      serverClientId,
      scopes,
      state,
    },
  };
}

function androidDropboxAuthorization(
  authorization: AuthUrlResult,
  nativeAppClientId: string | undefined,
): NativeAuthorizationResult {
  const url = new URL(authorization.url);
  if (url.origin + url.pathname !== DROPBOX_AUTHORIZATION_ENDPOINT) {
    throw new Error("Unexpected dropbox authorization endpoint");
  }
  const clientId = url.searchParams.get("client_id");
  if (!clientId) {
    throw new Error("Missing connector OAuth client");
  }
  if (!url.searchParams.get("state")) {
    throw new Error("Missing connector OAuth state");
  }
  // Android targetSdk 33+ requires a build-time db-<clientId> intent filter on
  // the callback activity. Keep standard HTTPS browser OAuth when the build key
  // is absent or configured for a different environment.
  if (nativeAppClientId !== clientId) {
    return authorization;
  }
  // Dropbox Android AUTHENTICATE_V2 uses PKCE S256 without a redirect URI;
  // Dropbox's token endpoint requires omitting redirect_uri during code exchange.
  url.searchParams.delete("redirect_uri");
  const codeVerifier = randomBytes(32).toString("base64url");
  url.searchParams.set(
    "code_challenge",
    createHash("sha256").update(codeVerifier).digest("base64url"),
  );
  url.searchParams.set("code_challenge_method", "S256");
  return {
    ...authorization,
    url: url.toString(),
    codeVerifier,
    redirectUri: "",
    nativeAppAuthorization: { provider: "dropbox" },
  };
}

function providerAuthorization(
  authorization: AuthUrlResult,
  provider: "tiktok" | "dropbox" | "spotify",
  nativeAppClientId: string | undefined,
): NativeAuthorizationResult {
  const endpoints = {
    tiktok: "https://www.tiktok.com/v2/auth/authorize/",
    dropbox: DROPBOX_AUTHORIZATION_ENDPOINT,
    spotify: "https://accounts.spotify.com/authorize",
  };
  const url = new URL(authorization.url);
  if (url.origin + url.pathname !== endpoints[provider]) {
    throw new Error(`Unexpected ${provider} authorization endpoint`);
  }
  const exchangeUrl = url.searchParams.get("redirect_uri");
  if (!exchangeUrl) {
    throw new Error("Missing connector OAuth redirect");
  }
  const clientId = url.searchParams.get(
    provider === "tiktok" ? "client_key" : "client_id",
  );
  if (!clientId) {
    throw new Error("Missing connector OAuth client");
  }
  // iOS URL schemes are fixed at build time. A different environment's public
  // app key must retain its normal HTTPS authorization rather than lose its return.
  if (provider === "dropbox" && nativeAppClientId !== clientId) {
    return authorization;
  }
  const originalState = url.searchParams.get("state");
  if (provider === "tiktok" && !originalState?.startsWith("ios-https-v1:")) {
    return authorization;
  }
  // Claim only Login Kit attempts. Generic iOS web callbacks must continue to
  // reach the API, including those made by older installed clients.
  const state =
    provider === "tiktok"
      ? originalState?.replace("ios-https-v1:", "ios-https-v1:app-tiktok:")
      : undefined;
  if (state) {
    url.searchParams.set("state", state);
  }
  const redirectUri =
    provider === "dropbox"
      ? `db-${clientId}://2/token`
      : provider === "spotify"
        ? "ai.okou.ios://connector-provider/spotify"
        : exchangeUrl;
  url.searchParams.set("redirect_uri", redirectUri);
  let codeVerifier: string | undefined;
  if (provider !== "spotify") {
    codeVerifier = randomBytes(32).toString("base64url");
    // TikTok's OpenSDK uses a hexadecimal SHA-256 challenge, not RFC 7636's
    // base64url encoding. Dropbox uses the standard S256 representation.
    url.searchParams.set(
      "code_challenge",
      createHash("sha256")
        .update(codeVerifier)
        .digest(provider === "tiktok" ? "hex" : "base64url"),
    );
    url.searchParams.set("code_challenge_method", "S256");
  }
  return {
    ...authorization,
    url: url.toString(),
    codeVerifier,
    redirectUri,
    state,
    nativeAppAuthorization: {
      provider,
      callbackUrl: redirectUri,
      ...(provider === "spotify" ? { exchangeUrl } : {}),
    },
  };
}

function stravaMobileAuthorizationUrl(authorizationUrl: string): string {
  const url = new URL(authorizationUrl);
  if (
    url.origin !== "https://www.strava.com" ||
    url.pathname !== "/oauth/authorize"
  ) {
    throw new Error("Unexpected Strava authorization endpoint");
  }
  url.pathname = "/oauth/mobile/authorize";
  return url.toString();
}

export function isStravaMobileAuthorization(
  state: StoredBuiltinOAuthState,
): boolean {
  return (
    state.connectorSlug === "strava" &&
    state.authMethod === "oauth" &&
    (state.oauthContext === STRAVA_IOS_AUTHORIZATION_CONTEXT ||
      state.oauthContext === STRAVA_ANDROID_AUTHORIZATION_CONTEXT)
  );
}

export function isAndroidGoogleAuthorization(
  state: StoredBuiltinOAuthState,
): boolean {
  return (
    state.authMethod === "oauth" &&
    state.oauthContext === ANDROID_GOOGLE_AUTHORIZATION_CONTEXT &&
    isGoogleOAuthConnectorSlug(state.connectorSlug)
  );
}

export function nativeConnectorCallbackResponse(
  response: Response,
  state: StoredBuiltinOAuthState | StoredCustomConnectorOAuthState,
): Response {
  const httpsReturn = connectorHttpsReturn(state);
  if (
    httpsReturn ||
    (state.connectorSlug !== null && isStravaMobileAuthorization(state))
  ) {
    response.headers.set(NATIVE_ATTEMPT_HEADER, state.id);
    response.headers.set(
      NATIVE_PLATFORM_HEADER,
      httpsReturn
        ? httpsReturn.platform
        : state.oauthContext === STRAVA_ANDROID_AUTHORIZATION_CONTEXT
          ? "android"
          : "ios",
    );
    response.headers.set("Cache-Control", "no-store");
    response.headers.set("Referrer-Policy", "no-referrer");
  }
  if (httpsReturn?.httpsHost) {
    response.headers.set(NATIVE_HTTPS_HOST_HEADER, httpsReturn.httpsHost);
  }
  return response;
}

export function nativeConnectorReturn(
  response: Response,
): ConnectorNativeAppReturn | undefined {
  const attemptId = response.headers.get(NATIVE_ATTEMPT_HEADER);
  return attemptId
    ? connectorNativeAppReturnSchema.parse({
        platform: response.headers.get(NATIVE_PLATFORM_HEADER),
        attemptId,
        httpsHost: response.headers.get(NATIVE_HTTPS_HOST_HEADER) ?? undefined,
      })
    : undefined;
}
