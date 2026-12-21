import { toJSONSchema, type ZodType } from "zod";
import { isNoBody } from "../contracts/trpc-contract";
import type { KotlinRouteBinding, KotlinTypeBinding } from "./bindings";
import {
  kotlinIdentifier as identifier,
  kotlinQuote as quote,
  schemaObject,
} from "./syntax";
import { isNever, scalarPredicate } from "./schema-shapes";

/** Retrofit represents an optional 204 alongside a single body with a null response body. */
export function successResponse(
  route: KotlinRouteBinding["route"],
  hasAcceptedResponse = false,
): KotlinRouteBinding["route"]["responses"][number] {
  const successes = Object.entries(route.responses).filter(([status]) => {
    const code = Number(status);
    if (code === 202 && hasAcceptedResponse) return false;
    return Number.isInteger(code) && code >= 200 && code < 300;
  });
  if (
    successes.length === 2 &&
    route.responses[200] &&
    !isNoBody(route.responses[200]) &&
    isNoBody(route.responses[204])
  )
    return route.responses[200];
  if (successes.length !== 1)
    throw new Error("Expected one canonical success response");
  return successes[0]![1];
}

export function pathBinding(route: KotlinRouteBinding["route"]): {
  path: string;
  parameters: string[];
  arguments: string[];
} {
  if (
    !/^\/api\/(?:[A-Za-z0-9_-]+|:[A-Za-z_][A-Za-z0-9_]*)(?:\/(?:[A-Za-z0-9_-]+|:[A-Za-z_][A-Za-z0-9_]*))*$/u.test(
      route.path,
    )
  )
    throw new Error("Unsupported Retrofit route path");
  const keys = [...route.path.matchAll(/:([A-Za-z_][A-Za-z0-9_]*)/gu)].map(
    (match) => {
      return match[1]!;
    },
  );
  const schema = route.pathParams
    ? toJSONSchema(route.pathParams, { io: "output" })
    : undefined;
  const pathArguments = keys.map((key) => {
    return identifier(`path${key[0]!.toUpperCase()}${key.slice(1)}`);
  });
  if (
    new Set(keys).size !== keys.length ||
    new Set(pathArguments).size !== pathArguments.length ||
    (keys.length === 0 && schema !== undefined)
  )
    throw new Error("Unsupported Retrofit path parameters");
  if (keys.length > 0) {
    if (
      !schemaObject(schema) ||
      schema.type !== "object" ||
      !schemaObject(schema.properties) ||
      !Array.isArray(schema.required) ||
      schema.required.length !== keys.length ||
      Object.keys(schema.properties).length !== keys.length ||
      !keys.every((key) => {
        return (
          schema.required!.includes(key) &&
          schemaObject(schema.properties![key]) &&
          schema.properties![key].type === "string" &&
          !schema.properties![key].anyOf &&
          !schema.properties![key].enum &&
          schema.properties![key].const === undefined
        );
      })
    )
      throw new Error("Unsupported Retrofit path parameters");
  }
  return {
    path: route.path.replaceAll(/:([A-Za-z_][A-Za-z0-9_]*)/gu, "{$1}"),
    parameters: keys.map((key) => {
      return `@Path(${quote(key)}) ${identifier(`path${key[0]!.toUpperCase()}${key.slice(1)}`)}: String`;
    }),
    arguments: pathArguments,
  };
}

export interface HeaderBinding {
  readonly parameters: readonly string[];
  readonly helperParameters: readonly string[];
  readonly arguments: readonly string[];
}

