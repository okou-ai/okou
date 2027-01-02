const SERIALIZED_VALUE_MAX_DEPTH = 32;
const SERIALIZED_OBJECT_MAX_ENTRIES = 64;
const SERIALIZED_VALUE_MAX_NODES = 1024;
const SERIALIZED_STRING_MAX_LENGTH = 4096;
const CIRCULAR_MARKER = "[Circular]";
const TRUNCATED_MARKER = "[Truncated]";
const UNREADABLE_MARKER = "[Unreadable]";

interface SerializationState {
  readonly seen: WeakSet<object>;
  nodes: number;
}

interface BoundedEntries {
  readonly entries: readonly [string, unknown][];
  readonly truncated: boolean;
}

function hasOwnSerializedField(
  value: Record<string, unknown>,
  key: string,
): boolean {
  return Object.prototype.hasOwnProperty.call(value, key);
}

function setSerializedField(
  value: Record<string, unknown>,
  key: string,
  child: unknown,
): void {
  Object.defineProperty(value, key, {
    value: child,
    enumerable: true,
    configurable: true,
    writable: true,
  });
}

const DATABASE_FAILURE = "Database operation failed";

function isQueryMessage(value: unknown): boolean {
  return typeof value === "string" && value.includes("Failed query:");
}

function stackLocations(error: object) {
  const stack = safeReadValue(() => {
    return "stack" in error ? error.stack : undefined;
  });
  const header = safeReadValue(() => {
    return Error.prototype.toString.call(error);
  });
  if (typeof stack !== "string" || typeof header !== "string" || !header) {
    return undefined;
  }

  // Bound parameters can include newlines and even text resembling a frame.
  // Parse only source locations after the complete exception message.
  if (!stack.startsWith(header + "\n")) return undefined;
  const frames = stack.slice(
    header.length,
    header.length + SERIALIZED_STRING_MAX_LENGTH,
  );
  const locations: string[] = [];
  for (const line of frames.split("\n")) {
    const match =
      /^ +at (?:.*[/ (])?([\w.-]{1,128}\.[cm]?[jt]s:\d+:\d+)\)?$/.exec(line);
    if (match?.[1]) locations.push(match[1]);
  }
  return locations.slice(0, 10).join("\n");
}

function postgresState(error: object): string | undefined {
  if (!("code" in error)) return undefined;
  const code = error.code;
  if (typeof code !== "string" || !/^[A-Z0-9]{5}$/.test(code)) return undefined;
  const name = "name" in error ? error.name : undefined;
  if (
    name === "error" ||
    name === "DatabaseError" ||
    "severity" in error ||
    "detail" in error
  ) {
    return code;
  }
}

function isQueryFailure(error: object): boolean {
  if ("name" in error && error.name === "DrizzleQueryError") return true;
  if ("message" in error && isQueryMessage(error.message)) return true;
  if (!("query" in error && "params" in error)) return false;
  if (safeIsError(error) || "cause" in error || "stack" in error) return true;
  // JSON copies can lose both the Error prototype and its message.
  return (
    typeof error.query === "string" &&
    safeIsArray(error.params) &&
    /^\s*(?:select|insert|update|delete|with|merge)\b/i.test(error.query)
  );
}

// Drizzle puts SQL and values in both message and stack. PostgreSQL can
// repeat them in detail and internalQuery. Summarize the entire failure,
// including wrappers that may already have copied the driver's message.
function databaseFailure(value: object) {
  let current: unknown = value;
  let database = false;
  let sqlState: string | undefined;
  for (
    let depth = 0;
    depth < SERIALIZED_VALUE_MAX_DEPTH && isObjectValue(current);
    depth++
  ) {
    const error = current;
    const state = safeReadValue(() => {
      return postgresState(error);
    });
    if (typeof state === "string" && state !== UNREADABLE_MARKER) {
      sqlState = state;
      database = true;
    }
    if (
      safeReadValue(() => {
        return isQueryFailure(error);
      }) === true
    ) {
      database = true;
    }
    current = safeReadValue(() => {
      return "cause" in error ? error.cause : undefined;
    });
    if (current === value) break;
  }
  if (!database) return undefined;

  const stack = stackLocations(value);
  return {
    name: "DatabaseError",
    message: DATABASE_FAILURE,
    ...(sqlState && { code: sqlState }),
    ...(stack && { stack }),
  };
}

