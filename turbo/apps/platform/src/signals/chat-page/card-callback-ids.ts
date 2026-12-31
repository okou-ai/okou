import { md5 } from "@noble/hashes/legacy.js";
import { bytesToHex } from "@noble/hashes/utils.js";

// Java UUID.nameUUIDFromBytes, for compatibility with existing Android
// receipts only. These IDs never authorize a grant or establish ownership.
function nameUuid(value: string): string {
  const bytes = md5(new TextEncoder().encode(value));
  bytes[6] = (bytes[6] & 0x0f) | 0x30;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = bytesToHex(bytes);
  return [
    hex.slice(0, 8),
    hex.slice(8, 12),
    hex.slice(12, 16),
    hex.slice(16, 20),
    hex.slice(20),
  ].join("-");
}

/** Match Android's per-message, per-fence identity across streaming and replay. */
export function optionsRequestId(
  threadId: string,
  eventId: string,
  index: number,
  json: string,
): string {
  return nameUuid(
    [
      "chat-options",
      threadId.toLowerCase(),
      eventId + "/0",
      index,
      json.trim(),
    ].join("\u0000"),
  );
}
