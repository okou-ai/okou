import type { MailRecipientDomainIssue } from "@okouai/api-contracts/validators/mail";
import { queryHostedDomainDns } from "../external/hosted-domain-dns";
import { joinAll, settle } from "../utils";
import type { MailDetails } from "./mail-details";

const CONCURRENT_DOMAINS = 4;
const LOOKUP_TIMEOUT_MS = 4000;

async function checkDomain(
  domain: string,
  lookupSignal: AbortSignal,
  signal: AbortSignal,
): Promise<MailRecipientDomainIssue["reason"] | null> {
  if (lookupSignal.aborted) {
    signal.throwIfAborted();
    return "unavailable";
  }
  const mx = await settle(
    queryHostedDomainDns(domain, "MX", lookupSignal),
    signal,
  );
  if (!mx.ok) {
    return "unavailable";
  }
  if (mx.value.Status === 3) {
    return "nonexistent";
  }
  const exchanges =
    mx.value.Answer?.filter((record) => {
      return record.type === 15;
    }) ?? [];
  if (exchanges.length > 0) {
    return exchanges.every((record) => {
      return /^0\s+\.$/u.test(record.data.trim());
    })
      ? "no_mail"
      : null;
  }

  // SMTP uses an implicit MX when the domain has an address but no MX record.
  const addresses = await joinAll([
    settle(queryHostedDomainDns(domain, "A", lookupSignal), signal),
    settle(queryHostedDomainDns(domain, "AAAA", lookupSignal), signal),
  ]);
  if (
    addresses.some((query) => {
      return (
        query.ok &&
        query.value.Status === 0 &&
        query.value.Answer?.some((record) => {
          return record.type === 1 || record.type === 28;
        })
      );
    })
  ) {
    return null;
  }
  return addresses.every((query) => {
    return query.ok;
  })
    ? "no_mail"
    : "unavailable";
}

export interface MailRecipientDomainRejection {
  readonly kind: "recipient_domains";
  readonly issues: MailRecipientDomainIssue[];
}

export async function checkRecipientDomains(
  recipients: Pick<MailDetails, "to" | "cc" | "bcc">,
  enabled: boolean,
  signal: AbortSignal,
): Promise<MailRecipientDomainRejection | null> {
  if (!enabled) {
    return null;
  }
  const addresses = [...recipients.to, ...recipients.cc, ...recipients.bcc];
  const domains = [
    ...new Set(
      addresses.map((address) => {
        return address.slice(address.lastIndexOf("@") + 1).toLowerCase();
      }),
    ),
  ];
  const issues: MailRecipientDomainIssue[] = [];
  const lookupSignal = AbortSignal.any([
    signal,
    AbortSignal.timeout(LOOKUP_TIMEOUT_MS),
  ]);
  for (let start = 0; start < domains.length; start += CONCURRENT_DOMAINS) {
    signal.throwIfAborted();
    const group = domains.slice(start, start + CONCURRENT_DOMAINS);
    const results = await joinAll(
      group.map(async (domain) => {
        const reason = await checkDomain(domain, lookupSignal, signal);
        return reason ? { domain, reason } : null;
      }),
    );
    for (const result of results) {
      if (result) {
        issues.push(result);
      }
    }
  }
  signal.throwIfAborted();
  return issues.length ? { kind: "recipient_domains", issues } : null;
}
