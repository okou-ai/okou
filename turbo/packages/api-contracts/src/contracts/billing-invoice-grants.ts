import { enum as zEnum, iso, object, string, uuid } from "zod";
import { getStartedQuestKeySchema } from "./get-started";

export const invoiceGrantMetadata = object({
  orgId: string().min(1),
  userId: string().min(1).optional(),
  type: string().optional(),
  planExpiresAt: iso.datetime({ offset: true }).optional(),
  cn2RelayAllowed: zEnum(["true", "false"]).optional(),
  creditsExpiresAt: iso.datetime({ offset: true }).optional(),
  taskKey: getStartedQuestKeySchema.optional(),
  taskInstance: string().min(1).optional(),
  taskCompletionKey: string().min(1).max(500).optional(),
  taskSourceEventId: uuid().optional(),
});

// The environment supplies Stripe identities; the units and entitlement are owned by App.
export const invoiceGrantPrices = {
  OKOU_PRICE_PLAN_GRANT_PRO: { kind: "plan", tier: "pro" },
  OKOU_PRICE_PLAN_GRANT_TEAM: { kind: "plan", tier: "team" },
  OKOU_PRICE_CREDIT_SINGLE: { kind: "credits", units: 1 },
  OKOU_PRICE_CUSTOM_CREDIT_UNIT: { kind: "credits", units: 1000 },
} as const;
