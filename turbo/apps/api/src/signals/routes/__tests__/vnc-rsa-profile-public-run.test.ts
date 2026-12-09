import { randomUUID } from "node:crypto";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { sshConnectionsRoutes } from "../ssh-connections";
import { requireOrgId } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";
import { inlineSshKey } from "./helpers/ssh-credential";
import {
  createVncRuntimeApi,
  initializeVncRuntimeTest,
  vncConnectionBody,
  vncRunnerHeaders,
  vncSessionHeaders,
} from "./helpers/vnc-runtime";

const context = testContext();
const vnc = createVncRuntimeApi(context);
const ssh = setupApp({ context, routes: sshConnectionsRoutes })(
  sshConnectionsContract,
);
const pin = "AB".repeat(32);
const rotatedPin = "CD".repeat(32);
const password = "界".repeat(85);
const credentials = Object.freeze([
  Object.freeze({ method: "rsa_aes_password" as const, password }),
  Object.freeze({
    method: "rsa_aes_username_password" as const,
    username: "用户名",
    password,
  }),
] as const);

async function desktop(mode: "direct" | "ssh") {
  initializeVncRuntimeTest();
  const encryption = useSecretKmsProbe();
  const runnerIdentity = {
    runnerId: randomUUID(),
    heartbeatGeneration: 5_000_000_000,
  };
  const owner = await publicChatActor(context, {
    stripeTransport: "http",
    runner: {
      runnerIdentity,
      heartbeatAuthorization: vncRunnerHeaders.authorization,
    },
  });
  const actor = { ...owner.actor, orgId: requireOrgId(owner.actor) };
  vnc.authenticate(actor);
  const host = (
    await accept(
      vnc.connections().create({
        headers: vncSessionHeaders,
        body: vncConnectionBody(),
      }),
      [201],
    )
  ).body;
  await vnc.enableDefault(actor, "vnc", host.id);
  const transport =
    mode === "ssh"
      ? await (async () => {
          const gateway = (
            await accept(
              ssh.create({
                headers: vncSessionHeaders,
                body: {
                  id: randomUUID(),
                  displayName: "My SSH gateway",
                  host: "gateway.example.test",
                  credential: inlineSshKey("member", "test-only gateway key"),
                },
              }),
              [201],
            )
          ).body;
          await vnc.enableDefault(actor, "ssh", gateway.id);
          return { type: "ssh" as const, connectionId: gateway.id };
        })()
      : { type: "direct" as const };
  const run = await owner.sendChatRun(actor, {
    prompt: "Use the configured desktop profile",
  });
  await owner.executionInput(run.runId);
  const securityType =
    mode === "ssh" ? ("rsa_aes_ra2ne" as const) : ("rsa_aes_ra2" as const);
  const params = { connectionId: host.id };
  const request = { runId: run.runId, runnerIdentity, connectionId: host.id };

  async function rebind(
    authentication: (typeof credentials)[number],
    generation: number,
  ) {
    return (
      await accept(
        vnc.connections().update({
          headers: vncSessionHeaders,
          params,
          body: {
            expectedGeneration: generation,
            host: mode === "ssh" ? "127.0.0.1" : "rsa.example.com",
            transport,
            security: { type: securityType, serverKeySha256: pin },
            credential: {
              create: { name: authentication.method, authentication },
            },
          },
        }),
        [200],
      )
    ).body;
  }

  return {
    actor,
    host,
    encryption,
    rebind,
    securityType,
    params,
    request,
    transport,
  };
}

