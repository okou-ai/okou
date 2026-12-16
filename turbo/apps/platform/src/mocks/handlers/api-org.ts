import {
  orgContract,
  orgLeaveContract,
  orgDeleteContract,
} from "@okouai/api-contracts/contracts/org-routes";
import type { OrgResponse } from "@okouai/api-contracts/contracts/orgs";
import { orgOpenrouterPresetContract } from "@okouai/api-contracts/contracts/org-openrouter-preset";
import { http, HttpResponse } from "msw";
import { mockApi } from "../msw-contract.ts";

// Mock org data — default to admin role and pro tier (matching defaultBillingStatus)
let mockOrg: OrgResponse = {
  id: "org_1",
  name: "User 12345678",
  tier: "pro",
  role: "admin",
};

let mockLogoUrl: string | null = null;
let mockOpenrouterPreset: string | null = null;

export function setMockOrg(overrides: Partial<OrgResponse>): void {
  mockOrg = { ...mockOrg, ...overrides };
}

export function resetMockOrg(): void {
  mockOpenrouterPreset = null;
  mockOrg = {
    id: "org_1",
    name: "User 12345678",
    tier: "pro",
    role: "admin",
  };
}

export function resetMockOrgLogo(): void {
  mockLogoUrl = null;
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
    return respond(200, mockOrg);
  }),

  mockApi(orgLeaveContract.leave, ({ respond }) => {
    return respond(200, { message: "Left org" });
  }),

  mockApi(orgDeleteContract.delete, ({ respond }) => {
    return respond(200, { message: "Org deleted" });
  }),

  http.get("*/api/org/logo", () => {
    return HttpResponse.json({ logoUrl: mockLogoUrl, hasImage: !!mockLogoUrl });
  }),
];
