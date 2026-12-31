import {
  type SlackOrgStatus,
  integrationsSlackContract,
} from "@okouai/api-contracts/contracts/integrations-slack";
import { mockApi } from "../msw-contract.ts";

let mockSlackOrgData: SlackOrgStatus = {
  isConnected: true,
  isInstalled: true,
  workspaceName: "Test Org Workspace",
  isAdmin: true,
};

export function resetMockSlackOrgIntegration(): void {
  mockSlackOrgData = {
    isConnected: true,
    isInstalled: true,
    workspaceName: "Test Org Workspace",
    isAdmin: true,
  };
}

export const apiIntegrationsSlackOrgHandlers = [
  // GET /api/integrations/slack
  mockApi(integrationsSlackContract.getStatus, ({ respond }) => {
    return respond(200, mockSlackOrgData);
  }),

  // DELETE /api/integrations/slack
  mockApi(integrationsSlackContract.disconnect, ({ query, respond }) => {
    if (query.action === "uninstall") {
      mockSlackOrgData = {
        ...mockSlackOrgData,
        isConnected: false,
        isInstalled: false,
      };
    } else {
      mockSlackOrgData = { ...mockSlackOrgData, isConnected: false };
    }
    return respond(200, { ok: true });
  }),
];
