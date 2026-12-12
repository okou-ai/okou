import { iosRouteBindings } from "../runtime-api-schema/ios-routes";
import {
  buildRuntimeApiSchemaDocument,
  type JsonObject,
  type RuntimeSchemaSnapshot,
} from "../runtime-api-schema/schema";
import { isNoBody } from "../contracts/trpc-contract";

interface Fields {
  readonly required: readonly string[];
  readonly optional: readonly string[];
  readonly values?: Readonly<Record<string, readonly string[]>>;
}

function fields(schema: JsonObject): (Fields | { readonly kind: "array" })[] {
  const variants = schema.oneOf ?? schema.anyOf;
  if (Array.isArray(variants)) {
    return variants.flatMap((variant) => {
      if (!variant || typeof variant !== "object" || Array.isArray(variant)) {
        throw new Error("Expected an object schema for a request variant");
      }
      return fields(variant);
    });
  }
  if (schema.type === "array") return [{ kind: "array" }];
  if (schema.type !== "object") {
    throw new Error(
      `Unsupported fixture request shape: ${String(schema.type)}`,
    );
  }
  const properties = schema.properties ?? {};
  if (typeof properties !== "object" || Array.isArray(properties)) {
    throw new Error("Expected request properties");
  }
  const required = new Set(
    Array.isArray(schema.required) ? schema.required.map(String) : [],
  );
  const optional = Object.entries(properties)
    .filter(([key, value]) => {
      return (
        !required.has(key) &&
        !(
          value &&
          typeof value === "object" &&
          !Array.isArray(value) &&
          "not" in value
        )
      );
    })
    .map(([key]) => key)
    .sort();
  const values: Record<string, string[]> = {};
  for (const [key, rule] of Object.entries(properties)) {
    if (!rule || typeof rule !== "object" || Array.isArray(rule)) continue;
    if (typeof rule.const === "string") values[key] = [rule.const];
    else if (
      Array.isArray(rule.enum) &&
      rule.enum.every((item) => typeof item === "string")
    ) {
      values[key] = rule.enum;
    }
  }
  return [
    {
      required: [...required].sort(),
      optional,
      ...(Object.keys(values).length ? { values } : {}),
    },
  ];
}

function signatures(snapshot: RuntimeSchemaSnapshot | undefined) {
  if (!snapshot) return undefined;
  if (snapshot.kind !== "json-schema") {
    throw new Error("Expected a JSON request schema");
  }
  return fields(snapshot.schema);
}

/** Test fixtures validate the operation and its wire fields before choosing a scenario response. */
export function renderIosFixtureRoutes(): string {
  const document = buildRuntimeApiSchemaDocument("", iosRouteBindings);
  const operations = document.routes.map(({ id, path, method, request }) => {
    const binding = iosRouteBindings.find((entry) => entry.id === id);
    if (!binding) throw new Error(`Missing iOS route binding for ${id}`);
    const query = signatures(request.query);
    const body =
      request.body?.kind === "opaque"
        ? isNoBody(binding.route.body)
          ? undefined
          : [{ kind: "binary" }]
        : signatures(request.body);
    return JSON.stringify({ method, path, query, body });
  });
  return `[\n${operations.map((line) => "  " + line).join(",\n")}\n]\n`;
}
