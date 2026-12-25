import { command } from "ccstate";
import { writeToClipboard } from "./clipboard.ts";

export const CHRISTMAS_OFFER_CODE = "CHRISTMAS20";

export const copyChristmasOfferCode$ = command(
  async (_context, signal: AbortSignal) => {
    const copied = await writeToClipboard(CHRISTMAS_OFFER_CODE);
    signal.throwIfAborted();
    return copied;
  },
);
