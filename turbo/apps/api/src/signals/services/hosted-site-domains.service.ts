import {
  HOSTED_DOMAIN_PROBE_HEADER,
  type HostedDomainVerification,
  type hostedDomainSettingsSchema,
} from "@okouai/api-contracts/contracts/hosted-site-domains";
import { ZodError, type infer as zInfer } from "zod";
import {
  fetchHostedDomainJson,
  HostedDomainDependencyError,
} from "../external/hosted-domain-request";
import { settle, settleIncludingAbort } from "../utils";
import { availableForSite$ } from "./hosted-site-url-availability.service";
import { isDeepStrictEqual } from "node:util";
import { backgroundJobs } from "@okouai/db/schema/background-job";
import { publishMemberSignal$ } from "../external/realtime";
import { randomBytes, randomUUID } from "node:crypto";
import { command } from "ccstate";
import { and, eq, exists, isNotNull, isNull, sql } from "drizzle-orm";
import { orgTierSchema } from "@okouai/api-contracts/contracts/orgs";
import {
  hostedSiteDomains,
  hostedSiteDomainSettings,
} from "@okouai/db/schema/hosted-site-domain";
import { hostedSites, hostedDeployments } from "@okouai/db/runtime/hosted-site";
import { hostedSiteBrowserSessions } from "@okouai/db/schema/hosted-site-browser-session";
import { env } from "../../lib/env";
import { now, nowDate } from "../../lib/time";
import { hostedLinkOrigin } from "../../lib/link-layout";
import {
  normalizeHostedSiteHostname,
  hostedSiteApexHostname,
} from "../../lib/hosted-site-hostname";
import { isUniqueViolation } from "../../lib/pg-errors";
import { db$, writeDb$ } from "../external/db";
import {
  verifyDomainOwnership,
  verifyHostedDomainRecord,
  verifyDomainRouting,
} from "../external/hosted-domain-dns";
import {
  createHostedDomain,
  deleteHostedDomain,
  findHostedDomain,
  readHostedDomain,
  refreshHostedDomainValidation,
  hostedDomainIngressConfigured,
} from "../external/hosted-domain-provider";
import { loadOrgPlanCapabilities$ } from "./org-plan-entitlement-read.service";
import { ORG_PLAN_ENTITLEMENT_TIER_VALUES } from "./org-plan-entitlement-tier-values";
import { discoverHostedDomainSetup } from "../external/hosted-domain-setup";

