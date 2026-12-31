import {
  fetchHostedDomainJson,
  HostedDomainDependencyError,
} from "./hosted-domain-request";
import { joinAll } from "../utils";
import { hostedSiteApexHostname } from "../../lib/hosted-site-hostname";
import { array, number, object, string, type infer as zInfer } from "zod";
import type {
  hostedDomainRecordCheckSchema,
  hostedDomainCheckSchema,
} from "@okouai/api-contracts/contracts/hosted-site-domains";

type DnsCheck = zInfer<typeof hostedDomainCheckSchema> & {
  observedValues: string[];
};
const answerSchema = object({
  Status: number(),
  Answer: array(
    object({ name: string(), type: number(), data: string() }),
  ).optional(),
});
export async function queryHostedDomainDns(
  name: string,
  type: string,
  signal: AbortSignal,
) {
  const url = new URL("https://cloudflare-dns.com/dns-query");
  url.search = new URLSearchParams({ name, type }).toString();
  const result = answerSchema.parse(
    await fetchHostedDomainJson(
      "dns",
      url,
      { headers: { Accept: "application/dns-json" } },
      signal,
    ),
  );
  if (result.Status !== 0 && result.Status !== 3) {
    throw new HostedDomainDependencyError("dns");
  }
  return result;
}
const normalize = (hostname: string) => {
  return hostname.toLowerCase().replace(/\.$/u, "");
};
export async function verifyDomainOwnership(
  hostname: string,
  challenge: string,
  signal: AbortSignal,
): Promise<DnsCheck> {
  const name = `_okou-challenge.${hostname}`;
  const result = await queryHostedDomainDns(name, "TXT", signal);
  const observedValues = (result.Answer ?? [])
    .filter((answer) => {
      return answer.type === 16 && normalize(answer.name) === name;
    })
    .map((answer) => {
      return hostedDomainTxtValues(answer.data);
    });
  return observedValues.includes(`okou-verification=${challenge}`)
    ? { observedValues, status: "passed", message: "Ownership verified" }
    : {
        observedValues,
        status: "failed",
        message:
          result.Status === 3
            ? "The TXT record was not found (NXDOMAIN). Add it and click Verify again."
            : "The TXT record does not match. Update it and click Verify again.",
      };
}
async function addressesFor(hostname: string, signal: AbortSignal) {
  const [a, aaaa] = await joinAll([
    queryHostedDomainDns(hostname, "A", signal),
    queryHostedDomainDns(hostname, "AAAA", signal),
  ]);
  if (a.Status !== 0 || aaaa.Status !== 0) {
    return [];
  }
  const addresses = [...(a.Answer ?? []), ...(aaaa.Answer ?? [])]
    .filter((answer) => {
      return (
        (answer.type === 1 || answer.type === 28) &&
        normalize(answer.name) === normalize(hostname)
      );
    })
    .map((answer) => {
      return answer.data.toLowerCase();
    });
  return [...new Set(addresses)].sort();
}

async function verifyApexRouting(
  hostname: string,
  target: string,
  apexAddresses: readonly string[],
  signal: AbortSignal,
): Promise<DnsCheck> {
  const [observedValues, expected] = await joinAll([
    addressesFor(hostname, signal),
    apexAddresses.length ? apexAddresses : addressesFor(target, signal),
  ]);
  // Allocated addresses are an allowlist. Flattening needs the entire current
  // target set, including IPv6. Shared addresses alone never activate a site.
  const matches =
    observedValues.length > 0 &&
    (apexAddresses.length > 0 || observedValues.length === expected.length) &&
    observedValues.every((address) => {
      return expected.includes(address);
    });
  return {
    observedValues,
    status: matches ? "passed" : "pending",
    message: matches
      ? "DNS connection verified"
      : "The root domain does not resolve to the expected addresses. Check its DNS records and click Verify again.",
  };
}

export async function verifyDomainRouting(
  hostname: string,
  target: string,
  apexAddresses: readonly string[],
  signal: AbortSignal,
): Promise<DnsCheck> {
  const seen = new Set<string>();
  let current = hostname;
  let observedValues: string[] = [];
  for (let depth = 0; depth < 8; depth++) {
    if (seen.has(current)) {
      return {
        observedValues,
        status: "failed",
        message: "Your DNS records contain a CNAME loop",
      };
    }
    seen.add(current);
    const result = await queryHostedDomainDns(current, "CNAME", signal);
    const cnames = (result.Answer ?? [])
      .filter((answer) => {
        return answer.type === 5 && normalize(answer.name) === current;
      })
      .map((answer) => {
        return normalize(answer.data);
      });
    if (depth === 0) {
      observedValues = cnames;
    }
    if (cnames.length > 1) {
      return {
        observedValues,
        status: "failed",
        message: "Remove conflicting CNAME records and click Verify again.",
      };
    }
    const cname = cnames[0];
    if (!cname) {
      // Only NODATA at the apex itself can represent flattening. Never
      // accept a different visible CNAME just because it shares CDN IPs.
      if (
        depth === 0 &&
        result.Status === 0 &&
        hostedSiteApexHostname(hostname)
      ) {
        return verifyApexRouting(hostname, target, apexAddresses, signal);
      }
      break;
    }
    current = cname;
    if (current === normalize(target)) {
      return {
        observedValues,
        status: "passed",
        message: "DNS connection verified",
      };
    }
  }
  return {
    observedValues,
    status: "pending",
    message:
      "Point your domain to the provided CNAME target. For a root domain, use supported flattening or the allocated Apex Proxying addresses.",
  };
}

/** TXT chunks in one RR are concatenated; separate RRs remain separate values. */
export function hostedDomainTxtValues(data: string): string {
  return Array.from(data.matchAll(/"((?:[^"\\]|\\.)*)"/gu), (match) => {
    return JSON.parse(`"${match[1]}"`) as string;
  }).join("");
}

export async function verifyHostedDomainRecord(
  record: {
    readonly type: "TXT" | "CNAME" | "A" | "AAAA";
    readonly name: string;
    readonly value: string;
  },
  checkedAt: string,
  signal: AbortSignal,
): Promise<zInfer<typeof hostedDomainRecordCheckSchema>> {
  const result = await queryHostedDomainDns(record.name, record.type, signal);
  const type = { TXT: 16, CNAME: 5, A: 1, AAAA: 28 }[record.type];
  const values = (result.Answer ?? [])
    .filter((answer) => {
      return (
        answer.type === type &&
        normalize(answer.name) === normalize(record.name)
      );
    })
    .map((answer) => {
      return record.type === "TXT"
        ? hostedDomainTxtValues(answer.data)
        : normalize(answer.data);
    });
  const expected =
    record.type === "TXT" ? record.value : normalize(record.value);
  const matched = values.includes(expected);
  return {
    ...record,
    checkedAt,
    observedValues: values,
    status: matched ? "passed" : "pending",
    message: matched
      ? "Record matches"
      : values.length
        ? "The record value does not match. Update it at your DNS provider, then click Verify."
        : "Record not found yet. Add it at your DNS provider, allow DNS to update, then click Verify.",
  };
}