export function headerBinding(
  route: KotlinRouteBinding["route"],
): HeaderBinding {
  if (
    !route.headers ||
    typeof route.headers !== "object" ||
    isNoBody(route.headers) ||
    !("safeParse" in route.headers)
  ) {
    return { parameters: [], helperParameters: [], arguments: [] };
  }
  const schema = toJSONSchema(route.headers as ZodType, { io: "input" });
  if (
    !schemaObject(schema) ||
    schema.type !== "object" ||
    !schemaObject(schema.properties)
  ) {
    throw new Error("Unsupported Retrofit header schema");
  }
  const required = new Set(
    Array.isArray(schema.required) ? schema.required : [],
  );
  const parameters: string[] = [];
  const helperParameters: string[] = [];
  const argumentsList: string[] = [];
  const names = new Set<string>();
  for (const [field, value] of Object.entries(schema.properties)) {
    if (field.toLowerCase() === "authorization") {
      continue;
    }
    if (
      required.has(field) ||
      !schemaObject(value) ||
      value.type !== "string"
    ) {
      throw new Error(`Unsupported Retrofit header field: ${field}`);
    }
    const camel = field
      .split(/[^A-Za-z0-9]+/u)
      .filter(Boolean)
      .map((part) => {
        return `${part[0]!.toUpperCase()}${part.slice(1).toLowerCase()}`;
      })
      .join("");
    const parameter = identifier(`header${camel}`);
    if (names.has(parameter)) {
      throw new Error("Duplicate Retrofit header parameter");
    }
    names.add(parameter);
    parameters.push(`@Header(${quote(field)}) ${parameter}: String? = null`);
    helperParameters.push(`${parameter}: String? = null`);
    argumentsList.push(parameter);
  }
  return { parameters, helperParameters, arguments: argumentsList };
}

export interface QueryBinding {
  readonly parameters: readonly string[];
  readonly type?: KotlinTypeBinding;
  readonly helper?: string;
}

const scalarKeys = new Set([
  "type",
  "const",
  "enum",
  "default",
  "description",
  "format",
  "pattern",
  "minLength",
  "maxLength",
  "minimum",
  "maximum",
  "exclusiveMinimum",
  "exclusiveMaximum",
]);

function queryObject(schema: unknown): asserts schema is Readonly<
  Record<string, unknown>
> & {
  properties: Record<string, Readonly<Record<string, unknown>>>;
} {
  if (
    !schemaObject(schema) ||
    schema.type !== "object" ||
    !schemaObject(schema.properties) ||
    (schema.additionalProperties !== undefined &&
      schema.additionalProperties !== false) ||
    Object.keys(schema).some((key) => {
      return ![
        "$schema",
        "type",
        "properties",
        "required",
        "additionalProperties",
        "description",
      ].includes(key);
    })
  )
    throw new Error("Unsupported Retrofit query schema");
  for (const [field, value] of Object.entries(schema.properties)) {
    identifier(field);
    if (
      !schemaObject(value) ||
      (!isNever(value) &&
        (!Object.keys(value).every((key) => {
          return scalarKeys.has(key);
        }) ||
          !["string", "integer", "number", "boolean"].includes(
            String(value.type),
          )))
    )
      throw new Error("Unsupported Retrofit query field");
  }
}

function assertProjectedQueryField(
  name: string,
  field: string,
  canonicalField: unknown,
  projectedField: Readonly<Record<string, unknown>>,
): void {
  if (!schemaObject(canonicalField)) {
    throw new Error(
      `${name}: querySchema field ${field} is not declared by the canonical route query`,
    );
  }
  if (isNever(projectedField)) {
    return;
  }
  if (canonicalField.type !== projectedField.type) {
    throw new Error(
      `${name}: querySchema field ${field} type does not match canonical route query`,
    );
  }
  if (
    canonicalField.const !== undefined &&
    projectedField.const !== canonicalField.const
  ) {
    throw new Error(
      `${name}: querySchema field ${field} const does not match canonical route query`,
    );
  }
  if (!Array.isArray(canonicalField.enum)) {
    return;
  }
  const projectedValues =
    projectedField.const !== undefined
      ? [projectedField.const]
      : Array.isArray(projectedField.enum)
        ? projectedField.enum
        : null;
  if (
    !projectedValues ||
    !projectedValues.every((value) => {
      return (canonicalField.enum as readonly unknown[]).includes(value);
    })
  ) {
    throw new Error(
      `${name}: querySchema field ${field} enum does not match canonical route query`,
    );
  }
}

