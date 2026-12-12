import { readFile } from "node:fs/promises";
import { describe, expect, it } from "vitest";
import { ZodType, array, boolean, object, string, unknown } from "zod";
import {
  voiceIoEditorContextSchema,
  voiceIoTranscribeSegmentOptionsSchema,
} from "../../contracts/voice-io-transcribe";
import { iosRouteBindings } from "../../runtime-api-schema/ios-routes";

const exampleSchema = array(
  object({
    method: string(),
    route: string(),
    target: string().optional(),
    body: unknown().optional(),
    bodyCases: array(
      object({ name: string(), valid: boolean(), body: unknown() }),
    ).optional(),
    bodyBase64: string().optional(),
    contentType: string().optional(),
  }),
);

async function checkVoiceForm(encoded?: string, contentType?: string) {
  if (!encoded || !contentType)
    throw new Error("Missing voice multipart example");
  const form = await new Response(
    Uint8Array.from(Buffer.from(encoded, "base64")),
    {
      headers: { "content-type": contentType },
    },
  ).formData();
  const files = form.getAll("file");
  expect(files).toHaveLength(1);
  const audio = files[0];
  if (!audio || typeof audio === "string")
    throw new Error("Expected a voice file");
  expect(audio.type).toBe("audio/wav");
  const bytes = Buffer.from(await audio.arrayBuffer());
  expect(bytes.toString("ascii", 0, 4)).toBe("RIFF");
  expect(bytes.readUInt32LE(24)).toBe(16_000);
  expect(bytes.readUInt32LE(40)).toBe(bytes.length - 44);
  voiceIoTranscribeSegmentOptionsSchema.parse(
    JSON.parse(String(form.get("options"))),
  );
  voiceIoEditorContextSchema.parse(
    JSON.parse(String(form.get("editorContext"))),
  );
}

describe("iOS fixture request examples", () => {
  it("covers every registered operation with an input accepted by the original contract", async () => {
    const url = new URL(
      "../../../../../../ios/Packages/ChatData/Tests/ChatDataTests/Resources/FixtureRouteRequests.json",
      import.meta.url,
    );
    const examples = exampleSchema.parse(
      JSON.parse(await readFile(url, "utf8")),
    );
    const bindings = new Map<
      string,
      (typeof iosRouteBindings)[number]["route"]
    >(
      iosRouteBindings.map(({ route }) => {
        return [
          `${String(route.method)} ${String(route.path)}`,
          route,
        ] as const;
      }),
    );
    expect(
      examples
        .map((row) => {
          return `${row.method} ${row.route}`;
        })
        .sort(),
    ).toEqual([...bindings.keys()].sort());
    for (const example of examples) {
      const key = `${example.method} ${example.route}`;
      const binding = bindings.get(key);
      if (!binding) throw new Error(`Missing iOS operation: ${key}`);
      const target = new URL(
        example.target ?? example.route,
        "https://example.invalid",
      );
      const values = target.pathname.split("/");
      const params: Record<string, string> = {};
      const segments = example.route.split("/");
      expect(values, key).toHaveLength(segments.length);
      for (const [index, token] of segments.entries()) {
        const value = values[index]!;
        if (token.startsWith(":"))
          params[token.slice(1)] = decodeURIComponent(value);
        else expect(value, key).toBe(token);
      }
      if (example.route === "/api/voice-io/transcribe/segment")
        await checkVoiceForm(example.bodyBase64, example.contentType);
      for (const sample of example.bodyCases ?? []) {
        if (!(binding.body instanceof ZodType))
          throw new Error(`Missing body schema: ${key}`);
        expect(
          binding.body.safeParse(sample.body).success,
          key + " " + sample.name,
        ).toBe(sample.valid);
      }
      const query = Object.fromEntries(target.searchParams);
      for (const [schema, input] of [
        [binding.pathParams, params],
        [binding.query, query],
        [binding.body, example.body],
      ] as const) {
        if (schema instanceof ZodType)
          expect(schema.safeParse(input).success, key).toBe(true);
      }
    }
  });
});
