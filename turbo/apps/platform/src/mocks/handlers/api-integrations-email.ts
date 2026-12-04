import { integrationsEmailContract } from "@okouai/api-contracts/contracts/integrations-email";
import { mockApi } from "../msw-contract.ts";

export const apiIntegrationsEmailHandlers = [
  mockApi(integrationsEmailContract.getLinkStatus, ({ respond }) => {
    return respond(200, {
      address: "okou@okou.io",
      configured: true,
      emails: [],
      availableEmails: [],
      emailSources: {},
    });
  }),
];
