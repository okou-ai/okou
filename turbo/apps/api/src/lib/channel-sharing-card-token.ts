import { createHmac, timingSafeEqual } from "node:crypto";
import {
  discriminatedUnion,
  literal,
  number,
  object,
  string,
  type ZodType,
} from "zod";
import { safeJsonParse } from "../signals/utils";
import { env } from "./env";

const envelope = discriminatedUnion("version", [
  object({
    version: literal(1),
    environment: string(),
    issuedAt: number().int(),
  }),
  object({
    version: literal(2),
    environment: string(),
    accessRevision: string().min(1),
  }),
]);

/** V1 cards lack a policy revision and can only refresh. Both versions retain the platform-specific signature. */
export function channelSharingCardTokens<State extends object>(
  purpose: string,
  schema: ZodType<State>,
) {
  function signature(payload: string): Buffer {
    return createHmac("sha256", env("SECRETS_ENCRYPTION_KEY"))
      .update(`${purpose}:${payload}`)
      .digest();
  }
  return {
    sign(state: State, accessRevision: string): string {
      const payload = Buffer.from(
        JSON.stringify({
          ...schema.parse(state),
          version: 2,
          environment: env("ENV"),
          accessRevision,
        }),
      ).toString("base64url");
      return `${payload}.${signature(payload).toString("base64url")}`;
    },
    verify(token: string) {
      const [payload, signed, extra] = token.split(".");
      if (!payload || !signed || extra !== undefined) {
        return null;
      }
      const actual = Buffer.from(signed, "base64url");
      const expected = signature(payload);
      if (
        actual.length !== expected.length ||
        !timingSafeEqual(actual, expected)
      ) {
        return null;
      }
      const data = safeJsonParse(Buffer.from(payload, "base64url").toString());
      const metadata = envelope.safeParse(data);
      const state = schema.safeParse(data);
      if (
        !state.success ||
        !metadata.success ||
        metadata.data.environment !== env("ENV")
      ) {
        return null;
      }
      return {
        ...state.data,
        accessRevision:
          metadata.data.version === 2
            ? metadata.data.accessRevision
            : undefined,
      };
    },
  };
}
