import {
  createHash,
  generateKeyPair,
  type KeyObject,
  randomBytes,
  randomUUID,
  verify,
} from "node:crypto";
import { promisify } from "node:util";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { HOSTED_DOMAIN_PROBE_HEADER } from "@okouai/api-contracts/contracts/hosted-site-domains";
import { createStore } from "ccstate";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { artifactAccessRoutes } from "../artifact-access";
import { hostedSiteAccessRoutes } from "../hosted-site-access";
import { hostedSiteDomainRoutes } from "../hosted-site-domains";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createHostBddApi } from "./helpers/api-bdd-host";
import { uploadHostedTextFiles } from "./helpers/api-bdd-host-files";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";
import {
  generatedStripeSubscriptionId,
  postSubscriptionInvoicePaid,
} from "./helpers/stripe-billing-webhook";
import { apiTestStripeCustomerId } from "../../../__tests__/mocks";

const context = testContext();
const store = createStore();
const bdd = createBddApi(context);
const host = createHostBddApi(context);
const TARGET = "connect.okou.app";
const ZONE_ID = "0123456789abcdef0123456789abcdef";
const WORKER = "okou-host-worker";
const DNS_TYPES: Readonly<Record<string, number>> = {
  A: 1,
  NS: 2,
  CNAME: 5,
  TXT: 16,
  AAAA: 28,
};

interface DnsAnswer {
  readonly name: string;
  readonly type: number;
  readonly data: string;
}

interface ProviderHostname {
  id: string;
  hostname: string;
  status: string;
  ssl: { status: string; method: string };
}

function domainsApi() {
  return setupApp({ context, routes: hostedSiteDomainRoutes })(hostContract);
}

