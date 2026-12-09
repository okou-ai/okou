import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { mockApi } from "../msw-contract.ts";

export const apiAuditEventsHandlers = [
  mockApi(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events: [], nextCursor: null });
  }),
];
