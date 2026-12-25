import { command } from "ccstate";
import { publicSiteUrl } from "../../lib/public-site-url.ts";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import { writeToClipboard } from "../../signals/okou-page/clipboard.ts";

export const CHRISTMAS_OFFER_CODE = "CHRISTMAS20";

/** Matches the Christmas offer end time on www.okou.ai (Jan 11, 2027 00:00 PST). */
export const CHRISTMAS_OFFER_END = Date.parse("2027-01-11T00:00:00-08:00");

export const christmasOfferHeroImg = platformStaticAssetUrl(
  "views/okou-page/assets/holiday-offer-hero-85807650aee5.webp",
);

export const christmasOfferTreeImg = platformStaticAssetUrl(
  "views/okou-page/assets/holiday-offer-tree-a59b1355a8dd.webp",
);

export function isChristmasOfferActive(now: number = Date.now()): boolean {
  return now < CHRISTMAS_OFFER_END;
}

export function christmasOfferUrl(language: string): string {
  return publicSiteUrl(language, "christmas");
}

export const copyChristmasOfferCode$ = command(
  async (_context, signal: AbortSignal) => {
    const copied = await writeToClipboard(CHRISTMAS_OFFER_CODE);
    signal.throwIfAborted();
    return copied;
  },
);