function signIn(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function member(): Promise<ApiTestUser> {
  const user = bdd.user({ orgRole: "org:admin" });
  await store.set(
    seedOrgMembership$,
    { orgId: user.orgId ?? "", userId: user.userId, role: "admin" },
    context.signal,
  );
  return user;
}

/** Stripe records a paid Pro invoice for the owner's workspace. */
async function upgrade(owner: ApiTestUser) {
  await postSubscriptionInvoicePaid(context.signal, {
    orgId: owner.orgId ?? "",
    userId: owner.userId,
    tier: "pro",
    customerId: apiTestStripeCustomerId(owner.orgId ?? ""),
    subscriptionId: generatedStripeSubscriptionId(),
    currentPeriodEnd: new Date(now() + 30 * 86_400_000),
  });
}

async function publishPublicSite(owner: ApiTestUser) {
  host.captureHostedSitesS3();
  const html = "<h1>Hosted</h1>";
  const prepared = await host.prepareHostedSite(owner, {
    site: `site-${randomUUID().slice(0, 8)}`,
    title: "Hosted page",
    visibility: "public",
    artifactKind: "hosted-site",
    spaFallback: false,
    files: [
      {
        path: "/index.html",
        size: Buffer.byteLength(html),
        sha256: createHash("sha256").update(html).digest("hex"),
        contentType: "text/html; charset=utf-8",
      },
    ],
  });
  await uploadHostedTextFiles(prepared, { "/index.html": html });
  await host.completeHostedSite(owner, prepared.deploymentId);
  return { siteId: prepared.siteId, publicSlug: prepared.publicSlug };
}

/** Public DNS over HTTPS: answers come from the records the test publishes. */
function installDns() {
  const records = new Map<string, DnsAnswer[]>();
  const queries: string[] = [];
  server.use(
    http.get("https://cloudflare-dns.com/dns-query", ({ request }) => {
      const url = new URL(request.url);
      const name = url.searchParams.get("name") ?? "";
      const type = url.searchParams.get("type") ?? "";
      queries.push(`${name} ${type}`);
      const answers = records.get(`${name.toLowerCase()} ${type}`) ?? [];
      return HttpResponse.json({
        Status: 0,
        ...(answers.length ? { Answer: answers } : {}),
      });
    }),
  );
  return {
    queries,
    set(name: string, type: string, values: readonly string[]) {
      records.set(
        `${name} ${type}`,
        values.map((data) => {
          return { name: `${name}.`, type: DNS_TYPES[type] ?? 0, data };
        }),
      );
    },
  };
}

function flattenApex(dns: ReturnType<typeof installDns>, hostname: string) {
  dns.set(TARGET, "A", ["192.0.2.1", "192.0.2.2"]);
  dns.set(hostname, "A", ["192.0.2.2", "192.0.2.1"]);
  dns.set(TARGET, "AAAA", ["2001:db8::1"]);
  dns.set(hostname, "AAAA", ["2001:db8::1"]);
}

/** Cloudflare for SaaS: custom hostnames, fallback origin, Worker route and ingress probe. */
function installProvider(
  options: { readonly preexisting?: readonly string[] } = {},
) {
  const hostnames = new Map<string, ProviderHostname>();
  const created: string[] = [];
  const deleted: string[] = [];
  const patches: unknown[] = [];
  let certificate = "pending_validation";
  let status = "pending";
  const base = `https://api.cloudflare.com/client/v4/zones/${ZONE_ID}`;
  const current = (hostname: ProviderHostname) => {
    return {
      ...hostname,
      status,
      ssl: {
        ...hostname.ssl,
        status: certificate,
        type: "dv",
        settings: { min_tls_version: "1.2", tls_1_3: "on" },
      },
    };
  };
  const envelope = (result: unknown) => {
    return HttpResponse.json({ success: true, result, errors: [] });
  };
  for (const hostname of options.preexisting ?? []) {
    hostnames.set(`foreign-${hostname}`, {
      id: `foreign-${hostname}`,
      hostname,
      status: "active",
      ssl: { status: "active", method: "http" },
    });
  }
  server.use(
    http.get(`${base}/custom_hostnames/fallback_origin`, () => {
      return envelope({ origin: "origin.okou.app", status: "active" });
    }),
    http.get(`${base}/workers/routes`, () => {
      return envelope([{ pattern: "*/*", script: WORKER }]);
    }),
    http.get(`${base}/custom_hostnames`, ({ request }) => {
      const wanted = new URL(request.url).searchParams.get("hostname");
      return envelope(
        [...hostnames.values()]
          .filter((hostname) => {
            return hostname.hostname === wanted;
          })
          .map(current),
      );
    }),
    http.post(`${base}/custom_hostnames`, async ({ request }) => {
      const body = (await request.json()) as { readonly hostname: string };
      const hostname: ProviderHostname = {
        id: `cf-${randomUUID()}`,
        hostname: body.hostname,
        status,
        ssl: { status: certificate, method: "http" },
      };
      hostnames.set(hostname.id, hostname);
      created.push(body.hostname);
      return envelope(current(hostname));
    }),
    http.get(`${base}/custom_hostnames/:id`, ({ params }) => {
      const hostname = hostnames.get(String(params.id));
      return hostname
        ? envelope(current(hostname))
        : HttpResponse.json(
            { success: false, result: null, errors: [] },
            { status: 404 },
          );
    }),
    http.patch(`${base}/custom_hostnames/:id`, async ({ params, request }) => {
      const hostname = hostnames.get(String(params.id));
      if (!hostname) {
        return new HttpResponse(null, { status: 404 });
      }
      patches.push(await request.json());
      status = "pending";
      return envelope(current(hostname));
    }),
    http.delete(`${base}/custom_hostnames/:id`, ({ params }) => {
      hostnames.delete(String(params.id));
      deleted.push(String(params.id));
      return envelope({ id: String(params.id) });
    }),
    http.get(`https://${TARGET}/.okou/domain-verification`, ({ request }) => {
      const proof = new URL(request.url).searchParams.get("proof");
      return HttpResponse.json(
        { proof },
        { headers: { [HOSTED_DOMAIN_PROBE_HEADER]: "1" } },
      );
    }),
  );
  return {
    created,
    deleted,
    patches,
    move() {
      status = "moved";
    },
    activate() {
      certificate = "active";
      status = "active";
    },
  };
}

/** A Pro owner with a published public site. */
async function paidOwnerWithSite() {
  mockEnv("HOSTED_SITE_CUSTOM_DOMAIN_TARGET", TARGET);
  mockEnv("HOSTED_SITE_CUSTOM_DOMAIN_ZONE_ID", ZONE_ID);
  mockEnv("HOSTED_SITE_CUSTOM_DOMAIN_API_TOKEN", `token-${randomUUID()}`);
  mockEnv("HOSTED_SITE_CUSTOM_DOMAIN_WORKER", WORKER);
  const owner = await member();
  // Publication reads the plan entitlement, so the paid upgrade lands first.
  await upgrade(owner);
  const site = await publishPublicSite(owner);
  return { owner, site };
}

async function addDomain(owner: ApiTestUser, siteId: string, hostname: string) {
  const added = await accept(
    domainsApi().addSiteDomain({
      headers: signIn(owner),
      params: { siteId },
      body: { hostname },
    }),
    [200],
  );
  const domain = added.body.domains.find((candidate) => {
    return candidate.hostname === hostname;
  });
  if (!domain) {
    throw new Error(`Expected ${hostname} in the domain settings`);
  }
  const ownership = domain.records.find((record) => {
    return record.type === "TXT";
  });
  if (!ownership) {
    throw new Error("Expected a TXT ownership record");
  }
  return { settings: added.body, domain, ownership };
}

/** Concurrent add attempts; returns their HTTP statuses in request order. */
async function addHostnames(
  owner: ApiTestUser,
  siteId: string,
  hostnames: readonly string[],
) {
  const headers = signIn(owner);
  const responses = await Promise.all(
    hostnames.map((hostname) => {
      return domainsApi().addSiteDomain({
        headers,
        params: { siteId },
        body: { hostname },
      });
    }),
  );
  return responses.map((response) => {
    return response.status;
  });
}

function verifyDomain(
  owner: ApiTestUser,
  siteId: string,
  domain: { readonly id: string; readonly revision: string },
) {
  return domainsApi().verifySiteDomain({
    headers: signIn(owner),
    params: { siteId, domainId: domain.id },
    body: { expectedRevision: domain.revision },
  });
}

function domainOf<T extends { readonly id: string }>(
  settings: { readonly domains: readonly T[] },
  id: string,
): T {
  const domain = settings.domains.find((candidate) => {
    return candidate.id === id;
  });
  if (!domain) {
    throw new Error(`Expected domain ${id}`);
  }
  return domain;
}

describe("hosted site custom domains", () => {
  it("hosted-site-domains-004 refuses custom domains for a free workspace", async () => {
    mockEnv("HOSTED_SITE_CUSTOM_DOMAIN_TARGET", TARGET);
    const owner = await member();
    const site = await publishPublicSite(owner);

    const added = await domainsApi().addSiteDomain({
      headers: signIn(owner),
      params: { siteId: site.siteId },
      body: { hostname: "www.customer-example.net" },
    });

    expect(added.status).toBe(402);
  });

  it("hosted-site-domains-005 keeps domain configuration scoped to the website owner", async () => {
    const { site } = await paidOwnerWithSite();
    const stranger = await member();
    const headers = signIn(stranger);

    const read = await domainsApi().siteDomains({
      headers,
      params: { siteId: site.siteId },
    });
    const added = await domainsApi().addSiteDomain({
      headers,
      params: { siteId: site.siteId },
      body: { hostname: "www.customer-example.net" },
    });

    expect([read.status, added.status]).toStrictEqual([404, 404]);
  });

  it("hosted-site-domains-003 (1/3) rejects URL syntax and local addresses before DNS", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();

    const rejected = await addHostnames(owner, site.siteId, [
      "https://example.net/path",
      "example.net/ignored",
      "127.0.0.1",
      "localhost",
      "*.example.net",
    ]);

    expect(rejected).toStrictEqual([400, 400, 400, 400, 400]);
    expect(dns.queries).toStrictEqual([]);
  });

  it("hosted-site-domains-003 (2/3) rejects public suffixes, reserved platform hosts and ports before DNS", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();

    const rejected = await addHostnames(owner, site.siteId, [
      "co.uk",
      "foo.okou.app",
      "foo.vm0.io",
      "user@example.net",
      "example.net:443",
    ]);

    expect(rejected).toStrictEqual([400, 400, 400, 400, 400]);
    expect(dns.queries).toStrictEqual([]);
  });

  it("hosted-site-domains-003 (3/3) normalizes an uppercase fully qualified hostname without DNS", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();

    const added = await accept(
      domainsApi().addSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId },
        body: { hostname: "WWW.CUSTOMER-EXAMPLE.NET." },
      }),
      [200],
    );

    expect(
      added.body.domains.map((domain) => {
        return domain.hostname;
      }),
    ).toStrictEqual(["www.customer-example.net"]);
    expect(dns.queries).toStrictEqual([]);
  });

  it("hosted-site-domains-001 (1/2) reports a pending certificate once, then makes the hostname selectable without applying it", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();
    const provider = installProvider();
    const hostname = `${site.publicSlug}.customer-example.net`;
    const { settings, domain, ownership } = await addDomain(
      owner,
      site.siteId,
      hostname,
    );
    expect(settings.effectiveUrl).toBe(settings.defaultUrl);
    expect(dns.queries).toStrictEqual([]);
    expect(provider.created).toStrictEqual([]);
    dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
    dns.set(hostname, "CNAME", [`${TARGET}.`]);

    const pending = await accept(
      verifyDomain(owner, site.siteId, domain),
      [200],
    );
    const pendingDomain = domainOf(pending.body, domain.id);
    expect(pendingDomain.ready).toBeFalsy();
    expect(pendingDomain.verification?.checks.certificate?.status).toBe(
      "pending",
    );

    provider.activate();
    const verified = await accept(
      verifyDomain(owner, site.siteId, pendingDomain),
      [200],
    );
    expect(provider.created).toStrictEqual([hostname]);
    expect(domainOf(verified.body, domain.id).ready).toBeTruthy();
    expect(verified.body.selectedDomainId).toBeNull();
    expect(verified.body.effectiveUrl).toBe(settings.defaultUrl);
  });

  it("hosted-site-domains-001 (2/2) selects, resolves and removes the verified hostname", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();
    const provider = installProvider();
    provider.activate();
    const hostname = `${site.publicSlug}.customer-example.net`;
    const { settings, domain, ownership } = await addDomain(
      owner,
      site.siteId,
      hostname,
    );
    dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
    dns.set(hostname, "CNAME", [`${TARGET}.`]);
    const verified = await accept(
      verifyDomain(owner, site.siteId, domain),
      [200],
    );

    const selected = await accept(
      domainsApi().selectSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId },
        body: { domainId: domain.id, expectedRevision: verified.body.revision },
      }),
      [200],
    );
    expect(selected.body.effectiveUrl).toBe(`https://${hostname}`);
    const resolved = await accept(
      domainsApi().resolveCustomDomain({ params: { hostname } }),
      [200],
    );
    expect(resolved.body?.siteId).toBe(site.siteId);

    await accept(
      domainsApi().selectSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId },
        body: { domainId: null, expectedRevision: verified.body.revision },
      }),
      [409],
    );
    await accept(
      domainsApi().removeSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId, domainId: domain.id },
        body: {
          expectedRevision: domainOf(selected.body, domain.id).revision,
        },
      }),
      [200],
    );
    const released = await accept(
      domainsApi().resolveCustomDomain({ params: { hostname } }),
      [200],
    );
    expect(released.body).toBeNull();
    const listed = await accept(
      domainsApi().siteDomains({
        headers: signIn(owner),
        params: { siteId: site.siteId },
      }),
      [200],
    );
    expect(listed.body.domains).toStrictEqual([]);
    expect(listed.body.effectiveUrl).toBe(settings.defaultUrl);
  });

  it("hosted-site-domains-002 keeps TXT ownership independent of a correct CNAME", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();
    const provider = installProvider();
    const hostname = `${site.publicSlug}.customer-example.net`;
    const { ownership, domain } = await addDomain(owner, site.siteId, hostname);
    dns.set(ownership.name, "TXT", ['"okou-verification=wrong"']);
    dns.set(hostname, "CNAME", [`${TARGET}.`]);

    const verified = await accept(
      verifyDomain(owner, site.siteId, domain),
      [200],
    );
    expect(
      domainOf(verified.body, domain.id).verification?.checks.ownership?.status,
    ).toBe("failed");
    expect(provider.created).toStrictEqual([]);
    await accept(
      domainsApi().selectSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId },
        body: { domainId: domain.id, expectedRevision: verified.body.revision },
      }),
      [409],
    );
  });

  it("hosted-site-domains-006 connects a root domain only through configured Apex Proxying addresses", async () => {
    const { owner, site } = await paidOwnerWithSite();
    mockEnv("HOSTED_SITE_CUSTOM_DOMAIN_APEX_ADDRESSES", "203.0.113.3");
    const dns = installDns();
    const provider = installProvider();
    provider.activate();
    const hostname = `${site.publicSlug}.net`;
    const { domain, ownership } = await addDomain(owner, site.siteId, hostname);
    expect(domain.records).toContainEqual({
      type: "A",
      name: hostname,
      value: "203.0.113.3",
    });
    dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
    dns.set(hostname, "A", ["203.0.113.3"]);

    const verified = await accept(
      verifyDomain(owner, site.siteId, domain),
      [200],
    );
    expect(domainOf(verified.body, domain.id).ready).toBeTruthy();
  });

  it("revalidates a moved hostname only after its owner restores the flattened apex", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();
    const provider = installProvider();
    provider.activate();
    const hostname = `${site.publicSlug}.net`;
    const { domain, ownership } = await addDomain(owner, site.siteId, hostname);
    dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
    flattenApex(dns, hostname);
    const verify = async () => {
      const response = await accept(
        verifyDomain(owner, site.siteId, domain),
        [200],
      );
      return domainOf(response.body, domain.id);
    };
    expect((await verify()).ready).toBeTruthy();
    provider.move();
    dns.set(hostname, "AAAA", ["2001:db8::1", "2001:db8::2"]);
    const away = await verify();
    expect(away.ready).toBeFalsy();
    expect(away.verification?.checks.dns.status).toBe("pending");
    expect(away.verification?.recordChecks[1]?.status).toBe("pending");

    flattenApex(dns, hostname);
    dns.set(ownership.name, "TXT", []);
    const missingTxt = await verify();
    expect(missingTxt.verification).toMatchObject({
      checks: { ownership: { status: "failed" } },
      recordChecks: [
        { type: "TXT", status: "failed" },
        { type: "CNAME", status: "not_checked" },
      ],
    });
    expect(provider.patches).toStrictEqual([]);

    dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
    const pending = await verify();
    expect(provider.patches).toStrictEqual([
      {
        ssl: {
          method: "http",
          type: "dv",
          settings: { min_tls_version: "1.2", tls_1_3: "on" },
        },
      },
    ]);
    expect(pending.ready).toBeFalsy();
    expect(pending.verification).toMatchObject({
      automatic: { status: "checking" },
      checks: {
        dns: { status: "passed" },
        provider: { status: "pending" },
        route: { status: "not_checked" },
      },
    });
    provider.activate();
    expect((await verify()).ready).toBeTruthy();
    expect(provider.patches).toHaveLength(1);
    expect(provider.created).toStrictEqual([hostname]);
  });

  it("retains the verified TXT answer when a flattened address lookup fails", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();
    installProvider().activate();
    const hostname = `${site.publicSlug}.net`;
    const { domain, ownership } = await addDomain(owner, site.siteId, hostname);
    dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
    flattenApex(dns, hostname);
    server.use(
      http.get("https://cloudflare-dns.com/dns-query", ({ request }) => {
        const { searchParams } = new URL(request.url);
        if (
          searchParams.get("name") === hostname &&
          searchParams.get("type") === "AAAA"
        ) {
          return HttpResponse.json({ Status: 2 });
        }
      }),
    );
    const verified = await accept(
      verifyDomain(owner, site.siteId, domain),
      [200],
    );
    expect(domainOf(verified.body, domain.id)).toMatchObject({
      ready: false,
      verification: {
        status: "unavailable",
        recordChecks: [
          { type: "TXT", status: "passed", observedValues: [ownership.value] },
          { type: "CNAME", status: "unavailable" },
        ],
      },
    });
    await accept(
      domainsApi().selectSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId },
        body: { domainId: domain.id, expectedRevision: verified.body.revision },
      }),
      [409],
    );
  });

  it.each([404, 503])(
    "blocks selection when Cloudflare cannot restart validation of a previously verified hostname (%i)",
    async (status) => {
      const { owner, site } = await paidOwnerWithSite();
      const dns = installDns();
      const provider = installProvider();
      provider.activate();
      const hostname = `www.${site.publicSlug}.net`;
      const { domain, ownership } = await addDomain(
        owner,
        site.siteId,
        hostname,
      );
      dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
      dns.set(hostname, "CNAME", [TARGET]);
      const initial = await accept(
        verifyDomain(owner, site.siteId, domain),
        [200],
      );
      expect(domainOf(initial.body, domain.id).ready).toBeTruthy();
      provider.move();
      const path = `https://api.cloudflare.com/client/v4/zones/${ZONE_ID}/custom_hostnames/:id`;
      const unavailable = () => {
        return new HttpResponse(null, { status });
      };
      server.use(
        status === 404
          ? http.get(path, unavailable)
          : http.patch(path, unavailable),
      );
      const moved = await accept(
        verifyDomain(owner, site.siteId, domain),
        [200],
      );
      const updated = domainOf(moved.body, domain.id);
      expect(updated.ready).toBeFalsy();
      expect(updated.verification?.checks.provider).toMatchObject({
        status: "failed",
        message: expect.stringContaining(
          status === 404 ? "reconnect" : "Verify",
        ),
      });
      expect(provider.created).toStrictEqual([hostname]);
      await accept(
        domainsApi().selectSiteDomain({
          headers: signIn(owner),
          params: { siteId: site.siteId },
          body: { domainId: domain.id, expectedRevision: moved.body.revision },
        }),
        [409],
      );
    },
  );

  it.each(["subdomain", "wrong CNAME", "empty answers"] as const)(
    "keeps DNS pending when address equality cannot prove flattening (%s)",
    async (scenario) => {
      const { owner, site } = await paidOwnerWithSite();
      const dns = installDns();
      installProvider().activate();
      const hostname = `${scenario === "subdomain" ? "www." : ""}${site.publicSlug}.net`;
      const { domain, ownership } = await addDomain(
        owner,
        site.siteId,
        hostname,
      );
      dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
      if (scenario !== "empty answers") {
        flattenApex(dns, hostname);
      }
      if (scenario === "wrong CNAME") {
        dns.set(hostname, "CNAME", ["elsewhere.example.net."]);
      }
      const verified = await accept(
        verifyDomain(owner, site.siteId, domain),
        [200],
      );
      expect(domainOf(verified.body, domain.id)).toMatchObject({
        ready: false,
        verification: {
          checks: {
            dns: { status: "pending" },
            route: { status: "not_checked" },
          },
        },
      });
    },
  );

  it("requires a matching website proof even for a flattened apex with active HTTPS", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();
    installProvider().activate();
    const hostname = `${site.publicSlug}.net`;
    const { domain, ownership } = await addDomain(owner, site.siteId, hostname);
    dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
    flattenApex(dns, hostname);
    server.use(
      http.get(`https://${TARGET}/.okou/domain-verification`, () => {
        return HttpResponse.json(
          { proof: null },
          { headers: { [HOSTED_DOMAIN_PROBE_HEADER]: "1" } },
        );
      }),
    );
    const verified = await accept(
      verifyDomain(owner, site.siteId, domain),
      [200],
    );
    expect(
      domainOf(verified.body, domain.id).verification?.checks.route.status,
    ).toBe("pending");
    await accept(
      domainsApi().selectSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId },
        body: { domainId: domain.id, expectedRevision: verified.body.revision },
      }),
      [409],
    );
  });

  it("hosted-site-domains-011 neither adopts nor deletes a provider hostname Okou did not create", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();
    const hostname = `${site.publicSlug}.customer-example.net`;
    const provider = installProvider({ preexisting: [hostname] });
    const { domain, ownership } = await addDomain(owner, site.siteId, hostname);
    dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
    dns.set(hostname, "CNAME", [`${TARGET}.`]);

    const conflict = await accept(
      verifyDomain(owner, site.siteId, domain),
      [409],
    );
    expect(conflict.body.error.code).toBe("DOMAIN_IN_USE");
    const removed = await accept(
      domainsApi().removeSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId, domainId: domain.id },
        body: { expectedRevision: domain.revision },
      }),
      [200],
    );
    expect(removed.body.domains).toStrictEqual([]);
    expect(provider.created).toStrictEqual([]);
    expect(provider.deleted).toStrictEqual([]);
  });

  function signInWithAppSession(actor: ApiTestUser) {
    const sessionId = `sess_${actor.userId}`;
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: true,
      toAuth: () => {
        return {
          userId: actor.userId,
          orgId: actor.orgId,
          orgRole: actor.orgRole,
          sessionId,
        };
      },
    });
    context.mocks.clerk.sessions.getSession.mockImplementation((id) => {
      return Promise.resolve({
        id,
        userId: String(id).slice("sess_".length),
        status: "active",
        expireAt: Date.parse("2100-01-01T00:00:00Z"),
      });
    });
    return { authorization: "Bearer clerk-session" };
  }

  function anonymous() {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    return {};
  }

  async function privateCustomDomainSite(
    routing: "cname" | "flattened" = "cname",
  ) {
    mockEnv("HOSTED_SITE_CUSTOM_DOMAIN_TARGET", TARGET);
    mockEnv("HOSTED_SITE_CUSTOM_DOMAIN_ZONE_ID", ZONE_ID);
    mockEnv("HOSTED_SITE_CUSTOM_DOMAIN_API_TOKEN", `token-${randomUUID()}`);
    mockEnv("HOSTED_SITE_CUSTOM_DOMAIN_WORKER", WORKER);
    const domains = domainsApi();
    const access = setupApp({ context, routes: hostedSiteAccessRoutes })(
      hostContract,
    );
    const owner = await member();
    const [, site] = await Promise.all([
      upgrade(owner),
      publishPublicSite(owner),
    ]);
    const dns = installDns();
    const provider = installProvider();
    provider.activate();
    const hostname =
      routing === "flattened"
        ? `${site.publicSlug}.net`
        : `${site.publicSlug}.customer-example.net`;
    const connect = async () => {
      const added = await accept(
        domains.addSiteDomain({
          headers: signIn(owner),
          params: { siteId: site.siteId },
          body: { hostname },
        }),
        [200],
      );
      const domain = added.body.domains.find((candidate) => {
        return candidate.hostname === hostname;
      });
      if (!domain) {
        throw new Error(`Expected ${hostname} in domain settings`);
      }
      const ownership = domain.records.find((record) => {
        return record.type === "TXT";
      });
      if (!ownership) {
        throw new Error("Expected a TXT ownership record");
      }
      dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
      if (routing === "flattened") {
        flattenApex(dns, hostname);
      } else {
        dns.set(hostname, "CNAME", [`${TARGET}.`]);
      }
      const verified = await accept(
        domains.verifySiteDomain({
          headers: signIn(owner),
          params: { siteId: site.siteId, domainId: domain.id },
          body: { expectedRevision: domain.revision },
        }),
        [200],
      );
      const selected = await accept(
        domains.selectSiteDomain({
          headers: signIn(owner),
          params: { siteId: site.siteId },
          body: {
            domainId: domain.id,
            expectedRevision: verified.body.revision,
          },
        }),
        [200],
      );
      return domainOf(selected.body, domain.id);
    };
    const makePrivate = async () => {
      const artifactAccess = setupApp({
        context,
        routes: artifactAccessRoutes,
      })(artifactAccessContract);
      await accept(
        artifactAccess.updateVisibility({
          headers: signIn(owner),
          params: { artifactId: site.siteId },
          body: { visibility: "private" },
        }),
        [200],
      );
    };
    const [domain] = await Promise.all([connect(), makePrivate()]);
    const authorizeSession = (targetOrigin: string) => {
      const verifier = randomBytes(32).toString("base64url");
      return {
        verifier,
        request: access.authorizeSiteSession({
          headers: signInWithAppSession(owner),
          params: { siteId: site.siteId },
          body: {
            origin: targetOrigin,
            codeChallenge: createHash("sha256")
              .update(verifier)
              .digest("base64url"),
            state: randomBytes(32).toString("base64url"),
          },
        }),
      };
    };
    const customOriginSession = async (targetOrigin: string) => {
      const authorization = authorizeSession(targetOrigin);
      const authorized = await accept(authorization.request, [200]);
      const code =
        new URL(authorized.body.callbackUrl).searchParams.get("code") ?? "";
      const exchanged = await accept(
        access.exchangeSiteSession({
          headers: anonymous(),
          params: { siteId: site.siteId },
          body: {
            origin: targetOrigin,
            code,
            codeVerifier: authorization.verifier,
          },
        }),
        [200],
      );
      return exchanged.body.sessionToken;
    };
    const sessionAccess = async (session: string, targetOrigin: string) => {
      anonymous();
      const response = await accept(
        access.siteAccess({
          headers: { authorization: `Bearer ${session}` },
          params: { siteId: site.siteId },
          query: { origin: targetOrigin },
        }),
        [200],
      );
      return response.body;
    };
    return {
      owner,
      site,
      origin: `https://${hostname}`,
      domain,
      domains,
      connect,
      authorizeSession,
      customOriginSession,
      sessionAccess,
    };
  }

  it("selects a flattened apex and still requires sign-in for the private site", async () => {
    const { domain, site, origin, domains } =
      await privateCustomDomainSite("flattened");
    expect(domain.verification?.recordChecks).toMatchObject([
      { type: "TXT", status: "passed" },
      {
        type: "CNAME",
        name: domain.hostname,
        value: TARGET,
        status: "passed",
        observedValues: ["192.0.2.1", "192.0.2.2", "2001:db8::1"],
      },
    ]);
    const resolved = await accept(
      domains.resolveCustomDomain({ params: { hostname: domain.hostname } }),
      [200],
    );
    expect(resolved.body?.siteId).toBe(site.siteId);
    const access = setupApp({ context, routes: hostedSiteAccessRoutes })(
      hostContract,
    );
    const response = await accept(
      access.siteAccess({
        headers: anonymous(),
        params: { siteId: site.siteId },
        query: { origin },
      }),
      [200],
    );
    expect(response.body).toMatchObject({
      allowed: false,
      decision: "authenticate",
    });
  });

  it("hosted-site-domains-010 (1/2) trusts only the exact custom origin for a private website session", async () => {
    const { origin, authorizeSession, customOriginSession, sessionAccess } =
      await privateCustomDomainSite();

    await accept(authorizeSession(`${origin}:8443`).request, [403]);
    const session = await customOriginSession(origin);

    await expect(sessionAccess(session, origin)).resolves.toMatchObject({
      allowed: true,
    });
  });

  it("hosted-site-domains-010 (2/2) does not keep a custom-origin session across domain rebinding", async () => {
    const {
      owner,
      site,
      origin,
      domain,
      domains,
      connect,
      customOriginSession,
      sessionAccess,
    } = await privateCustomDomainSite();
    const session = await customOriginSession(origin);

    await accept(
      domains.removeSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId, domainId: domain.id },
        body: { expectedRevision: domain.revision },
      }),
      [200],
    );
    await connect();

    await expect(sessionAccess(session, origin)).resolves.toMatchObject({
      allowed: false,
    });
  });

  it("hosted-site-domains-009 revokes the custom hostname when the website goes offline and keeps manual cleanup", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();
    const provider = installProvider();
    provider.activate();
    const hostname = `${site.publicSlug}.customer-example.net`;
    const { domain, ownership } = await addDomain(owner, site.siteId, hostname);
    dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
    dns.set(hostname, "CNAME", [`${TARGET}.`]);
    const verified = await accept(
      verifyDomain(owner, site.siteId, domain),
      [200],
    );
    await accept(
      domainsApi().selectSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId },
        body: { domainId: domain.id, expectedRevision: verified.body.revision },
      }),
      [200],
    );

    await host.deleteHostedSite(owner, site.publicSlug);
    const resolved = await accept(
      domainsApi().resolveCustomDomain({ params: { hostname } }),
      [200],
    );
    const settings = await accept(
      domainsApi().siteDomains({
        headers: signIn(owner),
        params: { siteId: site.siteId },
      }),
      [200],
    );
    const removing = domainOf(settings.body, domain.id);

    expect(resolved.body).toBeNull();
    expect(settings.body.selectedDomainId).toBeNull();
    expect(removing.removing).toBeTruthy();
    await accept(
      domainsApi().removeSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId, domainId: domain.id },
        body: { expectedRevision: removing.revision },
      }),
      [200],
    );
  });
});

