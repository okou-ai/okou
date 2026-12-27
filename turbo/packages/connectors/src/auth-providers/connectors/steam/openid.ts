import { object, string, enum as zEnum } from "zod";
import type {
  ConnectorCallbackParams,
  ConnectorOpenIdVerifyArgs,
} from "../../provider-flow-types";

const STEAM_OPENID_ENDPOINT = "https://steamcommunity.com/openid/login";
const STEAM_OPENID_NS = "http://specs.openid.net/auth/2.0";
const STEAM_OPENID_IDENTIFIER_SELECT =
  "http://specs.openid.net/auth/2.0/identifier_select";
const STEAM_CLAIMED_ID_PATTERN =
  /^https?:\/\/steamcommunity\.com\/openid\/id\/(?<steamId>\d{17})$/u;
const REQUIRED_SIGNED_OPENID_FIELDS = [
  "op_endpoint",
  "return_to",
  "response_nonce",
  "assoc_handle",
  "claimed_id",
  "identity",
] as const;

const steamOpenIdVerificationResponseSchema = object({
  ns: string().optional(),
  is_valid: zEnum(["true", "false"]).optional(),
});

interface SteamOpenIdVerificationResult {
  readonly steamId: string;
}

export function buildSteamOpenIdAuthorizationUrl(args: {
  readonly returnTo: string;
  readonly realm: string;
}): string {
  const params = new URLSearchParams({
    "openid.ns": STEAM_OPENID_NS,
    "openid.mode": "checkid_setup",
    "openid.return_to": args.returnTo,
    "openid.realm": args.realm,
    "openid.identity": STEAM_OPENID_IDENTIFIER_SELECT,
    "openid.claimed_id": STEAM_OPENID_IDENTIFIER_SELECT,
  });

  return `${STEAM_OPENID_ENDPOINT}?${params.toString()}`;
}

function requiredOpenIdParam(
  params: ConnectorCallbackParams,
  name: string,
): string {
  const value = params[name];
  if (!value) {
    throw new Error(`Steam OpenID callback missing ${name}`);
  }
  return value;
}

function parseSteamClaimedId(value: string): string {
  const match = STEAM_CLAIMED_ID_PATTERN.exec(value);
  const steamId = match?.groups?.steamId;
  if (!steamId) {
    throw new Error("Steam OpenID callback contained an invalid claimed ID");
  }
  return steamId;
}

function validateSignedFields(params: ConnectorCallbackParams): void {
  requiredOpenIdParam(params, "openid.sig");
  const signedFields = new Set(
    requiredOpenIdParam(params, "openid.signed")
      .split(",")
      .map((field) => {
        return field.trim();
      }),
  );

  for (const field of REQUIRED_SIGNED_OPENID_FIELDS) {
    if (!signedFields.has(field)) {
      throw new Error("Steam OpenID callback did not sign required fields");
    }
    requiredOpenIdParam(params, `openid.${field}`);
  }
}

export function parseSteamOpenIdCallback({
  callbackParams: params,
  expectedReturnTo,
  expectedRealm,
}: ConnectorOpenIdVerifyArgs) {
  if (requiredOpenIdParam(params, "openid.mode") !== "id_res") {
    throw new Error("Steam OpenID callback did not contain an assertion");
  }
  if (requiredOpenIdParam(params, "openid.ns") !== STEAM_OPENID_NS) {
    throw new Error("Steam OpenID callback used an unexpected namespace");
  }
  if (
    requiredOpenIdParam(params, "openid.op_endpoint") !== STEAM_OPENID_ENDPOINT
  ) {
    throw new Error("Steam OpenID callback used an unexpected endpoint");
  }
  if (requiredOpenIdParam(params, "openid.return_to") !== expectedReturnTo) {
    throw new Error("Steam OpenID callback used an unexpected return URL");
  }

  const callbackRealm = params["openid.realm"];
  if (callbackRealm && callbackRealm !== expectedRealm) {
    throw new Error("Steam OpenID callback used an unexpected realm");
  }
  validateSignedFields(params);

  const claimedSteamId = parseSteamClaimedId(
    requiredOpenIdParam(params, "openid.claimed_id"),
  );
  const identitySteamId = parseSteamClaimedId(
    requiredOpenIdParam(params, "openid.identity"),
  );
  if (claimedSteamId !== identitySteamId) {
    throw new Error("Steam OpenID callback identity did not match claimed ID");
  }
  const body = new URLSearchParams();
  for (const [name, value] of Object.entries(params)) {
    if (name.startsWith("openid.") && value !== undefined) {
      body.set(name, value);
    }
  }
  body.set("openid.mode", "check_authentication");
  return { claimedId: claimedSteamId, verificationBody: body.toString() };
}

function parseSteamOpenIdVerificationResponse(
  body: string,
): Record<string, string> {
  return Object.fromEntries(
    body.split(/\r?\n/u).flatMap((line) => {
      const separator = line.indexOf(":");
      if (separator === -1) {
        return [];
      }
      return [[line.slice(0, separator), line.slice(separator + 1)]] as const;
    }),
  );
}

export async function verifySteamOpenIdCallback(
  assertion: ReturnType<typeof parseSteamOpenIdCallback>,
  signal: AbortSignal,
): Promise<SteamOpenIdVerificationResult> {
  const response = await fetch(STEAM_OPENID_ENDPOINT, {
    method: "POST",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded",
      Accept: "text/plain",
    },
    body: assertion.verificationBody,
    signal,
  });
  if (!response.ok) {
    throw new Error(`Steam OpenID verification failed: ${response.status}`);
  }

  const parsed = steamOpenIdVerificationResponseSchema.parse(
    parseSteamOpenIdVerificationResponse(await response.text()),
  );
  if (parsed.ns && parsed.ns !== STEAM_OPENID_NS) {
    throw new Error("Steam OpenID verification used an unexpected namespace");
  }
  if (parsed.is_valid !== "true") {
    throw new Error("Steam OpenID assertion was not valid");
  }

  return { steamId: assertion.claimedId };
}
