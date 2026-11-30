import {
  discriminatedUnion,
  iso,
  literal,
  number,
  object,
  string,
  uuid,
  enum as zEnum,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const owner = {
  environment: zEnum(["development", "preview", "production"]),
  orgId: string().min(1).max(256),
  userId: string().min(1).max(256),
};
export const memberRewardReceiptContract = initContract().router({
  read: {
    method: "POST",
    path: "/api/internal/billing/member-reward-receipt",
    headers: authHeadersSchema,
    body: discriminatedUnion("kind", [
      object({
        ...owner,
        kind: literal("workflow"),
        sourceId: uuid(),
        since: iso.datetime().optional(),
      }).strict(),
      object({
        ...owner,
        kind: literal("invoice"),
        sourceId: string()
          .regex(/^in_[a-zA-Z0-9_-]+$/)
          .max(256),
      }).strict(),
    ]),
    responses: {
      200: discriminatedUnion("status", [
        object({ status: literal("pending") }).strict(),
        object({
          status: literal("settled"),
          credits: number().int().nonnegative(),
          sourceId: uuid().optional(),
        }).strict(),
      ]),
      400: apiErrorSchema,
      401: apiErrorSchema,
      409: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary:
      "Read committed member reward evidence for a verified invoice or completed workflow run",
  },
});
