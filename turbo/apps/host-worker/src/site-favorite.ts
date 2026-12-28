import { fetchSiteApi } from "./site-api";
import { boolean, object, uuid } from "zod";
import { hostedSiteFavoriteStateSchema } from "@okouai/api-contracts/contracts/hosted-site-access";
import { HOSTED_SITE_FAVORITE_PATH } from "@okouai/api-contracts/contracts/hosted-site-favorite";
import { siteSessionToken, type SiteAuthEnv } from "./site-access";

const favoriteRequestSchema = object({ siteId: uuid(), favorited: boolean() });

function favoriteResponse(
  status: number,
  body: string,
  headers: Record<string, string> = {},
) {
  return new Response(body, {
    status,
    headers: {
      ...headers,
      "Content-Type": "text/plain; charset=utf-8",
      "Cache-Control": "private, no-store",
    },
  });
}

async function requestBody(request: Request) {
  try {
    return favoriteRequestSchema.safeParse(await request.json());
  } catch (error) {
    if (error instanceof SyntaxError) return null;
    throw error;
  }
}

/**
 * The banner's in-place favorite. The API decides whether this site session
 * belongs to the named Site and this origin; the Worker only forwards it.
 */
export async function hostedSiteFavorite(
  request: Request,
  env: SiteAuthEnv,
): Promise<Response | null> {
  const url = new URL(request.url);
  if (url.pathname !== HOSTED_SITE_FAVORITE_PATH) return null;
  if (request.method !== "POST")
    return favoriteResponse(405, "Method not allowed", { Allow: "POST" });
  // Same-site pages on other hosted origins must not act for this viewer.
  const fetchSite = request.headers.get("Sec-Fetch-Site");
  if (
    request.headers.get("Origin") !== url.origin ||
    (fetchSite !== null && fetchSite !== "same-origin") ||
    !request.headers
      .get("Content-Type")
      ?.toLowerCase()
      .startsWith("application/json")
  )
    return favoriteResponse(403, "Forbidden");
  const token = siteSessionToken(request);
  if (!token) return favoriteResponse(401, "Website sign-in is required");
  const input = await requestBody(request);
  if (!input?.success) return favoriteResponse(400, "Invalid request");
  if (!env.HOSTED_SITE_API_ORIGIN)
    throw new Error("Hosted site authority is unavailable");
  const endpoint = new URL(
    `/api/host/sites/${input.data.siteId}/favorite`,
    env.HOSTED_SITE_API_ORIGIN,
  );
  endpoint.searchParams.set("origin", url.origin);
  const response = await fetchSiteApi(env, endpoint, {
    method: "PUT",
    cache: "no-store",
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ favorited: input.data.favorited }),
    signal: AbortSignal.any([request.signal, AbortSignal.timeout(5000)]),
  });
  if (response.status === 401)
    return favoriteResponse(401, "Website sign-in is required");
  if (response.status === 403)
    return favoriteResponse(403, "Favorites are not available");
  if (response.status === 404) return favoriteResponse(404, "Not found");
  if (response.status !== 200)
    throw new Error("Hosted site favorites are unavailable");
  const state = hostedSiteFavoriteStateSchema.parse(await response.json());
  return new Response(JSON.stringify(state), {
    headers: {
      "Content-Type": "application/json",
      "Cache-Control": "private, no-store",
    },
  });
}
