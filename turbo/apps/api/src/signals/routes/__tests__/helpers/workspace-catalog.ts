import { createHash, randomUUID } from "node:crypto";
import { gunzipSync } from "node:zlib";
import { http, HttpResponse } from "msw";
import { connectorSkillBundleReceiptKey } from "@okouai/connectors/connector-catalog/artifacts/skill-bundles";
import {
  cronConnectorCatalogContract,
  type CatalogPromotion,
} from "@okouai/api-contracts/contracts/cron";
import { API_TEST_CONNECTOR_CATALOG } from "../../../../test-fixtures/connector-catalog";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { env, mockEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";
import { createDeferredPromise } from "../../../utils";
import { cronConnectorCatalogRoutes } from "../../cron-connector-catalog";
import { varTemplate } from "./api-bdd-firewall";

const targets = Object.freeze(
  new Map([
    ["gmail", ["gmail"]],
    ["google-drive", ["drive", "slides"]],
  ]),
);
function digest(value: string | Buffer) {
  return createHash("sha256").update(value).digest("hex");
}
function skill(slug: string, version: number) {
  const versionId = digest(slug + version);
  const storageName = "connector-skill@" + slug;
  return {
    kind: "bundled" as const,
    storageName,
    versionId,
    storageVersionPrefix: "__system__/volume/" + storageName + "/" + versionId,
    size: 117,
    archiveSize: 172,
    fileCount: 1,
  };
}

function tokenAuth(name: string, scheme = "Bearer") {
  return { headers: { Authorization: `${scheme} \${{ secrets.${name} }}` } };
}

function catalogs() {
  // The same catalog can keep Calendar on HTTP while migrating Gmail and Drive.
  const entries = API_TEST_CONNECTOR_CATALOG.connectors.filter((entry) => {
    return (
      targets.has(entry.slug) ||
      entry.slug === "google-calendar" ||
      entry.slug === "automatic-mcp-query" ||
      entry.slug === "jira" ||
      entry.slug === "figma"
    );
  });
  const baseline = {
    ...API_TEST_CONNECTOR_CATALOG,
    catalogVersion: "tools-previous",
    connectors: entries.map((entry) => {
      if (entry.slug === "jira" || entry.slug === "figma") {
        // Simulate accounts created before a required storage key changed.
        const changed = structuredClone(entry);
        const method = changed.authMethods.find((item) => {
          return item.id === "api-token";
        });
        if (
          method?.grant.kind !== "manual" ||
          method.access.kind !== "static"
        ) {
          throw new Error("Missing manual connector fixture");
        }
        const secret = entry.slug === "figma";
        const key = secret ? "FIGMA_TOKEN" : "JIRA_DOMAIN";
        const next = key + "_NEW";
        const field = method.grant.fields.find((item) => {
          return item.privateName === key;
        });
        if (!field) {
          throw new Error("Missing manual connector field");
        }
        field.privateName = next;
        const column = secret ? "secrets" : "variables";
        method.storage[column] = method.storage[column].map((name) => {
          return name === key ? next : name;
        });
        method.access.envBindings[key] =
          (secret ? "$secrets." : "$vars.") + next;
        return changed;
      }
      if (!targets.has(entry.slug)) {
        return entry;
      }
      const legacy = { ...entry, skill: skill(entry.slug, 4) };
      if (entry.slug !== "gmail" || entry.firewall.kind !== "generated") {
        return legacy;
      }
      // An HTTP permission can have the exact same name as a future MCP tool.
      return {
        ...legacy,
        firewall: {
          ...entry.firewall,
          config: {
            ...entry.firewall.config,
            apis: entry.firewall.config.apis.map((api) => {
              return {
                ...api,
                permissions: api.permissions?.map((permission) => {
                  if (permission.name === "threads.read") {
                    return { ...permission, name: "trash_message" };
                  }
                  if (permission.name === "messages.detail") {
                    return { ...permission, name: "create_filter" };
                  }
                  return permission;
                }),
              };
            }),
          },
        },
      };
    }),
  };
  const notion = API_TEST_CONNECTOR_CATALOG.connectors.find((item) => {
    return item.slug === "notion";
  });
  const datadog = API_TEST_CONNECTOR_CATALOG.connectors.find((item) => {
    return item.slug === "datadog";
  });
  if (!notion || !datadog) {
    throw new Error("Missing mixed connector fixture");
  }
  const candidate = {
    ...baseline,
    catalogVersion: "tools-next",
    artifactSchemaVersion: 5,
    connectors: [
      ...baseline.connectors.map(({ mcp, firewall, ...entry }) => {
        const services = targets.get(entry.slug);
        if (!services) {
          if (firewall.kind !== "generated") {
            throw new Error("Missing firewall");
          }
          const { config, kind: _kind, ...policy } = firewall;
          if (mcp) {
            return {
              ...entry,
              firewall: {
                servers: [
                  {
                    ...mcp,
                    id: "primary",
                    description: config.description,
                    auth: config.apis[0]?.auth,
                  },
                ],
              },
            };
          }
          return { ...entry, firewall: { ...policy, ...config } };
        }
        const servers = services.map((id) => {
          const gmail = id === "gmail";
          const permissions = gmail
            ? [
                {
                  name: "search_threads",
                  defaultPolicy: "allow",
                  category: "Mail",
                },
                { name: "trash_message", defaultPolicy: "deny" },
                { name: "send_message", defaultPolicy: "deny" },
                { name: "reply", defaultPolicy: "deny" },
                { name: "forward", defaultPolicy: "deny" },
              ]
            : [{ name: "read_" + id, defaultPolicy: "allow" }];
          return {
            id,
            transport: "streamable-http",
            endpoint: "https://" + id + "mcp.googleapis.com/mcp/v1",
            auth: tokenAuth(gmail ? "GMAIL_TOKEN" : "GOOGLE_DRIVE_TOKEN"),
            permissions,
          };
        });
        return {
          ...entry,
          firewall: { servers },
          skill: skill(entry.slug, 5),
        };
      }),
      {
        ...datadog,
        firewall: {
          billable: false,
          categories: null,
          defaultAllowed: null,
          defaultUnknownPolicy: "deny",
          apis: [
            {
              base: "https://api." + varTemplate("DATADOG_DOMAIN"),
              hostPolicy: {
                kind: "providerOwned",
                suffixes: ["us3.datadoghq.com"],
              },
              auth: tokenAuth("DATADOG_TOKEN"),
              permissions: [{ name: "read_logs", rules: ["GET /logs"] }],
            },
          ],
          servers: [
            {
              id: "logs",
              transport: "streamable-http",
              endpoint: "https://mcp.datadoghq.com/mcp",
              auth: tokenAuth("DATADOG_TOKEN"),
              permissions: [{ name: "read_logs", defaultPolicy: "allow" }],
            },
          ],
        },
      },
      {
        ...notion,
        firewall: {
          billable: false,
          categories: null,
          defaultAllowed: ["read_content"],
          defaultUnknownPolicy: "deny",
          apis: [
            {
              base: "https://files.notion.com",
              auth: tokenAuth("NOTION_TOKEN"),
              permissions: [
                { name: "read_content", rules: ["GET /files/{id}"] },
              ],
            },
            {
              base: "https://api.notion.com",
              auth: tokenAuth("NOTION_TOKEN"),
              permissions: [
                { name: "read_page", rules: ["GET /v1/pages/{id}"] },
                { name: "read_content", rules: ["GET /v1/blocks/{id}"] },
              ],
            },
          ],
          servers: [
            ...["tasks", "notes"].map((id) => {
              return {
                id,
                transport: "streamable-http",
                endpoint: "https://mcp.notion.com/" + id,
                auth: tokenAuth("NOTION_TOKEN"),
                ...(id === "tasks" ? { permissions: [] } : {}),
              };
            }),
            {
              id: "comments",
              transport: "streamable-http",
              endpoint: "https://mcp.notion.com/comments",
              auth: tokenAuth("NOTION_TOKEN", "Token"),
              permissions: [
                { name: "read_comment", defaultPolicy: "allow" },
                { name: "read_page", defaultPolicy: "deny" },
              ],
            },
            {
              id: "pages",
              transport: "streamable-http",
              endpoint: "https://mcp.notion.com/mcp",
              auth: tokenAuth("NOTION_TOKEN"),
              permissions: [{ name: "read_page", defaultPolicy: "deny" }],
            },
          ],
        },
      },
    ],
  };
  return { baseline, candidate };
}

export function workspaceCatalog(context: TestContext) {
  const { baseline, candidate } = catalogs();
  const endpoint = "https://" + randomUUID() + ".r2.example.com";
  mockEnv("S3_ENDPOINT", endpoint);
  mockEnv("S3_FORCE_PATH_STYLE", "true");
  context.mocks.s3.useRealGetObject.mockReturnValue(true);
  context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
  context.mocks.s3.useRealUploads.mockReturnValue(true);
  const prefix =
    endpoint + "/" + env("R2_USER_STORAGES_BUCKET_NAME") + "/connectors/";
  const objects = new Map<string, Buffer>();
  const snapshotReads: string[] = [];
  function publish(artifact: typeof baseline | typeof candidate) {
    const { catalogVersion, artifactSchemaVersion } = artifact;
    const bytes = Buffer.from(JSON.stringify(artifact));
    const catalogDigest = "sha256:" + digest(bytes);
    const root = "connectors/v" + artifactSchemaVersion + "/";
    const catalogKey = root + "releases/" + catalogVersion + "/catalog.json";
    objects.set(
      root + "active.json",
      Buffer.from(
        JSON.stringify({ catalogVersion, catalogDigest, catalogKey }),
      ),
    );
    objects.set(catalogKey, bytes);
    const skills = artifact.connectors.flatMap(({ slug, skill }) => {
      return skill.kind === "bundled"
        ? [
            {
              slug,
              sourceVersionId: skill.versionId,
              bundle: {
                sha256: digest(skill.versionId),
                archiveBytes: skill.archiveSize,
              },
            },
          ]
        : [];
    });
    objects.set(
      connectorSkillBundleReceiptKey(catalogDigest),
      Buffer.from(JSON.stringify({ version: 1, catalogDigest, skills })),
    );
    return catalogDigest;
  }
  const baselineHash = publish(baseline);
  const catalogHash = publish(candidate);
  function storageKey(url: string) {
    return (
      "connectors/" +
      decodeURIComponent(url.slice(prefix.length).split("?")[0] ?? "")
    );
  }
  server.use(
    http.get(prefix + "*", ({ request }) => {
      const key = storageKey(request.url);
      if (key.includes("/run-snapshots/")) {
        snapshotReads.push(key);
      }
      const buffer = objects.get(key);
      return buffer
        ? new HttpResponse(new Uint8Array(buffer), {
            headers: { "Content-Length": String(buffer.length) },
          })
        : new HttpResponse(null, { status: 404 });
    }),
    http.head(prefix + "*", () => {
      return new HttpResponse(null, { status: 404 });
    }),
    http.put(prefix + "*", async ({ request }) => {
      objects.set(
        storageKey(request.url),
        Buffer.from(await request.arrayBuffer()),
      );
      return new HttpResponse(null, { headers: { ETag: '"uploaded"' } });
    }),
  );
  const cron = setupApp({ context, routes: cronConnectorCatalogRoutes })(
    cronConnectorCatalogContract,
  );
  const headers = { authorization: "Bearer " + env("CRON_SECRET") };
  return {
    baselineHash,
    catalogHash,
    baselineSize: baseline.connectors.length,
    snapshotReads,
    runSnapshot: (): unknown => {
      const bytes = objects.get(
        "connectors/v5/run-snapshots/v1/" + catalogHash + ".json.gz",
      );
      if (!bytes) {
        throw new Error("Missing v5 Run snapshot");
      }
      return JSON.parse(gunzipSync(bytes).toString("utf8"));
    },
    restoreBaseline: () => {
      return publish(baseline);
    },
    publishNewBaseline: () => {
      return publish({ ...baseline, catalogVersion: "tools-previous-2" });
    },
    holdCandidate: () => {
      const started = createDeferredPromise<void>(context.signal);
      const released = createDeferredPromise<void>(context.signal);
      server.use(
        http.get(
          prefix + "v5/active.json",
          async () => {
            started.resolve();
            await released.promise;
            // Continue to the object store handler below.
          },
          { once: true },
        ),
      );
      return { started: started.promise, release: released.resolve };
    },
    publishChangedHttpPolicy: () => {
      const changed = structuredClone(candidate);
      const calendar = changed.connectors.find((entry) => {
        return entry.slug === "google-calendar";
      });
      if (!calendar || !("apis" in calendar.firewall)) {
        throw new Error("Missing Calendar HTTP firewall");
      }
      calendar.firewall.defaultUnknownPolicy = "deny";
      return publish(changed);
    },
    publishChangedServiceAuth: () => {
      const changed = structuredClone(candidate);
      const service = changed.connectors.find((entry) => {
        return entry.slug === "automatic-mcp-query";
      });
      const target = service?.firewall.servers?.[0];
      const headers = target?.auth?.headers;
      if (!headers) {
        throw new Error("Missing direct MCP credentials");
      }
      target.auth = { headers: { ...headers, "X-Toolsets": "changed" } };
      return publish(changed);
    },
    corruptCandidate: () => {
      objects.set(
        "connectors/v5/releases/" + candidate.catalogVersion + "/catalog.json",
        Buffer.from("{}"),
      );
    },
    corruptBundleReceipt: () => {
      objects.set(
        connectorSkillBundleReceiptKey(catalogHash),
        Buffer.from("{}"),
      );
    },
    restoreCandidate: () => {
      publish(candidate);
    },
    sync: () => {
      return accept(cron.sync({ headers }), [200]);
    },
    promote: (pins: Partial<CatalogPromotion> = {}) => {
      return cron.promote({
        headers,
        body: { baselineHash, catalogHash, ...pins },
      });
    },
  };
}
