import { literal, number, object, string, type ZodType } from "zod";
import { env } from "./env";
import { signJsonToken, verifyJsonPayload } from "./signed-token";
import { now } from "./time";

const envelope = object({
  version: literal(1),
  environment: string(),
  issuedAt: number().int(),
});

/** Keep the shipped wire format. The callback checks live access for every action. */
export function channelSharingCardTokens<State extends object>(
  purpose: string,
  schema: ZodType<State>,
) {
  const options = { domainPrefix: `${purpose}:` };
  return {
    sign(state: State): string {
      return signJsonToken(
        {
          ...schema.parse(state),
          version: 1,
          environment: env("ENV"),
          issuedAt: now(),
        },
        options,
      );
    },
    verify(token: string) {
      const data = verifyJsonPayload(token, options);
      const metadata = envelope.safeParse(data);
      const state = schema.safeParse(data);
      if (
        !state.success ||
        !metadata.success ||
        metadata.data.environment !== env("ENV") ||
        metadata.data.issuedAt > now()
      ) {
        return null;
      }
      return state.data;
    },
  };
}
