import { core, json, record, string, toJSONSchema, ZodType } from "zod";
import { isNoBody } from "../contracts/trpc-contract";
import { iosRouteBindings } from "../runtime-api-schema/ios-routes";
import type { RuntimeApiRouteLike } from "../runtime-api-schema/routes";
import {
  buildRuntimeApiSchemaDocument,
  type JsonObject,
  type JsonValue,
  type RuntimeApiRouteSnapshot,
  type RuntimeSchemaSnapshot,
} from "../runtime-api-schema/schema";

const annotations = new Set([
  "$schema",
  "description",
  "default",
  "x-optional-input",
]);
const scalarConstraints = new Set([
  "format",
  "pattern",
  "minLength",
  "maxLength",
  "minimum",
  "exclusiveMinimum",
  "maximum",
  "minItems",
  "maxItems",
  "required",
  "trim",
]);
const nestedRules = new Set([
  "additionalProperties",
  "items",
  "not",
  "propertyNames",
]);
const alternatives = new Set(["oneOf", "anyOf", "prefixItems"]);

/** Share nested input shapes within one API root so its indices stay local. */
class RequestRules {
  readonly entries: string[] = [];
  private readonly ids = new Map<string, number>();

  private intern(rule: JsonObject): number {
    const key = JSON.stringify(rule);
    const existing = this.ids.get(key);
    if (existing !== undefined) return existing;
    const id = this.entries.length;
    this.entries.push(key);
    this.ids.set(key, id);
    return id;
  }

  snapshot(snapshot: RuntimeSchemaSnapshot | undefined, source: unknown) {
    if (!snapshot) return undefined;
    if (snapshot.kind !== "json-schema") {
      throw new Error("Expected an iOS fixture request schema");
    }
    if (!(source instanceof ZodType))
      throw new Error("Missing iOS request validator");
    const shape = toJSONSchema(source, {
      io: "input",
      override({ zodSchema, jsonSchema }) {
        if (zodSchema._zod.def.type !== "string") return;
        const trims = zodSchema._zod.def.checks?.some((check) => {
          return (
            check instanceof core.$ZodCheckOverwrite &&
            check._zod.def.tx(" A ") === "A"
          );
        });
        if (trims) jsonSchema.trim = true;
      },
    });
    return this.add(record(string(), json()).parse(shape));
  }

  private add(schema: JsonValue): number {
    if (typeof schema === "boolean") {
      return this.intern(schema ? {} : { never: true });
    }
    if (!schema || typeof schema !== "object" || Array.isArray(schema)) {
      throw new Error("Expected a request schema object");
    }
    const rule: Record<string, JsonValue> = {};
    for (const [key, value] of Object.entries(schema).sort(([a], [b]) => {
      return a.localeCompare(b);
    })) {
      if (annotations.has(key)) continue;
      if (scalarConstraints.has(key)) {
        rule[key] = value;
      } else if (nestedRules.has(key)) {
        rule[key] = this.add(value);
      } else if (alternatives.has(key)) {
        if (!Array.isArray(value))
          throw new Error(`Expected an array for ${key}`);
        rule[key] = value.map((child) => {
          return this.add(child);
        });
      } else if (key === "properties") {
        rule.properties = this.properties(value);
      } else if (key === "type") {
        rule.types = Array.isArray(value) ? value : [value];
      } else if (key === "enum" || key === "const") {
        rule.literals = key === "const" ? [value] : value;
      } else {
        throw new Error(`Unsupported iOS fixture schema keyword: ${key}`);
      }
    }
    return this.intern(rule);
  }
  private properties(value: JsonValue): JsonObject {
    if (!value || typeof value !== "object" || Array.isArray(value)) {
      throw new Error("Expected request properties");
    }
    return Object.fromEntries(
      Object.entries(value).map(([name, field]) => {
        return [name, this.add(field)];
      }),
    );
  }
}

function lines(values: readonly string[]): string {
  return `[\n${values
    .map((line) => {
      return "    " + line;
    })
    .join(",\n")}\n  ]`;
}

function renderGroup(
  routes: RuntimeApiRouteSnapshot[],
  sources: ReadonlyMap<string, RuntimeApiRouteLike>,
): string {
  const rules = new RequestRules();
  routes.sort((a, b) => {
    if (a.path === b.path) return a.method.localeCompare(b.method);
    return a.path < b.path ? -1 : 1;
  });
  const operations = routes.map(({ id, path, method, request }) => {
    const source = sources.get(id);
    if (!source) throw new Error(`Missing iOS route binding for ${id}`);
    if (request.body?.kind === "opaque" && !isNoBody(source.body)) {
      throw new Error(`Missing iOS fixture body validator for ${id}`);
    }
    return JSON.stringify({
      method,
      path,
      pathParams: rules.snapshot(request.pathParams, source.pathParams),
      query: rules.snapshot(request.query, source.query),
      body:
        request.body?.kind === "opaque"
          ? undefined
          : rules.snapshot(request.body, source.body),
    });
  });
  return `{\n  "operations": ${lines(operations)},\n  "rules": ${lines(rules.entries)}\n}`;
}

/** Keep changes under /api/<root> from renumbering unrelated fixture rules. */
export function renderIosFixtureRoutes(bindings = iosRouteBindings): string {
  const document = buildRuntimeApiSchemaDocument("", bindings);
  const sources = new Map<string, RuntimeApiRouteLike>();
  for (const { id, route } of bindings) sources.set(id, route);
  const groups = new Map<string, RuntimeApiRouteSnapshot[]>();
  for (const route of document.routes) {
    const root = route.path.split("/")[2];
    if (!route.path.startsWith("/api/") || !root) {
      throw new Error(`Expected an iOS API route under /api/: ${route.path}`);
    }
    const group = groups.get(root);
    if (group) group.push(route);
    else groups.set(root, [route]);
  }
  const sections = [...groups]
    .sort(([a], [b]) => {
      return a.localeCompare(b);
    })
    .map(([, routes]) => {
      return renderGroup(routes, sources);
    });
  return `[\n${sections.join(",\n")}\n]\n`;
}
