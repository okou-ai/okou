import { createDecipheriv } from "node:crypto";
import { http, HttpResponse } from "msw";
import { object, string, unknown } from "zod";
import { server } from "../../../../mocks/server";

export function recordNodeEvents(credentials: { url: string; key: string }) {
  const events: { name: string; data: unknown }[] = [];
  const url = new URL(credentials.url);
  const path = url.pathname.replace(/host$/u, "event");
  server.use(
    http.post("*" + path, async ({ request }) => {
      const bytes = Buffer.from(await request.text(), "base64url");
      const decrypt = createDecipheriv(
        "aes-256-gcm",
        Buffer.from(credentials.key, "base64url"),
        bytes.subarray(0, 12),
        { authTagLength: 16 },
      );
      decrypt.setAuthTag(bytes.subarray(-16));
      const clear = Buffer.concat([
        decrypt.update(bytes.subarray(12, -16)),
        decrypt.final(),
      ]);
      events.push(
        object({ name: string(), data: unknown() }).parse(
          JSON.parse(clear.toString()),
        ),
      );
      return new HttpResponse(null, { status: 204 });
    }),
  );
  return {
    messages(name: string) {
      return events
        .filter((event) => {
          return event.name === name;
        })
        .map((event) => {
          return event.data;
        });
    },
    disconnect() {
      server.use(
        http.post("*" + path, () => {
          return new HttpResponse(null, { status: 409 });
        }),
      );
    },
  };
}
