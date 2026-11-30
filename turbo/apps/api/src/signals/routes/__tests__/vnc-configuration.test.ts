import { generateKeyPairSync, randomUUID, X509Certificate } from "node:crypto";
import { readFileSync } from "node:fs";
import { rootCertificates } from "node:tls";
import { describe, expect, it } from "vitest";
import {
  vncCredentialsContract,
  type VncAuthentication,
} from "@okouai/api-contracts/contracts/vnc-credentials";
import {
  vncConnectionsContract,
  type VncSecurity,
} from "@okouai/api-contracts/contracts/vnc-connections";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockNow } from "../../../lib/time";
import { createDeferredPromise } from "../../utils";
import { vncConnectionsRoutes } from "../vnc-connections";
import { sshConnectionsRoutes } from "../ssh-connections";
import { remoteDevicesRoutes } from "../remote-devices";
import { createRouteMocks } from "./helpers/route-test";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { inlineSshKey } from "./helpers/ssh-credential";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";
import { requireVncCredentialId } from "./helpers/vnc-response";
import { certificateChain, privateKey } from "./helpers/vnc-synthetic-client";

const context = testContext();
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

describe("explicit Owner Kerberos sources", () => {
  const initiator = { realm: "EXAMPLE.INVALID", components: ["alice"] };
  const service = {
    realm: "EXAMPLE.INVALID",
    components: ["vnc", "desktop.example.com"],
  };
  const onlineSecurity = {
    type: "qemu_x509_gssapi" as const,
    trust: { mode: "system" as const },
    service,
    kdc: {
      host: "kdc.example.com",
      port: 88,
      transport: { type: "direct" as const },
      ticketLifetimeSeconds: 1200,
      renewableLifetimeSeconds: 7200,
    },
  };
  function onlineBody() {
    return {
      ...hostBody(),
      security: onlineSecurity,
      credential: {
        create: {
          name: "Kerberos password",
          authentication: {
            method: "qemu_kerberos_password" as const,
            initiator,
            password: "synthetic-kerberos-secret",
          },
        },
      },
    };
  }
  it.each(["cloudflare_access", "tailscale"] as const)(
    "rejects unavailable %s RFB and KDC bindings before encryption without changing saved data",
    async (type) => {
      const kms = useSecretKmsProbe();
      owner();
      const original = await accept(
        connections().create({ headers, body: hostBody() }),
        [201],
      );
      const generated = kms.generateDataKeyCalls;
      const transport = { type, configId: randomUUID() };
      const nativeRfb = {
        ...hostBody(),
        security: { ...security, serverName: "vnc.example.com" },
        port: type === "cloudflare_access" ? 443 : 5900,
        transport,
      };
      const kerberos = onlineBody();
      const nativeKdc = {
        ...kerberos,
        security: {
          ...onlineSecurity,
          kdc: {
            ...onlineSecurity.kdc,
            port: type === "cloudflare_access" ? 443 : 88,
            transport,
          },
        },
      };
      for (const body of [nativeRfb, nativeKdc]) {
        expect((await rawRequest("/api/vnc/connections", body)).status).toBe(
          404,
        );
        expect(
          (
            await rawRequest(
              `/api/vnc/connections/${original.body.id}`,
              {
                expectedGeneration: original.body.generation,
                ...(body === nativeRfb
                  ? {
                      transport,
                      host: nativeRfb.host,
                      port: nativeRfb.port,
                      credential: body.credential,
                      security: body.security,
                    }
                  : { security: body.security, credential: body.credential }),
              },
              "PATCH",
            )
          ).status,
        ).toBe(404);
      }
      expect(
        (await accept(connections().list({ headers }), [200])).body.connections,
      ).toStrictEqual([original.body]);
      expect(
        (await accept(credentials().list({ headers }), [200])).body.credentials,
      ).toHaveLength(1);
      expect(kms.generateDataKeyCalls).toBe(generated);
      expect(kms.decryptCalls).toBe(0);
    },
  );

  it.each(["saved", "inline"] as const)(
    "selects one concurrent Kerberos rebind using a %s credential without orphaning the loser",
    async (selection) => {
      useSecretKmsProbe();
      owner();
      const original = await accept(
        connections().create({ headers, body: onlineBody() }),
        [201],
      );
      const candidates = await Promise.all(
        ["first", "second"].map(async (name) => {
          const create = {
            name,
            authentication: {
              method: "qemu_kerberos_password" as const,
              initiator,
              password: `synthetic-${name}-password`,
            },
          };
          const selected =
            selection === "saved"
              ? {
                  id: (
                    await accept(
                      credentials().create({
                        headers,
                        body: { id: randomUUID(), ...create },
                      }),
                      [201],
                    )
                  ).body.id,
                }
              : { create };
          return {
            expectedGeneration: original.body.generation,
            security: {
              ...onlineSecurity,
              service: {
                ...service,
                components: ["vnc", `${name}.example.com`],
              },
            },
            credential: selected,
          };
        }),
      );
      const results = await Promise.all(
        candidates.map((body) => {
          return accept(
            connections().update({
              headers,
              params: { connectionId: original.body.id },
              body,
            }),
            [200, 409],
          );
        }),
      );
      expect(
        results
          .map(({ status }) => {
            return status;
          })
          .sort(),
      ).toStrictEqual([200, 409]);
      const winner = results.find((result) => {
        return result.status === 200;
      });
      if (!winner || !("credentialName" in winner.body)) {
        throw new Error("Expected one successful Kerberos rebind");
      }
      expect(winner.body.generation).toBe(2);
      const loser = results.find((result) => {
        return result.status === 409;
      });
      expect(loser?.body.error.code).toBe("VNC_GENERATION_CONFLICT");
      expect(
        (await accept(connections().list({ headers }), [200])).body.connections,
      ).toStrictEqual([winner.body]);
      const sources = (await accept(credentials().list({ headers }), [200]))
        .body.credentials;
      expect(sources).toHaveLength(selection === "saved" ? 3 : 2);
      expect(
        sources.filter(({ hosts }) => {
          return hosts.length > 0;
        }),
      ).toStrictEqual([
        expect.objectContaining({
          id: requireVncCredentialId(winner.body),
          name: winner.body.credentialName,
          hosts: [
            { id: original.body.id, displayName: original.body.displayName },
          ],
        }),
      ]);
    },
  );
  it("keeps public Kerberos readback complete and metadata-only", async () => {
    const kms = useSecretKmsProbe();
    owner();
    const created = await accept(
      connections().create({ headers, body: onlineBody() }),
      [201],
    );
    expect(created.body).toMatchObject({
      kerberosAuthentication: "qemu_kerberos_password",
      security: onlineSecurity,
    });
    const listed = await accept(connections().list({ headers }), [200]);
    expect(listed.body.connections).toStrictEqual([created.body]);
    const source = await accept(credentials().list({ headers }), [200]);
    expect(source.body.credentials).toHaveLength(1);
    expect(source.body.credentials[0]).toMatchObject({
      authMethod: "qemu_kerberos_password",
      initiator,
    });
    expect(JSON.stringify([created.body, source.body])).not.toContain(
      "synthetic-kerberos-secret",
    );
    expect(kms.generateDataKeyCalls).toBe(1);
  });
  it("refuses mismatched realm bindings before encryption or an orphan credential", async () => {
    const kms = useSecretKmsProbe();
    owner();
    const body = onlineBody();
    const rejected = await accept(
      connections().create({
        headers,
        body: {
          ...body,
          security: {
            ...onlineSecurity,
            service: { ...service, realm: "OTHER.INVALID" },
          },
        },
      }),
      [400],
    );
    expect(rejected.body.error.code).toBe("VNC_PROFILE_MISMATCH");
    expect(kms.generateDataKeyCalls).toBe(0);
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toStrictEqual([]);
  });
  it("refuses an online source without an independently saved KDC policy", async () => {
    const kms = useSecretKmsProbe();
    owner();
    const rejected = await accept(
      connections().create({
        headers,
        body: {
          ...onlineBody(),
          security: {
            type: "qemu_x509_gssapi",
            trust: { mode: "system" },
            service,
          },
        },
      }),
      [400],
    );
    expect(rejected.body.error.code).toBe("VNC_PROFILE_MISMATCH");
    expect(kms.generateDataKeyCalls).toBe(0);
  });
  it("rejects malformed FILE material before KMS using a generic credential error", async () => {
    const kms = useSecretKmsProbe();
    owner();
    const response = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "Invalid service ticket",
          authentication: {
            method: "qemu_kerberos_ticket",
            initiator,
            service,
            ticketCache: "AAAA",
          },
        },
      }),
      [400],
    );
    expect(response.body.error.code).toBe("VNC_INVALID_INPUT");
    expect(JSON.stringify(response.body)).not.toContain("AAAA");
    expect(kms.generateDataKeyCalls).toBe(0);
  });
  it("rotates the same source and fences principal changes without encrypting them", async () => {
    const kms = useSecretKmsProbe();
    owner();
    const created = await accept(
      connections().create({ headers, body: onlineBody() }),
      [201],
    );
    const id = requireVncCredentialId(created.body);
    const rotated = await accept(
      credentials().update({
        headers,
        params: { credentialId: id },
        body: {
          expectedRevision: 1,
          authentication: {
            method: "qemu_kerberos_password",
            initiator,
            password: "synthetic-new-secret",
          },
        },
      }),
      [200],
    );
    expect(rotated.body.revision).toBe(2);
    const bound = (await accept(connections().list({ headers }), [200])).body
      .connections[0]!;
    expect(bound.generation).toBe(2);
    const rejected = await accept(
      credentials().update({
        headers,
        params: { credentialId: id },
        body: {
          expectedRevision: 2,
          authentication: {
            method: "qemu_kerberos_password",
            initiator: { ...initiator, components: ["bob"] },
            password: "synthetic-other-secret",
          },
        },
      }),
      [400],
    );
    expect(rejected.body.error.code).toBe("VNC_PROFILE_MISMATCH");
    expect(kms.generateDataKeyCalls).toBe(2);
  });
});

