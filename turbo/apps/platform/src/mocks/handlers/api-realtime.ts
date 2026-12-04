import { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";

import { mockApi } from "../msw-contract.ts";

export const apiRealtimeHandlers = [
  mockApi(platformRealtimeTokenContract.get, ({ respond }) => {
    return respond(200, {
      token: `mock-ably-jwt.${crypto.randomUUID()}.sig`,
    });
  }),
];
