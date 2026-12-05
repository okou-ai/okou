import { chatRemoteAccessContract } from "@okouai/api-contracts/contracts/chat-remote-access";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { vncHostsContract } from "@okouai/api-contracts/contracts/vnc-access";
import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { chatRemoteAccessRoutes } from "../chat-remote-access";
import { sshConnectionsRoutes } from "../ssh-connections";
import { vncAccessRoutes } from "../vnc-access";
import type { ApiTestUser } from "./helpers/api-bdd";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";
import { inlineSshKey } from "./helpers/ssh-credential";
import { createVncRuntimeApi, vncConnectionBody } from "./helpers/vnc-runtime";
import { certificateChain, privateKey } from "./helpers/vnc-synthetic-client";

const context = testContext();
const vnc = createVncRuntimeApi(context);
const ssh = setupApp({ context, routes: sshConnectionsRoutes })(
  sshConnectionsContract,
);
const chatAccess = setupApp({ context, routes: chatRemoteAccessRoutes })(
  chatRemoteAccessContract,
);
const inventory = setupApp({ context, routes: vncAccessRoutes })(
  vncHostsContract,
);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function launch() {
  const owner = await publicChatActor(context);
  const kms = useSecretKmsProbe();
  const run = await owner.sendChatRun(owner.actor, {
    prompt: "List the desktops authorized for this chat",
  });
  const input = await owner.executionInput(run.runId);
  const token = input.platformEnvironment.OKOU_TOKEN;
  if (!token || !owner.actor.orgId) {
    throw new Error("Expected an issued Agent token and workspace identity");
  }
  const actor = { ...owner.actor, orgId: owner.actor.orgId };
  vnc.authenticate(actor);
  const headers = { authorization: `Bearer ${token}` };
  return { actor, kms, run, headers };
}

async function createHost(actor: ApiTestUser, body = vncConnectionBody()) {
  return (
    await accept(
      vnc
        .connections()
        .create({ headers: session(actor), body: { ...body, port: 5900 } }),
      [201],
    )
  ).body;
}

async function readInventory(headers: { authorization: string }) {
  return (await accept(inventory.list({ headers }), [200])).body;
}

test(
  "vnc-access-001 displays the approved client certificate profile without credential contents",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, kms, headers } = await launch();
    const host = (
      await accept(
        vnc.connections().create({
          headers: session(actor),
          body: {
            id: randomUUID(),
            displayName: "Client certificate QEMU",
            host: "qemu.example.com",
            port: 5900,
            security: { type: "x509_none", trust: { mode: "system" } },
            credential: {
              create: {
                name: "QEMU certificate",
                authentication: {
                  method: "client_certificate",
                  certificateChain,
                  privateKey,
                },
              },
            },
          },
        }),
        [201],
      )
    ).body;
    await vnc.enableDefault(actor, "vnc", host.id);
    const before = kms.decryptCalls;
    const result = await readInventory(headers);
    expect(result.hosts).toStrictEqual([
      {
        id: host.id,
        displayName: "Client certificate QEMU",
        host: "qemu.example.com",
        port: 5900,
        authMethod: "client_certificate",
        securityType: "x509_none",
        availability: { status: "ready" },
      },
    ]);
    expect(result.identities).toStrictEqual([
      {
        id: host.id,
        generation: host.generation,
        createdAt: expect.stringMatching(/\.\d{6}Z$/u),
      },
    ]);
    expect(JSON.stringify(result)).not.toContain(privateKey);
    expect(JSON.stringify(result)).not.toContain("certificateChain");
    expect(kms.decryptCalls).toBe(before);
  },
);

test(
  "vnc-access-002 shows QEMU SCRAM profile only when the owner permits chat access",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, kms, headers } = await launch();
    const password = "synthetic QEMU passphrase";
    const host = (
      await accept(
        vnc.connections().create({
          headers: session(actor),
          body: {
            id: randomUUID(),
            displayName: "QEMU SCRAM desktop",
            host: "qemu.example.com",
            port: 5900,
            security: { type: "qemu_x509_sasl", trust: { mode: "system" } },
            credential: {
              create: {
                name: "SCRAM operator",
                authentication: {
                  method: "qemu_scram_sha256",
                  username: "operator",
                  password,
                },
              },
            },
          },
        }),
        [201],
      )
    ).body;
    const before = kms.decryptCalls;
    const hidden = await readInventory(headers);
    expect(hidden).toStrictEqual({ hosts: [], identities: [] });
    await vnc.enableDefault(actor, "vnc", host.id);
    const enabled = await readInventory(headers);
    expect(enabled.hosts).toStrictEqual([
      {
        id: host.id,
        displayName: "QEMU SCRAM desktop",
        host: "qemu.example.com",
        port: 5900,
        authMethod: "qemu_scram_sha256",
        securityType: "qemu_x509_sasl",
        availability: { status: "ready" },
      },
    ]);
    expect(JSON.stringify(enabled)).not.toContain(password);
    expect(kms.decryptCalls).toBe(before);
  },
);

test(
  "vnc-access-003 withdraws a VNC desktop until the exact SSH dependency is authorized",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, headers, run } = await launch();
    const desktop = await createHost(actor);
    async function ids() {
      return (await readInventory(headers)).hosts.map(({ id }) => {
        return id;
      });
    }
    await expect(ids()).resolves.toStrictEqual([]);
    await vnc.enableDefault(actor, "vnc", desktop.id);
    await expect(ids()).resolves.toStrictEqual([desktop.id]);
    const relay = (
      await accept(
        ssh.create({
          headers: session(actor),
          body: {
            id: randomUUID(),
            displayName: "Desktop relay",
            host: "ssh.example.com",
            port: 22,
            credential: inlineSshKey("operator", "synthetic relay key"),
          },
        }),
        [201],
      )
    ).body;
    await accept(
      vnc.connections().update({
        headers: session(actor),
        params: { connectionId: desktop.id },
        body: {
          expectedGeneration: desktop.generation,
          transport: { type: "ssh", connectionId: relay.id },
        },
      }),
      [200],
    );
    await expect(ids()).resolves.toStrictEqual([]);
    await vnc.enableDefault(actor, "ssh", relay.id);
    await expect(ids()).resolves.toStrictEqual([desktop.id]);
    await accept(
      chatAccess.setThreadOverride({
        headers: session(actor),
        params: {
          threadId: run.threadId,
          protocol: "ssh",
          connectionId: relay.id,
        },
        body: { enabled: false },
      }),
      [200],
    );
    await expect(ids()).resolves.toStrictEqual([]);
  },
);

test(
  "vnc-access-004 keeps first and replacement desktops private to the owner by default",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, headers } = await launch();
    const original = await createHost(actor);
    const beforeDelete = await readInventory(headers);
    expect(beforeDelete).toStrictEqual({ hosts: [], identities: [] });
    const removed = await accept(
      vnc.connections().delete({
        headers: session(actor),
        params: { connectionId: original.id },
        body: { expectedGeneration: original.generation },
      }),
      [204],
    );
    expect(removed.status).toBe(204);
    const replacement = await createHost(actor);
    expect(replacement.id).not.toBe(original.id);
    await expect(readInventory(headers)).resolves.toStrictEqual({
      hosts: [],
      identities: [],
    });
  },
);
