import type {
  MailBounce,
  MailBounceReason,
} from "@okouai/api-contracts/contracts/mail";

const MINUTE_MS = 60_000;
const HOUR_MS = 60 * MINUTE_MS;

/**
 * Offsets after sending at which the sent thread is read for bounces. Most
 * bounces arrive within a minute; nothing is checked after 24 hours.
 */
const MAIL_BOUNCE_CHECK_OFFSETS_MS = [
  MINUTE_MS,
  10 * MINUTE_MS,
  HOUR_MS,
  6 * HOUR_MS,
  24 * HOUR_MS,
] as const;

/** The first scheduled check after `after`, or null when none remains. */
export function nextMailBounceCheckAt(sentAt: Date, after: Date): Date | null {
  for (const offset of MAIL_BOUNCE_CHECK_OFFSETS_MS) {
    const checkAt = sentAt.getTime() + offset;
    if (checkAt > after.getTime()) {
      return new Date(checkAt);
    }
  }
  return null;
}

/** True for an RFC 3464 delivery status notification. */
export function isDeliveryStatusReport(contentType: string | undefined) {
  return (
    contentType !== undefined &&
    /^\s*multipart\/report\s*;[\s\S]*\breport-type\s*=\s*"?(?:global-)?delivery-status"?/iu.test(
      contentType,
    )
  );
}

interface DeliveryStatusFailure {
  /** Original-Recipient first, then Final-Recipient. */
  readonly recipients: readonly string[];
  readonly reason: MailBounceReason;
}

function deliveryStatusFields(block: string): ReadonlyMap<string, string> {
  const fields = new Map<string, string>();
  let lastName: string | null = null;
  for (const line of block.split("\n")) {
    if (/^[ \t]/u.test(line) && lastName) {
      fields.set(lastName, `${fields.get(lastName) ?? ""} ${line.trim()}`);
      continue;
    }
    const separator = line.indexOf(":");
    if (separator <= 0) {
      lastName = null;
      continue;
    }
    const name = line.slice(0, separator).trim().toLowerCase();
    lastName = fields.has(name) ? null : name;
    if (lastName) {
      fields.set(name, line.slice(separator + 1).trim());
    }
  }
  return fields;
}

/** `rfc822; Name <user@example.com>` -> `user@example.com`. */
function recipientAddress(value: string | undefined): string | null {
  if (!value) {
    return null;
  }
  const separator = value.indexOf(";");
  const raw = (separator !== -1 ? value.slice(separator + 1) : value).trim();
  const address = (raw.match(/<([^>]+)>/u)?.[1] ?? raw).trim();
  return address.includes("@") ? address : null;
}

function reasonForStatusCode(code: string): MailBounceReason | null {
  if (code === "5.1.1") {
    return "address_not_found";
  }
  if (code === "5.1.2" || code === "5.4.4") {
    return "domain_not_found";
  }
  if (code === "5.2.2") {
    return "mailbox_full";
  }
  if (code === "5.4.5") {
    return "sending_limit";
  }
  if (code.startsWith("5.7.")) {
    return "rejected";
  }
  return null;
}

/**
 * Maps the DSN Status code, falling back to an enhanced code inside the
 * Diagnostic-Code when the Status is generic (for example `5.0.0`).
 */
function bounceReason(
  status: string | undefined,
  diagnostic: string | undefined,
): MailBounceReason {
  for (const value of [status, diagnostic]) {
    const code = value?.match(/\b[245]\.\d{1,3}\.\d{1,3}\b/u)?.[0];
    const reason = code ? reasonForStatusCode(code) : null;
    if (reason) {
      return reason;
    }
  }
  return "undeliverable";
}

/**
 * Reads the per-recipient blocks of a `message/delivery-status` body. Only
 * `Action: failed` recipients are returned; delayed deliveries change nothing.
 */
export function failedDeliveryStatusRecipients(
  body: string,
): DeliveryStatusFailure[] {
  return body
    .replace(/\r\n?/gu, "\n")
    .split(/\n[ \t]*\n/u)
    .flatMap((block): DeliveryStatusFailure[] => {
      const fields = deliveryStatusFields(block);
      if (!fields.get("action")?.toLowerCase().startsWith("failed")) {
        return [];
      }
      const recipients = [
        recipientAddress(fields.get("original-recipient")),
        recipientAddress(fields.get("final-recipient")),
      ].filter((address): address is string => {
        return address !== null;
      });
      if (recipients.length === 0) {
        return [];
      }
      return [
        {
          recipients,
          reason: bounceReason(
            fields.get("status"),
            fields.get("diagnostic-code"),
          ),
        },
      ];
    });
}

/** True once every recipient of the sent email has a recorded bounce. */
export function everyRecipientBounced(
  recipients: readonly string[],
  bounces: readonly MailBounce[],
): boolean {
  const bounced = new Set(
    bounces.map((bounce) => {
      return bounce.recipient.toLowerCase();
    }),
  );
  return (
    recipients.length > 0 &&
    recipients.every((recipient) => {
      return bounced.has(recipient.toLowerCase());
    })
  );
}

/** Appends recipients not recorded yet; null when nothing is new. */
export function mergeMailBounces(
  existing: readonly MailBounce[],
  found: readonly MailBounce[],
): MailBounce[] | null {
  const recorded = new Set(
    existing.map((bounce) => {
      return bounce.recipient.toLowerCase();
    }),
  );
  const added: MailBounce[] = [];
  for (const bounce of found) {
    const key = bounce.recipient.toLowerCase();
    if (!recorded.has(key)) {
      recorded.add(key);
      added.push(bounce);
    }
  }
  return added.length > 0 ? [...existing, ...added] : null;
}
