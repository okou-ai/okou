import { randomUUID } from "node:crypto";

import { now } from "../../../../lib/time";

export const headers = Object.freeze({ authorization: "Bearer clerk-session" });

export function jwt(payload: Record<string, unknown>): string {
  return `${Buffer.from('{"alg":"RS256","typ":"JWT"}').toString("base64url")}.${Buffer.from(JSON.stringify(payload)).toString("base64url")}.signature`;
}

export function credentials(accountId = randomUUID(), accessToken?: string) {
  const token =
    accessToken ??
    jwt({ exp: Math.floor(now() / 1000) + 7200, jti: randomUUID() });
  return {
    accountId,
    accessToken: token,
    raw: JSON.stringify({
      tokens: {
        access_token: token,
        refresh_token: `refresh-${randomUUID()}`,
        account_id: accountId,
        id_token: jwt({
          email: "expiry@example.com",
          "https://api.openai.com/auth": {
            chatgpt_account_id: accountId,
            chatgpt_plan_type: "plus",
          },
        }),
      },
    }),
  };
}
