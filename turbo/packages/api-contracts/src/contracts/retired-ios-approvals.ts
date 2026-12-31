import { object, string, url, uuid } from "zod";
import { apiErrorSchema } from "./api-error";
import { authHeadersSchema } from "./base";

// Installed iOS clients still send these requests. Keep the wire identities and
// inputs together until both production and the submission allow their removal.
// There are no success responses or SDK operations for these endpoints.
const denied = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
};

// Build 325 treats 403 as unavailable on these two polls.
export const retiredIosWalletPolls = [
  {
    id: "ios.walletUserContract.connectStatus",
    route: {
      method: "POST" as const,
      path: "/api/wallet/connect/status",
      headers: authHeadersSchema,
      body: object({ state: string().min(43).max(128) }),
      responses: denied,
    },
  },
  {
    id: "ios.walletUserContract.spendStatus",
    route: {
      method: "POST" as const,
      path: "/api/wallet/spend/status",
      headers: authHeadersSchema,
      body: object({ threadId: uuid(), approvalUrl: url().max(8192) }),
      responses: denied,
    },
  },
];