const security = Object.freeze({
  type: "x509_vnc" as const,
  trust: Object.freeze({ mode: "system" as const }),
});
const plainSecurity = Object.freeze({
  type: "x509_plain" as const,
  trust: Object.freeze({ mode: "system" as const }),
});
const leafCertificate = readFileSync(
  new URL("./fixtures/vnc-leaf.txt", import.meta.url),
  "utf8",
);
function credentials() {
  return setupApp({ context, routes: vncConnectionsRoutes })(
    vncCredentialsContract,
  );
}
function connections() {
  return setupApp({ context, routes: vncConnectionsRoutes })(
    vncConnectionsContract,
  );
}
function sshConnectionsClient() {
  return setupApp({ context, routes: sshConnectionsRoutes })(
    sshConnectionsContract,
  );
}
function owner(overrides: Partial<{ orgId: string; userId: string }> = {}) {
  const value = {
    orgId: `org_vnc_${randomUUID()}`,
    userId: `user_vnc_${randomUUID()}`,
    ...overrides,
  };
  mocks.clerk.session(value.userId, value.orgId);
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    {
      data: [
        {
          id: `member_${value.orgId}_${value.userId}`,
          publicUserData: { userId: value.userId },
          organization: { id: value.orgId },
          role: "org:admin",
        },
      ],
      totalCount: 1,
    },
  );
  return value;
}
function passwordAuthentication(password: string) {
  return { method: "vnc_password" as const, password };
}
function usernamePasswordAuthentication(username: string, password: string) {
  return { method: "username_password" as const, username, password };
}
function hostBody(host = "vnc.example.com") {
  return {
    id: randomUUID(),
    displayName: "Desktop",
    host,
    credential: {
      create: {
        name: "Desktop password",
        authentication: passwordAuthentication(" secret "),
      },
    },
    security,
  };
}
function rawRequest(path: string, body: unknown, method = "POST") {
  const request = setupRawAppRequest({ context, routes: vncConnectionsRoutes });
  return request(path, {
    method,
    headers: { ...headers, "content-type": "application/json" },
    body: JSON.stringify(body),
  });
}

describe("VNC connection attachment", () => {
  it("deletes dependent connections together and protects connections on other devices", async () => {
    useSecretKmsProbe();
    const actor = owner();
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.RemoteDevices]: true,
    });
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const sshDevice = { id: randomUUID(), displayName: "Gateway" };
    const vncDevice = { id: randomUUID(), displayName: "Desktop" };
    await accept(devices.create({ headers, body: sshDevice }), [201]);
    await accept(devices.create({ headers, body: vncDevice }), [201]);
    const { body: ssh } = await accept(
      sshConnectionsClient().create({
        headers,
        body: {
          id: randomUUID(),
          remoteDeviceId: sshDevice.id,
          displayName: "Gateway",
          host: "gateway.example.com",
          credential: inlineSshKey("deploy", "private-key"),
        },
      }),
      [201],
    );
    const { body: vnc } = await accept(
      connections().create({
        headers,
        body: {
          ...hostBody("127.0.0.1"),
          remoteDeviceId: vncDevice.id,
          transport: { type: "ssh", connectionId: ssh.id },
        },
      }),
      [201],
    );
    const deletion = {
      headers,
      params: { deviceId: sshDevice.id },
      body: undefined,
    };
    const blocked = await accept(devices.delete(deletion), [409]);
    expect(blocked.body.error.message).toContain(
      "dependency on the other device",
    );
    const before = await accept(devices.list({ headers }), [200]);
    expect(before.body.devices).toHaveLength(2);
    await accept(
      devices.moveConnection({
        headers,
        params: { deviceId: sshDevice.id, kind: "vnc", connectionId: vnc.id },
        body: undefined,
      }),
      [204],
    );

    await accept(devices.delete(deletion), [204]);
    const after = await accept(devices.list({ headers }), [200]);
    expect(after.body.devices).toMatchObject([
      { id: vncDevice.id, connections: [] },
    ]);
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toStrictEqual([]);
    expect(
      (await accept(sshConnectionsClient().list({ headers }), [200])).body
        .connections,
    ).toStrictEqual([]);
  });

  it.each(["inline", "saved"] as const)(
    "attaches using a %s credential and rejects another member's device atomically",
    async (selection) => {
      useSecretKmsProbe();
      const devices = setupApp({ context, routes: remoteDevicesRoutes })(
        remoteDevicesContract,
      );
      const foreignOwner = owner();
      await updateFeatureSwitchesForUser(context, foreignOwner, {
        [FeatureSwitchKey.RemoteDevices]: true,
      });
      const foreignId = randomUUID();
      await accept(
        devices.create({
          headers,
          body: { id: foreignId, displayName: "Other member's device" },
        }),
        [201],
      );

      const actor = owner({ orgId: foreignOwner.orgId });
      await updateFeatureSwitchesForUser(context, actor, {
        [FeatureSwitchKey.RemoteDevices]: true,
      });
      const deviceId = randomUUID();
      await accept(
        devices.create({
          headers,
          body: { id: deviceId, displayName: "My desktop" },
        }),
        [201],
      );
      const body = hostBody();
      const credential =
        selection === "inline"
          ? body.credential
          : {
              id: (
                await accept(
                  credentials().create({
                    headers,
                    body: { id: randomUUID(), ...body.credential.create },
                  }),
                  [201],
                )
              ).body.id,
            };
      await accept(
        connections().create({
          headers,
          body: { ...body, remoteDeviceId: foreignId, credential },
        }),
        [404],
      );
      expect(
        (await accept(connections().list({ headers }), [200])).body.connections,
      ).toStrictEqual([]);
      expect(
        (await accept(credentials().list({ headers }), [200])).body.credentials,
      ).toHaveLength(selection === "inline" ? 0 : 1);

      await accept(
        connections().create({
          headers,
          body: { ...body, remoteDeviceId: deviceId, credential },
        }),
        [201],
      );
      expect(
        (await accept(devices.list({ headers }), [200])).body.devices,
      ).toMatchObject([
        { id: deviceId, connections: [{ id: body.id, kind: "vnc" }] },
      ]);
    },
  );
});

const inlineUpdateProfiles = Object.freeze<
  readonly {
    readonly authentication: VncAuthentication;
    readonly security: VncSecurity;
    readonly tunneled: boolean;
  }[]
>([
  {
    authentication: passwordAuthentication("canary"),
    security,
    tunneled: false,
  },
  {
    authentication: usernamePasswordAuthentication("operator", "canary"),
    security: plainSecurity,
    tunneled: false,
  },
  {
    authentication: {
      method: "qemu_scram_sha256",
      username: "operator",
      password: "canary",
    },
    security: { type: "qemu_x509_sasl", trust: { mode: "system" } },
    tunneled: false,
  },
  {
    authentication: {
      method: "client_certificate",
      certificateChain,
      privateKey,
    },
    security: { type: "x509_none", trust: { mode: "system" } },
    tunneled: false,
  },
  {
    authentication: {
      method: "client_certificate_vnc_password",
      certificateChain,
      privateKey,
      password: "canary",
    },
    security,
    tunneled: false,
  },
  {
    authentication: { method: "rsa_aes_password", password: "canary" },
    security: { type: "rsa_aes_ra2", serverKeySha256: "1".repeat(64) },
    tunneled: false,
  },
  {
    authentication: {
      method: "rsa_aes_username_password",
      username: "operator",
      password: "canary",
    },
    security: { type: "rsa_aes_ra2_256", serverKeySha256: "1".repeat(64) },
    tunneled: false,
  },
  {
    authentication: { method: "rsa_aes_password", password: "canary" },
    security: { type: "rsa_aes_ra2ne", serverKeySha256: "1".repeat(64) },
    tunneled: true,
  },
  {
    authentication: {
      method: "rsa_aes_username_password",
      username: "operator",
      password: "canary",
    },
    security: { type: "rsa_aes_ra2ne_256", serverKeySha256: "1".repeat(64) },
    tunneled: true,
  },
  {
    authentication: passwordAuthentication("canary"),
    security: { type: "apple_vnc_password" },
    tunneled: true,
  },
  {
    authentication: {
      method: "apple_dh_username_password",
      username: "operator",
      password: "canary",
    },
    security: { type: "apple_dh" },
    tunneled: true,
  },
  {
    authentication: {
      method: "apple_srp_username_password",
      username: "操作员",
      password: "canary",
    },
    security: { type: "apple_srp" },
    tunneled: true,
  },
  {
    authentication: {
      method: "apple_rsa_srp_username_password",
      username: "操作员",
      password: "canary",
    },
    security: { type: "apple_rsa_srp" },
    tunneled: true,
  },
]);