function assertProjectedQuerySubset(
  name: string,
  canonicalQuery: ZodType,
  projectedSchema: Readonly<Record<string, unknown>>,
): void {
  const canonical = toJSONSchema(canonicalQuery, { io: "output" });
  if (
    !schemaObject(canonical) ||
    canonical.type !== "object" ||
    !schemaObject(canonical.properties)
  ) {
    throw new Error(`${name}: canonical route query cannot be projected`);
  }
  const canonicalRequired = Array.isArray(canonical.required)
    ? (canonical.required as readonly string[])
    : [];
  const unionSchema = projectedSchema.anyOf ?? projectedSchema.oneOf;
  const branches = Array.isArray(unionSchema) ? unionSchema : [projectedSchema];
  for (const branch of branches) {
    queryObject(branch);
    const branchRequired = new Set(
      Array.isArray(branch.required) ? branch.required : [],
    );
    for (const requiredField of canonicalRequired) {
      if (!branchRequired.has(requiredField)) {
        throw new Error(
          `${name}: querySchema omits required canonical route query field ${requiredField}`,
        );
      }
    }
    for (const [field, projectedField] of Object.entries(branch.properties)) {
      assertProjectedQueryField(
        name,
        field,
        canonical.properties[field],
        projectedField,
      );
    }
  }
}

export function queryBinding(
  name: string,
  route: KotlinRouteBinding["route"],
  projectedQuery?: ZodType,
): QueryBinding {
  if (projectedQuery && !route.query) {
    throw new Error(`${name}: querySchema requires a canonical route query`);
  }
  const effectiveQuery = projectedQuery ?? route.query;
  if (!effectiveQuery) return { parameters: [] };
  // Query arguments describe post-coercion values. Defaults remain explicit.
  const schema = toJSONSchema(effectiveQuery, { io: "output" });
  if (projectedQuery) {
    assertProjectedQuerySubset(name, route.query!, schema);
  }
  const unionSchema = schema.anyOf ?? schema.oneOf;
  const union = Array.isArray(unionSchema) ? unionSchema : null;
  const hasStringChoices =
    schemaObject(schema.properties) &&
    Object.values(schema.properties).some((value) => {
      return (
        schemaObject(value) &&
        value.type === "string" &&
        (Array.isArray(value.enum) || typeof value.const === "string")
      );
    });
  if (union || hasStringChoices) {
    if (union && union.length < 2)
      throw new Error("Unsupported Retrofit query union");
    const branches = union ?? [schema];
    const queryName = `${name[0]!.toUpperCase()}${name.slice(1)}Query`;
    const checks = branches.map((branch) => {
      queryObject(branch);
      if (Object.keys(branch.properties).length === 0)
        throw new Error("Unsupported empty Retrofit query union branch");
      const required = new Set(
        Array.isArray(branch.required) ? branch.required : [],
      );
      const fields = Object.entries(branch.properties).map(([field, value]) => {
        const access = `value[${quote(field)}]`;
        if (isNever(value)) {
          if (required.has(field))
            throw new Error("Unsupported required never query");
          return `!value.containsKey(${quote(field)})`;
        }
        const check = `${access}.let { field -> ${scalarPredicate(value, "field")} }`;
        return required.has(field)
          ? check
          : `(!value.containsKey(${quote(field)}) || ${check})`;
      });
      return `(value.keys.all { it in setOf(${Object.keys(branch.properties).map(quote).join(", ")}) } && ${fields.join(" && ")})`;
    });
    return {
      parameters: [`@QueryMap parameters: Map<String, String>`],
      type: { name: queryName, schema: effectiveQuery, direction: "output" },
      helper: `fun ${queryName}.toQueryParameters(): Map<String, String> {
    val value = Json.encodeToJsonElement(${queryName}.serializer(), this) as JsonObject
    require(listOf(${checks.join(", ")}).count { it } == 1) { "Invalid ${queryName}" }
    return value.mapValues { (_, field) -> (field as JsonPrimitive).content }
}`,
    };
  }
  queryObject(schema);
  const required = new Set(
    Array.isArray(schema.required) ? schema.required : [],
  );
  const names = new Set<string>();
  return {
    parameters: Object.entries(schema.properties).map(([field, value]) => {
      if (isNever(value) || value.enum || value.const !== undefined)
        throw new Error("Unsupported Retrofit query field");
      const scalar = {
        string: "String",
        integer: "Long",
        number: "Double",
        boolean: "Boolean",
      }[String(value.type)];
      const parameter = identifier(
        `query${field[0]!.toUpperCase()}${field.slice(1)}`,
      );
      if (names.has(parameter))
        throw new Error("Duplicate Retrofit query parameter");
      names.add(parameter);
      return `@Query(${quote(field)}) ${parameter}: ${scalar}${required.has(field) ? "" : "? = null"}`;
    }),
  };
}
