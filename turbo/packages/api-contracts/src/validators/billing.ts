import { literal, union, type ZodType } from "zod";

export const USAGE_PACKS_USD = [20, 50, 100, 200] as const;
export type UsagePackUsd = (typeof USAGE_PACKS_USD)[number];

export const usagePackUsdSchema: ZodType<UsagePackUsd> = union([
  literal(20),
  literal(50),
  literal(100),
  literal(200),
]);

export const PAID_USAGE_PACK_REQUIRED_MESSAGE =
  "At least one member must have a paid usage pack";

export function requiresPaidUsagePack(tier: "pro" | "team"): boolean {
  return tier === "pro";
}

export function meetsUsagePackRequirement(
  tier: "pro" | "team",
  memberUsagePacks: readonly { readonly usagePackUsd: UsagePackUsd | 0 }[],
): boolean {
  return (
    memberUsagePacks.length > 0 &&
    (!requiresPaidUsagePack(tier) ||
      memberUsagePacks.some((selection) => {
        return selection.usagePackUsd !== 0;
      }))
  );
}
