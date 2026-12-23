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

// A credit can expire in transit. Keep the first deadline that was still
// ahead at capture so the cache can retire the corresponding count.
export function parseCodexResetCreditExpiry(
  rawBody: string,
  observedAtMs: number,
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
    if (
      candidate.getTime() > observedAtMs &&
      (!earliest || candidate < earliest)
    ) {
      earliest = candidate;
    }
  }
  return earliest?.toISOString() ?? null;
}
