import { usageMembersContract } from "@okouai/api-contracts/contracts/usage";
import { mockApi } from "../msw-contract.ts";

export const apiUsageHandlers = [
  mockApi(usageMembersContract.get, ({ respond }) => {
    return respond(200, { period: null, members: [] });
  }),
];
