import { boolean, literal, number, object, string } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { orgResponseSchema, updateOrgRequestSchema } from "./orgs";
import { computerAccessDurationSchema } from "../validators/computer-access";
import { orgMessageResponseSchema } from "./org-members";

const c = initContract();

/**
 * Org contract for /api/org
 */
export const orgContract = c.router({
  get: {
    method: "GET",
    path: "/api/org",
    headers: authHeadersSchema,
    responses: {
      200: orgResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Get current org",
  },
  reverification: {
    method: "GET",
    path: "/api/org/reverification",
    headers: authHeadersSchema,
    responses: {
      200: object({ enabled: boolean(), required: boolean() }),
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary:
      "Check the active session against the organization security policy",
  },
  setComputerAccessLimit: {
    method: "PUT",
    path: "/api/org/computer-access-limit",
    headers: authHeadersSchema,
    body: object({ limit: computerAccessDurationSchema }).strict(),
    responses: {
      204: c.noBody(),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "Set the maximum Team computer grant duration",
  },
  verifyConsent: {
    method: "POST",
    path: "/api/org/reverification/consent",
    headers: authHeadersSchema,
    body: object({
      mcpSignupClientId: string().min(1).max(2048).optional(),
    }).strict(),
    responses: {
      200: object({ ok: literal(true) }),
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "Check identity before showing hosted OAuth consent",
  },
  setReverification: {
    method: "PUT",
    path: "/api/org/reverification",
    headers: authHeadersSchema,
    body: object({ enabled: boolean() }).strict(),
    responses: {
      200: object({ enabled: boolean() }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "Set the Team organization reverification policy",
  },
  createdCount: {
    method: "GET",
    path: "/api/org/created-count",
    headers: authHeadersSchema,
    responses: {
      200: object({
        createdOrganizationsCount: number().int().nonnegative(),
      }),
      401: apiErrorSchema,
      403: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Get current user's created organization count",
  },
  update: {
    method: "PUT",
    path: "/api/org",
    headers: authHeadersSchema,
    body: updateOrgRequestSchema,
    responses: {
      200: orgResponseSchema.pick({ id: true, name: true, tier: true }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Update org profile",
  },
});

export type OrgContract = typeof orgContract;

/**
 * Org contract for POST /api/org/leave
 */
export const orgLeaveContract = c.router({
  leave: {
    method: "POST",
    path: "/api/org/leave",
    headers: authHeadersSchema,
    body: object({}),
    responses: {
      200: orgMessageResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Leave the current org",
  },
});

export type OrgLeaveContract = typeof orgLeaveContract;

/**
 * Org contract for POST /api/org/delete
 */
export const orgDeleteContract = c.router({
  delete: {
    method: "POST",
    path: "/api/org/delete",
    headers: authHeadersSchema,
    body: object({ confirm: literal("confirm") }),
    responses: {
      200: orgMessageResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Delete the current org",
  },
});

export type OrgDeleteContract = typeof orgDeleteContract;
