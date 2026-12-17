import { createHash } from "node:crypto";
import { readCatalogEntry } from "../connector-catalog/entry-columns";
import { readFileSync } from "node:fs";

import {
  connectorCatalogArtifactSchema,
  type ConnectorCatalogArtifact,
  type ConnectorCatalogArtifactConnector,
} from "../connector-catalog/artifacts/artifacts";
import { AUTOMATIC_MCP_RUNTIME_BEARER_TEMPLATE } from "../connector-catalog/artifacts/mcp-auth";
import {
  loadConnectorCatalogCandidate,
  parseConnectorCatalogActivePointer,
  validateConnectorCatalogCandidateBytes,
} from "../connector-catalog/artifacts/loader";
import {
  connectorCatalogExecutableCapabilityState,
  evaluateConnectorCatalogCompatibility,
} from "../connector-catalog/compatibility";
import { connectorCatalogEntryPayload } from "../connector-catalog/entry-payload";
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
  const connector = requiredConnector(artifact, "plaud-mcp");
  if (connector.firewall.kind !== "generated") {
    throw new Error("Expected generated MCP firewall fixture");
  }
  const api = connector.firewall.config.apis[0];
  if (!api) {
    throw new Error("Expected MCP endpoint API fixture");
  }
  api.auth = { headers };
  return artifact;
}

function publishedCatalog() {
  const value: unknown = JSON.parse(
    readFileSync(
      new URL("./fixtures/published-v4-catalog.json", import.meta.url),
      "utf8",
    ),
  );
  return connectorCatalogArtifactSchema.parse(value);
}

