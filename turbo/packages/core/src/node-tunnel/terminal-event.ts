import {
  int,
  gte,
  lte,
  object,
  record,
  boolean,
  array,
  regex,
  string,
  looseObject,
} from "zod/mini";

// The wire format accepts RFC 9562 UUIDs including Nil and Max. Keep the
// pattern static because this schema also ships in the embedded iOS client.
const terminalId = string().check(
  regex(
    /^(?:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}|00000000-0000-0000-0000-000000000000|ffffffff-ffff-ffff-ffff-ffffffffffff)$/u,
  ),
);
const size = {
  cols: int().check(gte(2), lte(400)),
  rows: int().check(gte(2), lte(160)),
};
const envelope = object({ type: string() });
const list = looseObject({ ids: array(terminalId) });
const titlesById = record(terminalId, string());
const snapshot = object({ id: terminalId, ...size });
const dimensions = object(size);
const output = object({ data: string() });
const control = object({ control: boolean() });
const ended = object({ id: terminalId });

/** Validate only the selected frame shape. Zod's general union and optional
 * schemas also construct regular expressions dynamically for string matching. */
export function parseTerminalEvent(value: unknown) {
  const { type } = envelope.parse(value);
  switch (type) {
    case "list": {
      const { ids, titles, watch } = list.parse(value);
      return {
        type,
        ids,
        ...(watch === undefined ? {} : { watch: boolean().parse(watch) }),
        ...(titles === undefined ? {} : { titles: titlesById.parse(titles) }),
      } as const;
    }
    case "snapshot":
      return { type, ...snapshot.parse(value) } as const;
    case "size":
      return { type, ...dimensions.parse(value) } as const;
    case "output":
      return { type, ...output.parse(value) } as const;
    case "control":
      return { type, ...control.parse(value) } as const;
    case "ended":
      return { type, ...ended.parse(value) } as const;
    case "detached":
    case "unavailable":
      return { type } as const;
    default:
      throw new Error("Unknown terminal event");
  }
}
