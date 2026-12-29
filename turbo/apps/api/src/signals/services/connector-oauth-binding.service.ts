import { createHash, randomBytes } from "node:crypto";
import {
  CLIENT_TYPE_CLI,
  CLIENT_TYPE_HEADER,
  CLIENT_TYPE_IOS,
  CONNECTOR_RETURN_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import { command } from "ccstate";
import { parse, serialize } from "hono/utils/cookie";
import type { ConnectorOAuthBindingRequest } from "@okouai/api-contracts/contracts/connector-oauth-completion";
import type { ConnectorOAuthBinding } from "@okouai/db/jsonb-contracts/connector-oauth";
import { env } from "../../lib/env";
import type { AuthTokenType } from "../../types/auth";
import { badRequestMessage } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { cookie$, request$, setResHeader$ } from "../context/hono";

// These confidential browser flows also accept RFC 7636. Keep the verifier
// independent of both the client proof and the state visible to the provider.
export function boundBrowserAuthorization(authorization: {
  readonly url: string;
  readonly codeVerifier?: string;
}) {
  if (authorization.codeVerifier) {
    return authorization;
  }
  const url = new URL(authorization.url);
  const endpoint = url.origin + url.pathname;
  if (
    endpoint !== "https://github.com/login/oauth/authorize" &&
    endpoint !== "https://accounts.google.com/o/oauth2/v2/auth"
  ) {
    return authorization;
  }
  const codeVerifier = randomBytes(32).toString("base64url");
  url.searchParams.set("code_challenge_method", "S256");
  url.searchParams.set(
    "code_challenge",
    createHash("sha256").update(codeVerifier).digest("base64url"),
  );
  return { url: url.toString(), codeVerifier };
}

export function oauthProofHash(proof: string): string {
  return createHash("sha256").update(proof).digest("hex");
}

function cookieName(id: string): string {
  return `__Host-okou-oauth-${id}`;
}

function trustedOrigin(request: Request): boolean {
  return request.headers.get("origin") === new URL(env("APP_URL")).origin;
}

export function createBrowserBinding(family: ConnectorOAuthBinding["family"]) {
  const cookie = randomBytes(32).toString("base64url");
  return {
    cookie,
    binding: { family, mode: "web", proofHash: oauthProofHash(cookie) },
  } as const;
}

// A delegated client receives only a link. The signed-in browser approves
// this exact attempt before the provider URL can be released.
export const delegatedConnectorBinding$ = command(
  (
    { get },
    family: ConnectorOAuthBinding["family"],
    tokenType: AuthTokenType,
  ) => {
    const client = get(request$).raw.headers.get(CLIENT_TYPE_HEADER);
    const source =
      client === CLIENT_TYPE_IOS
        ? "ios"
        : client === CLIENT_TYPE_CLI
          ? "cli"
          : tokenType !== "session"
            ? "agent"
            : undefined;
    return source
      ? ({
          binding: { family, mode: "confirmation", source },
          cookie: undefined,
        } as const)
      : undefined;
  },
);

export const prepareConnectorBinding$ = command(
  (
    { get, set },
    args: {
      readonly completion?: ConnectorOAuthBindingRequest;
      readonly family: ConnectorOAuthBinding["family"];
      readonly nativeCallback?: string;
      readonly provider?:
        "google" | "tiktok" | "dropbox" | "spotify" | "strava";
      readonly platform?: "android" | "ios";
    },
  ) => {
    const request = args.completion;
    const auth = get(organizationAuthContext$);
    if (!request) {
      const delegated = set(
        delegatedConnectorBinding$,
        args.family,
        auth.tokenType,
      );
      if (!delegated) {
        return {
          ok: false,
          response: badRequestMessage(
            "Restart connector authorization in an updated client",
          ),
        } as const;
      }
      return { ok: true, ...delegated } as const;
    }
    if (auth.tokenType !== "session") {
      return {
        ok: false,
        response: badRequestMessage("Sign in to start connector authorization"),
      } as const;
    }
    if (request.mode === "web") {
      if (
        args.nativeCallback ||
        args.platform ||
        args.provider ||
        !trustedOrigin(get(request$).raw)
      ) {
        return {
          ok: false,
          response: badRequestMessage("Invalid connector authorization origin"),
        } as const;
      }
      // The signed-in Electron partition owns the HttpOnly proof. Only the
      // one-time ticket crosses the system browser, even for delegated starts.
      const browser = createBrowserBinding(args.family);
      const desktop =
        get(request$).raw.headers.get(CONNECTOR_RETURN_HEADER) === "desktop";
      return {
        ok: true,
        cookie: browser.cookie,
        binding: desktop
          ? { ...browser.binding, desktopReturn: true as const }
          : browser.binding,
      } as const;
    }
    if (
      !args.nativeCallback ||
      (args.platform && args.nativeCallback !== `${args.platform}-https`)
    ) {
      return {
        ok: false,
        response: badRequestMessage("Invalid native callback"),
      } as const;
    }
    // Strava returns via HTTPS. Only a provider whose SDK delivers its
    // result to the app can submit a grant directly.
    const mode = args.provider && args.provider !== "strava" ? "sdk" : "native";
    return {
      ok: true,
      cookie: undefined,
      binding: { family: args.family, mode, proofHash: request.proofHash },
    } as const;
  },
);

function proofCookie(id: string, proof: string) {
  return serialize(cookieName(id), proof, {
    secure: true,
    httpOnly: true,
    path: "/",
    sameSite: "Lax",
    maxAge: proof ? 15 * 60 : 0,
  });
}

export const clearConnectorProofCookie$ = command(({ set }, id: string) => {
  set(setResHeader$, "Set-Cookie", proofCookie(id, ""), { append: true });
});

export const setConnectorProofCookie$ = command(
  ({ set }, id: string, proof: string | undefined) => {
    if (!proof) {
      return;
    }
    set(setResHeader$, "Set-Cookie", proofCookie(id, proof), { append: true });
    set(setResHeader$, "Cache-Control", "no-store");
  },
);

export const readConnectorProofCookie$ = command(({ get }, id: string) => {
  const cookies = get(cookie$);
  if (!cookies || !trustedOrigin(get(request$).raw)) {
    return undefined;
  }
  const name = cookieName(id);
  return parse(cookies, name)[name];
});
