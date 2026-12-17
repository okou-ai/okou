import { createHash } from "node:crypto";
import { prepareConnectorCatalog } from "../connector-catalog/artifacts/prepare";
import { readFileSync } from "node:fs";

import {
  connectorCatalogArtifactSchema,
  type ConnectorCatalogArtifact,
  type ConnectorCatalogArtifactConnector,
} from "../connector-catalog/artifacts/artifacts";
import { AUTOMATIC_MCP_RUNTIME_BEARER_TEMPLATE } from "../connector-catalog/artifacts/mcp-auth";
import {
  parseConnectorCatalogActivePointer,
  validateConnectorCatalogCandidateBytes,
} from "../connector-catalog/artifacts/loader";
import {
  connectorCatalogExecutableCapabilityState,
  evaluateConnectorCatalogCompatibility,
} from "../connector-catalog/compatibility";
import {
  connectorCatalogFirewallConfig,
  deriveConnectorCatalogFirewallBaseUrls,
} from "../connector-catalog/artifacts/relationships";
import {
  createRunnerRuntimeFirewallCatalog,
  projectRunnerRuntimeFirewall,
} from "../firewall-metadata/runner-runtime-catalog";

function configuredMcpArtifact(headers: Record<string, string>) {
  const artifact = publishedCatalog();
  plaudServer(artifact).auth = { headers };
  return artifact;
}

function publishedCatalog() {
  const value: unknown = JSON.parse(
    readFileSync(
      new URL("./fixtures/published-catalog.json", import.meta.url),
      "utf8",
    ),
  );
  return connectorCatalogArtifactSchema.parse(value);
}

function plaudServer(artifact: ConnectorCatalogArtifact) {
  const server = requiredConnector(artifact, "plaud-mcp").firewall.servers?.[0];
  if (!server) throw new Error("Missing Plaud server");
  return server;
}

function plaudEntry(artifact: ConnectorCatalogArtifact) {
  const entry = prepareConnectorCatalog(artifact).connectors.find(
    ({ slug }) => {
      return slug === "plaud-mcp";
    },
  );
  if (!entry) throw new Error("Missing Plaud entry");
  return entry;
}

function requiredConnector(
  artifact: ConnectorCatalogArtifact,
  slug: string,
): ConnectorCatalogArtifactConnector {
  const connector = artifact.connectors.find((candidate) => {
    return candidate.slug === slug;
  });
  if (connector === undefined) {
    throw new Error(`Missing published fixture connector: ${slug}`);
  }
  return connector;
}

function catalogPointer(catalogVersion: string, rawBytes: Uint8Array) {
  return {
    catalogVersion,
    catalogKey: `connectors/v5/releases/${catalogVersion}/catalog.json`,
    catalogDigest: `sha256:${createHash("sha256").update(rawBytes).digest("hex")}`,
  };
}

function candidate(
  artifact: Omit<ConnectorCatalogArtifact, "artifactSchemaVersion"> & {
    artifactSchemaVersion: number;
  },
) {
  const rawBytes = Buffer.from(JSON.stringify(artifact));
  return {
    pointer: catalogPointer(artifact.catalogVersion, rawBytes),
    rawBytes,
  };
}

function decode(artifact: ConnectorCatalogArtifact) {
  return validateConnectorCatalogCandidateBytes(candidate(artifact)).artifact;
}

function filteredMethods(artifact: ConnectorCatalogArtifact) {
  return evaluateConnectorCatalogCompatibility({
    artifact,
    capability: connectorCatalogExecutableCapabilityState({
      isConfigured: () => {
        return true;
      },
    }),
  });
}