function contractedSkillCatalog() {
  const artifact = publishedCatalog();
  for (const connector of artifact.connectors) {
    if (connector.skill.kind === "bundled") {
      const skill = connector.skill;
      connector.skill = {
        kind: skill.kind,
        versionId: skill.versionId,
        size: skill.size,
        archiveSize: skill.archiveSize,
        fileCount: skill.fileCount,
      };
    }
  }
  return artifact;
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
    catalogKey: `connectors/v4/releases/${catalogVersion}/catalog.json`,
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

describe("v4 connector catalog reader", () => {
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

  it("reads published v4 HTTP contracts and preserves Plaud metadata without a skill", () => {
    const artifact = publishedCatalog();
    const decoded = decode(artifact);
    expect(decoded).toEqual(artifact);
    const plaud = requiredConnector(decoded, "plaud-mcp");
    expect(plaud.mcp).toEqual({
      transport: "streamable-http",
      endpoint: "https://mcp.plaud.ai/mcp",
    });
    expect(plaud.skill).toEqual({ kind: "none" });
    expect(
      JSON.parse(connectorCatalogEntryPayload(plaud).toString("utf8")),
    ).toEqual(plaud);
    expect(
      filteredMethods(decoded).find((method) => {
        return method.connectorSlug === "plaud-mcp";
      }),
    ).toBeUndefined();
  });

  it("reads contracted Skill descriptors without changing source identity or entry bytes", () => {
    const artifact = contractedSkillCatalog();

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
    expect(
      JSON.parse(connectorCatalogEntryPayload(skillConnector).toString("utf8")),
    ).toEqual(skillConnector);
  });

  it.each([
    { storageName: "connector-skill@019sms" },
    {
      storageVersionPrefix:
        "__system__/volume/connector-skill@019sms/8a4b16358576e79605485937b68623bf85e12ff932ef36a983a032d7ebb2245c",
    },
  ])(
    "rejects an incomplete Storage descriptor during contraction: %j",
    (storage) => {
      const artifact = contractedSkillCatalog();
      const rawBytes = Buffer.from(
        JSON.stringify({
          ...artifact,
          connectors: artifact.connectors.map((connector) => {
            return connector.slug === "019sms"
              ? { ...connector, skill: { ...connector.skill, ...storage } }
              : connector;
          }),
        }),
      );
      expect(() => {
        validateConnectorCatalogCandidateBytes({
          rawBytes,
          pointer: catalogPointer(artifact.catalogVersion, rawBytes),
        });
      }).toThrow("invalid-artifact");
    },
  );

  it("rejects shared source versions between contracted Skill owners", () => {
    const artifact = contractedSkillCatalog();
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
    for (const artifactSchemaVersion of [3, 5]) {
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
    if (connector.firewall.kind !== "generated") {
      throw new Error("Expected generated firewall fixture");
    }
    const api = connector.firewall.config.apis[0];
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

  it("loads candidates only from the canonical v4 release path", async () => {
    const artifact = publishedCatalog();
    const { pointer, rawBytes } = candidate(artifact);
    const pointerBytes = Buffer.from(JSON.stringify(pointer));
    expect(parseConnectorCatalogActivePointer(pointerBytes)).toEqual(pointer);
    const reader = {
      readArtifact: async () => {
        return rawBytes;
      },
    };
    const loaded = await loadConnectorCatalogCandidate({
      pointer,
      reader,
    });
    expect(loaded.identity).toEqual({ ...pointer, schemaVersion: 4 });
    expect(loaded.rawBytes).toEqual(rawBytes);
    expect(loaded.artifact).toEqual(artifact);
    for (const catalogKey of [
      "connectors/v4/active.json",
      "connectors/v4/releases/other/catalog.json",
      `connectors/v5/releases/${artifact.catalogVersion}/catalog.json`,
    ]) {
      const invalidPointer = { ...pointer, catalogKey };
      expect(() => {
        parseConnectorCatalogActivePointer(
          Buffer.from(JSON.stringify(invalidPointer)),
        );
      }).toThrow("invalid-pointer");
      await expect(
        loadConnectorCatalogCandidate({ pointer: invalidPointer, reader }),
      ).rejects.toThrow("invalid-pointer");
    }
  });

  it("classifies protocol only from metadata despite crossed slug names", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
    const http = requiredConnector(artifact, "019sms");
    plaud.slug = "recording-tools";
    http.slug = "messages-mcp";
    const decoded = decode(artifact);
    expect(requiredConnector(decoded, "recording-tools").mcp).toEqual(
      plaud.mcp,
    );
    expect(requiredConnector(decoded, "messages-mcp").mcp).toBeUndefined();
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
    const connector = requiredConnector(artifact, "plaud-mcp");
    connector.mcp = {
      transport: "streamable-http",
      endpoint: `https://mcp.plaud.ai/mcp${query}`,
    };

    const accepted = requiredConnector(decode(artifact), "plaud-mcp");
    expect(accepted.mcp).toStrictEqual(connector.mcp);
    expect(
      connectorCatalogFirewallConfig(readCatalogEntry(accepted))?.apis[0]?.base,
    ).toBe("https://mcp.plaud.ai/mcp");
    const payload: unknown = JSON.parse(
      connectorCatalogEntryPayload(accepted).toString("utf8"),
    );
    expect(payload).toMatchObject({ mcp: connector.mcp });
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
    requiredConnector(artifact, "plaud-mcp").mcp = {
      transport: "streamable-http",
      endpoint,
    };
    expect(() => {
      decode(artifact);
    }).toThrow("invalid-artifact");
  });

  it("rejects a bundled skill on every explicit MCP connector", () => {
    const artifact = publishedCatalog();
    requiredConnector(artifact, "plaud-mcp").skill = {
      kind: "bundled",
      storageName: "connector-skill@plaud-mcp",
      versionId: "a".repeat(64),
      storageVersionPrefix: `__system__/volume/connector-skill@plaud-mcp/${"a".repeat(64)}`,
      size: 128,
      archiveSize: 256,
      fileCount: 1,
    };
    expect(() => {
      decode(artifact);
    }).toThrow("invalid-artifact");
  });

  it("executes no-auth MCP without a provider registration", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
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
    plaud.mcp = undefined;
    expect(() => {
      decode(artifact);
    }).toThrow("invalid-artifact");
  });

  it("executes manual MCP through the shared credential capability", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
    const http = requiredConnector(artifact, "019sms");
    plaud.authMethods = http.authMethods;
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

  it("rejects removed replacement metadata", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
    Object.assign(plaud, { replaces: { connectorSlug: "plaud" } });
    expect(() => {
      decode(artifact);
    }).toThrow("invalid-artifact");
  });

  it("rejects protocol firewall mismatch and public endpoint leakage", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
    plaud.mcp = {
      transport: "streamable-http",
      endpoint: "https://other.example.com/mcp",
    };
    expect(() => {
      decode(artifact);
    }).toThrow("relationship-mismatch");
    plaud.mcp.endpoint = "https://mcp.plaud.ai/PLAUD_MCP_ACCESS_TOKEN";
    expect(() => {
      decode(artifact);
    }).toThrow("public-leakage");
  });

  it("rejects manual MCP authentication that rewrites the fixed endpoint", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
    const http = requiredConnector(artifact, "019sms");
    plaud.authMethods = http.authMethods;
    plaud.firewall = http.firewall;
    artifact.connectors = [plaud];
    if (plaud.firewall.kind !== "generated" || !plaud.mcp) {
      throw new Error("Expected generated MCP firewall fixture");
    }
    const api = plaud.firewall.config.apis[0];
    if (!api) {
      throw new Error("Expected MCP endpoint API fixture");
    }
    api.base = plaud.mcp.endpoint;
    delete api.hostPolicy;
    expect(decode(artifact).connectors).toHaveLength(1);

    api.auth.base = "https://other.example.com/mcp";
    expect(() => {
      decode(artifact);
    }).toThrow("relationship-mismatch");
  });

  it("accepts catalog-owned OAuth bearer auth for Automatic MCP", () => {
    const artifact = publishedCatalog();
    const plaud = requiredConnector(artifact, "plaud-mcp");
    if (plaud.firewall.kind !== "generated") {
      throw new Error("Expected generated MCP firewall fixture");
    }
    const api = plaud.firewall.config.apis[0];
    if (!api) {
      throw new Error("Expected MCP endpoint API fixture");
    }
    api.auth = {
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
      const plaud = requiredConnector(artifact, "plaud-mcp");
      if (plaud.firewall.kind !== "generated") {
        throw new Error("Expected generated MCP firewall fixture");
      }
      const api = plaud.firewall.config.apis[0];
      if (!api) {
        throw new Error("Expected MCP endpoint API fixture");
      }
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
    const firewall = connectorCatalogFirewallConfig(
      readCatalogEntry(connector),
    );
    if (firewall === null) {
      throw new Error("Expected the accepted MCP firewall");
    }
    expect(
      JSON.parse(connectorCatalogEntryPayload(connector).toString("utf8")),
    ).toEqual(connector);
    const runtime = createRunnerRuntimeFirewallCatalog([
      projectRunnerRuntimeFirewall(firewall),
    ]);
    expect(runtime.firewalls[connector.slug]?.apis[0]?.auth.headers).toEqual(
      headers,
    );
    const changed = requiredConnector(
      decode(
        configuredMcpArtifact({ ...headers, "X-Mcp-Options": "Mode=Basic" }),
      ),
      "plaud-mcp",
    );
    const changedFirewall = connectorCatalogFirewallConfig(
      readCatalogEntry(changed),
    );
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
      const connector = requiredConnector(artifact, "plaud-mcp");
      if (connector.firewall.kind !== "generated") {
        throw new Error("Expected generated MCP firewall fixture");
      }
      const api = connector.firewall.config.apis[0];
      if (!api) {
        throw new Error("Expected MCP endpoint API fixture");
      }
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
