import { boolean, object } from "zod/mini";

/** The Site banner's same-origin favorite action; the API owns its authority. */
export const HOSTED_SITE_FAVORITE_PATH = "/.okou/favorite";

// zod/mini keeps the banner script small; it is inlined into every Site page.
export const hostedSiteFavoriteResponseSchema = object({
  favorited: boolean(),
});