describe("Connector catalog reader", () => {
  it("projects the variables and host policies needed to resolve execution base URLs", () => {
    const tenantBase = "https://${{ vars.TENANT }}.example.com";
    const regionalBase =
      "https://api.example.com/${{ vars.REGION }}/${{ vars.TENANT }}";
    const hostPolicy = {
      kind: "providerOwned" as const,
      exactHosts: ["tenant.example.com"],
    };
    const result = deriveConnectorCatalogFirewallBaseUrls([
      { base: regionalBase, auth: {} },
      { base: "https://status.example.com", auth: {} },
      {
        base: tenantBase,
        auth: { headers: { Authorization: "Bearer ${{ secrets.TOKEN }}" } },
        hostPolicy,
      },
    ]);

    expect(result).toStrictEqual({
      baseUrlVarNames: ["REGION", "TENANT"],
      baseUrlTemplates: [
        { base: tenantBase, credentialed: true, hostPolicy },
        { base: regionalBase, credentialed: false },
      ],
    });
  });

  it("reads published HTTP contracts and preserves Plaud metadata without a skill", () => {
    const artifact = publishedCatalog();
    const decoded = decode(artifact);
    expect(decoded).toEqual(artifact);
    const plaud = requiredConnector(decoded, "plaud-mcp");
    expect(plaudServer(decoded)).toMatchObject({
      transport: "streamable-http",
      endpoint: "https://mcp.plaud.ai/mcp",
    });
    expect(plaud.skill).toEqual({ kind: "none" });
    expect(
      filteredMethods(decoded).find((method) => {
        return method.connectorSlug === "plaud-mcp";
      }),
    ).toBeUndefined();
  });

  it("preserves the bundled Skill version and archive metadata", () => {
    const artifact = publishedCatalog();

    const decoded = decode(artifact);
    expect(decoded).toEqual(artifact);
    const skillConnector = requiredConnector(decoded, "019sms");
    expect(skillConnector.skill).toStrictEqual({
      kind: "bundled",
      versionId:
        "8a4b16358576e79605485937b68623bf85e12ff932ef36a983a032d7ebb2245c",
      size: 15892,
      archiveSize: 4528,
      fileCount: 1,
    });
  });

  it.each([
    { size: -1 },
    { archiveSize: 0 },
    { fileCount: 65 },
    { versionId: "malformed" },
  ])("rejects invalid bundle metadata %j", (change) => {
    const artifact = publishedCatalog();
    const entry = requiredConnector(artifact, "019sms");
    Object.assign(entry.skill, change);
    expect(() => {
      decode(artifact);
    }).toThrow("invalid-artifact");
  });

  it("rejects shared source versions between Skill owners", () => {
    const artifact = publishedCatalog();
    const first = requiredConnector(artifact, "019sms");
    const second = requiredConnector(artifact, "ahrefs");
    if (first.skill.kind !== "bundled" || second.skill.kind !== "bundled") {
      throw new Error("Expected bundled Skill fixtures");
    }
    second.skill = { ...second.skill, versionId: first.skill.versionId };
    expect(() => {
      decode(artifact);
    }).toThrow(
      expect.objectContaining({
        code: "relationship-mismatch",
        relationshipRule: "duplicate-skill-version-owner",
      }),
    );
  });

  it("binds candidates to the supported schema, release, and digest", () => {
    const artifact = publishedCatalog();
    const args = candidate(artifact);
    expect(validateConnectorCatalogCandidateBytes(args).artifact).toEqual(
      artifact,
    );
    for (const artifactSchemaVersion of [0, 999]) {
      expect(() => {
        validateConnectorCatalogCandidateBytes(
          candidate({ ...artifact, artifactSchemaVersion }),
        );
      }).toThrow("unsupported-schema");
    }
    expect(() => {
      validateConnectorCatalogCandidateBytes({
        ...args,
        pointer: catalogPointer("another-release", args.rawBytes),
      });
    }).toThrow("invalid-reference");
    expect(() => {
      validateConnectorCatalogCandidateBytes({
        ...args,
        pointer: {
          ...args.pointer,
          catalogDigest: `sha256:${"0".repeat(64)}`,
        },
      });
    }).toThrow("digest-mismatch");
  });

  it("validates AWS firewall rules through the shared semantic parser", () => {
    const artifact = publishedCatalog();
    const connector = requiredConnector(artifact, "019sms");
    if (!("apis" in connector.firewall)) {
      throw new Error("Expected HTTP firewall fixture");
    }
    const api = connector.firewall.apis[0];
    const permission = api?.permissions?.[0];
    if (api === undefined || permission === undefined) {
      throw new Error("Expected firewall permission fixture");
    }
    api.auth = {
      awsSigv4: {
        accessKeyId: "${{ vars.SMS019_USERNAME }}",
        secretAccessKey: "${{ secrets.SMS019_API_TOKEN }}",
      },
    };
    permission.rules = ["POST / AWS sigv4=ec2 action=DescribeInstances"];
    expect(decode(artifact)).toEqual(artifact);

    delete api.auth.awsSigv4;
    expect(() => {
      decode(artifact);
    }).toThrow(
      expect.objectContaining({
        code: "relationship-mismatch",
        relationshipRule: "invalid-firewall-permission",
      }),
    );

    api.auth.awsSigv4 = {
      accessKeyId: "${{ vars.SMS019_USERNAME }}",
      secretAccessKey: "${{ secrets.SMS019_API_TOKEN }}",
    };
    permission.rules = ["POST / AWS action=DescribeInstances"];
    expect(() => {
      decode(artifact);
    }).toThrow(
      expect.objectContaining({
        code: "relationship-mismatch",
        relationshipRule: "invalid-firewall-permission",
      }),
    );
  });

  it("loads candidates only from the canonical release path", () => {
    const artifact = publishedCatalog();
    const { pointer, rawBytes } = candidate(artifact);
    const pointerBytes = Buffer.from(JSON.stringify(pointer));
    expect(parseConnectorCatalogActivePointer(pointerBytes)).toEqual(pointer);
    const loaded = validateConnectorCatalogCandidateBytes({
      pointer,
      rawBytes,
    });
    expect(loaded.pointer).toEqual(pointer);
    expect(loaded.byteLength).toBe(rawBytes.byteLength);
    expect(loaded.artifact).toEqual(artifact);
    for (const catalogKey of [
      "connectors/v5/active.json",
      "connectors/v5/releases/other/catalog.json",
      `connectors/v999/releases/${artifact.catalogVersion}/catalog.json`,
    ]) {
      const invalidPointer = { ...pointer, catalogKey };
      expect(() => {
        parseConnectorCatalogActivePointer(
          Buffer.from(JSON.stringify(invalidPointer)),
        );
      }).toThrow("invalid-pointer");
      expect(() => {
        validateConnectorCatalogCandidateBytes({
          pointer: invalidPointer,
          rawBytes,
        });
      }).toThrow("invalid-pointer");
    }
  });

  it("classifies protocol only from metadata despite crossed slug names", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
    const http = requiredConnector(artifact, "019sms");
    plaud.slug = "recording-tools";
    http.slug = "messages-mcp";
    const decoded = decode(artifact);
    expect(
      requiredConnector(decoded, "recording-tools").firewall.servers,
    ).toEqual(plaud.firewall.servers);
    expect(
      requiredConnector(decoded, "messages-mcp").firewall.servers,
    ).toBeUndefined();
    const filtered = filteredMethods(decoded);
    expect(
      filtered.find((method) => {
        return method.connectorSlug === "recording-tools";
      }),
    ).toBeUndefined();
    expect(
      filtered.filter((method) => {
        return method.connectorSlug === "messages-mcp";
      }),
    ).toEqual([]);
  });

  it.each([
    "?login",
    "?tag=one&tag=two&empty=&encoded=a%20b&literal=a+b&slash=%2f",
    "?token=public-mode",
  ])("retains the complete MCP endpoint query %s", (query) => {
    const artifact = publishedCatalog();
    const endpoint = `https://mcp.plaud.ai/mcp${query}`;
    plaudServer(artifact).endpoint = endpoint;
    const accepted = plaudEntry(decode(artifact));
    expect(accepted.mcp?.servers[0]?.endpoint).toBe(endpoint);
    expect(connectorCatalogFirewallConfig(accepted)?.apis[0]?.base).toBe(
      "https://mcp.plaud.ai/mcp",
    );
  });

  it.each([
    "http://mcp.example.com/mcp",
    "https://user:secret@mcp.example.com/mcp",
    "https://mcp.example.com/mcp#fragment",
    "https://127.0.0.1/mcp",
    "https://mcp.internal/mcp",
    "https://mcp.example.com/{tenant}",
    "https://mcp.example.com/mcp?tenant={tenant}",
  ])("rejects unsafe MCP endpoints: %s", (endpoint) => {
    const artifact = publishedCatalog();
    plaudServer(artifact).endpoint = endpoint;
    expect(() => {
      decode(artifact);
    }).toThrow("invalid-artifact");
  });

  it("executes no-auth MCP without a provider registration", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
    plaudServer(artifact).auth = {};
    plaud.authMethods = [
      {
        id: "public",
        label: "Connect",
        description: null,
        visible: true,
        storage: { version: 1, secrets: [], variables: [] },
        grant: { kind: "none" },
        access: { kind: "none" },
        revoke: { kind: "none" },
      },
    ];
    expect(
      filteredMethods(decode(artifact)).find((method) => {
        return method.connectorSlug === "plaud-mcp";
      }),
    ).toBeUndefined();
    plaud.firewall = {};
    expect(() => {
      decode(artifact);
    }).toThrow("invalid-artifact");
  });

  it("executes manual MCP through the shared credential capability", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
    const http = requiredConnector(artifact, "019sms");
    plaud.authMethods = http.authMethods;
    plaudServer(artifact).auth = {
      headers: { Authorization: "Bearer ${{ secrets.SMS019_API_TOKEN }}" },
    };
    artifact.connectors = [plaud];
    const filtered = filteredMethods(decode(artifact));
    expect(filtered).toEqual([]);
  });

  it("rejects mismatched Automatic token storage and access bindings", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
    for (const method of plaud.authMethods) {
      if (method.access.kind === "automatic") {
        method.access.inputs.accessToken = "$secrets.UNRELATED_TOKEN";
      }
    }
    expect(() => {
      decode(artifact);
    }).toThrow("invalid-artifact");
  });

  it("rejects private names in public endpoints", () => {
    const artifact = publishedCatalog();
    plaudServer(artifact).endpoint =
      "https://mcp.plaud.ai/PLAUD_MCP_ACCESS_TOKEN";
    expect(() => {
      decode(artifact);
    }).toThrow("public-leakage");
  });

  it("rejects manual MCP authentication that rewrites the fixed endpoint", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
    const http = requiredConnector(artifact, "019sms");
    plaud.authMethods = http.authMethods;
    artifact.connectors = [plaud];
    const server = plaudServer(artifact);
    server.auth = {
      headers: { Authorization: "Bearer ${{ secrets.SMS019_API_TOKEN }}" },
    };
    expect(decode(artifact).connectors).toHaveLength(1);
    server.auth.base = "https://other.example.com/mcp";
    expect(() => {
      decode(artifact);
    }).toThrow("invalid-artifact");
  });

  it("accepts catalog-owned OAuth bearer auth for Automatic MCP", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
    plaudServer(artifact).auth = {
      headers: { Authorization: AUTOMATIC_MCP_RUNTIME_BEARER_TEMPLATE },
    };

    expect(requiredConnector(decode(artifact), "plaud-mcp").firewall).toEqual(
      plaud.firewall,
    );
  });

  it("rejects noncanonical catalog auth for Automatic MCP", () => {
    const invalidAuth = [
      {
        headers: {
          Authorization: "Bearer ${{ secrets.PLAUD_MCP_ACCESS_TOKEN }}",
        },
      },
      {
        headers: {
          Authorization: "Basic ${{ secrets.MCP_ACCESS_TOKEN }}",
        },
      },
      { query: { access_token: "${{ secrets.MCP_ACCESS_TOKEN }}" } },
    ];
    for (const auth of invalidAuth) {
      const artifact = publishedCatalog();
      const api = plaudServer(artifact);
      api.auth = auth;
      expect(() => {
        decode(artifact);
      }).toThrow("relationship-mismatch");
    }
  });

  it.each([
    "X-Datadog-MCP-Toolsets",
    "x-datadog-mcp-toolsets",
    "X-DATADOG-MCP-TOOLSETS",
  ])("preserves catalog-owned static %s and opaque headers", (name) => {
    const headers = {
      Authorization: AUTOMATIC_MCP_RUNTIME_BEARER_TEMPLATE,
      [name]: "all,cases",
      "X-Mcp-Options": "Mode=FULL; preview=v2",
      Accept: "application/json, text/event-stream",
      "X-Empty": "",
    };
    const artifact = configuredMcpArtifact(headers);
    const connector = requiredConnector(decode(artifact), "plaud-mcp");
    const firewall = connectorCatalogFirewallConfig(plaudEntry(artifact));
    if (firewall === null) {
      throw new Error("Expected the accepted MCP firewall");
    }
    const runtime = createRunnerRuntimeFirewallCatalog([
      projectRunnerRuntimeFirewall(firewall),
    ]);
    expect(runtime.firewalls[connector.slug]?.apis[0]?.auth.headers).toEqual(
      headers,
    );
    const changed = decode(
      configuredMcpArtifact({ ...headers, "X-Mcp-Options": "Mode=Basic" }),
    );
    const changedFirewall = connectorCatalogFirewallConfig(plaudEntry(changed));
    if (changedFirewall === null) {
      throw new Error("Expected the changed MCP firewall");
    }
    expect(
      createRunnerRuntimeFirewallCatalog([
        projectRunnerRuntimeFirewall(changedFirewall),
      ]).catalogDigest,
    ).not.toBe(runtime.catalogDigest);
  });

  it("accepts a catalog-owned profile with many opaque static values", () => {
    const artifact = configuredMcpArtifact({
      Authorization: AUTOMATIC_MCP_RUNTIME_BEARER_TEMPLATE,
      ...Object.fromEntries(
        Array.from({ length: 12 }, (_, index) => {
          return [
            `X-Mcp-Option-${index}`,
            `Option_${index}; ${"x".repeat(2_048)}`,
          ];
        }),
      ),
    });
    expect(decode(artifact)).toEqual(artifact);
  });

  it("preserves canonical OAuth authority and existing auth modes", () => {
    const rejectedProfiles: Record<string, string>[] = [
      { Authorization: "Bearer caller-controlled" },
      { authorization: AUTOMATIC_MCP_RUNTIME_BEARER_TEMPLATE },
      { "X-Mcp-Options": "Mode=FULL" },
    ];
    for (const headers of rejectedProfiles) {
      expect(() => {
        return decode(configuredMcpArtifact(headers));
      }).toThrow("relationship-mismatch");
    }
    for (const extra of [
      { query: { toolsets: "all" } },
      { base: "https://other.example.com/mcp" },
      { awsSigv4: { accessKeyId: "key", secretAccessKey: "secret" } },
    ]) {
      const artifact = configuredMcpArtifact({
        Authorization: AUTOMATIC_MCP_RUNTIME_BEARER_TEMPLATE,
        "X-Mcp-Options": "Mode=FULL",
      });
      const api = plaudServer(artifact);
      Object.assign(api.auth, extra);
      expect(() => {
        return decode(artifact);
      }).toThrow();
    }
    const artifact = configuredMcpArtifact({
      Authorization: AUTOMATIC_MCP_RUNTIME_BEARER_TEMPLATE,
      "X-Mcp-Options": "Mode=FULL",
    });
    requiredConnector(artifact, "plaud-mcp").authMethods = [
      {
        id: "public",
        label: "Connect",
        description: null,
        visible: true,
        storage: { version: 1, secrets: [], variables: [] },
        grant: { kind: "none" },
        access: { kind: "none" },
        revoke: { kind: "none" },
      },
    ];
    expect(() => {
      return decode(artifact);
    }).toThrow("relationship-mismatch");
  });
});