const SAFE_ERROR_NAMES = new Set([
  "AggregateError",
  "EvalError",
  "RangeError",
  "ReferenceError",
  "SyntaxError",
  "TimeoutError",
  "TypeError",
  "URIError",
  "ZodError",
]);

/** Captures the JS caller at a failed read without wrapping the SDK rejection. */
export class StorageReadSite extends Error {
  constructor(
    readonly operation:
      | "R2HeadObject"
      | "R2GetObject"
      | "S3HeadObject"
      | "S3GetObject"
      | "S3ListObjectsV2",
  ) {
    super(operation);
  }
}

const SAFE_S3_CODES = new Set([
  "AccessDenied",
  "InternalError",
  "InvalidAccessKeyId",
  "NoSuchKey",
  "NoSuchBucket",
  "ServiceUnavailable",
  "SignatureDoesNotMatch",
  "SlowDown",
]);

function storageErrorCode(
  error: Error,
  name: unknown,
  operation: StorageReadSite["operation"],
) {
  if (operation.startsWith("S3")) {
    return typeof name === "string" && SAFE_S3_CODES.has(name)
      ? name
      : undefined;
  }
  const message = safeReadValue(() => {
    return error.message;
  });
  // Native R2 puts its internal error code in the message. Never copy the text.
  return typeof message === "string" && message.endsWith(" (10001)")
    ? "10001"
    : undefined;
}

/** Only emit known classes and source locations. Even error names can contain user data. */
export function redactedRequestError(error: Error, storage?: StorageReadSite) {
  const database = databaseFailure(error);
  const name = safeReadValue(() => {
    return error.name;
  });
  const read = database ? undefined : storage;
  const operation = read?.operation;
  const code = operation && storageErrorCode(error, name, operation);
  const defaultClass = operation ? `${operation}Error` : "Error";
  const errorClass =
    typeof name === "string" && SAFE_ERROR_NAMES.has(name)
      ? name
      : defaultClass;
  const original = database ? database.stack : stackLocations(error);
  // R2 can omit all frames. Smithy can change the message after formatting
  // the stack. Never relax the header check to recover untrusted frames.
  const stack = original || (read && stackLocations(read));
  const fields = {
    error_class: database?.name ?? errorClass,
    ...(database?.code && { sqlstate: database.code }),
    ...(operation && { storage_operation: operation }),
    ...(code && { storage_error_code: code }),
    ...(!original && stack && { stack_source: "storage_call_site" }),
    ...(stack && { stack }),
  };

  // Workers Issues reads a native Error alongside the structured log. Replace
  // even the constructor stack so missing frames never point at the logger.
  const issue = new Error("Unhandled request error");
  issue.name = fields.error_class;
  issue.stack = stack
    ? `${issue.toString()}\n    at ${stack.replaceAll("\n", "\n    at ")}`
    : issue.toString();
  return { fields, issue };
}

/**
 * Extract message string from log arguments.
 */
export function formatMessage(args: unknown[]): string {
  if (args.length === 0) return "";
  if (typeof args[0] === "string") {
    return isQueryMessage(args[0]) ? DATABASE_FAILURE : args[0];
  }
  // Array.toString() would stringify each error, including nested driver messages.
  if (safeIsArray(args[0])) {
    return safeString(
      serializeNestedErrors(
        args[0],
        { ancestors: new WeakSet<object>(), nodes: 0, forMessage: true },
        0,
      ),
    );
  }
  if (isObjectValue(args[0]) && databaseFailure(args[0])) {
    return DATABASE_FAILURE;
  }
  if (args[0] instanceof Error) {
    const message = safeReadValue(() => {
      return args[0] instanceof Error ? args[0].message : undefined;
    });
    return typeof message === "string" ? message : UNREADABLE_MARKER;
  }
  return safeString(args[0]);
}

