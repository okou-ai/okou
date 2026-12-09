import { randomUUID } from "node:crypto";
import { cloudflareAccessContract } from "@okouai/api-contracts/contracts/cloudflare-access";
import { tailscaleContract } from "@okouai/api-contracts/contracts/tailscale";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { cloudflareAccessRoutes } from "../cloudflare-access";
import { tailscaleRoutes } from "../tailscale";
import { publicChatActor } from "./helpers/public-chat-actor";
import {
  createVncRuntimeApi,
  initializeVncRuntimeTest,
  vncRunnerHeaders,
  vncSessionHeaders,
} from "./helpers/vnc-runtime";

const context = testContext();
const vnc = createVncRuntimeApi(context);
const cloudflare = setupApp({ context, routes: cloudflareAccessRoutes })(
  cloudflareAccessContract,
);
const tailscale = setupApp({ context, routes: tailscaleRoutes })(
  tailscaleContract,
);
const serverName = "inner.example.com";
const password = "Synthetic Kerberos password";
const service = Object.freeze({
  realm: "EXAMPLE.COM",
  components: ["vnc", serverName],
});

type Transport = "cloudflare_access" | "tailscale";
const address = Object.freeze({
  cloudflare_access: {
    rfb: { host: "desktop.example.test", port: 443 },
    kdc: { host: "kdc.example.test", port: 443 },
  },
  tailscale: {
    rfb: { host: "desktop.tailnet", port: 5900 },
    kdc: { host: "kdc.tailnet", port: 88 },
  },
});

async function save(type: Transport, role: "RFB" | "KDC") {
  const id = randomUUID();
  const credentials = {
    clientId: `${role.toLowerCase()}-synthetic-id`,
    clientSecret: `${role.toLowerCase()}-synthetic-private-key`,
  };
  const body = {
    id,
    name: `${role} private network`,
    scope: "personal" as const,
    credentials,
  };
  if (type === "cloudflare_access") {
    await accept(
      cloudflare.create({
        headers: vncSessionHeaders,
        query: { view: "scoped" },
        body,
      }),
      [201],
    );
  } else {
    await accept(
      tailscale.create({
        headers: vncSessionHeaders,
        body: { ...body, tags: ["tag:okou"] },
      }),
      [201],
    );
  }
  return { type, configId: id, credentials };
}

async function resolvesOwnedDesktop(rfbType: Transport, kdcType: Transport) {
  initializeVncRuntimeTest();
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
  const orgId = owner.actor.orgId;
  if (!orgId) {
    throw new Error("Expected a workspace for the desktop owner");
  }
  const actor = { userId: owner.actor.userId, orgId };
  vnc.authenticate(actor);
  const rfb = await save(rfbType, "RFB");
  const kdc = rfbType === kdcType ? rfb : await save(kdcType, "KDC");
  const host = await accept(
    vnc.connections().create({
      headers: vncSessionHeaders,
      body: {
        id: randomUUID(),
        displayName: "My Kerberos desktop",
        ...address[rfbType].rfb,
        transport: { type: rfb.type, configId: rfb.configId },
        credential: {
          create: {
            name: "My Kerberos password",
            authentication: {
              method: "qemu_kerberos_password",
              initiator: { realm: "EXAMPLE.COM", components: ["alice"] },
              password,
            },
          },
        },
        security: {
          type: "qemu_x509_gssapi",
          serverName,
          trust: { mode: "system" },
          service,
          kdc: {
            ...address[kdcType].kdc,
            transport: { type: kdc.type, configId: kdc.configId },
          },
        },
      },
    }),
    [201],
  );
  await vnc.enableDefault(actor, "vnc", host.body.id);
  const run = await owner.sendChatRun(owner.actor, {
    prompt: "Open my published desktop",
  });
  await owner.executionInput(run.runId);
  const request = {
    runId: run.runId,
    connectionId: host.body.id,
    runnerIdentity,
  };

  await expect(vnc.resolve(request)).resolves.toStrictEqual({
    outcome: "unsupported_profile",
  });
  await expect(
    vnc.resolve(request, {
      supportedProfiles: [
        {
          authMethod: "qemu_kerberos_password",
          securityType: "qemu_x509_gssapi",
          transportType: rfbType,
          kdcTransportType: kdcType,
        },
      ],
    }),
  ).resolves.toMatchObject({
    outcome: "resolved_kerberos",
    generation: host.body.generation,
    serverName,
    transport: { ...rfb, generation: 1 },
    authentication: { method: "qemu_kerberos_password", password },
    security: { service, kdc: { transport: { ...kdc, generation: 1 } } },
  });
  vnc.authenticate(actor);
  const listed = await accept(
    vnc.connections().list({ headers: vncSessionHeaders }),
    [200],
  );
  const response = JSON.stringify(listed.body);
  expect(response).toContain(host.body.id);
  for (const secret of [
    password,
    ...Object.values(rfb.credentials),
    ...Object.values(kdc.credentials),
  ]) {
    expect(response).not.toContain(secret);
  }
  return listed.body;
}

test(
  "vnc-native-authority-001 resolves the Cloudflare Access desktop against its own KDC",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      resolvesOwnedDesktop("cloudflare_access", "cloudflare_access"),
    ).resolves.toMatchObject({
      connections: [
        expect.objectContaining({ displayName: "My Kerberos desktop" }),
      ],
    });
  },
);

test(
  "vnc-native-authority-002 resolves the Cloudflare Access desktop against the saved Tailscale KDC",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      resolvesOwnedDesktop("cloudflare_access", "tailscale"),
    ).resolves.toMatchObject({
      connections: [
        expect.objectContaining({ displayName: "My Kerberos desktop" }),
      ],
    });
  },
);

test(
  "vnc-native-authority-003 resolves the Tailscale desktop against the saved Cloudflare Access KDC",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      resolvesOwnedDesktop("tailscale", "cloudflare_access"),
    ).resolves.toMatchObject({
      connections: [
        expect.objectContaining({ displayName: "My Kerberos desktop" }),
      ],
    });
  },
);

test(
  "vnc-native-authority-004 resolves the Tailscale desktop against its own KDC",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      resolvesOwnedDesktop("tailscale", "tailscale"),
    ).resolves.toMatchObject({
      connections: [
        expect.objectContaining({ displayName: "My Kerberos desktop" }),
      ],
    });
  },
);
