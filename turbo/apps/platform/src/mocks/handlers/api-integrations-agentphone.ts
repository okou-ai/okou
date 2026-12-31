import {
  integrationsAgentPhoneContract,
  type AgentPhoneLinkStatusResponse,
} from "@okouai/api-contracts/contracts/integrations-agentphone";
import { integrationsWhatsappContract } from "@okouai/api-contracts/contracts/integrations-whatsapp";
import { mockApi } from "../msw-contract.ts";

let mockAgentPhoneStatus: AgentPhoneLinkStatusResponse = {
  linked: false,
  agentPhoneNumber: "+19039853128",
  configured: true,
};

export function resetMockAgentPhoneIntegration(): void {
  mockAgentPhoneStatus = {
    linked: false,
    agentPhoneNumber: "+19039853128",
    configured: true,
  };
}

export function setMockAgentPhoneIntegration(
  status: AgentPhoneLinkStatusResponse,
): void {
  mockAgentPhoneStatus = structuredClone(status);
}

export const apiIntegrationsAgentPhoneHandlers = [
  mockApi(
    integrationsAgentPhoneContract.getConnectStatus,
    ({ query, respond }) => {
      return respond(
        200,
        mockAgentPhoneStatus.linked
          ? mockAgentPhoneStatus.phoneHandle === query.phoneHandle
            ? { kind: "connected", phoneHandle: query.phoneHandle }
            : {
                kind: "phone_mismatch",
                currentPhoneHandle: mockAgentPhoneStatus.phoneHandle,
              }
          : { kind: "connect" },
      );
    },
  ),

  mockApi(integrationsAgentPhoneContract.getLinkStatus, ({ respond }) => {
    return respond(200, mockAgentPhoneStatus);
  }),

  mockApi(integrationsWhatsappContract.getLinkStatus, ({ respond }) => {
    return respond(200, {
      linked: false,
      agentPhoneNumber: "+12025550199",
      configured: true,
    });
  }),

  mockApi(integrationsAgentPhoneContract.unlink, ({ respond }) => {
    mockAgentPhoneStatus = {
      linked: false,
      agentPhoneNumber: mockAgentPhoneStatus.agentPhoneNumber,
      configured: mockAgentPhoneStatus.configured,
    };
    return respond(204);
  }),
];