/**
 * Serialize an Error instance into a plain object. Error's built-in
 * properties (name, message, stack, cause) are non-enumerable, so spreading
 * an Error loses them. This explicitly copies them plus any additional
 * enumerable own properties (e.g. code, statusCode on custom errors).
 */
function serializeErrorWithSeen(
  err: Error,
  state: SerializationState,
  depth: number,
): Record<string, unknown> {
  const summary = databaseFailure(err);
  if (summary) return summary;
  const name = safeReadValue(() => {
    return err.name;
  });
  const message = safeReadValue(() => {
    return err.message;
  });
  const serialized: Record<string, unknown> = {
    name: typeof name === "string" ? name : "Error",
    message:
      typeof message === "string"
        ? serializeStringValue(message)
        : UNREADABLE_MARKER,
  };
  state.seen.add(err);
  const stack = safeReadValue(() => {
    return err.stack;
  });
  if (stack !== undefined) {
    setSerializedField(
      serialized,
      "stack",
      typeof stack === "string"
        ? serializeStringValue(stack)
        : serializeErrorValue(stack, state, depth + 1),
    );
  }
  const cause = safeReadValue(() => {
    return err.cause;
  });
  if (cause !== undefined) {
    setSerializedField(
      serialized,
      "cause",
      serializeErrorValue(cause, state, depth + 1),
    );
  }
  if (err instanceof AggregateError) {
    const errors = safeReadValue(() => {
      return err.errors;
    });
    if (errors !== undefined) {
      setSerializedField(
        serialized,
        "errors",
        serializeErrorValue(errors, state, depth + 1),
      );
    }
  }
  const result = safeOwnEnumerableEntries(err);
  if (!result) {
    serialized.__unreadable = true;
    return serialized;
  }
  for (const [key, value] of result.entries) {
    if (!hasOwnSerializedField(serialized, key)) {
      setSerializedField(
        serialized,
        key,
        serializeErrorValue(value, state, depth + 1),
      );
    }
  }
  if (result.truncated) {
    setSerializedField(serialized, "__truncated", true);
  }
  return serialized;
}

export function serializeError(err: unknown): Record<string, unknown> {
  const state: SerializationState = { seen: new WeakSet<object>(), nodes: 0 };
  if (err instanceof Error) {
    reserveSerializedNode(state);
    return serializeErrorWithSeen(err, state, 0);
  }
  return { value: serializeErrorValue(err, state, 0) };
}

function safeReadValue(read: () => unknown): unknown {
  try {
    return read();
  } catch {
    return UNREADABLE_MARKER;
  }
}

function safeOwnEnumerableEntries(value: object): BoundedEntries | null {
  const entries: [string, unknown][] = [];
  try {
    for (const key in value) {
      if (!Object.prototype.hasOwnProperty.call(value, key)) {
        continue;
      }
      if (!Object.prototype.propertyIsEnumerable.call(value, key)) {
        continue;
      }
      if (entries.length >= SERIALIZED_OBJECT_MAX_ENTRIES) {
        return { entries, truncated: true };
      }
      const child = safeReadValue(() => {
        return (value as Record<string, unknown>)[key];
      });
      entries.push([key, child]);
    }
  } catch {
    return null;
  }
  return { entries, truncated: false };
}

function safeString(value: unknown): string {
  const result = safeReadValue(() => {
    return String(value);
  });
  return typeof result === "string" ? result : UNREADABLE_MARKER;
}

function serializeStringValue(value: string): string {
  if (isQueryMessage(value)) return DATABASE_FAILURE;
  if (value.length <= SERIALIZED_STRING_MAX_LENGTH) {
    return value;
  }
  return `${value.slice(0, SERIALIZED_STRING_MAX_LENGTH - 3)}...`;
}

