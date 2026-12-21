import { serviceResource } from "../connector-catalog/artifacts/mcp-endpoint";
import { matchFirewallRequestDecision } from "../firewall-rule-matcher";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { describe, it, expect } from "vitest";
import {
  connectorCatalogArtifactSchema,
  connectorCatalogArtifactConnectorSchema,
} from "../connector-catalog/artifacts/artifacts";
import {
  parseConnectorCatalogActivePointer,
  validateConnectorCatalogCandidateBytes,
} from "../connector-catalog/artifacts/loader";
import { projectRunnerConnectorFirewall } from "../firewall-metadata/runner-runtime-catalog";
import { connectorCatalogEntryColumns } from "../connector-catalog/entry-columns";
import {
  eligiblePresets,
  productAllowsTool,
} from "../connector-catalog/artifacts/tool-policy";

function catalog() {
  const value: unknown = JSON.parse(
    readFileSync(
      new URL("./fixtures/published-catalog.json", import.meta.url),
      "utf8",
    ),
  );
  return connectorCatalogArtifactSchema.parse(value);
}

function server(id: string) {
  return {
    id,
    transport: "streamable-http",
    endpoint: "https://" + id + "mcp.googleapis.com/mcp/v1",
    auth: { headers: { Authorization: "Bearer ${{ secrets.ASANA_TOKEN }}" } },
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
    return c.slug === "asana";
  });
  if (!entry) throw new Error("Missing refreshable fixture");
  return {
    ...entry,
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
  const pointer = parseConnectorCatalogActivePointer(bytes);
  const [prepared] = validateConnectorCatalogCandidateBytes({
    pointer,
    rawBytes,
  }).entries;
  if (!prepared) throw new Error("Missing prepared connector");
  return connectorCatalogEntryColumns(prepared);
}

describe("Connector catalog firewalls", () => {
  it("preserves published connector order and checks the digest before projecting routes", () => {
    const artifact = catalog();
    const { rawBytes, bytes } = release(artifact);
    const pointer = parseConnectorCatalogActivePointer(bytes);
    const { entries } = validateConnectorCatalogCandidateBytes({
      pointer,
      rawBytes,
    });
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
      return e.firewall.kind === "http" && e.mcp !== null;
    });
    if (!direct) throw new Error("Missing service connector");
    expect(direct.mcp?.servers[0]?.endpoint).toBe("https://mcp.plaud.ai/mcp");
    expect(() => {
      return validateConnectorCatalogCandidateBytes({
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
    expect(serviceResource(stored.mcp)?.endpoint).toBe(authenticated.endpoint);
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
    expect(() => {
      return prepare({
        ...entry,
        firewall: {
          ...firewall,
          apis: [
            {
              base: "https://docs.plaud.ai",
              auth: authenticated.auth,
              permissions: [],
            },
          ],
        },
      });
    }).toThrow(
      expect.objectContaining({ relationshipRule: "mcp-firewall-contract" }),
    );
  });

  it("rejects MCP routes sharing a query-free base with another service or HTTP API", () => {
    const entry = toolEntry();
    const docs = server("docs");
    const first = { ...docs, endpoint: docs.endpoint + "?team=a" };
    const second = { ...server("slides"), endpoint: docs.endpoint + "?team=b" };
    for (const firewall of [
      { servers: [first, second] },
      {
        servers: [first],
        apis: [{ base: docs.endpoint, auth: docs.auth, permissions: [] }],
        categories: null,
        defaultAllowed: null,
        defaultUnknownPolicy: "deny",
        billable: false,
      },
    ]) {
      expect(() => {
        return prepare({ ...entry, firewall });
      }).toThrow(
        expect.objectContaining({ relationshipRule: "mcp-firewall-contract" }),
      );
    }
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
    expect(unrestricted.mcp?.servers[0]?.endpoint).toBe(server.endpoint);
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
      base: "https://api.asana.com",
      auth: {
        headers: { Authorization: "Bearer ${{ secrets.ASANA_TOKEN }}" },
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
      connectorCatalogArtifactConnectorSchema.safeParse({
        ...entry,
        firewall: { ...firewall, defaultAllowed: [] },
      }).success,
    ).toBe(false);
    expect(() => {
      return prepare({
        ...entry,
        firewall: {
          ...firewall,
          apis: [{ ...api, base: "http://api.asana.com" }],
        },
      });
    }).toThrow();
  });

  it("prevents standalone Gmail MCP grants from bypassing review or replacing draft attachments", () => {
    for (const name of [
      "send_message",
      "reply",
      "forward",
      "update_draft",
      "batch_request",
      "create_forwarding_address",
    ]) {
      expect(productAllowsTool("google-gmail-mcp", name)).toBe(false);
    }
    for (const name of ["search_threads", "get_message", "create_draft"]) {
      expect(productAllowsTool("google-gmail-mcp", name)).toBe(true);
    }
    expect(productAllowsTool("gmail", "update_draft")).toBe(true);
  });

  it.each(["gmail", "google-gmail-mcp"])(
    "limits the %s forward exception to the official full MCP endpoint",
    (slug) => {
      const endpoint = "https://gmailmcp.googleapis.com/mcp/v1";
      const trusted = { enabled: true, endpoint };
      expect(productAllowsTool(slug, "forward", trusted)).toBe(true);
      expect(
        productAllowsTool(slug, "forward", { ...trusted, enabled: false }),
      ).toBe(false);
      expect(
        productAllowsTool(slug, "forward", {
          ...trusted,
          endpoint: endpoint + "self",
        }),
      ).toBe(false);
      for (const name of [
        "send_message",
        "reply",
        "forward_message",
        "create_forwarding_address",
      ]) {
        expect(productAllowsTool(slug, name, trusted)).toBe(false);
      }
    },
  );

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

  it("rejects invalid server, tool and API declarations", () => {
    const entry = toolEntry();
    const { firewall } = entry;
    for (const change of [
      { firewall: { servers: { docs: firewall.servers[0] } } },
      { firewall: { ...firewall, tools: {} } },
      { firewall: { ...firewall, apis: [] } },
    ]) {
      expect(
        connectorCatalogArtifactConnectorSchema.safeParse({
          ...entry,
          ...change,
        }).success,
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
      apis: ["https://api.asana.com", "https://api2.asana.com"].map((base) => {
        return {
          base,
          auth: docs.auth,
          permissions: [{ name: "read_doc", rules: ["GET /docs"] }],
        };
      }),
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
        "https://api.asana.com/unknown",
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
        connectorCatalogArtifactConnectorSchema.safeParse({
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
      { ASANA_TOKEN: "$secrets.ASANA_REFRESH_TOKEN" },
    ]) {
      const authMethods = entry.authMethods.map((method) => {
        return { ...method, access: { ...method.access, envBindings } };
      });
      expect(
        connectorCatalogArtifactConnectorSchema.safeParse({
          ...entry,
          authMethods,
        }).success,
      ).toBe(false);
    }
    const automatic = catalog().connectors.find((c) => {
      return c.slug === "plaud-mcp";
    });
    expect(
      connectorCatalogArtifactConnectorSchema.safeParse({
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
          Authorization: "Bearer ${{ secrets.ASANA_REFRESH_TOKEN }}",
        },
      },
      { headers: { Authorization: "Bearer ${{ vars.ASANA_TOKEN }}" } },
      { ...slides.auth, query: { key: "value" } },
    ]) {
      expect(
        connectorCatalogArtifactConnectorSchema.safeParse({
          ...entry,
          firewall: {
            servers: [entry.firewall.servers[0], { ...slides, auth }],
          },
        }).success,
      ).toBe(false);
    }
  });
});
