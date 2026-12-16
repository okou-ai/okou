import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { describe, it, expect } from "vitest";
import { connectorCatalogArtifactSchema } from "../connector-catalog/artifacts/artifacts";
import {
  connectorArtifactV5Schema,
  serviceMcp,
} from "../connector-catalog/artifacts/v5";
import {
  parseConnectorCatalogActivePointer,
  validateCatalogV5Candidate,
} from "../connector-catalog/artifacts/loader";
import { connectorCatalogEntryColumns } from "../connector-catalog/entry-columns";

function catalog() {
  const value: unknown = JSON.parse(
    readFileSync(
      new URL("./fixtures/published-v4-catalog.json", import.meta.url),
      "utf8",
    ),
  );
  const current = connectorCatalogArtifactSchema.parse(value);
  return {
    ...current,
    artifactSchemaVersion: 5,
    connectors: current.connectors.map((entry) => {
      return {
        ...entry,
        mcp: entry.mcp ? { servers: { service: entry.mcp } } : undefined,
        firewall:
          entry.firewall.kind === "generated"
            ? { ...entry.firewall, kind: "http" }
            : entry.firewall,
      };
    }),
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
    mcp: {
      servers: {
        docs: {
          transport: "streamable-http",
          endpoint: "https://docsmcp.googleapis.com/mcp/v1",
        },
        slides: {
          transport: "streamable-http",
          endpoint: "https://slidesmcp.googleapis.com/mcp/v1",
        },
      },
    },
    firewall: {
      kind: "mcp",
      defaultUnknownPolicy: "deny",
      tools: {
        read_doc: { server: "docs", defaultPolicy: "allow" },
        update_slides: { server: "slides", defaultPolicy: "deny" },
      },
    },
  };
}
function release(artifact: {
  catalogVersion: string;
  connectors: readonly unknown[];
}) {
  const rawBytes = Buffer.from(JSON.stringify(artifact));
  const { catalogVersion } = artifact;
  const bytes = Buffer.from(
    JSON.stringify({
      catalogVersion,
      catalogKey: "connectors/v5/releases/" + catalogVersion + "/catalog.json",
      catalogDigest:
        "sha256:" + createHash("sha256").update(rawBytes).digest("hex"),
    }),
  );
  return { rawBytes, bytes };
}
describe("Catalog v5", () => {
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
    expect(serviceMcp(direct)?.endpoint).toBe("https://mcp.plaud.ai/mcp");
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
    const direct = connectorArtifactV5Schema.parse({
      ...entry,
      skill: toolEntry().skill,
      mcp: {
        servers: { service: { transport: "streamable-http", endpoint } },
      },
    });
    const stored = connectorCatalogEntryColumns(direct);
    expect(stored.mcp).toEqual({
      servers: { service: { transport: "streamable-http", endpoint } },
    });
    expect(serviceMcp(direct)?.endpoint).toBe(endpoint);
    expect(stored.firewall.kind).toBe("http");
    expect(stored.skill.kind).toBe("bundled");
    expect(stored.permissionSummary.hasPermissions).toBe(false);
  });
  it("resolves an exact name on one of two servers, without exporting a direct MCP target", () => {
    const fixture = toolEntry();
    const entry = connectorArtifactV5Schema.parse(fixture);
    const stored = connectorCatalogEntryColumns(entry);
    expect(serviceMcp(entry)).toBeUndefined();
    expect(stored.mcp).toStrictEqual(fixture.mcp);
    expect(stored.firewall).toStrictEqual(fixture.firewall);
    expect(stored.authMethods).toStrictEqual(fixture.authMethods);
    expect(stored.permissionSummary).toStrictEqual({
      hasPermissions: true,
      permissionCount: 2,
      hasCategories: false,
      hasDefaultPolicyOverrides: true,
    });
  });
  it("rejects multiple servers for direct HTTP access and mixed firewall rules", () => {
    const http = catalog().connectors.find((entry) => {
      return entry.slug === "ahrefs";
    });
    if (!http) throw new Error("Missing HTTP fixture");
    const { mcp, firewall } = toolEntry();
    expect(connectorArtifactV5Schema.safeParse({ ...http, mcp }).success).toBe(
      false,
    );
    expect(
      connectorArtifactV5Schema.safeParse({
        ...http,
        firewall: { ...http.firewall, tools: firewall.tools },
      }).success,
    ).toBe(false);
  });
  it("rejects a private binding in a public tool description", () => {
    const entry = toolEntry();
    const privateName = entry.authMethods[0]?.storage.secrets[0];
    if (!privateName) throw new Error("Missing secret binding");
    const { tools } = entry.firewall;
    const { rawBytes, bytes } = release({
      ...catalog(),
      connectors: [
        {
          ...entry,
          firewall: {
            ...entry.firewall,
            tools: {
              ...tools,
              read_doc: {
                ...tools.read_doc,
                description: "Look up " + privateName,
              },
            },
          },
        },
      ],
    });
    const pointer = parseConnectorCatalogActivePointer(bytes, 5);
    expect(() => {
      return validateCatalogV5Candidate({ pointer, rawBytes });
    }).toThrow("public-leakage");
  });
  it("rejects a tool account whose refreshable access token has no runtime binding", () => {
    const entry = toolEntry();
    const authMethods = entry.authMethods.map((method) => {
      return { ...method, access: { ...method.access, envBindings: {} } };
    });
    expect(
      connectorArtifactV5Schema.safeParse({ ...entry, authMethods }).success,
    ).toBe(false);
  });
  it("rejects unbound servers, ambiguous tool mappings, wildcard, query drift and invalid auth", () => {
    const fixture = toolEntry();
    const {
      firewall,
      mcp: { servers },
    } = fixture;
    for (const change of [
      { mcp: { servers: {} } },
      { mcp: { servers: { ...servers, slides: servers.docs } } },
      {
        mcp: {
          servers: {
            ...servers,
            docs: { ...servers.docs, endpoint: "http://docs.example.com" },
          },
        },
      },
      { firewall: { ...firewall, defaultUnknownPolicy: "allow" } },
      ...[undefined, "absent"].map((server) => {
        return {
          firewall: {
            ...firewall,
            tools: {
              ...firewall.tools,
              read_doc: { server, defaultPolicy: "allow" },
            },
          },
        };
      }),
      {
        firewall: {
          ...firewall,
          tools: {
            ...firewall.tools,
            __unknown__: { server: "docs", defaultPolicy: "allow" },
          },
        },
      },
      {
        authMethods: catalog().connectors.find((c) => {
          return c.slug === "plaud-mcp";
        })?.authMethods,
      },
      { mcp: undefined },
      { firewall: { kind: "none" } },
      { firewall: { ...firewall, tools: {} } },
    ]) {
      expect(
        connectorArtifactV5Schema.safeParse({ ...fixture, ...change }).success,
      ).toBe(false);
    }
  });
});