/** Domain Connect discovery for the zone of `<site>.customer-example.net`. */
function installDomainConnect(
  dns: ReturnType<typeof installDns>,
  provider: "cloudflare" | "vercel",
  templateSupported: boolean,
  zone = "customer-example.net",
) {
  const discovery =
    provider === "cloudflare"
      ? {
          record: "api.cloudflare.com/client/v4/dns/domainconnect",
          api: "https://api.cloudflare.com/client/v4/dns/domainconnect",
          ux: "https://dash.cloudflare.com/domainconnect",
        }
      : {
          record: "domainconnect.vercel.com",
          api: "https://domainconnect.vercel.com",
          ux: "https://vercel.com/domain-connect",
        };
  dns.set(`_domainconnect.${zone}`, "TXT", [`"${discovery.record}"`]);
  server.use(
    http.get(`https://${discovery.record}/v2/${zone}/settings`, () => {
      return HttpResponse.json({
        providerId: provider,
        providerName: provider,
        urlAPI: discovery.api,
        urlSyncUX: discovery.ux,
      });
    }),
    http.get(
      `${discovery.api}/v2/domainTemplates/providers/okou.ai/services/hosted-site`,
      () => {
        return templateSupported
          ? HttpResponse.json({
              providerId: "okou.ai",
              serviceId: "hosted-site",
            })
          : new HttpResponse(null, { status: 404 });
      },
    ),
  );
  return discovery;
}

