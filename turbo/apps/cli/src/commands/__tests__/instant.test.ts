import { afterEach, expect, it, vi } from "vitest";
import { http, HttpResponse } from "msw";
import { server } from "../../mocks/server";
import { createInstantCommand } from "../instant";

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
});
it.each(["wait", "finish"] as const)(
  "okou %s acts only on the authenticated Run",
  async (action) => {
    vi.stubEnv("OKOU_TOKEN", "test-run-token");
    vi.stubEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
    const output = vi.spyOn(console, "log").mockImplementation(() => {
      return undefined;
    });
    server.use(
      http.post("https://api.okou.ai/api/run/instant", async ({ request }) => {
        expect(await request.json()).toStrictEqual({ action });
        return HttpResponse.json({
          eventId: crypto.randomUUID(),
          text: "Complete answer",
        });
      }),
    );
    await createInstantCommand(action).parseAsync([], { from: "user" });
    expect(output).toHaveBeenCalledWith(
      action === "finish"
        ? "Instant accepted.\nComplete answer"
        : "Complete answer",
    );
  },
);
