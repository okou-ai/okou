import { createHmac, timingSafeEqual } from "node:crypto";
import type { ZodType } from "zod";
import { safeJsonParse } from "../signals/utils";
import { env } from "./env";
import { now } from "./time";

function hmacSha256(secret: string, input: string): Buffer {
  return createHmac("sha256", secret).update(input).digest();
}

export function timingSafeBufferEqual(
  expected: Buffer,
  actual: Buffer,
): boolean {
  return actual.length === expected.length && timingSafeEqual(actual, expected);
}

export function timingSafeTextEqual(expected: string, actual: string): boolean {
  return timingSafeBufferEqual(
    Buffer.from(expected, "utf8"),
    Buffer.from(actual, "utf8"),
  );
}

export function isTimestampWithinSeconds(
  timestampSeconds: number,
  maxAgeSeconds: number,
  maxFutureSeconds = 60,
): boolean {
  const currentSeconds = Math.floor(now() / 1000);
  return (
    timestampSeconds <= currentSeconds + maxFutureSeconds &&
    currentSeconds - timestampSeconds <= maxAgeSeconds
  );
}

export function verifyTimestampedHmacHex(args: {
  readonly secret: string;
  readonly timestamp: string | null;
  readonly signature: string | null;
  readonly body: string;
  readonly maxSkewSeconds?: number;
  readonly payload?: (timestamp: string, body: string) => string;
  readonly caseInsensitiveHex?: boolean;
}): boolean {
  const hexPattern = args.caseInsensitiveHex
    ? /^[0-9a-f]{64}$/iu
    : /^[a-f0-9]{64}$/u;
  if (
    !args.timestamp ||
    !/^\d{1,12}$/u.test(args.timestamp) ||
    !args.signature ||
    !hexPattern.test(args.signature) ||
    Math.abs(Math.floor(now() / 1000) - Number(args.timestamp)) >
      (args.maxSkewSeconds ?? 300)
  ) {
    return false;
  }
  const data = args.payload
    ? args.payload(args.timestamp, args.body)
    : `${args.timestamp}.${args.body}`;
  return timingSafeEqual(
    hmacSha256(args.secret, data),
    Buffer.from(args.signature, "hex"),
  );
}

export function signJsonToken(
  payload: object,
  options?: { readonly secret?: string; readonly domainPrefix?: string },
): string {
  const encoded = Buffer.from(JSON.stringify(payload)).toString("base64url");
  const secret = options?.secret ?? env("SECRETS_ENCRYPTION_KEY");
  const input = options?.domainPrefix
    ? `${options.domainPrefix}${encoded}`
    : encoded;
  return `${encoded}.${hmacSha256(secret, input).toString("base64url")}`;
}

export function verifyJsonPayload(
  token: string,
  options?: { readonly secret?: string; readonly domainPrefix?: string },
): unknown {
  const [encoded, signature, extra] = token.split(".");
  if (!encoded || !signature || extra !== undefined) {
    return null;
  }
  const secret = options?.secret ?? env("SECRETS_ENCRYPTION_KEY");
  if (!secret) {
    return null;
  }
  const input = options?.domainPrefix
    ? `${options.domainPrefix}${encoded}`
    : encoded;
  if (
    !timingSafeTextEqual(
      hmacSha256(secret, input).toString("base64url"),
      signature,
    )
  ) {
    return null;
  }
  return safeJsonParse(Buffer.from(encoded, "base64url").toString("utf8"));
}

export function verifyJsonToken<T>(
  token: string,
  schema: ZodType<T>,
  options?: { readonly secret?: string; readonly domainPrefix?: string },
): T | null {
  const parsed = schema.safeParse(verifyJsonPayload(token, options));
  return parsed.success ? parsed.data : null;
}