/** A Domain Connect signing key whose public half is published under `_test`. */
function publishSigningKey(
  dns: ReturnType<typeof installDns>,
  { privateKey, publicKey }: { privateKey: KeyObject; publicKey: KeyObject },
) {
  mockEnv(
    "HOSTED_SITE_DOMAIN_CONNECT_PRIVATE_KEY_BASE64",
    privateKey.export({ type: "pkcs8", format: "der" }).toString("base64"),
  );
  mockEnv("HOSTED_SITE_DOMAIN_CONNECT_KEY_HOST", "_test");
  const published = publicKey
    .export({ type: "spki", format: "der" })
    .toString("base64");
  const chunks = `p=1,a=RS256,d=${published}`.match(/.{1,200}/gu) ?? [];
  dns.set("_test.domainconnect.okou.ai", "TXT", [
    chunks
      .map((chunk) => {
        return `"${chunk}"`;
      })
      .join(" "),
  ]);
  return publicKey;
}

async function signedApplyScenario(provider: "cloudflare" | "vercel") {
  // Key generation runs off the request path while the owner publishes.
  const signingKey = promisify(generateKeyPair)("rsa", {
    modulusLength: 2048,
  });
  const { owner, site } = await paidOwnerWithSite();
  mockEnv("APP_URL", "https://app.okou.ai");
  const dns = installDns();
  const discovery = installDomainConnect(dns, provider, true);
  const publicKey = publishSigningKey(dns, await signingKey);
  const hostname = `${site.publicSlug}.customer-example.net`;
  if (provider === "cloudflare") {
    // #51958 limits Cloudflare's live apply URLs to configured hostnames.
    mockEnv("HOSTED_SITE_DOMAIN_CONNECT_CLOUDFLARE_HOSTNAMES", hostname);
  }
  const { domain } = await addDomain(owner, site.siteId, hostname);

  const setup = await accept(
    domainsApi().siteDomainSetup({
      headers: signIn(owner),
      params: { siteId: site.siteId, domainId: domain.id },
    }),
    [200],
  );
  const listed = await accept(
    domainsApi().siteDomains({
      headers: signIn(owner),
      params: { siteId: site.siteId },
    }),
    [200],
  );

  expect(setup.body.status).toBe("supported");
  const automatic = new URL(setup.body.automaticUrl ?? "");
  expect(automatic.origin).toBe(new URL(discovery.ux).origin);
  expect(automatic.pathname).toContain(
    "/providers/okou.ai/services/hosted-site/apply",
  );
  const params = [...automatic.searchParams.entries()];
  expect(params.at(-1)?.[0]).toBe("sig");
  expect(automatic.searchParams.get("domain")).toBe("customer-example.net");
  expect(automatic.searchParams.get("host")).toBe(site.publicSlug);
  expect(automatic.searchParams.get("target")).toBe("connect");
  expect(automatic.searchParams.get("redirect_uri")).toBe(
    "https://app.okou.ai/artifacts?domain-connect-return=1",
  );
  const signedParams = params.filter(([name]) => {
    return name !== "sig" && name !== "key";
  });
  const names = signedParams.map(([name]) => {
    return name;
  });
  expect(names).toStrictEqual([...names].sort());
  expect(
    verify(
      "RSA-SHA256",
      Buffer.from(new URLSearchParams(signedParams).toString()),
      publicKey,
      Buffer.from(automatic.searchParams.get("sig") ?? "", "base64"),
    ),
  ).toBeTruthy();
  expect(listed.body.selectedDomainId).toBeNull();
  expect(domainOf(listed.body, domain.id).verification).toBeNull();
}

