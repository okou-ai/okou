import { now } from "../../lib/time";

const UNREAD_LOOKBACK_MS = 7 * 24 * 60 * 60 * 1000;

/** Inclusive start of the rolling window shared by indicators and iOS badges. */
export function unreadWindowStart(): Date {
  return new Date(now() - UNREAD_LOOKBACK_MS);
}