interface Owner {
  readonly orgId: string;
  readonly userId: string;
}
type SiteArgs = Owner & { readonly siteId: string };
type DomainArgs = SiteArgs & {
  readonly domainId: string;
  readonly expectedRevision: string;
};
type Domain = typeof hostedSiteDomains.$inferSelect;
export class HostedDomainError extends Error {
  constructor(
    readonly status: 400 | 402 | 403 | 404 | 409 | 503,
    readonly code: string,
    message: string,
  ) {
    super(message);
  }
}
const domainInUseError = () => {
  return new HostedDomainError(
    409,
    "DOMAIN_IN_USE",
    "This domain is already connected to another website",
  );
};
const revisionConflictError = (
  message = "The domain changed. Reload and try again.",
) => {
  return new HostedDomainError(409, "REVISION_CONFLICT", message);
};
const siteNotFoundError = () => {
  return new HostedDomainError(404, "NOT_FOUND", "Published website not found");
};
function hostedDomainReady(
  domain: Pick<
    Domain,
    "verifiedAt" | "revokedAt" | "releasedAt" | "verification"
  >,
) {
  return (
    domain.verifiedAt !== null &&
    domain.revokedAt === null &&
    domain.releasedAt === null &&
    domain.verification?.eligibleForSelection === true
  );
}
export const customDomainsAllowed$ = command(
  async ({ set }, orgId: string, signal: AbortSignal) => {
    const capabilities = await set(loadOrgPlanCapabilities$, orgId, signal);
    signal.throwIfAborted();
    const tier = orgTierSchema.safeParse(capabilities?.planKey);
    return (
      capabilities?.status === "active" &&
      tier.success &&
      ORG_PLAN_ENTITLEMENT_TIER_VALUES[tier.data].hostedSiteCustomDomainsAllowed
    );
  },
);
const requireCapability$ = command(
  async ({ set }, args: Owner, signal: AbortSignal) => {
    if (!(await set(customDomainsAllowed$, args.orgId, signal))) {
      throw new HostedDomainError(
        402,
        "PAID_PLAN_REQUIRED",
        "Subscribe to connect and use custom domains",
      );
    }
  },
);
const ownedSite$ = command(
  async ({ get }, args: SiteArgs, signal: AbortSignal) => {
    const [site] = await get(db$)
      .select()
      .from(hostedSites)
      .where(
        and(
          eq(hostedSites.id, args.siteId),
          eq(hostedSites.orgId, args.orgId),
          eq(hostedSites.userId, args.userId),
          eq(hostedSites.linkLayoutSegment, "okou"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!site) {
      throw siteNotFoundError();
    }
    return site;
  },
);
const ownedDomain$ = command(
  async ({ get }, args: DomainArgs, signal: AbortSignal) => {
    const [domain] = await get(db$)
      .select()
      .from(hostedSiteDomains)
      .where(
        and(
          eq(hostedSiteDomains.siteId, args.siteId),
          eq(hostedSiteDomains.id, args.domainId),
          eq(hostedSiteDomains.revision, args.expectedRevision),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!domain) {
      throw revisionConflictError();
    }
    return domain;
  },
);
function target() {
  const hostname = env("HOSTED_SITE_CUSTOM_DOMAIN_TARGET");
  if (!hostname) {
    throw new HostedDomainError(
      503,
      "NOT_CONFIGURED",
      "Custom domain DNS target is not configured",
    );
  }
  return hostname;
}
const ensureSettings$ = command(
  async ({ set }, siteId: string, signal: AbortSignal) => {
    await set(writeDb$)
      .insert(hostedSiteDomainSettings)
      .values({ siteId, revision: siteId })
      .onConflictDoNothing();
    signal.throwIfAborted();
  },
);
function apexAddresses(): readonly string[] {
  return (
    env("HOSTED_SITE_CUSTOM_DOMAIN_APEX_ADDRESSES")
      ?.split(",")
      .map((value) => {
        return value.trim();
      })
      .filter(Boolean) ?? []
  );
}

function isProviderNotFoundError(error: unknown): boolean {
  return (
    error instanceof HostedDomainDependencyError &&
    error.dependency === "provider" &&
    error.status === 404
  );
}

function freshDomainChallenge() {
  return {
    challenge: randomBytes(32).toString("hex"),
    challengeExpiresAt: new Date(nowDate().getTime() + 7 * 24 * 60 * 60 * 1000),
  };
}

const requireManageableSite$ = command(
  async (
    { get, set },
    args: SiteArgs & { readonly requireCapability?: boolean },
    signal: AbortSignal,
  ) => {
    const site = await set(ownedSite$, args, signal);
    signal.throwIfAborted();
    const [deployment] = await get(db$)
      .select({ id: hostedDeployments.id })
      .from(hostedDeployments)
      .where(
        and(
          eq(hostedDeployments.siteId, site.id),
          eq(
            hostedDeployments.id,
            site.activeDeploymentId ?? "00000000-0000-0000-0000-000000000000",
          ),
          eq(hostedDeployments.status, "ready"),
          isNull(sql`${hostedDeployments.manifest}->>'access'`),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (site.deletedAt || !deployment) {
      throw siteNotFoundError();
    }
    if (args.requireCapability !== false) {
      await set(requireCapability$, args, signal);
      signal.throwIfAborted();
    }
    return site;
  },
);

function domainRecords(domain: Domain) {
  const apex = hostedSiteApexHostname(domain.hostname) ? apexAddresses() : [];
  return [
    {
      type: "TXT" as const,
      name: `_okou-challenge.${domain.hostname}`,
      value: `okou-verification=${domain.challenge}`,
    },
    ...(apex.length
      ? apex.map((value) => {
          return {
            type: value.includes(":") ? ("AAAA" as const) : ("A" as const),
            name: domain.hostname,
            value,
          };
        })
      : [
          {
            type: "CNAME" as const,
            name: domain.hostname,
            value: target(),
          },
        ]),
  ];
}

export const readHostedSiteDomainSetup$ = command(
  async (
    { get, set },
    args: SiteArgs & { readonly domainId: string },
    signal: AbortSignal,
  ) => {
    await set(requireManageableSite$, args, signal);
    const [domain] = await get(db$)
      .select()
      .from(hostedSiteDomains)
      .where(
        and(
          eq(hostedSiteDomains.siteId, args.siteId),
          eq(hostedSiteDomains.id, args.domainId),
          isNull(hostedSiteDomains.revokedAt),
          isNull(hostedSiteDomains.releasedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!domain) {
      throw new HostedDomainError(
        404,
        "NOT_FOUND",
        "Connected domain not found",
      );
    }
    return discoverHostedDomainSetup(
      domain.hostname,
      domainRecords(domain),
      signal,
    );
  },
);

export const readHostedSiteDomains$ = command(
  async (
    { get, set },
    args: SiteArgs,
    signal: AbortSignal,
  ): Promise<zInfer<typeof hostedDomainSettingsSchema>> => {
    const site = await set(ownedSite$, args, signal);
    signal.throwIfAborted();
    const [storedSettings] = await get(db$)
      .select()
      .from(hostedSiteDomainSettings)
      .where(eq(hostedSiteDomainSettings.siteId, site.id));
    signal.throwIfAborted();
    const settings = storedSettings ?? {
      selectedDomainId: null,
      revision: site.id,
    };
    const domains = await get(db$)
      .select()
      .from(hostedSiteDomains)
      .where(
        and(
          eq(hostedSiteDomains.siteId, site.id),
          isNull(hostedSiteDomains.releasedAt),
        ),
      )
      .orderBy(hostedSiteDomains.createdAt);
    signal.throwIfAborted();
    const allowed = await set(customDomainsAllowed$, site.orgId, signal);
    signal.throwIfAborted();
    const selected = domains.find((domain) => {
      return (
        domain.id === settings.selectedDomainId && hostedDomainReady(domain)
      );
    });
    const defaultUrl = hostedLinkOrigin("current", site.publicSlug);
    return {
      siteId: site.id,
      defaultUrl,
      effectiveUrl:
        allowed && selected ? `https://${selected.hostname}` : defaultUrl,
      selectedDomainId: settings.selectedDomainId,
      revision: settings.revision,
      allowed,
      domains: domains.map((domain) => {
        return {
          id: domain.id,
          hostname: domain.hostname,
          revision: domain.revision,
          ready: hostedDomainReady(domain),
          removing: domain.revokedAt !== null,
          verification:
            domain.verification?.automatic?.status === "checking" &&
            Date.parse(domain.verification.automatic.expiresAt) <= now()
              ? {
                  ...domain.verification,
                  automatic: {
                    ...domain.verification.automatic,
                    status: "timed_out" as const,
                  },
                }
              : domain.verification,
          records: domainRecords(domain),
        };
      }),
    };
  },
);
export const addHostedSiteDomain$ = command(
  async (
    { get, set },
    args: SiteArgs & { readonly hostname: string },
    signal: AbortSignal,
  ) => {
    const site = await set(requireManageableSite$, args, signal);
    target();
    const hostname = normalizeHostedSiteHostname(args.hostname);
    if (!hostname) {
      throw new HostedDomainError(
        400,
        "INVALID_HOSTNAME",
        "Enter a valid domain you own; URLs, IP addresses, wildcards and reserved hostnames are not supported",
      );
    }
    await set(ensureSettings$, args.siteId, signal);
    signal.throwIfAborted();
    await set(writeDb$)
      .insert(hostedSiteDomains)
      .values({
        siteId: site.id,
        hostname,
        ...freshDomainChallenge(),
      })
      .onConflictDoNothing();
    signal.throwIfAborted();
    const [domain] = await get(db$)
      .select()
      .from(hostedSiteDomains)
      .where(
        and(
          eq(hostedSiteDomains.siteId, site.id),
          eq(hostedSiteDomains.hostname, hostname),
          isNull(hostedSiteDomains.releasedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!domain) {
      throw domainInUseError();
    }
    if (
      !domain.verifiedAt &&
      domain.challengeExpiresAt <= nowDate() &&
      !domain.revokedAt
    ) {
      await set(writeDb$)
        .update(hostedSiteDomains)
        .set({
          ...freshDomainChallenge(),
          revision: randomUUID(),
        })
        .where(
          and(
            eq(hostedSiteDomains.id, domain.id),
            eq(hostedSiteDomains.revision, domain.revision),
          ),
        );
      signal.throwIfAborted();
    }
    return set(readHostedSiteDomains$, args, signal);
  },
);
const notChecked = () => {
  return {
    status: "not_checked" as const,
    message: "Verify to check this step",
  };
};
const prepareHostedDomainVerification$ = command(
  async ({ set }, args: DomainArgs, signal: AbortSignal) => {
    await set(requireManageableSite$, args, signal);
    const domain = await set(ownedDomain$, args, signal);
    signal.throwIfAborted();
    if (domain.revokedAt || domain.releasedAt) {
      throw new HostedDomainError(
        409,
        "DOMAIN_REMOVING",
        "Finish removing this domain before adding it again",
      );
    }
    if (!domain.verifiedAt && domain.challengeExpiresAt <= nowDate()) {
      throw new HostedDomainError(
        409,
        "CHALLENGE_EXPIRED",
        "Add this hostname again to generate a fresh TXT record",
      );
    }
    return { domain, started: nowDate() };
  },
);
const resetRejectedHostedDomainCreation$ = command(
  async ({ set }, domainId: string, error: unknown, signal: AbortSignal) => {
    if (
      !(error instanceof HostedDomainDependencyError) ||
      error.dependency !== "provider" ||
      !error.status ||
      error.status < 400 ||
      error.status >= 499 ||
      error.status === 408
    ) {
      return;
    }
    await set(writeDb$)
      .update(hostedSiteDomains)
      .set({ providerStarted: false })
      .where(
        and(
          eq(hostedSiteDomains.id, domainId),
          isNull(hostedSiteDomains.providerId),
        ),
      );
    signal.throwIfAborted();
  },
);
const provisionHostedDomain$ = command(
  async (
    { set },
    domain: Domain,
    bounded: AbortSignal,
    signal: AbortSignal,
  ) => {
    if (domain.providerId) {
      const provider = await readHostedDomain(domain.providerId, bounded);
      signal.throwIfAborted();
      return provider;
    }
    if (domain.providerStarted) {
      throw new HostedDomainError(
        503,
        "DOMAIN_PROVIDER_UNCONFIRMED",
        "Domain setup has not been confirmed. Try Verify after the current request finishes; contact support if it remains unconfirmed.",
      );
    }
    const existing = await findHostedDomain(domain.hostname, bounded);
    signal.throwIfAborted();
    // A matching name is not proof that this website created the resource.
    if (existing.length) {
      throw domainInUseError();
    }
    const started = await set(writeDb$)
      .update(hostedSiteDomains)
      .set({ providerStarted: true })
      .where(
        and(
          eq(hostedSiteDomains.id, domain.id),
          eq(hostedSiteDomains.revision, domain.revision),
          eq(hostedSiteDomains.providerStarted, false),
          isNull(hostedSiteDomains.revokedAt),
          isNull(hostedSiteDomains.releasedAt),
        ),
      );
    signal.throwIfAborted();
    if (!started.rowCount) {
      throw new HostedDomainError(
        409,
        "DOMAIN_CHANGED",
        "The domain changed. Reopen its settings and try again.",
      );
    }
    const created = await settleIncludingAbort(
      createHostedDomain(domain.hostname, bounded),
    );
    signal.throwIfAborted();
    if (!created.ok) {
      await set(
        resetRejectedHostedDomainCreation$,
        domain.id,
        created.error,
        signal,
      );
      signal.throwIfAborted();
      throw created.error;
    }
    const provider = created.value;
    if (provider.hostname !== domain.hostname) {
      throw new HostedDomainError(
        409,
        "DOMAIN_IN_USE",
        "The provider binding does not belong to this website",
      );
    }
    // Keep a confirmed provider ID even when removal revoked the binding while
    // the request was in flight. That ID is needed for safe cleanup, not serving.
    const recorded = await set(writeDb$)
      .update(hostedSiteDomains)
      .set({ providerId: provider.id })
      .where(
        and(
          eq(hostedSiteDomains.id, domain.id),
          eq(hostedSiteDomains.providerStarted, true),
          isNull(hostedSiteDomains.providerId),
        ),
      );
    signal.throwIfAborted();
    if (!recorded.rowCount) {
      throw new Error("The created domain provider ID could not be recorded");
    }
    return provider;
  },
);
async function removeHostedDomainProvider(
  domain: Pick<Domain, "providerId" | "providerStarted" | "hostname">,
  signal: AbortSignal,
) {
  if (!domain.providerId) {
    if (domain.providerStarted) {
      throw new HostedDomainError(
        503,
        "DOMAIN_PROVIDER_UNCONFIRMED",
        "The domain is disconnected, but setup has not been confirmed. Try Remove after setup finishes; contact support if it remains unconfirmed.",
      );
    }
    return;
  }
  const remote = await settleIncludingAbort(
    readHostedDomain(domain.providerId, signal),
  );
  if (!remote.ok) {
    if (isProviderNotFoundError(remote.error)) {
      return;
    }
    throw remote.error;
  }
  if (
    remote.value.id !== domain.providerId ||
    remote.value.hostname !== domain.hostname
  ) {
    throw new HostedDomainError(
      503,
      "DOMAIN_CLEANUP_PENDING",
      "The provider binding changed. Keep the hostname reserved until cleanup is confirmed.",
    );
  }
  const removed = await settleIncludingAbort(
    deleteHostedDomain(domain.providerId, signal),
  );
  if (!removed.ok && !isProviderNotFoundError(removed.error)) {
    throw removed.error;
  }
}
async function verifyHostedDomainIngress(
  domain: Domain,
  verification: HostedDomainVerification,
  bounded: AbortSignal,
) {
  // Probe a fixed operator-controlled SaaS ingress. Customer hostnames are
  // data in this narrow challenge, never arbitrary outbound fetch targets.
  const probe = new URL(`https://${target()}/.okou/domain-verification`);
  probe.search = new URLSearchParams({
    domainId: domain.id,
    hostname: domain.hostname,
    proof: domain.challenge,
  }).toString();
  const ingressConfigured = await hostedDomainIngressConfigured(bounded);
  const proof = await fetchHostedDomainJson(
    "ingress",
    probe,
    { headers: { [HOSTED_DOMAIN_PROBE_HEADER]: "1" } },
    bounded,
  );
  const matches =
    ingressConfigured &&
    proof !== null &&
    typeof proof === "object" &&
    "proof" in proof &&
    proof.proof === domain.challenge;
  verification.checks.route = {
    status: matches ? "passed" : "pending",
    message: matches
      ? "Website routing verified"
      : "The domain ingress is not ready. Try Verify again after setup.",
  };
  if (matches) {
    verification.status = "ready";
  }
}
function hostedDomainCertificateCheck(
  ssl: Awaited<ReturnType<typeof readHostedDomain>>["ssl"],
): HostedDomainVerification["checks"]["certificate"] {
  if (ssl.status === "active") {
    return { status: "passed", message: "HTTPS certificate is active" };
  }
  const failed =
    Boolean(ssl.validation_errors?.length) ||
    [
      "validation_timed_out",
      "issuance_timed_out",
      "deployment_timed_out",
      "expired",
      "deleted",
    ].includes(ssl.status);
  const validationErrors = ssl.validation_errors
    ?.map((error) => {
      return error.message;
    })
    .join("; ")
    .slice(0, 400);
  return {
    status: failed ? "failed" : "pending",
    message:
      validationErrors ||
      (ssl.status.endsWith("_timed_out")
        ? "HTTPS certificate setup timed out. Verify again or contact support."
        : ["expired", "deleted"].includes(ssl.status)
          ? "HTTPS certificate setup failed. Verify again or contact support."
          : "HTTPS certificate setup usually takes a few minutes; no additional DNS records are needed."),
  };
}
type DnsObservations = Record<"TXT" | "CNAME", string[]>;

async function checkHostedDomainDns(
  domain: Domain,
  verification: HostedDomainVerification,
  observations: DnsObservations,
  signal: AbortSignal,
) {
  const { observedValues: txt, ...ownership } = await verifyDomainOwnership(
    domain.hostname,
    domain.challenge,
    signal,
  );
  verification.checks.ownership = ownership;
  observations.TXT = txt;
  if (ownership.status !== "passed") {
    return;
  }
  const { observedValues, ...dns } = await verifyDomainRouting(
    domain.hostname,
    target(),
    apexAddresses().map((value) => {
      return value.toLowerCase();
    }),
    signal,
  );
  verification.checks.dns = dns;
  observations.CNAME = observedValues;
}

function checkDomainRecords(
  domain: Domain,
  verification: HostedDomainVerification,
  observations: DnsObservations,
  bounded: AbortSignal,
  signal: AbortSignal,
): Promise<HostedDomainVerification["recordChecks"]> {
  const records = domainRecords(domain);
  return Promise.all(
    records.map(async (record) => {
      // The settings panel and automatic rechecks must see the same answers
      // as the ownership and routing decisions, including a flattened apex.
      if (record.type === "TXT" || record.type === "CNAME") {
        const check =
          record.type === "TXT"
            ? verification.checks.ownership
            : verification.checks.dns;
        // Before TXT passes, a literal CNAME lookup would incorrectly tell
        // owners to add a record that their DNS provider has flattened.
        if (
          check.status !== "not_checked" ||
          (record.type === "CNAME" && hostedSiteApexHostname(record.name))
        ) {
          return {
            ...record,
            ...check,
            checkedAt: verification.checkedAt,
            observedValues: observations[record.type],
          };
        }
      }
      const checked = await settleIncludingAbort(
        verifyHostedDomainRecord(record, verification.checkedAt, bounded),
      );
      signal.throwIfAborted();
      if (checked.ok) {
        return checked.value;
      }
      if (!(checked.error instanceof HostedDomainDependencyError)) {
        throw checked.error;
      }
      return {
        ...record,
        checkedAt: verification.checkedAt,
        observedValues: [],
        status: "unavailable" as const,
        message: "We could not check this record. Click Verify to try again.",
      };
    }),
  );
}

const checkHostedDomain$ = command(
  async (
    { set },
    { domain, background }: { domain: Domain; background: boolean },
    verification: HostedDomainVerification,
    bounded: AbortSignal,
    signal: AbortSignal,
  ) => {
    const observations: DnsObservations = { TXT: [], CNAME: [] };
    const dns = await settleIncludingAbort(
      checkHostedDomainDns(domain, verification, observations, bounded),
    );
    signal.throwIfAborted();
    if (!dns.ok) {
      applyHostedDomainVerificationFailure(verification, dns.error);
    }
    verification.recordChecks = await checkDomainRecords(
      domain,
      verification,
      observations,
      bounded,
      signal,
    );
    signal.throwIfAborted();
    if (dns.ok && verification.checks.ownership.status === "passed") {
      let provider = await set(provisionHostedDomain$, domain, bounded, signal);
      signal.throwIfAborted();
      if (
        provider.hostname !== domain.hostname ||
        (domain.providerId && provider.id !== domain.providerId)
      ) {
        verification.checks.provider = {
          status: "failed",
          message:
            "The provider binding no longer matches this domain. Remove and reconnect it.",
        };
        return;
      }
      // Only an owner's Verify action may restart a moved binding. Background
      // checks must not keep resetting Cloudflare's validation backoff.
      const refresh =
        provider.status === "moved"
          ? !background && domain.providerId !== null
          : provider.ssl.method === "txt" && provider.ssl.status !== "active";
      if (refresh && verification.checks.dns.status === "passed") {
        // A failed refresh cannot preserve a previously verified binding once
        // Cloudflare has confirmed that the hostname moved away.
        if (provider.status === "moved") {
          verification.checks.provider = {
            status: "failed",
            message:
              "The domain moved away. Click Verify to restart activation.",
          };
        }
        provider = await refreshHostedDomainValidation(provider, bounded);
        signal.throwIfAborted();
      }
      verification.checks.provider = {
        status: provider.status === "active" ? "passed" : "pending",
        message:
          provider.status === "active"
            ? "Domain provider is ready"
            : "Domain activation is in progress. This usually takes a few minutes; no additional DNS records are needed.",
      };
      verification.checks.certificate = hostedDomainCertificateCheck(
        provider.ssl,
      );
      if (verification.checks.certificate.status === "pending") {
        verification.checks.route = {
          status: "pending",
          message: "Website routing will be checked when HTTPS is ready",
        };
      }
    }
  },
);
function applyHostedDomainVerificationFailure(
  verification: HostedDomainVerification,
  error: unknown,
) {
  if (
    !(error instanceof HostedDomainDependencyError) &&
    !(error instanceof ZodError)
  ) {
    throw error;
  }
  verification.status = "unavailable";
  if (isProviderNotFoundError(error)) {
    verification.checks.provider = {
      status: "failed",
      message:
        "The provider binding was removed. Remove and reconnect this domain.",
    };
  }
  if (verification.checks.provider.status === "failed") {
    verification.status = "incomplete";
    return;
  }
  const check = Object.values(verification.checks).find((item) => {
    return item.status === "not_checked" || item.status === "pending";
  });
  if (check) {
    check.status = "unavailable";
    check.message =
      "We couldn’t finish checking your domain. Click Verify to try again.";
  }
}
export const HOSTED_DOMAIN_JOB_KIND = "hosted-domain-verification";
const VERIFICATION_WINDOW_MS = 30 * 60_000;
export const DOMAIN_RECHECK_MS = 30_000;
export const DOMAIN_ATTEMPT_TIMEOUT_MS = 8000;

function verificationProgress(verification: HostedDomainVerification | null) {
  if (!verification) {
    return null;
  }
  // Each probe has a new timestamp. Only user-visible changes invalidate the panel.
  return {
    checks: verification.checks,
    status: verification.status,
    automatic: verification.automatic,
    eligible: verification.eligibleForSelection,
    validationRecords: verification.validationRecords,
    records: verification.recordChecks.map(
      ({ type, name, value, status, message, observedValues }) => {
        return { type, name, value, status, message, observedValues };
      },
    ),
  };
}

const persistHostedDomainVerification$ = command(
  async (
    { set },
    owner: Owner,
    domain: Domain,
    verification: HostedDomainVerification,
    signal: AbortSignal,
  ) => {
    verification.eligibleForSelection =
      verification.status === "ready" ||
      (hostedDomainReady(domain) &&
        verification.status === "unavailable" &&
        !Object.values(verification.checks).some((check) => {
          return check.status === "failed" || check.status === "pending";
        }));
    const db = set(writeDb$);
    const update = db
      .update(hostedSiteDomains)
      .set({
        verification,
        verifiedAt:
          verification.status === "ready"
            ? (domain.verifiedAt ?? nowDate())
            : domain.verifiedAt,
      })
      .where(
        and(
          eq(hostedSiteDomains.id, domain.id),
          eq(hostedSiteDomains.revision, domain.revision),
          domain.verification === null
            ? isNull(hostedSiteDomains.verification)
            : eq(hostedSiteDomains.verification, domain.verification),
          isNull(hostedSiteDomains.revokedAt),
        ),
      )
      .returning({ id: hostedSiteDomains.id });
    const automatic = verification.automatic;
    const updated = db.$with("verified_domain").as(update);
    // Persist the first pending snapshot and its wakeup in one statement.
    const queued =
      automatic?.status === "checking" &&
      automatic.id !== domain.verification?.automatic?.id
        ? db.$with("queued_check", {}).as(sql`INSERT INTO ${backgroundJobs}
          (id, kind, handler_version, user_id, org_id, input, available_at)
          SELECT ${automatic.id}::uuid, ${HOSTED_DOMAIN_JOB_KIND}, 1, ${owner.userId}, ${owner.orgId},
            ${sql.param({ siteId: domain.siteId, domainId: domain.id, expectedRevision: domain.revision }, backgroundJobs.input)},
            ${new Date(now() + DOMAIN_RECHECK_MS).toISOString()}::timestamptz AT TIME ZONE 'UTC'
          FROM ${updated} RETURNING id`)
        : null;
    const persisted = await settle(
      queued
        ? db.with(updated, queued).select({ id: updated.id }).from(updated)
        : update,
      signal,
    );
    signal.throwIfAborted();
    if (!persisted.ok) {
      const error = persisted.error;
      if (isUniqueViolation(error, "hosted_site_domains_verified_hostname")) {
        throw domainInUseError();
      }
      throw error;
    }
    if (!persisted.value[0]) {
      throw revisionConflictError(
        "The domain changed while verification was running",
      );
    }
    if (
      !isDeepStrictEqual(
        verificationProgress(domain.verification),
        verificationProgress(verification),
      )
    ) {
      await set(
        publishMemberSignal$,
        owner,
        `hostedSiteDomainsChanged:${domain.siteId}`,
      );
    }
  },
);
function needsBackgroundVerification(verification: HostedDomainVerification) {
  return (
    verification.status === "incomplete" &&
    verification.checks.ownership.status === "passed" &&
    verification.checks.dns.status === "passed" &&
    !Object.values(verification.checks).some((check) => {
      return check.status === "failed" || check.status === "unavailable";
    }) &&
    verification.recordChecks.every((record) => {
      return record.status === "passed";
    })
  );
}
function routingPrerequisitesPassed(
  checks: HostedDomainVerification["checks"],
) {
  return (
    checks.dns.status === "passed" &&
    checks.provider.status === "passed" &&
    checks.certificate.status === "passed"
  );
}
const checkAndSaveDomain$ = command(
  async (
    { set },
    args: DomainArgs,
    {
      domain,
      started,
      background,
    }: { domain: Domain; started: Date; background: boolean },
    signal: AbortSignal,
  ) => {
    const verification: HostedDomainVerification = {
      status: "incomplete",
      eligibleForSelection: false,
      checkedAt: started.toISOString(),
      recordChecks: [],
      validationRecords: [],
      checks: {
        ownership: notChecked(),
        dns: notChecked(),
        provider: notChecked(),
        certificate: notChecked(),
        route: notChecked(),
      },
    };
    const previous = domain.verification?.automatic;
    const continuing =
      previous?.status === "checking" &&
      (background || Date.parse(previous.expiresAt) > started.getTime());
    const deadline = continuing
      ? Date.parse(previous.expiresAt)
      : started.getTime() + VERIFICATION_WINDOW_MS;
    const bounded = AbortSignal.any([
      signal,
      AbortSignal.timeout(
        Math.max(1, Math.min(DOMAIN_ATTEMPT_TIMEOUT_MS, deadline - now())),
      ),
    ]);
    const attempt = await settleIncludingAbort(
      set(
        checkHostedDomain$,
        { domain, background },
        verification,
        bounded,
        signal,
      ),
    );
    signal.throwIfAborted();
    if (!attempt.ok) {
      applyHostedDomainVerificationFailure(verification, attempt.error);
    }
    let lastSnapshot = domain;
    if (routingPrerequisitesPassed(verification.checks)) {
      if (
        background &&
        previous &&
        domain.verification &&
        !routingPrerequisitesPassed(domain.verification.checks)
      ) {
        // The browser can now distinguish an actual routing probe from one
        // waiting for TLS. A lost worker resumes from this durable checkpoint.
        const routing: HostedDomainVerification = {
          ...verification,
          automatic: previous,
          checks: {
            ...verification.checks,
            route: { status: "pending", message: "Checking website routing" },
          },
        };
        await set(
          persistHostedDomainVerification$,
          args,
          domain,
          routing,
          signal,
        );
        signal.throwIfAborted();
        lastSnapshot = { ...domain, verification: routing };
      }
      const probe = await settleIncludingAbort(
        verifyHostedDomainIngress(domain, verification, bounded),
      );
      signal.throwIfAborted();
      if (!probe.ok) {
        applyHostedDomainVerificationFailure(verification, probe.error);
      }
    }
    if (background && verification.status === "unavailable") {
      // Keep the last confirmed progress through a transient dependency outage.
      return previous;
    }
    if (needsBackgroundVerification(verification)) {
      verification.automatic = {
        id: continuing ? previous.id : randomUUID(),
        expiresAt: new Date(deadline).toISOString(),
        status: now() >= deadline ? "timed_out" : "checking",
      };
    }
    await set(
      persistHostedDomainVerification$,
      args,
      lastSnapshot,
      verification,
      signal,
    );
    signal.throwIfAborted();
    return verification.automatic;
  },
);
export const verifyHostedSiteDomain$ = command(
  async ({ set }, args: DomainArgs, signal: AbortSignal) => {
    const { domain, started } = await set(
      prepareHostedDomainVerification$,
      args,
      signal,
    );
    signal.throwIfAborted();
    await set(
      checkAndSaveDomain$,
      args,
      { domain, started, background: false },
      signal,
    );
    signal.throwIfAborted();
    return set(readHostedSiteDomains$, args, signal);
  },
);

export const recheckHostedDomain$ = command(
  async (
    { get, set },
    args: DomainArgs,
    jobId: string,
    signal: AbortSignal,
  ) => {
    const [domain] = await get(db$)
      .select()
      .from(hostedSiteDomains)
      .where(
        and(
          eq(hostedSiteDomains.id, args.domainId),
          eq(hostedSiteDomains.siteId, args.siteId),
          eq(hostedSiteDomains.revision, args.expectedRevision),
          isNull(hostedSiteDomains.revokedAt),
          isNull(hostedSiteDomains.releasedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    const snapshot = domain?.verification;
    const automatic = snapshot?.automatic;
    if (
      !domain ||
      !snapshot ||
      automatic?.id !== jobId ||
      automatic.status !== "checking"
    ) {
      return null;
    }
    if (now() >= Date.parse(automatic.expiresAt)) {
      await set(
        persistHostedDomainVerification$,
        args,
        domain,
        {
          ...snapshot,
          automatic: { ...automatic, status: "timed_out" },
        },
        signal,
      );
      return null;
    }
    // Recheck ownership, entitlement and publication on every provider attempt.
    const access = await settle(
      set(prepareHostedDomainVerification$, args, signal),
      signal,
    );
    signal.throwIfAborted();
    if (!access.ok) {
      if (!(access.error instanceof HostedDomainError)) {
        throw access.error;
      }
      if (access.error.status === 503) {
        return automatic;
      }
      const stopped = {
        ...snapshot,
        status: "unavailable" as const,
        automatic: undefined,
        checks: {
          ...snapshot.checks,
          provider: {
            status: "unavailable" as const,
            message: access.error.message,
          },
        },
      };
      await set(
        persistHostedDomainVerification$,
        args,
        domain,
        stopped,
        signal,
      );
      return null;
    }
    if (!isDeepStrictEqual(access.value.domain.verification, snapshot)) {
      return automatic;
    }
    return set(
      checkAndSaveDomain$,
      args,
      { domain, started: access.value.started, background: true },
      signal,
    );
  },
);
export const selectHostedSiteDomain$ = command(
  async (
    { set },
    args: SiteArgs & {
      readonly domainId: string | null;
      readonly expectedRevision: string;
      readonly publicSlug?: string;
      readonly expectedPublicSlug?: string;
    },
    signal: AbortSignal,
  ) => {
    const site = await set(
      requireManageableSite$,
      { ...args, requireCapability: Boolean(args.domainId) },
      signal,
    );
    await set(ensureSettings$, args.siteId, signal);
    signal.throwIfAborted();
    const db = set(writeDb$);
    const eligible = db
      .select({ id: hostedSiteDomains.id })
      .from(hostedSiteDomains)
      .where(
        and(
          eq(hostedSiteDomains.siteId, site.id),
          eq(
            hostedSiteDomains.id,
            args.domainId ?? "00000000-0000-0000-0000-000000000000",
          ),
          isNotNull(hostedSiteDomains.verifiedAt),
          isNull(hostedSiteDomains.revokedAt),
          isNull(hostedSiteDomains.releasedAt),
          sql`${hostedSiteDomains.verification}->>'eligibleForSelection' = 'true'`,
        ),
      );
    const publicSlug =
      args.domainId === null
        ? (args.publicSlug ?? site.publicSlug)
        : site.publicSlug;
    if (publicSlug !== site.publicSlug) {
      await set(requireCapability$, args, signal);
      signal.throwIfAborted();
      if (!(await set(availableForSite$, site, publicSlug, signal))) {
        throw new HostedDomainError(
          409,
          "DOMAIN_IN_USE",
          "This website address is already taken",
        );
      }
    }
    const selected = db.$with("selected_address").as(
      db
        .update(hostedSiteDomainSettings)
        .set({ selectedDomainId: args.domainId, revision: randomUUID() })
        .where(
          and(
            eq(hostedSiteDomainSettings.siteId, site.id),
            eq(hostedSiteDomainSettings.revision, args.expectedRevision),
            args.domainId ? exists(eligible) : undefined,
            exists(
              db
                .select({ id: hostedSites.id })
                .from(hostedSites)
                .where(
                  and(
                    eq(hostedSites.id, site.id),
                    eq(
                      hostedSites.publicSlug,
                      args.expectedPublicSlug ?? site.publicSlug,
                    ),
                    isNull(hostedSites.deletedAt),
                  ),
                ),
            ),
          ),
        )
        .returning({ siteId: hostedSiteDomainSettings.siteId }),
    );
    const renamed = db.$with("renamed_address").as(
      db
        .update(hostedSites)
        .set({ publicSlug })
        .where(
          and(
            eq(hostedSites.id, site.id),
            exists(db.select({ siteId: selected.siteId }).from(selected)),
          ),
        )
        .returning({ id: hostedSites.id }),
    );
    const updated = await settle(
      db
        .with(selected, renamed)
        .select({ siteId: selected.siteId })
        .from(selected)
        .innerJoin(renamed, eq(renamed.id, selected.siteId)),
      signal,
    );
    signal.throwIfAborted();
    if (!updated.ok) {
      if (isUniqueViolation(updated.error, "idx_hosted_sites_public_slug")) {
        throw new HostedDomainError(
          409,
          "DOMAIN_IN_USE",
          "This website address is already taken",
        );
      }
      throw updated.error;
    }
    if (!updated.value.length) {
      throw new HostedDomainError(
        409,
        "REVISION_CONFLICT",
        "The address changed or this domain is not ready. Reload and try again.",
      );
    }
    return set(readHostedSiteDomains$, args, signal);
  },
);
export const removeHostedSiteDomain$ = command(
  async ({ set }, args: DomainArgs, signal: AbortSignal) => {
    const site = await set(ownedSite$, args, signal);
    signal.throwIfAborted();
    const domain = await set(ownedDomain$, args, signal);
    signal.throwIfAborted();
    if (domain.releasedAt) {
      return set(readHostedSiteDomains$, args, signal);
    }
    const db = set(writeDb$);
    const revoked = db.$with("revoked_domain").as(
      db
        .update(hostedSiteDomains)
        .set({
          revokedAt: domain.revokedAt ?? nowDate(),
        })
        .where(
          and(
            eq(hostedSiteDomains.id, domain.id),
            eq(hostedSiteDomains.revision, args.expectedRevision),
          ),
        )
        .returning({
          id: hostedSiteDomains.id,
          providerId: hostedSiteDomains.providerId,
          providerStarted: hostedSiteDomains.providerStarted,
        }),
    );
    const fallback = db.$with("fallback_address").as(
      db
        .update(hostedSiteDomainSettings)
        .set({
          selectedDomainId: sql`CASE WHEN ${hostedSiteDomainSettings.selectedDomainId} = ${domain.id} THEN NULL ELSE ${hostedSiteDomainSettings.selectedDomainId} END`,
          revision: randomUUID(),
        })
        .where(
          and(
            eq(hostedSiteDomainSettings.siteId, site.id),
            exists(db.select({ id: revoked.id }).from(revoked)),
          ),
        )
        .returning({ siteId: hostedSiteDomainSettings.siteId }),
    );
    const sessions = db.$with("revoked_domain_sessions").as(
      db
        .delete(hostedSiteBrowserSessions)
        .where(
          and(
            eq(hostedSiteBrowserSessions.siteId, site.id),
            eq(hostedSiteBrowserSessions.origin, `https://${domain.hostname}`),
            exists(db.select({ id: revoked.id }).from(revoked)),
          ),
        )
        .returning({ id: hostedSiteBrowserSessions.id }),
    );
    const rows = await db
      .with(revoked, fallback, sessions)
      .select({
        id: revoked.id,
        providerId: revoked.providerId,
        providerStarted: revoked.providerStarted,
      })
      .from(revoked);
    signal.throwIfAborted();
    const current = rows[0];
    if (!current) {
      throw revisionConflictError();
    }
    const bounded = AbortSignal.any([signal, AbortSignal.timeout(8000)]);
    const cleanup = await settleIncludingAbort(
      removeHostedDomainProvider(
        { ...current, hostname: domain.hostname },
        bounded,
      ),
    );
    signal.throwIfAborted();
    if (!cleanup.ok) {
      if (cleanup.error instanceof HostedDomainError) {
        throw cleanup.error;
      }
      throw new HostedDomainError(
        503,
        "DOMAIN_CLEANUP_PENDING",
        "The domain is disconnected. Click Remove again to finish provider cleanup.",
      );
    }
    await db
      .update(hostedSiteDomains)
      .set({ releasedAt: nowDate() })
      .where(
        and(
          eq(hostedSiteDomains.id, domain.id),
          isNotNull(hostedSiteDomains.revokedAt),
        ),
      );
    signal.throwIfAborted();
    return set(readHostedSiteDomains$, args, signal);
  },
);
export const resolveHostedCustomDomain$ = command(
  async ({ get, set }, hostname: string, signal: AbortSignal) => {
    const [row] = await get(db$)
      .select({ domain: hostedSiteDomains, site: hostedSites })
      .from(hostedSiteDomains)
      .innerJoin(hostedSites, eq(hostedSiteDomains.siteId, hostedSites.id))
      .innerJoin(
        hostedSiteDomainSettings,
        and(
          eq(hostedSiteDomainSettings.siteId, hostedSiteDomains.siteId),
          eq(hostedSiteDomainSettings.selectedDomainId, hostedSiteDomains.id),
        ),
      )
      .where(
        and(
          eq(hostedSiteDomains.hostname, hostname),
          isNull(hostedSites.deletedAt),
          isNull(hostedSiteDomains.revokedAt),
          isNull(hostedSiteDomains.releasedAt),
          isNotNull(hostedSiteDomains.verifiedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (
      !row ||
      !hostedDomainReady(row.domain) ||
      !(await set(customDomainsAllowed$, row.site.orgId, signal))
    ) {
      return null;
    }
    return {
      siteId: row.site.id,
      publicSlug: row.site.publicSlug,
      revision: row.domain.revision,
    };
  },
);
export const hostedDomainProbe$ = command(
  async (
    { get, set },
    args: {
      readonly domainId: string;
      readonly hostname: string;
      readonly proof: string;
    },
    signal: AbortSignal,
  ) => {
    const [row] = await get(db$)
      .select({ domain: hostedSiteDomains, orgId: hostedSites.orgId })
      .from(hostedSiteDomains)
      .innerJoin(hostedSites, eq(hostedSites.id, hostedSiteDomains.siteId))
      .where(
        and(
          eq(hostedSiteDomains.id, args.domainId),
          eq(hostedSiteDomains.hostname, args.hostname),
          eq(hostedSiteDomains.challenge, args.proof),
          isNull(hostedSites.deletedAt),
          isNull(hostedSiteDomains.revokedAt),
          isNull(hostedSiteDomains.releasedAt),
          isNotNull(hostedSiteDomains.providerId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return {
      proof:
        row &&
        (row.domain.verifiedAt !== null ||
          row.domain.challengeExpiresAt > nowDate()) &&
        (await set(customDomainsAllowed$, row.orgId, signal))
          ? args.proof
          : null,
    };
  },
);
export const selectedHostedCustomUrl$ = command(
  async ({ get, set }, siteId: string, signal: AbortSignal) => {
    const [row] = await get(db$)
      .select({ domain: hostedSiteDomains, orgId: hostedSites.orgId })
      .from(hostedSiteDomainSettings)
      .innerJoin(
        hostedSiteDomains,
        and(
          eq(hostedSiteDomainSettings.selectedDomainId, hostedSiteDomains.id),
          eq(hostedSiteDomainSettings.siteId, hostedSiteDomains.siteId),
        ),
      )
      .innerJoin(hostedSites, eq(hostedSites.id, hostedSiteDomains.siteId))
      .where(
        and(
          eq(hostedSiteDomainSettings.siteId, siteId),
          isNull(hostedSites.deletedAt),
          isNull(hostedSiteDomains.revokedAt),
          isNull(hostedSiteDomains.releasedAt),
          isNotNull(hostedSiteDomains.verifiedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return row &&
      hostedDomainReady(row.domain) &&
      (await set(customDomainsAllowed$, row.orgId, signal))
      ? `https://${row.domain.hostname}`
      : null;
  },
);
