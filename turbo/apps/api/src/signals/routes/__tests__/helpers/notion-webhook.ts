import { createHmac, randomUUID } from "node:crypto";

export function signedNotionEvent(
  token: string,
  body = JSON.stringify({
    id: randomUUID(),
    timestamp: "2026-01-01T00:00:00Z",
    workspace_id: randomUUID(),
    subscription_id: randomUUID(),
    integration_id: randomUUID(),
    type: "page.created",
    entity: { type: "page", id: randomUUID() },
  }),
) {
  return {
    body,
    extraHeaders: {
      "x-notion-signature": `sha256=${createHmac("sha256", token).update(body).digest("hex")}`,
    },
  };
}
