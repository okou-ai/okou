// Only intentional, user-facing diagnostics may leave the extension.
export class ActionError extends Error {}
export function check(
  condition,
  reason = "Invalid arguments. Check capabilities.get.",
) {
  if (!condition) throw new ActionError(reason);
}
export function text(value, max = 256) {
  check(typeof value === "string" && value.length > 0 && value.length <= max);
  return value;
}
export function integer(value, max, min = 0) {
  check(Number.isSafeInteger(value) && value >= min && value <= max);
  return value;
}
export function list(value, max = 16) {
  check(Array.isArray(value) && value.length > 0 && value.length <= max);
  check(new Set(value).size === value.length);
  return value;
}

export function webOrigin(url) {
  if (!URL.canParse(url)) return null;
  const parsed = new URL(url);
  if (
    ["http:", "https:"].includes(parsed.protocol) &&
    !parsed.username &&
    !parsed.password
  ) {
    return parsed.origin;
  }
  return null;
}

export function safeName(name) {
  return (name ?? "")
    .replace(/[\x00-\x1f\x7f\u202a-\u202e\u2066-\u2069]/g, "")
    .slice(0, 180);
}

// A hidden Chrome window can acknowledge input without delivering it.
// Ask the compositor for one frame before the final target check. Discard
// the pixel locally. Never retry the actual click or key.
export async function renderInputFrame(send) {
  await send("Page.captureScreenshot", {
    format: "png",
    clip: { x: 0, y: 0, width: 1, height: 1, scale: 1 },
  });
}

export function bytesToBase64(bytes) {
  let ascii = "";
  for (let i = 0; i < bytes.length; i += 8192) {
    ascii += String.fromCharCode(...bytes.subarray(i, i + 8192));
  }
  return btoa(ascii);
}
export function decode(data) {
  return Uint8Array.from(atob(data), (ch) => ch.charCodeAt(0));
}

export const maxFile = 32 * 1024 * 1024;

// References are opaque, short-lived, and local to one signed run on this port.
// In particular, a history or bookmark URL never needs to traverse the tunnel.
export function newScope() {
  const refs = new Map();
  return {
    audit: [],
    clipboard: "",
    lastUse: Date.now(),
    save(kind, value) {
      if (refs.size >= 2048) refs.delete(refs.keys().next().value);
      const id = crypto.randomUUID();
      refs.set(id, { kind, value, until: Date.now() + 600000 });
      return id;
    },
    get(kind, id, consume = false) {
      const item = refs.get(id);
      check(
        item?.kind === kind && item.until > Date.now(),
        "Reference expired. List the items again.",
      );
      if (consume) refs.delete(id);
      return item.value;
    },
  };
}
