import { array, object, string } from "zod";

import { safeJsonParse } from "../utils";

const detailsSchema = object({
  credits: array(
    object({
      status: string(),
      expires_at: string().nullish(),
    }),
  ),
});

// Missing or malformed details leave the previous observation alone. A valid
// list with no future expiry explicitly clears it.
export function parseCodexResetCreditExpiry(
  rawBody: string,
  nowMs: number,
): string | null | undefined {
  const parsed = detailsSchema.safeParse(safeJsonParse(rawBody));
  if (!parsed.success) {
    return undefined;
  }
  let earliest: Date | undefined;
  for (const credit of parsed.data.credits) {
    if (credit.status !== "available" || !credit.expires_at) {
      continue;
    }
    const candidate = new Date(credit.expires_at);
    if (candidate.getTime() > nowMs && (!earliest || candidate < earliest)) {
      earliest = candidate;
    }
  }
  return earliest?.toISOString() ?? null;
}
