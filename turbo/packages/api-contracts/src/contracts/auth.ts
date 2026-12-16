import { object, string } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

/**
 * Authenticated identity checks
 */
export const authContract = c.router({
  debugMcp: {
    method: "GET",
    path: "/api/auth/debug-mcp",
    headers: authHeadersSchema,
    responses: {
      200: object({ userId: string(), orgId: string() }),
      401: apiErrorSchema,
      403: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Confirm current Staff membership for the Debug MCP caller",
  },
  /**
   * GET /api/auth/me
   * Get current user information
   */
  me: {
    method: "GET",
    path: "/api/auth/me",
    headers: authHeadersSchema,
    responses: {
      200: object({
        userId: string(),
        email: string(),
        orgId: string().nullable(),
        // Older API deployments omit this. Only Clerk session auth supplies it.
        sessionId: string().optional(),
      }),
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Get current user information",
  },
});

export type AuthContract = typeof authContract;
