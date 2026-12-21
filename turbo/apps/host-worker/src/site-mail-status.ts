import {
  HOSTED_SITE_MAIL_STATUS_PATH,
  hostedSiteMailStatusRequestSchema,
  hostedSiteMailStatusResponseSchema,
} from "@okouai/api-contracts/contracts/hosted-site-mail-status";
import { siteSessionToken, type SiteAuthEnv } from "./site-access";

function mailStatusResponse(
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
    return hostedSiteMailStatusRequestSchema.safeParse(await request.json());
  } catch (error) {
    if (error instanceof SyntaxError) return null;
    throw error;
  }
}

/**
 * Same-origin read-only lookup for owned mail-draft send and bounce status.
 * The API decides session ownership, feature-switch state, and draft access;
 * the Worker only validates same-origin framing and forwards the request.
 */
export async function hostedSiteMailStatus(
  request: Request,
  env: SiteAuthEnv,
): Promise<Response | null> {
  const url = new URL(request.url);
  if (url.pathname !== HOSTED_SITE_MAIL_STATUS_PATH) return null;
  if (request.method !== "POST")
    return mailStatusResponse(405, "Method not allowed", { Allow: "POST" });
  // Same-site pages on other hosted origins must not query this viewer's drafts.
  const fetchSite = request.headers.get("Sec-Fetch-Site");
  if (
    request.headers.get("Origin") !== url.origin ||
    (fetchSite !== null && fetchSite !== "same-origin") ||
    !request.headers
      .get("Content-Type")
      ?.toLowerCase()
      .startsWith("application/json")
  )
    return mailStatusResponse(403, "Forbidden");
  const token = siteSessionToken(request);
  if (!token) return mailStatusResponse(401, "Website sign-in is required");
  const input = await requestBody(request);
  if (!input?.success) return mailStatusResponse(400, "Invalid request");
  if (!env.HOSTED_SITE_API_ORIGIN)
    throw new Error("Hosted site authority is unavailable");
  const endpoint = new URL("/api/host/mail-status", env.HOSTED_SITE_API_ORIGIN);
  endpoint.searchParams.set("origin", url.origin);
  const response = await fetch(endpoint, {
    method: "POST",
    cache: "no-store",
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ mailDraftIds: input.data.mailDraftIds }),
    signal: AbortSignal.any([request.signal, AbortSignal.timeout(5000)]),
  });
  if (response.status === 401)
    return mailStatusResponse(401, "Website sign-in is required");
  if (response.status === 403)
    return mailStatusResponse(403, "Hosted site mail status is not available");
  if (response.status === 404) return mailStatusResponse(404, "Not found");
  if (response.status !== 200)
    throw new Error("Hosted site mail status is unavailable");
  const payload = hostedSiteMailStatusResponseSchema.parse(
    await response.json(),
  );
  return new Response(JSON.stringify(payload), {
    headers: {
      "Content-Type": "application/json",
      "Cache-Control": "private, no-store",
    },
  });
}
