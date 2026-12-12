import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";

export const api = "https://api.okou.ai/api/integrations/wechat";

export function conversation(
  status: "active" | "reconnect_required" = "active",
) {
  return {
    id: randomUUID(),
    name: "Finance",
    status,
    binding: {
      workspace: { id: "org_ledger", name: "Ledger" },
      accountId: "account-42",
    },
  };
}

export function directory(...channels: ReturnType<typeof conversation>[]) {
  return http.get(api + "/channels", () => {
    return HttpResponse.json({ channels });
  });
}
