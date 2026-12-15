import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { describe, it, expect } from "vitest";
import { connectorCatalogArtifactSchema } from "../connector-catalog/artifacts/artifacts";
import {
  connectorArtifactV5Schema,
  normalizeCatalogV5Connector,
} from "../connector-catalog/artifacts/v5";
import {
  parseConnectorCatalogActivePointer,
  validateCatalogV5Candidate,
} from "../connector-catalog/artifacts/loader";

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
      return entry.mcp
        ? {
            ...entry,
            mcp: { servers: { service: entry.mcp } },
            permissions: { kind: "none" },
          }
        : { ...entry, permissions: { kind: "http" } };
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
    firewall: { kind: "none" },
    permissions: {
      kind: "mcp-tools",
      defaultUnknownPolicy: "deny",
      tools: {
        read_doc: { server: "docs", defaultPolicy: "allow" },
        update_slides: { server: "slides", defaultPolicy: "deny" },
      },
    },
  };
}
describe("Catalog v5", () => {
  it("verifies the release digest without interpreting a v5 pointer as a v4 upgrade", () => {
    const artifact = catalog();
    const rawBytes = Buffer.from(JSON.stringify(artifact));
    const { catalogVersion } = artifact;
    const bytes = Buffer.from(
      JSON.stringify({
        catalogVersion,
        catalogKey:
          "connectors/v5/releases/" + catalogVersion + "/catalog.json",
        catalogDigest:
          "sha256:" + createHash("sha256").update(rawBytes).digest("hex"),
      }),
    );
    expect(() => {
      return parseConnectorCatalogActivePointer(bytes);
    }).toThrow();
    const pointer = parseConnectorCatalogActivePointer(bytes, 5);
    const { entries } = validateCatalogV5Candidate({ pointer, rawBytes });
    expect(
      entries.map((e) => {
        return e.connector.slug;
      }),
    ).toStrictEqual(
      artifact.connectors.map((e) => {
        return e.slug;
      }),
    );
    expect(
      entries.find((e) => {
        return e.definition.kind === "none";
      })?.connector.mcp?.endpoint,
    ).toBe("https://mcp.plaud.ai/mcp");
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
    const normalized = normalizeCatalogV5Connector(
      connectorArtifactV5Schema.parse({
        ...entry,
        skill: toolEntry().skill,
        mcp: {
          servers: { service: { transport: "streamable-http", endpoint } },
        },
      }),
    );
    expect(normalized.connector.mcp?.endpoint).toBe(endpoint);
    expect(normalized.connector.skill.kind).toBe("bundled");
  });
  it("resolves an exact name on one of two servers, without exporting a direct MCP target", () => {
    const fixture = toolEntry();
    const normalized = normalizeCatalogV5Connector(
      connectorArtifactV5Schema.parse(fixture),
    );
    expect(normalized.connector.mcp).toBeUndefined();
    expect(normalized.definition).toStrictEqual({
      ...fixture.permissions,
      ...fixture.mcp,
    });
    expect(normalized.connector.authMethods).toStrictEqual(fixture.authMethods);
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
  it("rejects unbound servers, ambiguous permissions, wildcard, query drift and invalid auth", () => {
    const fixture = toolEntry();
    const {
      permissions,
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
      { permissions: { ...permissions, defaultUnknownPolicy: "allow" } },
      ...[undefined, "absent"].map((server) => {
        return {
          permissions: {
            ...permissions,
            tools: {
              ...permissions.tools,
              read_doc: { server, defaultPolicy: "allow" },
            },
          },
        };
      }),
      {
        permissions: {
          ...permissions,
          tools: {
            ...permissions.tools,
            __unknown__: { server: "docs", defaultPolicy: "allow" },
          },
        },
      },
      {
        authMethods: catalog().connectors.find((c) => {
          return c.slug === "plaud-mcp";
        })?.authMethods,
      },
      { permissions: { kind: "http" } },
    ]) {
      expect(
        connectorArtifactV5Schema.safeParse({ ...fixture, ...change }).success,
      ).toBe(false);
    }
  });
});
