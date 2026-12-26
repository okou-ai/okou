import { http, HttpResponse } from "msw";

// Cron scans the shared database. A transient failure leaves another case's
// account eligible for its own cron without consuming a scripted response.
export function codexRefreshHandler(
  tokens: readonly string[],
  respond: (token: string, clientId: unknown) => Response | Promise<Response>,
) {
  return http.post(
    "https://auth.openai.com/oauth/token",
    async ({ request }) => {
      const { refresh_token: token, client_id: clientId } =
        (await request.json()) as {
          refresh_token?: unknown;
          client_id?: unknown;
        };
      if (typeof token !== "string" || !tokens.includes(token)) {
        return HttpResponse.json(
          { error: "temporarily_unavailable" },
          { status: 503 },
        );
      }
      return await respond(token, clientId);
    },
  );
}
