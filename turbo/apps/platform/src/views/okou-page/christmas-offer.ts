import { publicSiteUrl } from "../../lib/public-site-url.ts";
import { now } from "../../lib/time.ts";

/** Matches the Christmas offer end time on www.okou.ai (Jan 11, 2027 00:00 PST). */
const CHRISTMAS_OFFER_END = Date.parse("2027-01-11T00:00:00-08:00");

export function isChristmasOfferActive(): boolean {
  return now() < CHRISTMAS_OFFER_END;
}

export function christmasOfferUrl(language: string): string {
  return publicSiteUrl(language, "christmas");
}
