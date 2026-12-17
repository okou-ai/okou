import { serviceResource } from "../connector-catalog/artifacts/mcp-endpoint";
import { matchFirewallRequestDecision } from "../firewall-rule-matcher";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { describe, it, expect } from "vitest";
import { connectorCatalogArtifactSchema } from "../connector-catalog/artifacts/artifacts";
import {
  connectorArtifactV5Schema,
  connectorSourceV5Schema,
} from "../connector-catalog/artifacts/v5";
import {
  parseConnectorCatalogActivePointer,
  validateCatalogV5Candidate,
  validateConnectorCatalogCandidateBytes,
} from "../connector-catalog/artifacts/loader";
import { projectRunnerConnectorFirewall } from "../firewall-metadata/runner-runtime-catalog";
import {
  connectorCatalogEntryColumns,
  readCatalogEntry,
} from "../connector-catalog/entry-columns";
import { eligiblePresets } from "../connector-catalog/artifacts/tool-policy";

function publishedCatalog() {
  const value: unknown = JSON.parse(
    readFileSync(
      new URL("./fixtures/published-v4-catalog.json", import.meta.url),
      "utf8",
    ),
  );
  return connectorCatalogArtifactSchema.parse(value);
}

function catalog() {
  const current = publishedCatalog();
  return {
    ...current,
    artifactSchemaVersion: 5,
    connectors: current.connectors.map(({ mcp, firewall, ...entry }) => {
      if (firewall.kind === "none") return { ...entry, firewall: {} };
      const { config, kind: _kind, ...policy } = firewall;
      if (!mcp) return { ...entry, firewall: { ...policy, ...config } };
      return {
        ...entry,
        firewall: {
          servers: [
            {
              id: "primary",
              ...mcp,
              description: config.description,
              auth: config.apis[0]?.auth,
            },
          ],
        },
      };
    }),
  };
}

function server(id: string) {
  return {
    id,
    transport: "streamable-http",
    endpoint: "https://" + id + "mcp.googleapis.com/mcp/v1",
    auth: { headers: { Authorization: "Bearer ${{ secrets.AHREFS_TOKEN }}" } },
  };
}

function toolServer(id: string, name: string, defaultPolicy: "allow" | "deny") {
  return {
    ...server(id),
    permissions: [{ name, defaultPolicy }],
  };
}

function toolEntry() {
  const entry = catalog().connectors.find((c) => {
    return c.slug === "ahrefs";
  });
  if (!entry) throw new Error("Missing refreshable fixture");
  return {
    ...entry,
    authMethods: entry.authMethods.filter((m) => {
      return m.grant.kind === "auth-code";
    }),
    firewall: {
      servers: [
        toolServer("docs", "read_doc", "allow"),
        toolServer("slides", "update_slides", "deny"),
      ],
    },
  };
}

function release(artifact: {
  catalogVersion: string;
  connectors: readonly unknown[];
  artifactSchemaVersion: number;
}) {
  const rawBytes = Buffer.from(JSON.stringify(artifact));
  const { catalogVersion } = artifact;
  const bytes = Buffer.from(
    JSON.stringify({
      catalogVersion,
      catalogKey: `connectors/v${artifact.artifactSchemaVersion}/releases/${catalogVersion}/catalog.json`,
      catalogDigest:
        "sha256:" + createHash("sha256").update(rawBytes).digest("hex"),
    }),
  );
  return { rawBytes, bytes };
}
function prepare(entry: unknown) {
  const { rawBytes, bytes } = release({ ...catalog(), connectors: [entry] });
  const pointer = parseConnectorCatalogActivePointer(bytes, 5);
  const [prepared] = validateCatalogV5Candidate({ pointer, rawBytes }).entries;
  if (!prepared) throw new Error("Missing prepared connector");
  return readCatalogEntry(connectorCatalogEntryColumns(prepared));
}

