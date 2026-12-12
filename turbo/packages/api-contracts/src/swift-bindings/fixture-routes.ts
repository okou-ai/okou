import { isNoBody } from "../contracts/trpc-contract";
import { iosRouteBindings } from "../runtime-api-schema/ios-routes";
import {
  buildRuntimeApiSchemaDocument,
  type JsonObject,
  type JsonValue,
  type RuntimeSchemaSnapshot,
} from "../runtime-api-schema/schema";

/** Intern nested input shapes so shared documents and UUID patterns ship only once. */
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

  snapshot(snapshot: RuntimeSchemaSnapshot | undefined) {
    if (!snapshot) return undefined;
    if (snapshot.kind !== "json-schema") {
      throw new Error("Expected an iOS fixture request schema");
    }
    return this.add(snapshot.schema);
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
      switch (key) {
        case "$schema":
        case "description":
        case "default":
        case "x-optional-input":
          break;
        case "type":
          rule.types = Array.isArray(value) ? value : [value];
          break;
        case "const":
          rule.literals = [value];
          break;
        case "enum":
          rule.literals = value;
          break;
        case "properties":
          if (!value || typeof value !== "object" || Array.isArray(value))
            throw new Error("Expected request properties");
          rule.properties = Object.fromEntries(
            Object.entries(value).map(([name, field]) => {
              return [name, this.add(field)];
            }),
          );
          break;
        case "oneOf":
        case "anyOf":
        case "prefixItems":
          if (!Array.isArray(value))
            throw new Error(`Expected an array for ${key}`);
          rule[key] = value.map((child) => {
            return this.add(child);
          });
          break;
        case "additionalProperties":
        case "items":
        case "not":
        case "propertyNames":
          rule[key] = this.add(value);
          break;
        case "format":
        case "pattern":
        case "minLength":
        case "maxLength":
        case "minimum":
        case "exclusiveMinimum":
        case "maximum":
        case "minItems":
        case "maxItems":
        case "required":
          rule[key] = value;
          break;
        default:
          throw new Error(`Unsupported iOS fixture schema keyword: ${key}`);
      }
    }
    return this.intern(rule);
  }
}

function lines(values: readonly string[]): string {
  return `[\n${values
    .map((line) => {
      return "    " + line;
    })
    .join(",\n")}\n  ]`;
}

/** Build the native test manifest from the same request schemas as the iOS HTTP API. */
export function renderIosFixtureRoutes(): string {
  const rules = new RequestRules();
  const document = buildRuntimeApiSchemaDocument("", iosRouteBindings);
  const operations = document.routes.map(({ id, path, method, request }) => {
    const binding = iosRouteBindings.find((entry) => {
      return entry.id === id;
    });
    if (!binding) throw new Error(`Missing iOS route binding for ${id}`);
    return JSON.stringify({
      method,
      path,
      pathParams: rules.snapshot(request.pathParams),
      query: rules.snapshot(request.query),
      body:
        request.body?.kind === "opaque"
          ? undefined
          : rules.snapshot(request.body),
      ...(request.body?.kind === "opaque" && !isNoBody(binding.route.body)
        ? { binary: true }
        : {}),
    });
  });
  return `{\n  "operations": ${lines(operations)},\n  "rules": ${lines(rules.entries)}\n}\n`;
}
