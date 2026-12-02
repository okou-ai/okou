import { cookie, setCookie, siteSessionToken } from "./site-access";

const NAME = "__Host-okou-site-assets";
export const SITE_ASSET_GRANT_MS = 60 * 60 * 1000;
const encoder = new TextEncoder();

interface GrantEnv {
  /** A dedicated 256-bit Worker secret, encoded as 64 hex digits. */
  readonly HOSTED_SITE_ASSET_GRANT_KEY?: string;
}

const keys = new WeakMap<GrantEnv, Promise<CryptoKey>>();

function signingKey(env: GrantEnv) {
  let key = keys.get(env);
  if (!key) {
    const hex = env.HOSTED_SITE_ASSET_GRANT_KEY;
    if (!hex || !/^[0-9a-f]{64}$/iu.test(hex))
      throw new Error("Invalid hosted site asset signing key");
    key = crypto.subtle.importKey(
      "raw",
      bytesFromHex(hex),
      { name: "HMAC", hash: "SHA-256" },
      false,
      ["sign", "verify"],
    );
    keys.set(env, key);
  }
  return key;
}

function bytesFromHex(value: string) {
  return Uint8Array.from(value.match(/../gu)!, (pair) => {
    return Number.parseInt(pair, 16);
  });
}

function signedMessage(request: Request, scope: string, claims: string) {
  // The opaque session handle is authenticated but never written into the grant.
  return encoder.encode(
    JSON.stringify([
      NAME,
      new URL(request.url).origin,
      scope,
      siteSessionToken(request),
      claims,
    ]),
  );
}

export async function readSiteAssetGrant(
  request: Request,
  env: GrantEnv,
  scope: string,
) {
  const value = cookie(request, NAME);
  const parts =
    value &&
    /^(v1\.(\d{13})\.(session|anonymous))\.([0-9a-f]{64})$/u.exec(value);
  if (!parts) return null;
  const [, claims, expiry, viewer, signature] = parts;
  const expiresAt = Number(expiry);
  const now = Date.now();
  if (
    expiresAt <= now ||
    expiresAt > now + SITE_ASSET_GRANT_MS ||
    (viewer === "session" && !siteSessionToken(request))
  )
    return null;
  const verified = await crypto.subtle.verify(
    "HMAC",
    await signingKey(env),
    bytesFromHex(signature!),
    signedMessage(request, scope, claims!),
  );
  return verified && Date.now() < expiresAt
    ? { session: viewer === "session", expiresAt }
    : null;
}

export async function setSiteAssetGrant(
  headers: Headers,
  request: Request,
  env: GrantEnv,
  scope: string,
  session: boolean,
  expiresAt: number,
) {
  if (expiresAt <= Date.now()) return;
  const claims = `v1.${expiresAt}.${session ? "session" : "anonymous"}`;
  const signature = await crypto.subtle.sign(
    "HMAC",
    await signingKey(env),
    signedMessage(request, scope, claims),
  );
  const hex = Array.from(new Uint8Array(signature), (byte) => {
    return byte.toString(16).padStart(2, "0");
  }).join("");
  const remaining = Math.ceil((expiresAt - Date.now()) / 1000);
  if (remaining > 0) setCookie(headers, NAME, `${claims}.${hex}`, remaining);
}