function serializeFunctionValue(value: { readonly name: string }): string {
  const name = safeReadValue(() => {
    return value.name;
  });
  return typeof name === "string" && name
    ? serializeStringValue(`[Function ${name}]`)
    : "[Function]";
}

function serializeNonObjectValue(value: unknown): unknown {
  if (typeof value === "string") {
    return serializeStringValue(value);
  }
  if (typeof value === "bigint" || typeof value === "symbol") {
    return serializeStringValue(safeString(value));
  }
  if (typeof value === "function") {
    return serializeFunctionValue(value);
  }
  return value;
}

function isObjectValue(value: unknown): value is object {
  return value !== null && typeof value === "object";
}

function serializeDateValue(value: Date): unknown {
  const time = safeReadValue(() => {
    return value.getTime();
  });
  if (typeof time !== "number" || Number.isNaN(time)) {
    return serializeStringValue(safeString(value));
  }
  const iso = safeReadValue(() => {
    return value.toISOString();
  });
  return typeof iso === "string" ? iso : UNREADABLE_MARKER;
}

function serializeArrayValue(
  value: readonly unknown[],
  state: SerializationState,
  depth: number,
): unknown {
  const result = safeOwnEnumerableEntries(value);
  if (!result) {
    return UNREADABLE_MARKER;
  }
  const items = result.entries.map((item) => {
    const [, child] = item;
    return serializeErrorValue(child, state, depth + 1);
  });
  if (result.truncated) {
    items.push(TRUNCATED_MARKER);
  }
  return items;
}

function serializePlainObjectValue(
  value: object,
  state: SerializationState,
  depth: number,
): unknown {
  const result = safeOwnEnumerableEntries(value);
  if (!result) {
    return UNREADABLE_MARKER;
  }
  const serialized: Record<string, unknown> = {};
  for (const [key, child] of result.entries) {
    setSerializedField(
      serialized,
      key,
      serializeErrorValue(child, state, depth + 1),
    );
  }
  if (result.truncated) {
    setSerializedField(serialized, "__truncated", true);
  }
  return serialized;
}

function reserveSerializedNode(state: SerializationState): boolean {
  if (state.nodes >= SERIALIZED_VALUE_MAX_NODES) {
    return false;
  }
  state.nodes += 1;
  return true;
}

function serializeErrorValue(
  value: unknown,
  state: SerializationState,
  depth: number,
): unknown {
  if (!reserveSerializedNode(state)) {
    return TRUNCATED_MARKER;
  }
  if (!isObjectValue(value)) {
    return serializeNonObjectValue(value);
  }
  if (state.seen.has(value)) {
    return CIRCULAR_MARKER;
  }
  if (depth > SERIALIZED_VALUE_MAX_DEPTH) {
    return TRUNCATED_MARKER;
  }
  if (value instanceof Error) {
    return serializeErrorWithSeen(value, state, depth);
  }
  const summary = databaseFailure(value);
  if (summary) return summary;
  if (value instanceof Date) {
    return serializeDateValue(value);
  }
  if (value instanceof RegExp) {
    return serializeStringValue(safeString(value));
  }

  state.seen.add(value);
  if (Array.isArray(value)) {
    return serializeArrayValue(value, state, depth);
  }
  return serializePlainObjectValue(value, state, depth);
}

interface NestedErrorScanState {
  readonly ancestors: WeakSet<object>;
  readonly forMessage?: boolean;
  nodes: number;
}

function safeIsError(value: unknown): value is Error {
  try {
    return value instanceof Error;
  } catch {
    return false;
  }
}

function safeIsArray(value: unknown): value is readonly unknown[] {
  try {
    return Array.isArray(value);
  } catch {
    return false;
  }
}

function safeOwnKeys(value: object): readonly string[] | null {
  try {
    return Object.keys(value);
  } catch {
    return null;
  }
}

function isPlainRecord(value: object): value is Record<string, unknown> {
  try {
    const proto: unknown = Object.getPrototypeOf(value);
    return proto === Object.prototype || proto === null;
  } catch {
    return false;
  }
}

