import { object, string } from "zod";

export { initContract } from "./trpc-contract";

/**
 * Shared headers schema for endpoints requiring authentication.
 * The authorization header is optional - endpoints handle missing auth
 * by returning 401 responses.
 *
 */
export const authHeadersSchema = object({
  authorization: string().optional(),
});
