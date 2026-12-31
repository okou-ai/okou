import { readFile } from "node:fs/promises";
import { describe, expect, it } from "vitest";
import { ZodType, array, boolean, object, string, unknown } from "zod";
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
  }),
);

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
