import { HttpResponse, http, type HttpHandler } from "msw";

export const handlers: readonly HttpHandler[] = [
  http.get("https://chatgpt.com/backend-api/codex/models", () => {
    return HttpResponse.json({
      models: [
        "gpt-6.2-astra",
        "gpt-6.2-sol",
        "gpt-6.1-sol",
        "gpt-6.1-terra",
        "gpt-6-astra",
        "gpt-6-sol",
        "gpt-6-luna",
        "gpt-5.6-sol",
        "gpt-5.6-luna",
      ].map((slug) => {
        return {
          slug,
          visibility: "list",
          service_tiers: [{ id: "priority" }],
        };
      }),
    });
  }),
  http.get("https://api.anthropic.com/api/claude_cli/bootstrap", () => {
    return HttpResponse.json({ model_access: [] });
  }),
  http.post(
    /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:fetchAvailableModels$/,
    () => {
      return HttpResponse.json({
        agentModelSorts: [
          {
            groups: [
              {
                modelIds: [
                  "gemini-4-neon",
                  "gemini-4-carbon",
                  "gemini-4-hydrogen",
                ],
              },
            ],
          },
        ],
        models: {
          "gemini-4-neon": { selectable: true },
          "gemini-4-carbon": { selectable: true },
          "gemini-4-hydrogen": { selectable: true },
        },
      });
    },
  ),
  http.post(
    "https://api.axiom.co/v1/datasets/:dataset/ingest",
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
  http.get("https://chatgpt.com/backend-api/wham/usage", () => {
    return HttpResponse.json({});
  }),
  http.get(
    "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
    () => {
      return HttpResponse.json({ credits: [] });
    },
  ),
];
