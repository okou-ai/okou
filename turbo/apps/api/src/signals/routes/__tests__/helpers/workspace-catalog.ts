import { createHash, randomUUID } from "node:crypto";
import { gunzipSync } from "node:zlib";
import {
  GetObjectCommand,
  HeadObjectCommand,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
import { connectorSkillBundleReceiptKey } from "@okouai/connectors/connector-catalog/artifacts/skill-bundles";
import {
  cronConnectorCatalogContract,
  type CatalogPromotion,
} from "@okouai/api-contracts/contracts/cron";
import { API_TEST_CONNECTOR_CATALOG } from "../../../../test-fixtures/connector-catalog";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { env, mockEnv } from "../../../../lib/env";
import { createChatCallbacksApi } from "./api-bdd-chat-callbacks";
import { installWorkflowVolumeS3Fixture } from "./workflow-volume-s3";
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
  return {
    kind: "bundled" as const,
    versionId,
    size: 117,
    archiveSize: 172,
    fileCount: 1,
  };
}

function tokenAuth(name: string, scheme = "Bearer") {
  return { headers: { Authorization: `${scheme} \${{ secrets.${name} }}` } };
}

function gmailForwardEntry() {
  const gmail = API_TEST_CONNECTOR_CATALOG.connectors.find((entry) => {
    return entry.slug === "google-gmail-mcp";
  });
  if (!gmail) {
    throw new Error("Missing standalone Gmail MCP fixture");
  }
  return {
    ...gmail,
    firewall: {
      servers: [
        {
          id: "primary",
          transport: "streamable-http",
          endpoint: "https://gmailmcp.googleapis.com/mcp/v1",
          auth: tokenAuth("GOOGLE_GMAIL_MCP_TOKEN"),
          permissions: [
            { name: "get_draft", defaultPolicy: "allow" },
            { name: "create_draft", defaultPolicy: "deny" },
            { name: "forward", defaultPolicy: "deny" },
          ],
        },
      ],
    },
  };
}

function catalogs(gmailForward: boolean) {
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
      const initial = { ...entry, skill: skill(entry.slug, 1) };
      if (entry.slug !== "gmail" || !("apis" in entry.firewall)) {
        return initial;
      }
      // An HTTP permission can have the exact same name as a future MCP tool.
      return {
        ...initial,
        firewall: {
          ...entry.firewall,
          apis: entry.firewall.apis.map((api) => {
            return {
              ...api,
              permissions: api.permissions?.map((permission) => {
                // Use the published Gmail send rule across the MCP promotion.
                if (gmailForward && permission.name === "messages.write") {
                  return { ...permission, name: "messages.send" };
                }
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
    connectors: [
      ...(gmailForward ? [gmailForwardEntry()] : []),
      ...baseline.connectors.map((entry) => {
        const services = targets.get(entry.slug);
        if (!services) {
          return entry;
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
          skill: skill(entry.slug, 2),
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

export function workspaceCatalog(
  context: TestContext,
  {
    gmailForward = false,
    slugs,
  }: { gmailForward?: boolean; slugs?: readonly string[] } = {},
) {
  const { baseline, candidate } = catalogs(gmailForward);
  if (slugs) {
    const included = ({ slug }: { slug: string }) => {
      return slugs.includes(slug);
    };
    baseline.connectors = baseline.connectors.filter(included);
    candidate.connectors = candidate.connectors.filter(included);
  }
  return setupCatalogReleases(context, { baseline, candidate });
}

export function setupCatalogReleases(
  context: TestContext,
  { baseline, candidate }: ReturnType<typeof catalogs>,
) {
  // Give each isolated release its own source and warmup lifetime.
  mockEnv("S3_ENDPOINT", "https://" + randomUUID() + ".r2.example.com");
  const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
  const candidateKey =
    "connectors/v5/releases/" + candidate.catalogVersion + "/catalog.json";
  let holdDownload: (() => Promise<void>) | undefined;
  const { objects } = installWorkflowVolumeS3Fixture(context);
  const storage = context.mocks.s3.send.getMockImplementation()!;
  const snapshotReads: string[] = [];
  const snapshotUploads: Pick<
    PutObjectCommand["input"],
    "Key" | "ContentType" | "IfNoneMatch"
  >[] = [];
  function publish(
    artifact: Omit<typeof candidate, "artifactSchemaVersion"> & {
      artifactSchemaVersion: number;
    },
  ) {
    const { catalogVersion } = artifact;
    const bytes = Buffer.from(JSON.stringify(artifact));
    const catalogDigest = "sha256:" + digest(bytes);
    const root = "connectors/v5/";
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
  const catalogHash = publish(candidate);
  const baselineHash = publish(baseline);
  // Keep chat objects on the normal storage fixture. Only the publisher's
  // bucket and prefix participate in this release sequence.
  createChatCallbacksApi(context).acceptChatObjectStorage();
  const chatStorage = context.mocks.s3.send.getMockImplementation()!;
  context.mocks.s3.send.mockImplementation(async (command, ...options) => {
    if (
      !(
        command instanceof GetObjectCommand ||
        command instanceof HeadObjectCommand ||
        command instanceof PutObjectCommand
      ) ||
      command.input.Bucket !== bucket ||
      !command.input.Key?.startsWith("connectors/")
    ) {
      return chatStorage(command, ...options);
    }
    if (command instanceof GetObjectCommand) {
      const key = command.input.Key;
      if (key === candidateKey && holdDownload) {
        const wait = holdDownload;
        holdDownload = undefined;
        await wait();
      }
      if (key?.includes("/run-snapshots/")) {
        snapshotReads.push(key);
      }
    }
    if (
      command instanceof PutObjectCommand &&
      command.input.Key?.includes("/run-snapshots/")
    ) {
      const { Key, ContentType, IfNoneMatch } = command.input;
      snapshotUploads.push({ Key, ContentType, IfNoneMatch });
    }
    return storage(command, ...options);
  });
  const cron = setupApp({ context, routes: cronConnectorCatalogRoutes })(
    cronConnectorCatalogContract,
  );
  const headers = { authorization: "Bearer " + env("CRON_SECRET") };
  return {
    baselineHash,
    catalogHash,
    baselineSize: baseline.connectors.length,
    snapshotReads,
    snapshotUploads,
    runSnapshot: (hash = catalogHash): unknown => {
      const bytes = objects.get(
        "connectors/v5/run-snapshots/v1/" + hash + ".json.gz",
      );
      if (!bytes) {
        throw new Error("Missing Run snapshot");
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
      holdDownload = () => {
        started.resolve();
        return released.promise;
      };
      return { started: started.promise, release: released.resolve };
    },
    publishUnsupported: () => {
      return publish({
        ...candidate,
        artifactSchemaVersion: 999,
        catalogVersion: "unsupported",
      });
    },
    corruptCandidate: () => {
      objects.set(candidateKey, Buffer.from("{}"));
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