describe("VNC owner configuration", () => {
  it.each(inlineUpdateProfiles)(
    "rebinds inline $authentication.method with $security.type and returns persisted metadata",
    async (profile) => {
      useSecretKmsProbe();
      owner();
      const created = await accept(
        connections().create({
          headers,
          body: {
            id: randomUUID(),
            displayName: "Initial desktop",
            host: "initial.example.com",
            security: { type: "x509_none", trust: { mode: "system" } },
            credential: { type: "none" },
          },
        }),
        [201],
      );
      const ssh = profile.tunneled
        ? await accept(
            sshConnectionsClient().create({
              headers,
              body: {
                id: randomUUID(),
                displayName: "Gateway",
                host: "gateway.example.com",
                credential: inlineSshKey("deploy", "private-key"),
              },
            }),
            [201],
          )
        : undefined;
      const rebound = await accept(
        connections().update({
          headers,
          params: { connectionId: created.body.id },
          body: {
            expectedGeneration: 1,
            displayName: "Rebound 桌面",
            host: profile.tunneled ? "127.0.0.1" : "rebound.example.com",
            port: 5901,
            security: profile.security,
            ...(ssh
              ? {
                  transport: {
                    type: "ssh" as const,
                    connectionId: ssh.body.id,
                  },
                }
              : {}),
            credential: {
              create: {
                name: "新 credential",
                authentication: profile.authentication,
              },
            },
          },
        }),
        [200],
      );
      const credentialId = requireVncCredentialId(rebound.body);
      expect(rebound.body).toMatchObject({
        id: created.body.id,
        displayName: "Rebound 桌面",
        port: 5901,
        credentialId,
        credentialName: "新 credential",
        security: profile.security,
        generation: 2,
        createdAt: created.body.createdAt,
      });
      expect(
        (await accept(connections().list({ headers }), [200])).body.connections,
      ).toStrictEqual([rebound.body]);
      const saved = (await accept(credentials().list({ headers }), [200])).body
        .credentials;
      expect(saved).toStrictEqual([
        expect.objectContaining({
          id: credentialId,
          name: "新 credential",
          authMethod: profile.authentication.method,
          revision: 1,
          createdAt: expect.any(String),
          updatedAt: expect.any(String),
          hosts: [{ id: created.body.id, displayName: "Rebound 桌面" }],
        }),
      ]);
      const edited = await accept(
        connections().update({
          headers,
          params: { connectionId: created.body.id },
          body: {
            expectedGeneration: 2,
            displayName: "Kept inline credential",
          },
        }),
        [200],
      );
      if (profile.authentication.method === "client_certificate") {
        expect(edited.body).toMatchObject({
          credential: { type: "none" },
          security: profile.security,
          generation: 3,
        });
        expect(edited.body).not.toHaveProperty("credentialId");
        expect(
          (await accept(credentials().list({ headers }), [200])).body
            .credentials,
        ).toStrictEqual([
          expect.objectContaining({ id: credentialId, revision: 1, hosts: [] }),
        ]);
      } else {
        expect(edited.body).toMatchObject({
          credentialId,
          credentialName: "新 credential",
          security: profile.security,
          generation: 3,
        });
      }
      for (const value of [rebound.body, saved, edited.body]) {
        expect(JSON.stringify(value)).not.toContain("encryptedPassword");
        expect(JSON.stringify(value)).not.toContain("encryptedClientIdentity");
        expect(JSON.stringify(value)).not.toContain(privateKey);
        expect(JSON.stringify(value)).not.toContain('"password":');
      }
    },
  );

  it("requires session and current membership before exposing configuration", async () => {
    const kms = useSecretKmsProbe();
    await accept(credentials().list({ headers: {} }), [401]);
    owner();
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      { data: [], totalCount: 0 },
    );
    await accept(credentials().list({ headers }), [404]);
    await accept(connections().create({ headers, body: hostBody() }), [404]);
    expect(kms.generateDataKeyCalls).toBe(0);
  });

  it("returns secret-free metadata, shared references and an accurate summary", async () => {
    useSecretKmsProbe();
    owner();
    const credential = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: " Shared ",
          authentication: passwordAuthentication(" secret "),
        },
      }),
      [201],
    );
    expect(credential.body).toMatchObject({
      name: "Shared",
      authMethod: "vnc_password",
      revision: 1,
      hosts: [],
    });
    const hosts = [];
    for (const host of ["VNC.EXAMPLE.COM.", "192.0.2.5"]) {
      const created = await accept(
        connections().create({
          headers,
          body: { ...hostBody(host), credential: { id: credential.body.id } },
        }),
        [201],
      );
      hosts.push(created.body);
      expect(created.headers.get("cache-control")).toBe("no-store");
    }
    expect(hosts[0]?.host).toBe("vnc.example.com");
    expect(hosts[0]?.port).toBe(5900);
    expect(hosts[0]?.security).toStrictEqual(security);
    expect(hosts[0]).not.toHaveProperty("transport");
    expect(
      (await accept(connections().summary({ headers }), [200])).body,
    ).toStrictEqual({ configuredCount: 2 });
    const listed = await accept(credentials().list({ headers }), [200]);
    expect(listed.headers.get("cache-control")).toBe("no-store");
    expect(listed.body.credentials[0]?.authMethod).toBe("vnc_password");
    expect(listed.body.credentials[0]?.hosts).toStrictEqual(
      expect.arrayContaining(
        hosts.map(({ id, displayName }) => {
          return { id, displayName };
        }),
      ),
    );
    for (const response of [credential.body, hosts, listed.body]) {
      for (const secret of [
        " secret ",
        '"password":',
        "encryptedPassword",
        "vm0secret:",
      ]) {
        expect(JSON.stringify(response)).not.toContain(secret);
      }
    }
    await accept(
      credentials().delete({
        headers,
        params: { credentialId: credential.body.id },
        body: { expectedRevision: 1 },
      }),
      [409],
    );
    for (const host of hosts) {
      await accept(
        connections().delete({
          headers,
          params: { connectionId: host.id },
          body: { expectedGeneration: 1 },
        }),
        [204],
      );
    }
    await accept(
      credentials().delete({
        headers,
        params: { credentialId: credential.body.id },
        body: { expectedRevision: 1 },
      }),
      [204],
    );
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toStrictEqual([]);
  });

  it("stores two exact client-certificate pairs without changing certificate-free X509None", async () => {
    const kms = useSecretKmsProbe();
    owner();
    const certificateOnly = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "QEMU client identity",
          authentication: {
            method: "client_certificate",
            certificateChain,
            privateKey,
          },
        },
      }),
      [201],
    );
    expect(certificateOnly.body).toMatchObject({
      authMethod: "client_certificate",
      revision: 1,
    });
    const created = await accept(
      connections().create({
        headers,
        body: {
          id: randomUUID(),
          displayName: "QEMU X509None mTLS",
          host: "qemu.example.com",
          security: { type: "x509_none", trust: { mode: "system" } },
          credential: { id: certificateOnly.body.id },
        },
      }),
      [201],
    );
    expect(created.body).toMatchObject({
      credentialId: certificateOnly.body.id,
      clientCertificateAuthentication: "client_certificate",
      security: { type: "x509_none" },
      generation: 1,
    });
    expect(created.body).not.toHaveProperty("credential");
    const certificateAndPassword = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "QEMU VNC mTLS",
          authentication: {
            method: "client_certificate_vnc_password",
            certificateChain,
            privateKey,
            password: " secret ",
          },
        },
      }),
      [201],
    );
    const second = await accept(
      connections().create({
        headers,
        body: {
          id: randomUUID(),
          displayName: "QEMU X509Vnc mTLS",
          host: "qemuvnc.example.com",
          security: { type: "x509_vnc", trust: { mode: "system" } },
          credential: { id: certificateAndPassword.body.id },
        },
      }),
      [201],
    );
    expect(second.body).toMatchObject({
      clientCertificateAuthentication: "client_certificate_vnc_password",
      security: { type: "x509_vnc" },
    });
    for (const value of [
      certificateOnly.body,
      certificateAndPassword.body,
      created.body,
      second.body,
      (await accept(credentials().list({ headers }), [200])).body,
      (await accept(connections().list({ headers }), [200])).body,
    ]) {
      const output = JSON.stringify(value);
      for (const secret of [
        privateKey,
        "privateKey",
        "encryptedClientIdentity",
        " secret ",
      ]) {
        expect(output).not.toContain(secret);
      }
    }
    expect(kms.generateDataKeyCalls).toBe(3);
    expect(
      (
        await rawRequest("/api/vnc/connections", {
          id: randomUUID(),
          displayName: "Do not downgrade",
          host: "qemu.example.com",
          security: { type: "x509_none", trust: { mode: "system" } },
          credential: { id: certificateAndPassword.body.id },
        })
      ).status,
    ).toBe(400);
    const rotated = await accept(
      credentials().update({
        headers,
        params: { credentialId: certificateOnly.body.id },
        body: {
          expectedRevision: 1,
          authentication: {
            method: "client_certificate",
            certificateChain,
            privateKey,
          },
        },
      }),
      [200],
    );
    expect(rotated.body.revision).toBe(2);
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections[0]
        ?.generation,
    ).toBe(2);
  });

  it("rejects a malformed or mismatched client identity before KMS", async () => {
    const kms = useSecretKmsProbe();
    owner();
    const otherKey = generateKeyPairSync("ec", { namedCurve: "prime256v1" })
      .privateKey.export({ format: "pem", type: "pkcs8" })
      .toString();
    for (const method of [
      "client_certificate",
      "client_certificate_vnc_password",
    ] as const) {
      for (const [chain, key] of [
        [certificateChain, "not a key"],
        [certificateChain, otherKey],
        [certificateChain + "\nGARBAGE", privateKey],
        [certificateChain + certificateChain.repeat(8), privateKey],
        [certificateChain, privateKey + "\n" + privateKey],
        [
          certificateChain,
          "-----BEGIN ENCRYPTED PRIVATE KEY-----\nAA==\n-----END ENCRYPTED PRIVATE KEY-----",
        ],
      ] as const) {
        const response = await rawRequest("/api/vnc/credentials", {
          id: randomUUID(),
          name: "Rejected",
          authentication: {
            method,
            certificateChain: chain,
            privateKey: key,
            ...(method === "client_certificate_vnc_password"
              ? { password: "secret" }
              : {}),
          },
        });
        expect(response.status).toBe(400);
        expect(JSON.stringify(response.body)).not.toContain(otherKey);
      }
    }
    mockNow(new Date("2037-01-01T00:00:00Z"));
    const expired = await rawRequest("/api/vnc/credentials", {
      id: randomUUID(),
      name: "Expired",
      authentication: {
        method: "client_certificate",
        certificateChain,
        privateKey,
      },
    });
    expect(expired.status).toBe(400);
    const inline = await rawRequest("/api/vnc/connections", {
      id: randomUUID(),
      displayName: "Rejected inline identity",
      host: "qemu.example.com",
      security: { type: "x509_none", trust: { mode: "system" } },
      credential: {
        create: {
          name: "Rejected identity",
          authentication: {
            method: "client_certificate",
            certificateChain,
            privateKey: "not a key",
          },
        },
      },
    });
    expect(inline.status).toBe(400);
    expect(inline.body).toMatchObject({
      error: { code: "VNC_INVALID_CLIENT_IDENTITY" },
    });
    expect(kms.generateDataKeyCalls).toBe(0);
  });

  it("persists explicitly selected X509None without a credential and requires explicit rebinds", async () => {
    useSecretKmsProbe();
    owner();
    const none = {
      type: "x509_none" as const,
      trust: { mode: "system" as const },
    };
    const created = await accept(
      connections().create({
        headers,
        body: {
          id: randomUUID(),
          displayName: "No VNC password",
          host: "vnc.example.com",
          security: none,
          credential: { type: "none" },
        },
      }),
      [201],
    );
    expect(created.body).toMatchObject({
      security: none,
      credential: { type: "none" },
      generation: 1,
    });
    expect("credentialId" in created.body).toBeFalsy();
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toStrictEqual([created.body]);
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toStrictEqual([]);

    const invalid = await rawRequest("/api/vnc/connections", {
      id: randomUUID(),
      displayName: "Wrong authentication",
      host: "vnc.example.com",
      security: none,
      credential: {
        create: {
          name: "Secret",
          authentication: passwordAuthentication("secret"),
        },
      },
    });
    expect(invalid.status).toBe(400);
    const silentSwitch = await rawRequest(
      `/api/vnc/connections/${created.body.id}`,
      {
        expectedGeneration: 1,
        security,
      },
      "PATCH",
    );
    expect(silentSwitch.status).toBe(400);
    const withPassword = await accept(
      connections().update({
        headers,
        params: { connectionId: created.body.id },
        body: {
          expectedGeneration: 1,
          security,
          credential: {
            create: {
              name: "Explicit password",
              authentication: passwordAuthentication("secret"),
            },
          },
        },
      }),
      [200],
    );
    expect(withPassword.body).toMatchObject({ security, generation: 2 });
    expect(requireVncCredentialId(withPassword.body)).toBeDefined();
    const backToNone = await accept(
      connections().update({
        headers,
        params: { connectionId: created.body.id },
        body: {
          expectedGeneration: 2,
          security: none,
          credential: { type: "none" },
        },
      }),
      [200],
    );
    expect(backToNone.body).toMatchObject({
      security: none,
      credential: { type: "none" },
      generation: 3,
    });
    expect("credentialId" in backToNone.body).toBeFalsy();
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toHaveLength(1);
  });

  it("persists typed SSH routes, certificate identity and restrictive deletion", async () => {
    useSecretKmsProbe();
    const routeOwner = owner();
    const ssh = await accept(
      sshConnectionsClient().create({
        headers,
        body: {
          id: randomUUID(),
          displayName: "VNC gateway",
          host: "gateway.example.com",
          credential: inlineSshKey("deploy", "private-key"),
        },
      }),
      [201],
    );

    for (const host of ["127.0.0.1", "0:0:0:0:0:0:0:1", "::ffff:192.168.1.8"]) {
      const directPrivate = await rawRequest(
        "/api/vnc/connections",
        hostBody(host),
      );
      expect(directPrivate.status).toBe(400);
      expect(directPrivate.body).toMatchObject({
        error: { code: "VNC_INVALID_HOST" },
      });
    }

    const tunneled = await accept(
      connections().create({
        headers,
        body: {
          ...hostBody("127.0.0.1"),
          security: {
            ...security,
            serverName: "DESKTOP.Internal.Example.",
          },
          transport: { type: "ssh", connectionId: ssh.body.id },
        },
      }),
      [201],
    );
    expect(tunneled.body).toMatchObject({
      host: "127.0.0.1",
      generation: 1,
      transport: { type: "ssh", connectionId: ssh.body.id },
      security: { ...security, serverName: "desktop.internal.example" },
    });
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toStrictEqual([tunneled.body]);

    owner({ orgId: routeOwner.orgId });
    const foreign = await accept(
      connections().create({
        headers,
        body: {
          ...hostBody("10.0.0.8"),
          transport: { type: "ssh", connectionId: ssh.body.id },
        },
      }),
      [404],
    );
    expect(foreign.body.error.code).toBe("VNC_SSH_CONNECTION_NOT_FOUND");
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toStrictEqual([]);
    owner(routeOwner);

    const referenced = await accept(
      sshConnectionsClient().delete({
        headers,
        params: { connectionId: ssh.body.id },
        body: { expectedGeneration: ssh.body.generation },
      }),
      [409],
    );
    expect(referenced.body.error.code).toBe("SSH_CONNECTION_IN_USE");

    const renamed = await accept(
      connections().update({
        headers,
        params: { connectionId: tunneled.body.id },
        body: { expectedGeneration: 1, displayName: "Renamed desktop" },
      }),
      [200],
    );
    expect(renamed.body).toMatchObject({
      generation: 2,
      transport: { type: "ssh", connectionId: ssh.body.id },
    });

    const direct = await accept(
      connections().update({
        headers,
        params: { connectionId: tunneled.body.id },
        body: {
          expectedGeneration: 2,
          host: "public.example.com",
          transport: { type: "direct" },
        },
      }),
      [200],
    );
    expect(direct.body).toMatchObject({
      host: "public.example.com",
      generation: 3,
      security: { ...security, serverName: "desktop.internal.example" },
    });
    expect(direct.body).not.toHaveProperty("transport");
    const clearedIdentity = await accept(
      connections().update({
        headers,
        params: { connectionId: tunneled.body.id },
        body: { expectedGeneration: 3, security },
      }),
      [200],
    );
    expect(clearedIdentity.body.generation).toBe(4);
    expect(clearedIdentity.body.security).toStrictEqual(security);
    expect(clearedIdentity.body).not.toHaveProperty("transport");
    await accept(
      sshConnectionsClient().delete({
        headers,
        params: { connectionId: ssh.body.id },
        body: { expectedGeneration: ssh.body.generation },
      }),
      [204],
    );
  });

  it("rejects non-ASCII and oversized passwords without truncating or echoing them", async () => {
    const kms = useSecretKmsProbe();
    owner();
    for (const password of ["123456789", "秘密", "x\n", "x\t", "\u007f", "é"]) {
      const response = await rawRequest("/api/vnc/credentials", {
        id: randomUUID(),
        name: "Canary",
        authentication: passwordAuthentication(password),
      });
      expect(response.status).toBe(400);
      expect(response.body).toMatchObject({
        error: { code: "VNC_INVALID_INPUT" },
      });
    }
    expect(kms.generateDataKeyCalls).toBe(0);
    await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "Spaces",
          authentication: passwordAuthentication("        "),
        },
      }),
      [201],
    );
  });

  it("bounds Apple DH credential fields before encryption and returns no password", async () => {
    const kms = useSecretKmsProbe();
    owner();
    for (const [username, password] of [
      ["é".repeat(32), "secret"],
      ["operator", "é".repeat(32)],
      ["oper\u0000ator", "secret"],
      ["operator", "sec\u0000ret"],
    ]) {
      const result = await rawRequest("/api/vnc/credentials", {
        id: randomUUID(),
        name: "Mac login",
        authentication: {
          method: "apple_dh_username_password",
          username,
          password,
        },
      });
      expect(result.status).toBe(400);
      expect(result.body).toMatchObject({
        error: { code: "VNC_INVALID_INPUT" },
      });
    }
    expect(kms.generateDataKeyCalls).toBe(0);

    const username = `${"é".repeat(31)}x`;
    const password = "p".repeat(63);
    const created = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "Mac login",
          authentication: {
            method: "apple_dh_username_password",
            username,
            password,
          },
        },
      }),
      [201],
    );
    expect(created.body).toMatchObject({
      authMethod: "apple_dh_username_password",
      username,
    });
    expect(JSON.stringify(created.body)).not.toContain(password);
  });

  it("bounds Apple SRP UTF-8 credentials before encryption and returns no password", async () => {
    const kms = useSecretKmsProbe();
    owner();
    for (const [username, password] of [
      ["é".repeat(128), "secret"],
      ["operator", "é".repeat(512)],
      ["oper\u0000ator", "secret"],
      ["operator", "sec\u0000ret"],
    ]) {
      const result = await rawRequest("/api/vnc/credentials", {
        id: randomUUID(),
        name: "Mac SRP login",
        authentication: {
          method: "apple_srp_username_password",
          username,
          password,
        },
      });
      expect(result.status).toBe(400);
      expect(result.body).toMatchObject({
        error: { code: "VNC_INVALID_INPUT" },
      });
    }
    expect(kms.generateDataKeyCalls).toBe(0);

    const username = `${"é".repeat(127)}x`;
    const password = "p".repeat(1023);
    const created = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "Mac SRP login",
          authentication: {
            method: "apple_srp_username_password",
            username,
            password,
          },
        },
      }),
      [201],
    );
    expect(created.body).toMatchObject({
      authMethod: "apple_srp_username_password",
      username,
    });
    expect(JSON.stringify(created.body)).not.toContain(password);
  });

  it("bounds Apple RSA/SRP credentials at 234 UTF-8 bytes before encryption", async () => {
    const kms = useSecretKmsProbe();
    owner();
    for (const [username, password] of [
      ["é".repeat(118), "secret"],
      ["operator", "é".repeat(512)],
      ["oper\u0000ator", "secret"],
      ["operator", "sec\u0000ret"],
    ]) {
      const result = await rawRequest("/api/vnc/credentials", {
        id: randomUUID(),
        name: "Mac RSA/SRP login",
        authentication: {
          method: "apple_rsa_srp_username_password",
          username,
          password,
        },
      });
      expect(result.status).toBe(400);
      expect(result.body).toMatchObject({
        error: { code: "VNC_INVALID_INPUT" },
      });
    }
    expect(kms.generateDataKeyCalls).toBe(0);

    const username = "é".repeat(117);
    const password = "p".repeat(1023);
    const created = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "Mac RSA/SRP login",
          authentication: {
            method: "apple_rsa_srp_username_password",
            username,
            password,
          },
        },
      }),
      [201],
    );
    expect(created.body).toMatchObject({
      authMethod: "apple_rsa_srp_username_password",
      username,
    });
    expect(JSON.stringify(created.body)).not.toContain(password);
  });

  it("rejects unsupported authentication and security profiles without changing saved configuration", async () => {
    useSecretKmsProbe();
    owner();
    const saved = await accept(
      connections().create({ headers, body: hostBody() }),
      [201],
    );
    const before = (await accept(credentials().list({ headers }), [200])).body;
    for (const authentication of [{ method: "none" }]) {
      expect(
        (
          await rawRequest("/api/vnc/credentials", {
            id: randomUUID(),
            name: "Unsupported",
            authentication,
          })
        ).status,
      ).toBe(400);
      expect(
        (
          await rawRequest("/api/vnc/connections", {
            ...hostBody(),
            credential: { create: { name: "Unsupported", authentication } },
          })
        ).status,
      ).toBe(400);
      expect(
        (
          await rawRequest(
            `/api/vnc/credentials/${requireVncCredentialId(saved.body)}`,
            {
              expectedRevision: 1,
              authentication,
            },
            "PATCH",
          )
        ).status,
      ).toBe(400);
    }
    for (const unsupportedSecurity of [
      { type: "none" },
      { type: "tls_vnc" },
      { type: "x509_vnc", trust: { mode: "insecure" } },
    ]) {
      expect(
        (
          await rawRequest("/api/vnc/connections", {
            ...hostBody(),
            security: unsupportedSecurity,
          })
        ).status,
      ).toBe(400);
      expect(
        (
          await rawRequest(
            `/api/vnc/connections/${saved.body.id}`,
            {
              expectedGeneration: 1,
              security: unsupportedSecurity,
            },
            "PATCH",
          )
        ).status,
      ).toBe(400);
    }
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toStrictEqual([saved.body]);
    expect(
      (await accept(credentials().list({ headers }), [200])).body,
    ).toStrictEqual(before);
  });

  it("stores only the exact QEMU SCRAM credential and verified-X509 pair without leaking secrets", async () => {
    const kms = useSecretKmsProbe();
    owner();
    const auth = (username: string, password: string) => {
      return {
        method: "qemu_scram_sha256" as const,
        username,
        password,
      };
    };
    for (const invalid of [
      auth("has space", "secret"),
      auth("has,comma", "secret"),
      auth("has=equal", "secret"),
      auth("é", "secret"),
      auth("x".repeat(256), "secret"),
      auth("operator", "bad\u0000password"),
      auth("operator", "é"),
      auth("operator", "x".repeat(1024)),
    ]) {
      const request = {
        id: randomUUID(),
        name: "QEMU SCRAM",
        authentication: invalid,
      };
      expect((await rawRequest("/api/vnc/credentials", request)).status).toBe(
        400,
      );
    }
    expect(kms.generateDataKeyCalls).toBe(0);
    const password = ` ${"s".repeat(1021)} `;
    const credential = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "QEMU SCRAM",
          authentication: auth("operator", password),
        },
      }),
      [201],
    );
    expect(credential.body).toMatchObject({
      authMethod: "qemu_scram_sha256",
      username: "operator",
      revision: 1,
    });
    const scramSecurity = {
      type: "qemu_x509_sasl" as const,
      trust: { mode: "system" as const },
      serverName: "qemu.example.com",
    };
    const base = {
      ...hostBody("qemu.example.com"),
      credential: { id: credential.body.id },
    };
    for (const securityType of ["x509_plain", "x509_vnc", "x509_none"]) {
      const response = await rawRequest("/api/vnc/connections", {
        ...base,
        id: randomUUID(),
        security: { ...scramSecurity, type: securityType },
      });
      expect(response.status).toBe(400);
    }
    const connection = await accept(
      connections().create({
        headers,
        body: { ...base, security: scramSecurity },
      }),
      [201],
    );
    expect(connection.body).toMatchObject({
      credentialId: credential.body.id,
      security: scramSecurity,
      generation: 1,
    });
    for (const response of [
      credential.body,
      connection.body,
      (await accept(credentials().list({ headers }), [200])).body,
      (await accept(connections().list({ headers }), [200])).body,
    ]) {
      expect(JSON.stringify(response)).not.toContain(password);
      expect(JSON.stringify(response)).not.toContain("encryptedPassword");
    }
    const rotated = await accept(
      credentials().update({
        headers,
        params: { credentialId: credential.body.id },
        body: {
          expectedRevision: 1,
          authentication: auth("operator", "new-secret"),
        },
      }),
      [200],
    );
    expect(rotated.body.revision).toBe(2);
    expect(JSON.stringify(rotated.body)).not.toContain("new-secret");
    expect(kms.generateDataKeyCalls).toBe(2);
  });

  it("models username/password credentials and enforces exact profile pairs", async () => {
    const kms = useSecretKmsProbe();
    owner();
    for (const authentication of [
      usernamePasswordAuthentication("bad\u0000name", "secret"),
      usernamePasswordAuthentication("é".repeat(128), "secret"),
      usernamePasswordAuthentication("canary", "bad\u0000secret"),
      usernamePasswordAuthentication("canary", "é".repeat(512)),
    ]) {
      const result = await rawRequest("/api/vnc/credentials", {
        id: randomUUID(),
        name: "Invalid username password",
        authentication,
      });
      expect(result.status).toBe(400);
      expect(result.body).toMatchObject({
        error: { code: "VNC_INVALID_INPUT" },
      });
    }
    expect(kms.generateDataKeyCalls).toBe(0);

    const username = `${"é".repeat(127)}a`;
    const password = " ".repeat(1023);
    const credential = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "Username password",
          authentication: usernamePasswordAuthentication(username, password),
        },
      }),
      [201],
    );
    expect(credential.body).toMatchObject({
      authMethod: "username_password",
      username,
      revision: 1,
      hosts: [],
    });
    expect(JSON.stringify(credential.body)).not.toContain(password);
    expect(JSON.stringify(credential.body)).not.toContain("encryptedPassword");

    const plain = await accept(
      connections().create({
        headers,
        body: {
          ...hostBody("plain.example.com"),
          credential: { id: credential.body.id },
          security: plainSecurity,
        },
      }),
      [201],
    );
    expect(plain.body.security).toStrictEqual(plainSecurity);

    for (const body of [
      {
        ...hostBody("inline-plain.example.com"),
        credential: {
          create: {
            name: "Mismatched username password",
            authentication: usernamePasswordAuthentication(
              "operator",
              "secret",
            ),
          },
        },
      },
      {
        ...hostBody("selected-plain.example.com"),
        credential: { id: credential.body.id },
      },
      {
        ...hostBody("inline-vnc.example.com"),
        security: plainSecurity,
      },
    ]) {
      const result = await accept(
        connections().create({ headers, body }),
        [400],
      );
      expect(result.body.error.code).toBe("VNC_PROFILE_MISMATCH");
    }

    const rejectedMethod = await accept(
      credentials().update({
        headers,
        params: { credentialId: credential.body.id },
        body: {
          expectedRevision: 1,
          authentication: passwordAuthentication("replace"),
        },
      }),
      [400],
    );
    expect(rejectedMethod.body.error.code).toBe("VNC_PROFILE_MISMATCH");
    const rejectedSecurity = await accept(
      connections().update({
        headers,
        params: { connectionId: plain.body.id },
        body: { expectedGeneration: 1, security },
      }),
      [400],
    );
    expect(rejectedSecurity.body.error.code).toBe("VNC_PROFILE_MISMATCH");

    const legacy = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "Legacy password",
          authentication: passwordAuthentication("legacy"),
        },
      }),
      [201],
    );
    const rebound = await accept(
      connections().update({
        headers,
        params: { connectionId: plain.body.id },
        body: {
          expectedGeneration: 1,
          credential: { id: legacy.body.id },
          security,
        },
      }),
      [200],
    );
    expect(rebound.body).toMatchObject({
      credentialId: legacy.body.id,
      generation: 2,
      security,
    });

    const changedUnreferenced = await accept(
      credentials().update({
        headers,
        params: { credentialId: credential.body.id },
        body: {
          expectedRevision: 1,
          authentication: passwordAuthentication("changed"),
        },
      }),
      [200],
    );
    expect(changedUnreferenced.body).toMatchObject({
      authMethod: "vnc_password",
      revision: 2,
      hosts: [],
    });
    expect("username" in changedUnreferenced.body).toBeFalsy();
  });

  it("validates canonical endpoints and bounded certificate-only trust", async () => {
    const kms = useSecretKmsProbe();
    owner();
    for (const host of [
      "https://vnc.example.com",
      "user@vnc.example.com",
      "vnc.example.com/path",
      "bad host",
      " vnc.example.com",
      "vnc.example.com ",
      "localhost:5900",
      "-bad.example",
      "a".repeat(254),
    ]) {
      expect(
        (await rawRequest("/api/vnc/connections", hostBody(host))).status,
      ).toBe(400);
    }
    for (const serverName of [
      "https://desktop.example.com",
      "desktop.example.com/path",
      "desktop.example.com%eth0",
      "bad server name",
      " desktop.example.com",
      "desktop.example.com ",
    ]) {
      const response = await rawRequest("/api/vnc/connections", {
        ...hostBody(),
        security: { ...security, serverName },
      });
      expect(response.status).toBe(400);
      expect(response.body).toMatchObject({
        error: { code: "VNC_INVALID_SERVER_NAME" },
      });
    }
    const certificate = rootCertificates[0];
    expect(certificate).toBeDefined();
    const appendedDer = Buffer.concat([
      new X509Certificate(certificate!).raw,
      Buffer.from("junk"),
    ]);
    const appendedCertificate = `-----BEGIN CERTIFICATE-----\n${appendedDer.toString("base64")}\n-----END CERTIFICATE-----`;
    for (const invalidTrust of [
      { mode: "insecure" },
      { mode: "custom_ca", caBundle: leafCertificate },
      { mode: "custom_ca", caBundle: appendedCertificate },
      { mode: "custom_ca", caBundle: `${certificate}\ntrailing-junk` },
      { mode: "system", caBundle: certificate },
      {
        mode: "custom_ca",
        caBundle:
          "-----BEGIN PRIVATE KEY-----\ncanary\n-----END PRIVATE KEY-----",
      },
      { mode: "custom_ca", caBundle: "malformed-canary" },
      {
        mode: "custom_ca",
        caBundle: Array.from({ length: 9 }, () => {
          return certificate;
        }).join("\n"),
      },
      { mode: "custom_ca", caBundle: "x".repeat(65_537) },
    ]) {
      expect(
        (
          await rawRequest("/api/vnc/connections", {
            ...hostBody(),
            security: { type: "x509_vnc", trust: invalidTrust },
          })
        ).status,
      ).toBe(400);
    }
    expect(kms.generateDataKeyCalls).toBe(0);
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toStrictEqual([]);
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toStrictEqual([]);
    const created = await accept(
      connections().create({
        headers,
        body: {
          ...hostBody("2001:0db8::1"),
          security: {
            type: "x509_vnc",
            trust: { mode: "custom_ca", caBundle: certificate! },
          },
        },
      }),
      [201],
    );
    expect(created.body.host).toBe("2001:db8::1");
    expect(created.body.security.type).toBe("x509_vnc");
    expect(created.body.security).toMatchObject({
      trust: { mode: "custom_ca" },
    });
  });

  it("isolates owners and rejects foreign creation IDs and credentials", async () => {
    useSecretKmsProbe();
    const first = owner();
    const credential = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "First",
          authentication: passwordAuthentication("first"),
        },
      }),
      [201],
    );
    const host = await accept(
      connections().create({
        headers,
        body: { ...hostBody(), credential: { id: credential.body.id } },
      }),
      [201],
    );
    for (const other of [{ orgId: first.orgId }, { userId: first.userId }]) {
      owner(other);
      expect(
        (await accept(credentials().list({ headers }), [200])).body.credentials,
      ).toStrictEqual([]);
      expect(
        (await accept(connections().list({ headers }), [200])).body.connections,
      ).toStrictEqual([]);
      await accept(
        credentials().create({
          headers,
          body: {
            id: credential.body.id,
            name: "Foreign",
            authentication: passwordAuthentication("foreign"),
          },
        }),
        [409],
      );
      await accept(
        connections().create({
          headers,
          body: { ...hostBody(), id: host.body.id },
        }),
        [409],
      );
      await accept(
        connections().create({
          headers,
          body: { ...hostBody(), credential: { id: credential.body.id } },
        }),
        [404],
      );
      await accept(
        credentials().update({
          headers,
          params: { credentialId: credential.body.id },
          body: { expectedRevision: 1, name: "Foreign" },
        }),
        [404],
      );
      await accept(
        connections().delete({
          headers,
          params: { connectionId: host.body.id },
          body: { expectedGeneration: 1 },
        }),
        [404],
      );
    }
  });

  it.each(["orgId", "userId"] as const)(
    "rejects an owned connection rebind to a foreign credential sharing the %s without changing configuration",
    async (shared) => {
      useSecretKmsProbe();
      const first = owner();
      const created = await accept(
        connections().create({ headers, body: hostBody() }),
        [201],
      );
      const before = (await accept(credentials().list({ headers }), [200])).body
        .credentials;
      const peer = owner({ [shared]: first[shared] });
      const foreign = await accept(
        credentials().create({
          headers,
          body: {
            id: randomUUID(),
            name: "Foreign credential",
            authentication: passwordAuthentication("foreign"),
          },
        }),
        [201],
      );
      owner(first);
      const denied = await accept(
        connections().update({
          headers,
          params: { connectionId: created.body.id },
          body: {
            expectedGeneration: 1,
            displayName: "Forbidden credential rebind",
            credential: { id: foreign.body.id },
          },
        }),
        [404],
      );
      expect(denied.body.error.code).toBe("VNC_CREDENTIAL_NOT_FOUND");
      expect(
        (await accept(connections().list({ headers }), [200])).body.connections,
      ).toStrictEqual([created.body]);
      expect(
        (await accept(credentials().list({ headers }), [200])).body.credentials,
      ).toStrictEqual(before);
      owner(peer);
      expect(
        (await accept(credentials().list({ headers }), [200])).body.credentials,
      ).toStrictEqual([foreign.body]);
      owner(first);
      const recovered = await accept(
        connections().update({
          headers,
          params: { connectionId: created.body.id },
          body: { expectedGeneration: 1, displayName: "Recovered" },
        }),
        [200],
      );
      expect(recovered.body).toMatchObject({
        id: created.body.id,
        credentialId: requireVncCredentialId(created.body),
        displayName: "Recovered",
        generation: 2,
      });
    },
  );

  it.each(["orgId", "userId"] as const)(
    "rejects an owned connection rebind to a foreign SSH route sharing the %s without storing an inline credential",
    async (shared) => {
      useSecretKmsProbe();
      const first = owner();
      const created = await accept(
        connections().create({ headers, body: hostBody() }),
        [201],
      );
      const before = (await accept(credentials().list({ headers }), [200])).body
        .credentials;
      const peer = owner({ [shared]: first[shared] });
      const foreign = await accept(
        sshConnectionsClient().create({
          headers,
          body: {
            id: randomUUID(),
            displayName: "Foreign gateway",
            host: "gateway.example.com",
            credential: inlineSshKey("deploy", "synthetic-private-key"),
          },
        }),
        [201],
      );
      const peerRoutes = (
        await accept(sshConnectionsClient().list({ headers }), [200])
      ).body.connections;
      owner(first);
      const denied = await accept(
        connections().update({
          headers,
          params: { connectionId: created.body.id },
          body: {
            expectedGeneration: 1,
            host: "127.0.0.1",
            transport: { type: "ssh", connectionId: foreign.body.id },
            credential: {
              create: {
                name: "Rejected inline credential",
                authentication: passwordAuthentication("rejected"),
              },
            },
          },
        }),
        [404],
      );
      expect(denied.body.error.code).toBe("VNC_SSH_CONNECTION_NOT_FOUND");
      expect(
        (await accept(connections().list({ headers }), [200])).body.connections,
      ).toStrictEqual([created.body]);
      expect(
        (await accept(credentials().list({ headers }), [200])).body.credentials,
      ).toStrictEqual(before);
      owner(peer);
      expect(
        (await accept(sshConnectionsClient().list({ headers }), [200])).body
          .connections,
      ).toStrictEqual(peerRoutes);
      expect(
        (await accept(credentials().list({ headers }), [200])).body.credentials,
      ).toStrictEqual([]);
      owner(first);
      const recovered = await accept(
        connections().update({
          headers,
          params: { connectionId: created.body.id },
          body: { expectedGeneration: 1, displayName: "Recovered" },
        }),
        [200],
      );
      expect(recovered.body).toMatchObject({
        id: created.body.id,
        credentialId: requireVncCredentialId(created.body),
        host: created.body.host,
        displayName: "Recovered",
        generation: 2,
      });
      expect(recovered.body).not.toHaveProperty("transport");
    },
  );

  it("makes creation retries no-ops even with changed inline secrets and metadata", async () => {
    useSecretKmsProbe();
    owner();
    const body = hostBody();
    const created = await accept(
      connections().create({ headers, body }),
      [201],
    );
    await accept(
      connections().create({
        headers,
        body: {
          ...body,
          displayName: "Retry",
          host: "retry.example.com",
          credential: {
            create: {
              name: "Retry",
              authentication: passwordAuthentication("changed"),
            },
          },
        },
      }),
      [204],
    );
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toStrictEqual([created.body]);
    const before = (await accept(credentials().list({ headers }), [200])).body
      .credentials;
    expect(before).toHaveLength(1);
    const credential = before[0]!;
    await accept(
      credentials().create({
        headers,
        body: {
          id: credential.id,
          name: "Retry",
          authentication: passwordAuthentication("changed"),
        },
      }),
      [204],
    );
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toStrictEqual(before);
  });

  it("keeps configurations for one canonical endpoint independent during updates and deletion", async () => {
    useSecretKmsProbe();
    owner();
    const first = await accept(
      connections().create({ headers, body: hostBody() }),
      [201],
    );
    const certificate = rootCertificates[0];
    expect(certificate).toBeDefined();
    const second = await accept(
      connections().create({
        headers,
        body: {
          ...hostBody("VNC.EXAMPLE.COM."),
          displayName: "Other login and trust",
          credential: {
            create: {
              name: "Other login",
              authentication: passwordAuthentication("other"),
            },
          },
          security: {
            type: "x509_vnc",
            trust: { mode: "custom_ca", caBundle: certificate! },
          },
        },
      }),
      [201],
    );
    expect(second.body.host).toBe(first.body.host);
    expect(second.body.port).toBe(first.body.port);
    expect(second.body.security).toMatchObject({
      trust: { mode: "custom_ca" },
    });
    expect(
      (await accept(connections().summary({ headers }), [200])).body,
    ).toStrictEqual({ configuredCount: 2 });
    const updated = await accept(
      connections().update({
        headers,
        params: { connectionId: second.body.id },
        body: { expectedGeneration: 1, displayName: "Renamed", security },
      }),
      [200],
    );
    expect(updated.body).toMatchObject({
      id: second.body.id,
      credentialId: requireVncCredentialId(second.body),
      generation: 2,
      displayName: "Renamed",
      security,
    });
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toStrictEqual(expect.arrayContaining([first.body, updated.body]));
    await accept(
      connections().delete({
        headers,
        params: { connectionId: first.body.id },
        body: { expectedGeneration: 1 },
      }),
      [204],
    );
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toStrictEqual([updated.body]);
    await accept(
      credentials().delete({
        headers,
        params: { credentialId: requireVncCredentialId(first.body) },
        body: { expectedRevision: 1 },
      }),
      [204],
    );
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toMatchObject([
      {
        id: requireVncCredentialId(second.body),
        authMethod: "vnc_password",
        revision: 1,
        hosts: [{ id: second.body.id, displayName: "Renamed" }],
      },
    ]);
  });

  it("allows a new credential creation to reuse a deleted credential ID", async () => {
    useSecretKmsProbe();
    owner();
    const body = {
      id: randomUUID(),
      name: "Deleted",
      authentication: passwordAuthentication("original"),
    };
    const saved = await accept(credentials().create({ headers, body }), [201]);
    await accept(
      credentials().delete({
        headers,
        params: { credentialId: saved.body.id },
        body: { expectedRevision: saved.body.revision },
      }),
      [204],
    );
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toStrictEqual([]);
    const recreated = await accept(
      credentials().create({
        headers,
        body: {
          ...body,
          name: "New credential",
          authentication: passwordAuthentication("new"),
        },
      }),
      [201],
    );
    expect(recreated.body).toMatchObject({
      id: body.id,
      name: "New credential",
      revision: 1,
      hosts: [],
    });
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toStrictEqual([recreated.body]);
  });

  it("allows a new host creation to reuse a deleted host ID with a new inline credential", async () => {
    useSecretKmsProbe();
    owner();
    const body = hostBody();
    const saved = await accept(connections().create({ headers, body }), [201]);
    await accept(
      connections().delete({
        headers,
        params: { connectionId: saved.body.id },
        body: { expectedGeneration: saved.body.generation },
      }),
      [204],
    );
    await accept(
      credentials().delete({
        headers,
        params: { credentialId: requireVncCredentialId(saved.body) },
        body: { expectedRevision: 1 },
      }),
      [204],
    );
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toStrictEqual([]);
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toStrictEqual([]);
    const recreated = await accept(
      connections().create({
        headers,
        body: {
          ...body,
          displayName: "New desktop",
          credential: {
            create: {
              name: "New login",
              authentication: passwordAuthentication("new"),
            },
          },
        },
      }),
      [201],
    );
    expect(recreated.body).toMatchObject({
      id: body.id,
      displayName: "New desktop",
      generation: 1,
    });
    expect(requireVncCredentialId(recreated.body)).not.toBe(
      requireVncCredentialId(saved.body),
    );
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toStrictEqual([recreated.body]);
    const logins = await accept(credentials().list({ headers }), [200]);
    expect(logins.body.credentials).toMatchObject([
      {
        id: requireVncCredentialId(recreated.body),
        name: "New login",
        revision: 1,
      },
    ]);
  });

  it("acknowledges completed creation retries during a KMS outage", async () => {
    useSecretKmsProbe();
    owner();
    const body = hostBody();
    const saved = await accept(connections().create({ headers, body }), [201]);
    const kms = useSecretKmsProbe(() => {
      return Promise.reject(new Error("Synthetic KMS outage"));
    });
    await accept(connections().create({ headers, body }), [204]);
    await accept(
      credentials().create({
        headers,
        body: {
          id: requireVncCredentialId(saved.body),
          name: "Retry",
          authentication: passwordAuthentication("changed"),
        },
      }),
      [204],
    );
    await accept(
      credentials().update({
        headers,
        params: { credentialId: randomUUID() },
        body: {
          expectedRevision: 1,
          authentication: passwordAuthentication("changed"),
        },
      }),
      [404],
    );
    await accept(
      connections().update({
        headers,
        params: { connectionId: randomUUID() },
        body: {
          expectedGeneration: 1,
          credential: {
            create: {
              name: "Missing",
              authentication: passwordAuthentication("changed"),
            },
          },
        },
      }),
      [404],
    );
    expect(kms.generateDataKeyCalls).toBe(0);
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toStrictEqual([saved.body]);
  });

  it("accepts only one concurrent metadata update at the reviewed credential revision", async () => {
    useSecretKmsProbe();
    owner();
    const created = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "Original",
          authentication: passwordAuthentication(" secret "),
        },
      }),
      [201],
    );
    const results = await Promise.all(
      ["First rename", "Second rename"].map((name) => {
        return accept(
          credentials().update({
            headers,
            params: { credentialId: created.body.id },
            body: { expectedRevision: created.body.revision, name },
          }),
          [200, 409],
        );
      }),
    );
    expect(
      results
        .map((result) => {
          return result.status;
        })
        .sort(),
    ).toStrictEqual([200, 409]);
    const winner = results.find((result) => {
      return result.status === 200;
    });
    const loser = results.find((result) => {
      return result.status === 409;
    });
    if (!winner) {
      throw new Error("Expected one successful credential rename");
    }
    expect(winner.body.revision).toBe(2);
    expect(loser?.body.error.code).toBe("VNC_CREDENTIAL_REVISION_CONFLICT");
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toStrictEqual([winner.body]);
  });

  it("leaves concurrent password rotations recoverable, advances every shared host and rejects stale writes", async () => {
    useSecretKmsProbe();
    owner();
    const first = await accept(
      connections().create({ headers, body: hostBody() }),
      [201],
    );
    const second = await accept(
      connections().create({
        headers,
        body: {
          ...hostBody("VNC.EXAMPLE.COM."),
          credential: { id: requireVncCredentialId(first.body) },
        },
      }),
      [201],
    );
    const independent = await accept(
      connections().create({ headers, body: hostBody() }),
      [201],
    );
    const params = { credentialId: requireVncCredentialId(first.body) };
    const rotations = await Promise.all(
      ["rotated1", "rotated2"].map((password) => {
        return accept(
          credentials().update({
            headers,
            params,
            body: {
              expectedRevision: 1,
              authentication: passwordAuthentication(password),
            },
          }),
          [200, 409],
        );
      }),
    );
    const statuses = rotations
      .map((result) => {
        return result.status;
      })
      .sort();
    expect(statuses).toStrictEqual([200, 409]);
    expect(
      rotations.find((result) => {
        return result.status === 409;
      })?.body.error.code,
    ).toBe("VNC_CREDENTIAL_REVISION_CONFLICT");
    const revision = 2;
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({ id: params.credentialId, revision }),
      ]),
    );
    const hosts = (await accept(connections().list({ headers }), [200])).body
      .connections;
    expect(hosts).toHaveLength(3);
    expect(hosts).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({ id: first.body.id, generation: revision }),
        expect.objectContaining({ id: second.body.id, generation: revision }),
        independent.body,
      ]),
    );
    await accept(
      credentials().update({
        headers,
        params,
        body: { expectedRevision: 1, name: "Stale" },
      }),
      [409],
    );
    await accept(
      credentials().delete({ headers, params, body: { expectedRevision: 1 } }),
      [409],
    );
    for (const host of [first.body, second.body]) {
      const connectionParams = { connectionId: host.id };
      await accept(
        connections().update({
          headers,
          params: connectionParams,
          body: {
            expectedGeneration: 1,
            credential: {
              create: {
                name: "Stale inline credential",
                authentication: passwordAuthentication("stale"),
              },
            },
          },
        }),
        [409],
      );
      await accept(
        connections().delete({
          headers,
          params: connectionParams,
          body: { expectedGeneration: 1 },
        }),
        [409],
      );
    }
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toHaveLength(2);
    const renamed = await accept(
      credentials().update({
        headers,
        params,
        body: { expectedRevision: revision, name: "Recovered" },
      }),
      [200],
    );
    expect(renamed.body).toMatchObject({
      name: "Recovered",
      revision: revision + 1,
    });
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toStrictEqual(
      hosts.map((host) => {
        return host.id === first.body.id || host.id === second.body.id
          ? { ...host, credentialName: "Recovered" }
          : host;
      }),
    );
    const edited = await accept(
      connections().update({
        headers,
        params: { connectionId: first.body.id },
        body: {
          expectedGeneration: revision,
          host: "new.example.com",
          security,
        },
      }),
      [200],
    );
    expect(edited.body).toMatchObject({
      generation: revision + 1,
      host: "new.example.com",
    });
  });

  it("preserves the credential and every host when a compatible auth method violates the native profile pin", async () => {
    useSecretKmsProbe();
    owner();
    const first = await accept(
      connections().create({ headers, body: hostBody() }),
      [201],
    );
    const credentialId = requireVncCredentialId(first.body);
    await accept(
      connections().create({
        headers,
        body: { ...hostBody(), credential: { id: credentialId } },
      }),
      [201],
    );
    const beforeCredentials = await accept(
      credentials().list({ headers }),
      [200],
    );
    const beforeHosts = await accept(connections().list({ headers }), [200]);
    const rejected = await accept(
      credentials().update({
        headers,
        params: { credentialId },
        body: {
          expectedRevision: 1,
          name: "Must not publish",
          authentication: {
            method: "client_certificate_vnc_password",
            password: "rotated",
            certificateChain,
            privateKey,
          },
        },
      }),
      [400],
    );
    expect(rejected.body.error.code).toBe("VNC_PROFILE_MISMATCH");
    expect(
      (await accept(credentials().list({ headers }), [200])).body,
    ).toStrictEqual(beforeCredentials.body);
    expect(
      (await accept(connections().list({ headers }), [200])).body,
    ).toStrictEqual(beforeHosts.body);
  });

  it("publishes a delayed rotation after a public host rename and rebind while returning the earlier host snapshot", async () => {
    useSecretKmsProbe();
    owner();
    const body = hostBody();
    const host = await accept(connections().create({ headers, body }), [201]);
    const replacement = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "Replacement",
          authentication: passwordAuthentication("other"),
        },
      }),
      [201],
    );
    const params = { credentialId: requireVncCredentialId(host.body) };
    const entered = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    useSecretKmsProbe(async (request) => {
      entered.resolve();
      await release.promise;
      return {
        keyId: request.keyId,
        plaintext: Buffer.from("0123456789abcdef0123456789abcdef"),
        encryptedDataKey: Buffer.from("test-wrapped-key"),
      };
    });
    const delayed = accept(
      credentials().update({
        headers,
        params,
        body: {
          expectedRevision: 1,
          authentication: passwordAuthentication("rotated"),
        },
      }),
      [200],
    );
    await (async () => {
      await entered.promise;
      await accept(
        connections().update({
          headers,
          params: { connectionId: host.body.id },
          body: {
            expectedGeneration: 1,
            displayName: "Rebound desktop",
            credential: { id: replacement.body.id },
          },
        }),
        [200],
      );
    })().finally(() => {
      release.resolve();
    });
    const saved = await delayed;
    expect(saved.body).toMatchObject({
      id: params.credentialId,
      name: body.credential.create.name,
      revision: 2,
      authMethod: "vnc_password",
      hosts: [{ id: host.body.id, displayName: host.body.displayName }],
    });
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toContainEqual({ ...saved.body, hosts: [] });
    expect(
      (await accept(connections().list({ headers }), [200])).body.connections,
    ).toContainEqual({
      ...host.body,
      displayName: "Rebound desktop",
      credentialId: replacement.body.id,
      credentialName: replacement.body.name,
      generation: 2,
      updatedAt: expect.any(String),
    });
  });

  it("keeps a newly bound host at its generation when a delayed rotation initially observed no hosts", async () => {
    useSecretKmsProbe();
    owner();
    const created = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "Initially unused",
          authentication: passwordAuthentication("first"),
        },
      }),
      [201],
    );
    const entered = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    useSecretKmsProbe(async (request) => {
      entered.resolve();
      await release.promise;
      return {
        keyId: request.keyId,
        plaintext: Buffer.from("0123456789abcdef0123456789abcdef"),
        encryptedDataKey: Buffer.from("test-wrapped-key"),
      };
    });
    const delayed = accept(
      credentials().update({
        headers,
        params: { credentialId: created.body.id },
        body: {
          expectedRevision: 1,
          authentication: passwordAuthentication("rotated"),
        },
      }),
      [200],
    );
    await (async () => {
      await entered.promise;
      await accept(
        connections().create({
          headers,
          body: { ...hostBody(), credential: { id: created.body.id } },
        }),
        [201],
      );
    })().finally(() => {
      release.resolve();
    });
    const saved = await delayed;
    expect(saved.body).toMatchObject({ revision: 2, hosts: [] });
    const hosts = (await accept(connections().list({ headers }), [200])).body
      .connections;
    expect(hosts).toHaveLength(1);
    expect(hosts[0]).toMatchObject({
      credentialId: created.body.id,
      generation: 1,
    });
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toContainEqual({
      ...saved.body,
      hosts: [{ id: hosts[0]!.id, displayName: hosts[0]!.displayName }],
    });
  });

  it("reports a credential deleted through the public API during encryption as missing", async () => {
    useSecretKmsProbe();
    owner();
    const created = await accept(
      credentials().create({
        headers,
        body: {
          id: randomUUID(),
          name: "Unused",
          authentication: passwordAuthentication("first"),
        },
      }),
      [201],
    );
    const params = { credentialId: created.body.id };
    const entered = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    useSecretKmsProbe(async (request) => {
      entered.resolve();
      await release.promise;
      return {
        keyId: request.keyId,
        plaintext: Buffer.from("0123456789abcdef0123456789abcdef"),
        encryptedDataKey: Buffer.from("test-wrapped-key"),
      };
    });
    const delayed = accept(
      credentials().update({
        headers,
        params,
        body: {
          expectedRevision: 1,
          authentication: passwordAuthentication("rotated"),
        },
      }),
      [404],
    );
    await (async () => {
      await entered.promise;
      await accept(
        credentials().delete({
          headers,
          params,
          body: { expectedRevision: 1 },
        }),
        [204],
      );
    })().finally(() => {
      release.resolve();
    });
    const missing = await delayed;
    expect(missing.body.error.code).toBe("VNC_CREDENTIAL_NOT_FOUND");
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toStrictEqual([]);
  });

  it("rejects a concurrent creation by another owner without leaving an inline credential", async () => {
    useSecretKmsProbe();
    const owners = [owner(), owner()];
    context.mocks.clerk.authenticateRequest.mockImplementation((request) => {
      if (!(request instanceof Request)) {
        throw new Error("Expected a Clerk authentication request");
      }
      const authorization = request.headers.get("authorization");
      const authenticatedOwner = owners.find((candidate) => {
        return authorization === `Bearer ${candidate.userId}`;
      });
      if (!authenticatedOwner) {
        throw new Error("Expected a VNC creation owner token");
      }
      return Promise.resolve({
        isAuthenticated: true,
        toAuth: () => {
          return { ...authenticatedOwner, orgRole: "org:admin" };
        },
      });
    });
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      {
        data: owners.map((candidate) => {
          return {
            id: `member_${candidate.orgId}_${candidate.userId}`,
            publicUserData: { userId: candidate.userId },
            organization: { id: candidate.orgId },
            role: "org:admin",
          };
        }),
        totalCount: owners.length,
      },
    );

    const body = hostBody();
    const outcomes = await Promise.all(
      owners.map(async (candidate, index) => {
        const ownerHeaders = { authorization: `Bearer ${candidate.userId}` };
        const response = await accept(
          connections().create({
            headers: ownerHeaders,
            body: {
              ...body,
              id: index === 0 ? body.id : body.id.toUpperCase(),
            },
          }),
          [201, 409],
        );
        return { headers: ownerHeaders, response };
      }),
    );
    expect(
      outcomes
        .map(({ response }) => {
          return response.status;
        })
        .sort(),
    ).toStrictEqual([201, 409]);

    for (const outcome of outcomes) {
      const [hosts, logins] = await Promise.all([
        accept(connections().list({ headers: outcome.headers }), [200]),
        accept(credentials().list({ headers: outcome.headers }), [200]),
      ]);
      if (outcome.response.status === 409) {
        expect(outcome.response.body.error.code).toBe(
          "VNC_RESOURCE_ID_CONFLICT",
        );
        expect(hosts.body.connections).toStrictEqual([]);
        expect(logins.body.credentials).toStrictEqual([]);
      } else {
        expect(outcome.response.body.id).toBe(body.id);
        expect(hosts.body.connections).toStrictEqual([outcome.response.body]);
        expect(logins.body.credentials).toStrictEqual([
          expect.objectContaining({
            id: requireVncCredentialId(outcome.response.body),
            name: "Desktop password",
            hosts: [{ id: body.id, displayName: "Desktop" }],
          }),
        ]);
      }
    }
  });

  it("serializes concurrent duplicate creation and binding against credential deletion", async () => {
    useSecretKmsProbe();
    owner();
    const body = hostBody();
    const results = await Promise.all([
      connections().create({ headers, body }),
      connections().create({ headers, body }),
    ]);
    expect(
      results
        .map(({ status }) => {
          return status;
        })
        .sort(),
    ).toStrictEqual([201, 204]);
    const listed = (await accept(connections().list({ headers }), [200])).body
      .connections;
    expect(listed).toHaveLength(1);
    expect(
      (await accept(credentials().list({ headers }), [200])).body.credentials,
    ).toHaveLength(1);
    const host = listed[0]!;
    await accept(
      connections().delete({
        headers,
        params: { connectionId: host.id },
        body: { expectedGeneration: 1 },
      }),
      [204],
    );
    const [bound, deleted] = await Promise.all([
      accept(
        connections().create({
          headers,
          body: {
            ...hostBody("race.example.com"),
            credential: { id: requireVncCredentialId(host) },
          },
        }),
        [201, 404],
      ),
      accept(
        credentials().delete({
          headers,
          params: { credentialId: requireVncCredentialId(host) },
          body: { expectedRevision: 1 },
        }),
        [204, 409],
      ),
    ]);
    expect([bound.status, deleted.status]).toStrictEqual(
      bound.status === 201 ? [201, 409] : [404, 204],
    );
  });
});
