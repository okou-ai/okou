import { HttpResponse, http, type HttpHandler } from "msw";

export const handlers: readonly HttpHandler[] = [
  http.post("https://openrouter.ai/api/v1/chat/completions", () => {
    return new HttpResponse(null, { status: 503 });
  }),
  http.post(
    "https://us-east-1.aws.edge.axiom.co/v1/ingest/:dataset",
    async ({ request }) => {
      const body: unknown = await request.json();
      const ingested = Array.isArray(body) ? body.length : 0;
      return HttpResponse.json({
        ingested,
        failed: 0,
        processedBytes: 0,
        blocksCreated: 0,
        walLength: 0,
      });
    },
  ),
];
