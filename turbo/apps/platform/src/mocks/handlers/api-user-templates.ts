import { userTemplatesContract } from "@okouai/api-contracts/contracts/user-templates";

import { mockApi } from "../msw-contract.ts";

// Tests that publish templates supply the catalog and detail responses together.
export const apiUserTemplatesHandlers = [
  mockApi(userTemplatesContract.list, ({ respond }) => {
    return respond(200, []);
  }),
];
