import {
  array,
  enum as zEnum,
  json,
  literal,
  object,
  record,
  strictObject,
  string,
  type infer as Infer,
} from "zod";

const selectionSchema = strictObject({
  label: string().trim().min(1).max(200),
  context: record(string(), json()).optional(),
  items: array(
    strictObject({
      id: string().min(1).max(200),
      label: string().trim().min(1).max(200),
      data: record(string(), json()),
    }),
  )
    .min(1)
    .max(100)
    .refine((items) => {
      return (
        new Set(
          items.map((item) => {
            return item.id;
          }),
        ).size === items.length
      );
    }),
});

const requestSchema = strictObject({
  type: literal("okou:artifact-context:add"),
  version: literal(1),
  requestId: string().min(1).max(128),
  interaction: literal("checkbox"),
  selection: selectionSchema,
});

const envelopeSchema = object({
  type: zEnum(["okou:artifact-context:hello", "okou:artifact-context:add"]),
  version: literal(1),
  requestId: string().min(1).max(128).optional(),
});

export type ArtifactCheckboxSelection = Infer<typeof selectionSchema>;

/** Bound traversal before JSON serialization or Zod recursion. Structured-cloned
 * input can contain cycles, BigInts, non-finite numbers or excessive nesting. */
function isBoundedJson(data: unknown): boolean {
  let remaining = 32_768;
  const visit = (value: unknown, depth: number): boolean => {
    remaining--;
    if (remaining < 0 || depth > 32) {
      return false;
    }
    if (typeof value === "string") {
      remaining -= value.length;
      return remaining >= 0;
    }
    if (value === null || typeof value === "boolean") {
      return true;
    }
    if (typeof value === "number") {
      return Number.isFinite(value);
    }
    if (typeof value !== "object") {
      return false;
    }
    if (Array.isArray(value)) {
      return (
        value.length <= remaining &&
        value.every((item: unknown) => {
          return visit(item, depth + 1);
        })
      );
    }
    if (
      Object.getPrototypeOf(value) !== Object.prototype &&
      Object.getPrototypeOf(value) !== null
    ) {
      return false;
    }
    return Object.entries(value as Record<string, unknown>).every(
      ([key, item]) => {
        remaining -= key.length;
        return visit(item, depth + 1);
      },
    );
  };
  return visit(data, 0);
}

function readSelection(data: unknown): ArtifactCheckboxSelection | null {
  if (!isBoundedJson(data) || JSON.stringify(data).length > 32_768) {
    return null;
  }
  const request = requestSchema.safeParse(data);
  return request.success ? request.data.selection : null;
}

/** Opt-in bridge for the exact mounted HTML preview, never a global inbox. */
export function bindArtifactCheckboxContext(
  frame: HTMLIFrameElement,
  accept: (selection: ArtifactCheckboxSelection) => void,
): () => void {
  const url = new URL(frame.src);
  if (url.protocol !== "https:" && url.protocol !== "http:") {
    return () => {};
  }
  const origin = url.origin;
  const advertise = () => {
    frame.contentWindow?.postMessage(
      { type: "okou:artifact-context:ready", version: 1 },
      origin,
    );
  };
  const receive = (event: MessageEvent<unknown>) => {
    if (
      !frame.isConnected ||
      !event.source ||
      event.source !== frame.contentWindow ||
      event.origin !== origin
    ) {
      return;
    }
    const envelope = envelopeSchema.safeParse(event.data);
    if (!envelope.success) {
      return;
    }
    if (envelope.data.type === "okou:artifact-context:hello") {
      advertise();
      return;
    }
    if (!envelope.data.requestId) {
      return;
    }
    const selection = readSelection(event.data);
    if (selection) {
      accept(selection);
    }
    frame.contentWindow?.postMessage(
      {
        type: "okou:artifact-context:result",
        version: 1,
        requestId: envelope.data.requestId,
        accepted: selection !== null,
      },
      origin,
    );
  };
  window.addEventListener("message", receive);
  frame.addEventListener("load", advertise);
  // Metadata or the feature flag can resolve after the child has sent hello.
  advertise();
  return () => {
    window.removeEventListener("message", receive);
    frame.removeEventListener("load", advertise);
  };
}
