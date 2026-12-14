import { acquisitionEventsContract } from "@okouai/api-contracts/contracts/acquisition-events";
import { mockApi } from "../msw-contract.ts";

export const apiAcquisitionEventsHandlers = [
  mockApi(acquisitionEventsContract.record, ({ respond }) => {
    return respond(204);
  }),
];
