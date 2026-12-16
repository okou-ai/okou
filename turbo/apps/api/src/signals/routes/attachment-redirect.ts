import { env } from "../../lib/env";

// A top-level navigation cannot supply an Authorization header. If the API
// lacks the App session cookie, resume on the trusted App origin with only
// the validated identity. The App requests JSON, never this redirect again.
export function resumeAttachment(
  source: "artifact" | "upload",
  id: string,
): Response {
  return attachmentRedirect(
    new URL(`/downloads/${source}/${encodeURIComponent(id)}`, env("APP_URL"))
      .href,
  );
}

export function attachmentRedirect(url: string): Response {
  return new Response(null, {
    status: 302,
    headers: {
      Location: url,
      "Cache-Control": "private, no-store",
      "Referrer-Policy": "no-referrer",
    },
  });
}
