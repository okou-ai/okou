import {
  orgContract,
  orgLeaveContract,
  orgDeleteContract,
} from "@okouai/api-contracts/contracts/org-routes";
import type { OrgResponse } from "@okouai/api-contracts/contracts/orgs";
import { orgOpenrouterPresetContract } from "@okouai/api-contracts/contracts/org-openrouter-preset";
import { orgLogoContract } from "@okouai/api-contracts/contracts/org-logo";
import { mockApi } from "../msw-contract.ts";

// Mock org data — default to admin role and pro tier (matching defaultBillingStatus)
function defaultOrg(): OrgResponse {
  return {
    id: "org_1",
    name: "User 12345678",
    tier: "pro",
    computerLimit: 5,
    role: "admin",
  };
}

let mockOrg = defaultOrg();
let mockOpenrouterPreset: string | null = null;

export function setMockOrg(overrides: Partial<OrgResponse>): void {
  mockOrg = { ...mockOrg, ...overrides };
}

export function resetMockOrg(): void {
  mockOpenrouterPreset = null;
  mockOrg = defaultOrg();
}

export const apiOrgHandlers = [
  mockApi(orgOpenrouterPresetContract.get, ({ respond }) => {
    return respond(200, { openrouterPreset: mockOpenrouterPreset });
  }),
  mockApi(orgOpenrouterPresetContract.update, ({ body, respond }) => {
    mockOpenrouterPreset = body.openrouterPreset;
    return respond(200, { openrouterPreset: mockOpenrouterPreset });
  }),
  mockApi(orgContract.verifyConsent, ({ respond }) => {
    return respond(200, { ok: true });
  }),
  mockApi(orgContract.reverification, ({ respond }) => {
    const enabled = mockOrg.requireReverification === true;
    return respond(200, { enabled, required: enabled });
  }),
  mockApi(orgContract.setComputerAccessLimit, ({ body, respond }) => {
    setMockOrg({ computerAccessLimit: body.limit });
    return respond(204);
  }),
  mockApi(orgContract.setReverification, ({ body, respond }) => {
    setMockOrg({ requireReverification: body.enabled });
    return respond(200, body);
  }),
  mockApi(orgContract.get, ({ respond }) => {
    return respond(200, mockOrg);
  }),

  mockApi(orgContract.update, ({ body, respond }) => {
    mockOrg = { ...mockOrg, ...body };
    const { id, name, tier } = mockOrg;
    return respond(200, { id, name, tier });
  }),

  mockApi(orgLeaveContract.leave, ({ respond }) => {
    return respond(200, { message: "Left org" });
  }),

  mockApi(orgDeleteContract.delete, ({ respond }) => {
    return respond(200, { message: "Org deleted" });
  }),

  mockApi(orgLogoContract.get, ({ respond }) => {
    return respond(200, { logoUrl: null, hasImage: false });
  }),
];