async function verifySubtypes(mode: "direct" | "ssh") {
  const scene = await desktop(mode);
  let generation = scene.host.generation;
  const methods: string[] = [];
  for (const authentication of credentials) {
    const saved = await scene.rebind(authentication, generation);
    generation = saved.generation;
    expect(saved).toMatchObject({
      generation,
      rsaAesAuthentication: authentication.method,
      security: {
        type: scene.securityType,
        serverKeySha256: pin.toLowerCase(),
      },
    });
    expect(JSON.stringify(saved)).not.toContain(password);
    const result = await vnc.resolve(scene.request, {
      supportedProfiles: [
        {
          authMethod: authentication.method,
          securityType: scene.securityType,
          transportType: mode,
        },
      ],
    });
    expect(result).toMatchObject({
      outcome: "resolved_rsa_aes",
      generation,
      authentication,
      security: {
        type: scene.securityType,
        serverKeySha256: pin.toLowerCase(),
      },
    });
    expect(result).not.toHaveProperty("serverName");
    if (result.outcome !== "resolved_rsa_aes") {
      throw new Error("Expected the saved RSA-AES profile");
    }
    methods.push(result.authentication.method);
  }
  return methods;
}

test(
  "vnc-rsa-aes-001 retains both exact RSA-AES authentication methods on a direct host",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(verifySubtypes("direct")).resolves.toStrictEqual([
      "rsa_aes_password",
      "rsa_aes_username_password",
    ]);
  },
);

test(
  "vnc-rsa-aes-003 retains both exact RSA-AES authentication methods over the authorized SSH transport",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(verifySubtypes("ssh")).resolves.toStrictEqual([
      "rsa_aes_password",
      "rsa_aes_username_password",
    ]);
  },
);

test(
  "vnc-rsa-aes-005 accepts only the matching profile until its chat authorization is revoked",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await desktop("direct");
    const saved = await scene.rebind(credentials[0], scene.host.generation);
    const before = scene.encryption.decryptCalls;
    const profile = {
      authMethod: "rsa_aes_password",
      securityType: "rsa_aes_ra2",
      transportType: "direct",
    } as const;
    await expect(vnc.resolve(scene.request)).resolves.toStrictEqual({
      outcome: "unsupported_profile",
    });
    await expect(
      vnc.resolve(scene.request, {
        supportedProfiles: [{ ...profile, securityType: "rsa_aes_ra2_256" }],
      }),
    ).resolves.toStrictEqual({ outcome: "unsupported_profile" });
    expect(scene.encryption.decryptCalls).toBe(before);
    const body = {
      expectedGeneration: saved.generation,
      security: { type: "rsa_aes_ra2" as const, serverKeySha256: rotatedPin },
    };
    const change = () => {
      return vnc
        .connections()
        .update({ headers: vncSessionHeaders, params: scene.params, body });
    };
    const changed = await accept(change(), [200]);
    expect(changed.body.generation).toBe(saved.generation + 1);
    await accept(change(), [409]);
    if (!("credentialId" in changed.body)) {
      throw new Error("Expected a named desktop credential");
    }
    const list = await accept(
      vnc.credentials().list({ headers: vncSessionHeaders }),
      [200],
    );
    const credentialId = changed.body.credentialId;
    const entry = list.body.credentials.find((credential) => {
      return credential.id === credentialId;
    });
    if (!entry) {
      throw new Error(
        "Expected the selected credential in the owner's inventory",
      );
    }
    await accept(
      vnc.credentials().update({
        headers: vncSessionHeaders,
        params: { credentialId },
        body: {
          expectedRevision: entry.revision,
          authentication: { method: "rsa_aes_password", password: "rotated" },
        },
      }),
      [200],
    );
    await expect(
      vnc.resolve(scene.request, { supportedProfiles: [profile] }),
    ).resolves.toMatchObject({
      outcome: "resolved_rsa_aes",
      generation: changed.body.generation + 1,
      security: {
        type: "rsa_aes_ra2",
        serverKeySha256: rotatedPin.toLowerCase(),
      },
      authentication: { method: "rsa_aes_password", password: "rotated" },
    });
    await vnc.setDefault(scene.actor, "vnc", scene.host.id, false);
    const after = scene.encryption.decryptCalls;
    await expect(
      vnc.resolve(scene.request, { supportedProfiles: [profile] }),
    ).resolves.toStrictEqual({ outcome: "unavailable" });
    expect(scene.encryption.decryptCalls).toBe(after);
  },
);
