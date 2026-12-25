import { command, computed, state } from "ccstate";
import { writeToClipboard } from "./clipboard.ts";

export const CHRISTMAS_OFFER_CODE = "CHRISTMAS20";

const internalPricingOfferDismissed$ = state(false);

export const pricingChristmasOfferDismissed$ = computed((get) => {
  return get(internalPricingOfferDismissed$);
});

export const dismissPricingChristmasOffer$ = command(({ set }) => {
  set(internalPricingOfferDismissed$, true);
});

export const resetPricingChristmasOffer$ = command(({ set }) => {
  set(internalPricingOfferDismissed$, false);
});

export const copyChristmasOfferCode$ = command(
  async (_context, signal: AbortSignal) => {
    const copied = await writeToClipboard(CHRISTMAS_OFFER_CODE);
    signal.throwIfAborted();
    return copied;
  },
);