function serializeNestedErrorsInArray(
  value: readonly unknown[],
  state: NestedErrorScanState,
  depth: number,
): readonly unknown[] {
  const length = safeReadValue(() => {
    return value.length;
  });
  if (typeof length !== "number") {
    return value;
  }
  const items: unknown[] = [];
  let changed = false;
  for (let index = 0; index < length; index += 1) {
    const child = safeReadValue(() => {
      return value[index];
    });
    const serialized = serializeNestedErrors(child, state, depth + 1);
    if (!Object.is(serialized, child)) {
      changed = true;
    }
    items.push(serialized);
  }
  return changed ? items : value;
}

function serializeNestedErrorsInRecord(
  value: Record<string, unknown>,
  state: NestedErrorScanState,
  depth: number,
): Record<string, unknown> {
  const keys = safeOwnKeys(value);
  if (!keys) {
    return value;
  }
  const entries: [string, unknown][] = [];
  let changed = false;
  for (const key of keys) {
    const child = safeReadValue(() => {
      return value[key];
    });
    const serialized = serializeNestedErrors(child, state, depth + 1);
    if (!Object.is(serialized, child)) {
      changed = true;
    }
    entries.push([key, serialized]);
  }
  if (!changed) {
    return value;
  }
  const copy: Record<string, unknown> = {};
  for (const [key, serialized] of entries) {
    setSerializedField(copy, key, serialized);
  }
  return copy;
}

function serializeNestedErrors(
  value: unknown,
  state: NestedErrorScanState,
  depth: number,
): unknown {
  if (isQueryMessage(value)) return DATABASE_FAILURE;
  if (safeIsError(value)) {
    if (state.forMessage) {
      return databaseFailure(value) ? DATABASE_FAILURE : safeString(value);
    }
    return serializeError(value);
  }
  if (!isObjectValue(value)) return value;
  // Returning an unvisited subtree would expose its original error objects.
  if (state.ancestors.has(value)) return CIRCULAR_MARKER;
  if (
    depth >= SERIALIZED_VALUE_MAX_DEPTH ||
    state.nodes >= SERIALIZED_VALUE_MAX_NODES
  ) {
    return TRUNCATED_MARKER;
  }
  state.nodes += 1;
  if (safeIsArray(value)) {
    state.ancestors.add(value);
    const result = serializeNestedErrorsInArray(value, state, depth);
    state.ancestors.delete(value);
    return result;
  }
  if (isPlainRecord(value)) {
    const summary = databaseFailure(value);
    if (summary) return summary;
    state.ancestors.add(value);
    const result = serializeNestedErrorsInRecord(value, state, depth);
    state.ancestors.delete(value);
    return result;
  }
  return value;
}

export function serializeLogValue(value: unknown): unknown {
  return serializeNestedErrors(
    value,
    { ancestors: new WeakSet<object>(), nodes: 0 },
    0,
  );
}

/**
 * Extract structured fields from log arguments.
 * If second argument is an object, use it as fields with nested Error values
 * explicitly serialized (preserving non-enumerable name/message/stack/cause
 * and AggregateError.errors) without mutating the caller's object.
 * If second argument is an Error, wrap it under `error`.
 * Otherwise, wrap remaining arguments in an 'args' field.
 */
export function extractFields(args: unknown[]): Record<string, unknown> {
  if (args.length <= 1) {
    if (args.length === 1 && safeIsError(args[0])) {
      return { error: serializeError(args[0]) };
    }
    return {};
  }
  const fields = args.slice(1);
  if (
    fields.length === 1 &&
    typeof fields[0] === "object" &&
    fields[0] !== null &&
    !safeIsArray(fields[0])
  ) {
    const value = fields[0];
    if (safeIsError(value)) {
      return { error: serializeError(value) };
    }
    return serializeLogValue(value) as Record<string, unknown>;
  }
  return {
    args: serializeLogValue(fields),
  };
}