describe("Catalog v5", () => {
  it("projects equivalent published catalogs and immutable rows to identical execution entries", () => {
    const previous = release(publishedCatalog());
    const current = release(catalog());
    const v4 = validateConnectorCatalogCandidateBytes({
      pointer: parseConnectorCatalogActivePointer(previous.bytes, 4),
      rawBytes: previous.rawBytes,
    });
    const v5 = validateCatalogV5Candidate({
      pointer: parseConnectorCatalogActivePointer(current.bytes, 5),
      rawBytes: current.rawBytes,
    });
    expect(v4.entries).toStrictEqual(v5.entries);
    const stored = v4.artifact.connectors.map(connectorCatalogEntryColumns);
    expect(
      stored.map((row) => {
        return readCatalogEntry(row);
      }),
    ).toStrictEqual(
      v5.entries.map((entry) => {
        return readCatalogEntry(connectorCatalogEntryColumns(entry));
      }),
    );
    // Reconstruct the old wire format from the exact columns used on rollback.
    const connectors = v4.artifact.connectors.map((connector) => {
      const {
        mcp,
        permissionSummary: _summary,
        ...columns
      } = connectorCatalogEntryColumns(connector);
      return { slug: connector.slug, ...columns, ...(mcp ? { mcp } : {}) };
    });
    expect(
      connectorCatalogArtifactSchema.parse({ ...v4.artifact, connectors }),
    ).toStrictEqual(v4.artifact);
    expect(v4.entries.map(projectRunnerConnectorFirewall)).toStrictEqual(
      v5.entries.map(projectRunnerConnectorFirewall),
    );
  });

  it("verifies the release digest without interpreting a v5 pointer as a v4 upgrade", () => {
    const artifact = catalog();
    const { rawBytes, bytes } = release(artifact);
    expect(() => {
      return parseConnectorCatalogActivePointer(bytes);
    }).toThrow();
    const pointer = parseConnectorCatalogActivePointer(bytes, 5);
    const { entries } = validateCatalogV5Candidate({ pointer, rawBytes });
    expect(
      entries.map((e) => {
        return e.slug;
      }),
    ).toStrictEqual(
      artifact.connectors.map((e) => {
        return e.slug;
      }),
    );
    const direct = entries.find((e) => {
      return e.firewall.kind === "http" && e.mcp !== undefined;
    });
    if (!direct) throw new Error("Missing service connector");
    expect(direct.mcp?.servers[0]?.endpoint).toBe("https://mcp.plaud.ai/mcp");
    expect(() => {
      return validateCatalogV5Candidate({
        pointer,
        rawBytes: Buffer.concat([rawBytes, Buffer.from(" ")]),
      });
    }).toThrow();
  });
  it("keeps the exact service resource including its query and allows an independent Skill", () => {
    const entry = catalog().connectors.find((c) => {
      return c.slug === "plaud-mcp";
    });
    const endpoint = "https://mcp.plaud.ai/mcp?region=eu%2Fwest&product=test";
    const auth = {
      headers: {
        Authorization: "Bearer ${{ secrets.MCP_ACCESS_TOKEN }}",
        "X-Toolsets": "files,notes",
      },
    };
    const stored = prepare({
      ...entry,
      skill: toolEntry().skill,
      firewall: {
        servers: [
          {
            id: "primary",
            transport: "streamable-http",
            endpoint,
            description: "Plaud MCP service",
            auth,
          },
        ],
      },
    });
    expect(stored.mcp).toStrictEqual({
      servers: [{ id: "primary", transport: "streamable-http", endpoint }],
      hasHttp: false,
    });
    expect(stored.firewall).toMatchObject({
      kind: "http",
      config: {
        description: "Plaud MCP service",
        apis: [
          {
            base: "https://mcp.plaud.ai/mcp",
            auth,
            permissions: [],
          },
        ],
      },
    });
    expect(stored.skill.kind).toBe("bundled");
    expect(stored.permissionSummary.hasPermissions).toBe(false);
  });

  it("keeps automatic OAuth bound to its authenticated server alongside public routes", () => {
    const entry = catalog().connectors.find((c) => {
      return c.slug === "plaud-mcp";
    });
    const authenticated = {
      id: "notes",
      transport: "streamable-http",
      endpoint: "https://mcp.plaud.ai/mcp?region=eu",
      auth: {
        headers: { Authorization: "Bearer ${{ secrets.MCP_ACCESS_TOKEN }}" },
      },
    };
    const other = {
      ...authenticated,
      id: "help",
      endpoint: "https://mcp.plaud.ai/help",
      auth: {},
    };
    const firewall = {
      servers: [other, authenticated],
      apis: [{ base: "https://docs.plaud.ai", auth: {}, permissions: [] }],
      categories: null,
      defaultAllowed: null,
      defaultUnknownPolicy: "deny",
      billable: false,
    };
    const stored = prepare({ ...entry, firewall });
    expect(serviceResource(stored.mcp ?? undefined)?.endpoint).toBe(
      authenticated.endpoint,
    );
    expect(stored.mcp?.servers).toHaveLength(2);
    expect(() => {
      return prepare({
        ...entry,
        firewall: {
          ...firewall,
          servers: [authenticated, { ...other, auth: authenticated.auth }],
        },
      });
    }).toThrow("relationship-mismatch");
  });

  it("treats omitted and empty permission lists as unrestricted for public servers", () => {
    const entry = catalog().connectors.find((c) => {
      return c.slug === "plaud-mcp";
    });
    const publicService = {
      ...entry,
      authMethods: [
        {
          id: "public",
          label: "Public",
          description: null,
          visible: true,
          storage: { version: 1, secrets: [], variables: [] },
          grant: { kind: "none" },
          access: { kind: "none" },
          revoke: { kind: "none" },
        },
      ],
    };
    expect(prepare(publicService).mcp?.servers[0]?.endpoint).toBe(
      "https://mcp.plaud.ai/mcp",
    );
    const server = {
      id: "primary",
      transport: "streamable-http",
      endpoint: "https://mcp.plaud.ai/mcp",
      auth: {},
    };
    const unrestricted = prepare({
      ...publicService,
      firewall: { servers: [server] },
    });
    expect(unrestricted.permissionSummary.hasPermissions).toBe(false);
    expect(
      prepare({
        ...publicService,
        firewall: { servers: [{ ...server, permissions: [] }] },
      }),
    ).toStrictEqual(unrestricted);
  });

  it("indexes tools by stable server ID and marks the protected network routes", () => {
    const fixture = toolEntry();
    const stored = prepare(fixture);
    expect(stored.mcp).toMatchObject({
      servers: [
        { id: "docs", toolPermissions: { read_doc: "allow" } },
        { id: "slides", toolPermissions: { update_slides: "deny" } },
      ],
    });
    expect(stored.firewall).toMatchObject({
      kind: "mcp",
      servers: {
        docs: {
          endpoint: "https://docsmcp.googleapis.com/mcp/v1",
        },
        slides: { endpoint: "https://slidesmcp.googleapis.com/mcp/v1" },
      },
      permissions: {
        read_doc: { servers: ["docs"], defaultPolicy: "allow" },
        update_slides: { servers: ["slides"], defaultPolicy: "deny" },
      },
    });
    fixture.firewall.servers.reverse();
    expect(prepare(fixture)).toStrictEqual(stored);
    expect(stored.authMethods).toStrictEqual(fixture.authMethods);
    expect(stored.permissionSummary).toStrictEqual({
      hasToolPolicy: true,
      hasPermissions: true,
      permissionCount: 2,
      hasCategories: false,
      hasDefaultPolicyOverrides: true,
    });
  });

  it("shares a permission across HTTP and MCP and projects protected endpoints to Runner", () => {
    const entry = toolEntry();
    const api = {
      base: "https://api.ahrefs.com",
      auth: {
        headers: { Authorization: "Bearer ${{ secrets.AHREFS_TOKEN }}" },
      },
      permissions: [
        { name: "read_doc", rules: ["GET /docs"] },
        { name: "archive", rules: ["POST /archive"] },
      ],
    };
    const firewall = {
      ...entry.firewall,
      apis: [api],
      billable: false,
      categories: null,
      defaultAllowed: ["read_doc"],
      defaultUnknownPolicy: "ask",
    };
    const stored = prepare({ ...entry, firewall });
    expect(stored.permissionSummary.permissionCount).toBe(3);
    expect(stored.firewall).toMatchObject({
      permissions: {
        read_doc: { defaultPolicy: "allow", servers: ["docs"] },
        archive: { defaultPolicy: "deny" },
        update_slides: { defaultPolicy: "deny", servers: ["slides"] },
      },
    });
    const projected = projectRunnerConnectorFirewall({
      ...stored,
      slug: entry.slug,
    });
    expect(projected?.apis).toMatchObject([
      { base: api.base },
      ...entry.firewall.servers.map(({ endpoint, auth }) => {
        return { base: endpoint, auth, mcpEndpoint: endpoint };
      }),
    ]);
    expect(
      connectorArtifactV5Schema.safeParse({
        ...entry,
        firewall: { ...firewall, defaultAllowed: [] },
      }).success,
    ).toBe(false);
    expect(() => {
      return prepare({
        ...entry,
        firewall: {
          ...firewall,
          apis: [{ ...api, base: "http://api.ahrefs.com" }],
        },
      });
    }).toThrow();
  });

  it("keeps a Gmail HTTP permission editable when a blocked tool has the same name", () => {
    const mail = toolServer("mail", "messages.read", "deny");
    const stored = prepare({
      ...toolEntry(),
      slug: "gmail",
      firewall: {
        billable: false,
        categories: null,
        defaultAllowed: [],
        defaultUnknownPolicy: "deny",
        apis: [
          {
            base: "https://gmail.googleapis.com",
            auth: mail.auth,
            permissions: [
              {
                name: "messages.read",
                rules: ["GET /gmail/v1/users/me/messages"],
              },
            ],
          },
        ],
        servers: [mail, toolServer("delivery", "send_message", "deny")],
      },
    });
    if (stored.firewall.kind !== "mcp") throw new Error("Missing tool policy");
    expect(eligiblePresets("gmail", stored.firewall)).toStrictEqual([
      ["messages.read", { defaultPolicy: "deny" }],
    ]);
    expect(stored.permissionSummary).toMatchObject({
      hasPermissions: true,
      permissionCount: 1,
    });
  });

  it("uses the same inline MCP firewall for source and artifact, with no legacy split declarations", () => {
    const entry = toolEntry();
    const {
      label,
      description,
      category,
      generation,
      tags,
      authMethods,
      firewall,
    } = entry;
    const source = {
      label,
      description,
      category,
      generation,
      tags,
      authMethods,
      firewall,
    };
    expect(connectorSourceV5Schema.parse(source)).toStrictEqual(source);
    const mcp = { servers: { docs: firewall.servers[0] } };
    expect(connectorSourceV5Schema.safeParse({ ...source, mcp }).success).toBe(
      false,
    );
    for (const change of [
      { mcp },
      { permissions: { kind: "mcp" } },
      { firewall: { kind: "mcp", servers: firewall.servers } },
      { firewall: { servers: mcp.servers } },
      { firewall: { ...firewall, tools: {} } },
      { firewall: { ...firewall, apis: [] } },
    ]) {
      expect(
        connectorArtifactV5Schema.safeParse({ ...entry, ...change }).success,
      ).toBe(false);
    }
  });

  it("rejects a private binding in a public tool description", () => {
    const entry = toolEntry();
    const privateName = entry.authMethods[0]?.storage.secrets[0];
    if (!privateName) throw new Error("Missing secret binding");
    const docs = toolServer("docs", "read_doc", "allow");
    expect(() => {
      return prepare({
        ...entry,
        firewall: {
          servers: [
            {
              ...docs,
              permissions: [
                {
                  name: "read_doc",
                  defaultPolicy: "allow",
                  description: "Look up " + privateName,
                },
              ],
            },
          ],
        },
      });
    }).toThrow("public-leakage");
  });

  it("routes multiple HTTP APIs, direct services and same-name tools on one account", () => {
    const entry = toolEntry();
    const docs = toolServer("docs", "read_doc", "allow");
    const slides = toolServer("slides", "read_doc", "allow");
    const files = server("files");
    const tasks = { ...server("tasks"), permissions: [] };
    const firewall = {
      servers: [files, slides, tasks, docs],
      apis: ["https://api.ahrefs.com", "https://api2.ahrefs.com"].map(
        (base) => {
          return {
            base,
            auth: docs.auth,
            permissions: [{ name: "read_doc", rules: ["GET /docs"] }],
          };
        },
      ),
      billable: false,
      categories: null,
      defaultAllowed: ["read_doc"],
      defaultUnknownPolicy: "deny",
    };
    const stored = prepare({ ...entry, firewall });
    expect(stored.permissionSummary.permissionCount).toBe(1);
    expect(stored.firewall).toMatchObject({
      permissions: {
        read_doc: { defaultPolicy: "allow", servers: ["docs", "slides"] },
      },
    });
    expect(
      stored.mcp?.servers.map(({ id }) => {
        return id;
      }),
    ).toStrictEqual(["docs", "files", "slides", "tasks"]);
    const projected = projectRunnerConnectorFirewall({
      ...stored,
      slug: entry.slug,
    });
    expect(
      projected?.apis.map(({ base }) => {
        return base;
      }),
    ).toStrictEqual([
      ...firewall.apis.map(({ base }) => {
        return base;
      }),
      docs.endpoint,
      files.endpoint,
      slides.endpoint,
      tasks.endpoint,
    ]);
    expect(
      projected?.apis.map((api) => {
        return api.mcpEndpoint;
      }),
    ).toStrictEqual([
      undefined,
      undefined,
      docs.endpoint,
      undefined,
      slides.endpoint,
      undefined,
    ]);
    const policies = {
      [entry.slug]: {
        allow: ["read_doc"],
        deny: [],
        ask: [],
        unknownPolicy: "deny",
      },
    };
    for (const { endpoint } of [files, tasks, docs, slides]) {
      expect(
        matchFirewallRequestDecision([projected], "POST", endpoint, policies)
          .kind,
      ).toBe("allow");
    }
    expect(
      matchFirewallRequestDecision(
        [projected],
        "POST",
        "https://api.ahrefs.com/unknown",
        policies,
      ).kind,
    ).toBe("block");
    firewall.servers.reverse();
    expect(prepare({ ...entry, firewall })).toStrictEqual(stored);
    const serviceOnly = prepare({
      ...entry,
      firewall: { servers: [tasks, files] },
    });
    expect(serviceOnly.mcp?.servers).toHaveLength(2);
    expect(serviceOnly.permissionSummary.hasPermissions).toBe(false);
    // A member may still have an HTTP fallback override after a catalog switch.
    for (const storedEntry of [serviceOnly, prepare(entry)]) {
      const mcpOnly = projectRunnerConnectorFirewall({
        ...storedEntry,
        slug: entry.slug,
      });
      for (const { endpoint } of storedEntry.mcp?.servers ?? []) {
        for (const method of ["GET", "POST", "DELETE"]) {
          expect(
            matchFirewallRequestDecision([mcpOnly], method, endpoint, policies)
              .kind,
          ).toBe("allow");
        }
      }
    }
  });

  it("rejects duplicate server identities, conflicting defaults and malformed permissions", () => {
    const entry = toolEntry();
    const docs = toolServer("docs", "read_doc", "allow");
    const slides = toolServer("slides", "update_slides", "deny");
    const direct = server("docs");
    const { permissions } = docs;
    for (const servers of [
      [],
      [docs, { ...slides, id: docs.id }],
      [docs, { ...slides, endpoint: docs.endpoint }],
      [docs, toolServer("slides", "read_doc", "deny")],
      [direct, { ...slides, id: docs.id }],
      [slides, { ...direct, endpoint: slides.endpoint }],
      [{ ...docs, id: undefined }],
      [{ ...docs, id: "constructor" }],
      [{ ...docs, endpoint: "http://docs.example.com" }],
      [{ ...docs, permissions: "service" }],
      [{ ...docs, permissions: null }],
      [
        {
          ...docs,
          permissions: {
            defaultUnknownPolicy: "deny",
            tools: { read_doc: { defaultPolicy: "allow" } },
          },
        },
      ],
      [{ ...docs, permissions: [...permissions, ...permissions] }],
      [{ ...docs, permissions: [{ name: "read_doc" }] }],
      [
        {
          ...docs,
          permissions: [
            { name: "read_doc", defaultPolicy: "allow", server: "slides" },
          ],
        },
      ],
      ...["*", "__unknown__", "all"].map((name) => {
        return [toolServer("docs", name, "deny")];
      }),
    ]) {
      expect(
        connectorArtifactV5Schema.safeParse({
          ...entry,
          firewall: { servers },
        }).success,
      ).toBe(false);
    }
  });

  it("only permits templates bound to the selected OAuth method's access token on every server", () => {
    const entry = toolEntry();
    for (const envBindings of [
      {},
      { AHREFS_TOKEN: "$secrets.AHREFS_REFRESH_TOKEN" },
    ]) {
      const authMethods = entry.authMethods.map((method) => {
        return { ...method, access: { ...method.access, envBindings } };
      });
      expect(
        connectorArtifactV5Schema.safeParse({ ...entry, authMethods }).success,
      ).toBe(false);
    }
    const automatic = catalog().connectors.find((c) => {
      return c.slug === "plaud-mcp";
    });
    expect(
      connectorArtifactV5Schema.safeParse({
        ...entry,
        authMethods: automatic?.authMethods,
      }).success,
    ).toBe(false);
    const slides = toolServer("slides", "update_slides", "deny");
    for (const auth of [
      undefined,
      {},
      { headers: { Authorization: "Bearer literal" } },
      { headers: { Authorization: "Bearer ${{ secrets.OTHER_TOKEN }}" } },
      {
        headers: {
          Authorization: "Bearer ${{ secrets.AHREFS_REFRESH_TOKEN }}",
        },
      },
      { headers: { Authorization: "Bearer ${{ vars.AHREFS_TOKEN }}" } },
      { ...slides.auth, query: { key: "value" } },
    ]) {
      expect(
        connectorArtifactV5Schema.safeParse({
          ...entry,
          firewall: {
            servers: [entry.firewall.servers[0], { ...slides, auth }],
          },
        }).success,
      ).toBe(false);
    }
  });
});