/** Cloudflare can sign the Okou template; only the hostname rules differ. */
async function cloudflareSetup(options: {
  readonly accepted: string;
  readonly zone?: string;
  readonly hostnameOf: (publicSlug: string) => string;
}) {
  const signingKey = promisify(generateKeyPair)("rsa", {
    modulusLength: 2048,
  });
  const { owner, site } = await paidOwnerWithSite();
  const dns = installDns();
  installDomainConnect(dns, "cloudflare", true, options.zone);
  publishSigningKey(dns, await signingKey);
  mockEnv("HOSTED_SITE_DOMAIN_CONNECT_CLOUDFLARE_HOSTNAMES", options.accepted);
  const { domain } = await addDomain(
    owner,
    site.siteId,
    options.hostnameOf(site.publicSlug),
  );
  const setup = await accept(
    domainsApi().siteDomainSetup({
      headers: signIn(owner),
      params: { siteId: site.siteId, domainId: domain.id },
    }),
    [200],
  );
  return setup.body;
}

describe("hosted site custom domain setup", () => {
  it("hosted-site-domains-017 offers a signed Cloudflare apply URL for the owned domain and Okou template", async () => {
    await expect(signedApplyScenario("cloudflare")).resolves.toBeUndefined();
  });

  it("hosted-site-domains-018 offers a signed Vercel apply URL for the owned domain and Okou template", async () => {
    await expect(signedApplyScenario("vercel")).resolves.toBeUndefined();
  });

  it("hosted-site-domains-019 keeps manual DNS setup when only other templates are supported", async () => {
    mockEnv("HOSTED_SITE_DOMAIN_CONNECT_CLOUDFLARE_HOSTNAMES", "*");
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();
    installDomainConnect(dns, "cloudflare", false);
    const hostname = `${site.publicSlug}.customer-example.net`;
    const { domain } = await addDomain(owner, site.siteId, hostname);

    const setup = await accept(
      domainsApi().siteDomainSetup({
        headers: signIn(owner),
        params: { siteId: site.siteId, domainId: domain.id },
      }),
      [200],
    );

    expect(setup.body).toStrictEqual({
      status: "manual",
      providerName: "Cloudflare",
      controlPanelUrl: "https://dash.cloudflare.com/",
      automaticUrl: null,
    });
  });

  it("pf-085 a pending TXT certificate switches to HTTP without resetting TLS settings", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();
    const hostname = `${site.publicSlug}.customer-example.net`;
    const base = `https://api.cloudflare.com/client/v4/zones/${ZONE_ID}`;
    const tlsSettings = { min_tls_version: "1.2", tls_1_3: "on" };
    const patchBodies: unknown[] = [];
    let currentMethod = "txt";
    const cfId = `cf-${randomUUID()}`;
    server.use(
      http.get(`${base}/custom_hostnames/fallback_origin`, () => {
        return HttpResponse.json({
          success: true,
          result: { origin: "origin.okou.app", status: "active" },
          errors: [],
        });
      }),
      http.get(`${base}/workers/routes`, () => {
        return HttpResponse.json({
          success: true,
          result: [{ pattern: "*/*", script: WORKER }],
          errors: [],
        });
      }),
      http.get(`${base}/custom_hostnames`, () => {
        return HttpResponse.json({ success: true, result: [], errors: [] });
      }),
      http.post(`${base}/custom_hostnames`, () => {
        return HttpResponse.json({
          success: true,
          result: {
            id: cfId,
            hostname,
            status: "pending",
            ssl: {
              status: "pending_validation",
              method: currentMethod,
              settings: tlsSettings,
            },
          },
          errors: [],
        });
      }),
      http.patch(`${base}/custom_hostnames/${cfId}`, async ({ request }) => {
        patchBodies.push(await request.json());
        currentMethod = "http";
        return HttpResponse.json({
          success: true,
          result: {
            id: cfId,
            hostname,
            status: "pending",
            ssl: {
              status: "pending_validation",
              method: "http",
              settings: tlsSettings,
            },
          },
          errors: [],
        });
      }),
    );

    const { domain, ownership } = await addDomain(owner, site.siteId, hostname);
    dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
    dns.set(hostname, "CNAME", [`${TARGET}.`]);

    const verified = await accept(
      verifyDomain(owner, site.siteId, domain),
      [200],
    );
    expect(patchBodies).toStrictEqual([
      { ssl: { method: "http", type: "dv", settings: tlsSettings } },
    ]);
    expect(
      domainOf(verified.body, domain.id).verification?.checks.certificate
        ?.status,
    ).toBe("pending");
  });

  it("pf-087 certificate validation failure is actionable without new DNS records", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();
    const hostname = `${site.publicSlug}.customer-example.net`;
    const base = `https://api.cloudflare.com/client/v4/zones/${ZONE_ID}`;
    const cfId = `cf-${randomUUID()}`;
    server.use(
      http.get(`${base}/custom_hostnames/fallback_origin`, () => {
        return HttpResponse.json({
          success: true,
          result: { origin: "origin.okou.app", status: "active" },
          errors: [],
        });
      }),
      http.get(`${base}/workers/routes`, () => {
        return HttpResponse.json({
          success: true,
          result: [{ pattern: "*/*", script: WORKER }],
          errors: [],
        });
      }),
      http.get(`${base}/custom_hostnames`, () => {
        return HttpResponse.json({ success: true, result: [], errors: [] });
      }),
      http.post(`${base}/custom_hostnames`, () => {
        return HttpResponse.json({
          success: true,
          result: {
            id: cfId,
            hostname,
            status: "pending",
            ssl: {
              status: "validation_timed_out",
              method: "http",
              validation_errors: [{ message: "CAA record prevents issuance" }],
            },
          },
          errors: [],
        });
      }),
    );

    const { domain, ownership } = await addDomain(owner, site.siteId, hostname);
    dns.set(ownership.name, "TXT", [`"${ownership.value}"`]);
    dns.set(hostname, "CNAME", [`${TARGET}.`]);

    const verified = await accept(
      verifyDomain(owner, site.siteId, domain),
      [200],
    );
    const updated = domainOf(verified.body, domain.id);
    expect(updated.ready).toBeFalsy();
    expect(updated.verification?.checks.certificate).toMatchObject({
      status: "failed",
      message: expect.stringContaining("CAA record prevents issuance"),
    });
    expect(
      updated.records.map((record) => {
        return record.type;
      }),
    ).toStrictEqual(["TXT", "CNAME"]);
  });

  it("pf-088 only the saved domain serves a website and switching retains configured domains", async () => {
    const { owner, site } = await paidOwnerWithSite();
    const dns = installDns();
    const provider = installProvider();
    provider.activate();
    const firstHost = `a-${site.publicSlug}.customer-example.net`;
    const secondHost = `b-${site.publicSlug}.customer-example.net`;

    const [first, second] = await Promise.all([
      addDomain(owner, site.siteId, firstHost),
      addDomain(owner, site.siteId, secondHost),
    ]);
    dns.set(first.ownership.name, "TXT", [`"${first.ownership.value}"`]);
    dns.set(firstHost, "CNAME", [`${TARGET}.`]);
    dns.set(second.ownership.name, "TXT", [`"${second.ownership.value}"`]);
    dns.set(secondHost, "CNAME", [`${TARGET}.`]);

    const verifiedFirst = await accept(
      verifyDomain(owner, site.siteId, first.domain),
      [200],
    );
    const verifiedSecond = await accept(
      verifyDomain(
        owner,
        site.siteId,
        domainOf(verifiedFirst.body, second.domain.id),
      ),
      [200],
    );

    const selectedFirst = await accept(
      domainsApi().selectSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId },
        body: {
          domainId: first.domain.id,
          expectedRevision: verifiedSecond.body.revision,
        },
      }),
      [200],
    );
    expect(selectedFirst.body.effectiveUrl).toBe(`https://${firstHost}`);
    const [resolvedFirstA, resolvedSecondA] = await Promise.all([
      accept(
        domainsApi().resolveCustomDomain({ params: { hostname: firstHost } }),
        [200],
      ),
      accept(
        domainsApi().resolveCustomDomain({ params: { hostname: secondHost } }),
        [200],
      ),
    ]);
    expect(resolvedFirstA.body?.siteId).toBe(site.siteId);
    expect(resolvedSecondA.body).toBeNull();

    const selectedSecond = await accept(
      domainsApi().selectSiteDomain({
        headers: signIn(owner),
        params: { siteId: site.siteId },
        body: {
          domainId: second.domain.id,
          expectedRevision: selectedFirst.body.revision,
        },
      }),
      [200],
    );
    expect(selectedSecond.body.effectiveUrl).toBe(`https://${secondHost}`);
    expect(selectedSecond.body.domains).toHaveLength(2);
    const [resolvedFirstB, resolvedSecondB] = await Promise.all([
      accept(
        domainsApi().resolveCustomDomain({ params: { hostname: firstHost } }),
        [200],
      ),
      accept(
        domainsApi().resolveCustomDomain({ params: { hostname: secondHost } }),
        [200],
      ),
    ]);
    expect(resolvedFirstB.body).toBeNull();
    expect(resolvedSecondB.body?.siteId).toBe(site.siteId);
  });

  it("pf-237 keeps Cloudflare setup manual for a hostname outside the configured acceptance list", async () => {
    await expect(
      cloudflareSetup({
        accepted: "another.customer-example.net",
        hostnameOf: (slug) => {
          return `${slug}.customer-example.net`;
        },
      }),
    ).resolves.toStrictEqual({
      status: "manual",
      providerName: "Cloudflare",
      controlPanelUrl: "https://dash.cloudflare.com/",
      automaticUrl: null,
    });
  });

  it("pf-240 keeps Cloudflare setup manual for an apex hostname even when every hostname is accepted", async () => {
    const zone = `apex-${randomUUID().slice(0, 8)}.net`;
    await expect(
      cloudflareSetup({
        accepted: "*",
        zone,
        hostnameOf: () => {
          return zone;
        },
      }),
    ).resolves.toMatchObject({ status: "manual", automaticUrl: null });
  });
});
