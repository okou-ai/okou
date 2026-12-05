import { randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
import { chatRemoteAccessContract } from "@okouai/api-contracts/contracts/chat-remote-access";
import type {
  RunnerVncCheckRequest,
  RunnerVncObservationRequest,
  RunnerVncResolveRequest,
} from "@okouai/api-contracts/contracts/runner-vnc";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import type {
  CreateVncConnectionRequest,
  UpdateVncConnectionRequest,
  VncConnectionResponse,
} from "@okouai/api-contracts/contracts/vnc-connections";
import type { VncAuthentication } from "@okouai/api-contracts/contracts/vnc-credentials";
import { beforeEach, expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now, nowDate, withMockNowForTest } from "../../../lib/time";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { chatRemoteAccessRoutes } from "../chat-remote-access";
import { sshConnectionsRoutes } from "../ssh-connections";
import { createBddApi } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { publicRunOwner } from "./helpers/public-run-owner";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";
import { inlineSshKey } from "./helpers/ssh-credential";
import { certificateChain, privateKey } from "./helpers/vnc-synthetic-client";
import {
  createVncRuntimeApi,
  initializeVncRuntimeTest,
  vncConnectionBody,
  vncPassword,
  vncRunnerHeaders,
  vncSecurity,
  vncSessionHeaders,
  vncX509VncProfiles,
} from "./helpers/vnc-runtime";

const context = testContext();
const runtime = createVncRuntimeApi(context);
const runs = createRunsApi(context);
const bdd = createBddApi(context);
const trust = { mode: "system" } as const;
const direct = { type: "direct" } as const;
const noneSecurity = { type: "x509_none", trust } as const;
const sshKey =
  "-----BEGIN OPENSSH PRIVATE KEY-----\nbdd-gateway-key\n-----END OPENSSH PRIVATE KEY-----";
type Profile = RunnerVncResolveRequest["supportedProfiles"][number];

beforeEach(() => {
  initializeVncRuntimeTest();
});

function workspace() {
  const actor = bdd.user();
  if (!actor.orgId) {
    throw new Error("VNC owner needs a workspace");
  }
  const owner = { ...actor, orgId: actor.orgId };
  runtime.authenticate(owner);
  return owner;
}

async function launch(owner: ReturnType<typeof workspace>) {
  const runnerIdentity = {
    runnerId: randomUUID(),
    heartbeatGeneration: 5_000_000_000,
  };
  const lifecycle = publicRunOwner(context, owner);
  const execution = await lifecycle.run(async () => {
    bdd.acceptStorageWrites();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", "vnc-test-provider-key");
    await runs.configureRunnerGroup({
      runnerIdentity,
      heartbeatAuthorization: vncRunnerHeaders.authorization,
    });
    await runs.grantProEntitlement(owner);
    const run = await runs.createThreadRun(owner, {
      prompt: "Open my saved desktop",
      model: null,
    });
    const input = await lifecycle.executionInput(run.runId);
    return { ...run, sandboxToken: input.sandboxToken };
  });
  runtime.authenticate(owner);

  function resolveResponse(
    connectionId: string,
    supportedProfiles: Profile[] = [...vncX509VncProfiles],
  ) {
    return accept(
      runtime.runner().resolve({
        headers: vncRunnerHeaders,
        params: { runId: execution.runId },
        body: { connectionId, runnerIdentity, supportedProfiles },
      }),
      [200],
    );
  }

  return {
    ...execution,
    runnerIdentity,
    resolveResponse,
    async resolve(connectionId: string, profiles?: Profile[]) {
      return (await resolveResponse(connectionId, profiles)).body;
    },
    async check(
      connectionId: string,
      expectedGeneration: number,
      expectedTransport: RunnerVncCheckRequest["expectedTransport"] = direct,
      binding: Pick<
        RunnerVncCheckRequest,
        "expectedKdcTransport" | "expectedCredentialRevision"
      > = {},
    ) {
      return (
        await accept(
          runtime.runner().check({
            headers: vncRunnerHeaders,
            params: { runId: execution.runId },
            body: {
              connectionId,
              runnerIdentity,
              expectedGeneration,
              expectedTransport,
              ...binding,
            },
          }),
          [200],
        )
      ).body;
    },
    async observe(
      connectionId: string,
      expectedCreatedAt: string,
      observedAt: string,
      options: Partial<RunnerVncObservationRequest> = {},
    ) {
      return (
        await accept(
          runtime.runner().observe({
            headers: vncRunnerHeaders,
            params: { runId: execution.runId },
            body: {
              connectionId,
              runnerIdentity,
              expectedCreatedAt,
              expectedGeneration: 1,
              expectedTransport: direct,
              observedAt,
              failureReason: "authentication_failed",
              ...options,
            },
          }),
          [200],
        )
      ).body;
    },
  };
}

async function createDesktop(
  body: Omit<CreateVncConnectionRequest, "port"> & {
    readonly port?: number;
  } = vncConnectionBody(),
) {
  return (
    await accept(
      runtime.connections().create({
        headers: vncSessionHeaders,
        body,
      }),
      [201],
    )
  ).body;
}

async function enabledDesktop(
  owner: ReturnType<typeof workspace>,
  body?: Parameters<typeof createDesktop>[0],
) {
  const host = await createDesktop(body);
  await runtime.enableDefault(owner, "vnc", host.id);
  return host;
}

async function updateDesktop(
  host: Pick<VncConnectionResponse, "id" | "generation">,
  patch: Omit<UpdateVncConnectionRequest, "expectedGeneration">,
) {
  return (
    await accept(
      runtime.connections().update({
        headers: vncSessionHeaders,
        params: { connectionId: host.id },
        body: { expectedGeneration: host.generation, ...patch },
      }),
      [200],
    )
  ).body;
}

async function deleteDesktop(
  host: Pick<VncConnectionResponse, "id" | "generation">,
) {
  await accept(
    runtime.connections().delete({
      headers: vncSessionHeaders,
      params: { connectionId: host.id },
      body: { expectedGeneration: host.generation },
    }),
    [204],
  );
}

function gatewayClient() {
  return setupApp({ context, routes: sshConnectionsRoutes })(
    sshConnectionsContract,
  );
}

function renameGateway(
  gateway: { readonly id: string; readonly generation: number },
  displayName: string,
) {
  return accept(
    gatewayClient().update({
      headers: vncSessionHeaders,
      params: { connectionId: gateway.id },
      body: { expectedGeneration: gateway.generation, displayName },
    }),
    [200],
  );
}

async function createGateway() {
  return (
    await accept(
      gatewayClient().create({
        headers: vncSessionHeaders,
        body: {
          id: randomUUID(),
          displayName: "Saved gateway",
          host: "jump.example.com",
          port: 22,
          credential: inlineSshKey("operator", sshKey),
        },
      }),
      [201],
    )
  ).body;
}

function savedCredential(host: VncConnectionResponse) {
  if (!("credentialId" in host)) {
    throw new Error("Expected a saved credential");
  }
  return host.credentialId;
}

async function rotate(
  host: VncConnectionResponse,
  authentication: VncAuthentication,
) {
  return (
    await accept(
      runtime.credentials().update({
        headers: vncSessionHeaders,
        params: { credentialId: savedCredential(host) },
        body: { expectedRevision: 1, authentication },
      }),
      [200],
    )
  ).body;
}

function ownerObservations(owner: ReturnType<typeof workspace>) {
  runtime.authenticate(owner);
  return accept(
    runtime.connections().observations({ headers: vncSessionHeaders }),
    [200],
  );
}

function creationTime(
  response: Awaited<
    ReturnType<Awaited<ReturnType<typeof launch>>["resolveResponse"]>
  >,
) {
  const value = response.headers.get("x-vnc-connection-created-at");
  if (!value) {
    throw new Error(
      "Runner did not receive the saved connection creation time",
    );
  }
  return value;
}

const unavailable = Object.freeze({ outcome: "unavailable" });
const unsupported = Object.freeze({ outcome: "unsupported_profile" });
const changed = Object.freeze({ outcome: "configuration_changed" });
const valid = Object.freeze({ outcome: "valid" });

function isoAt(epoch: number) {
  return new Date(epoch).toISOString();
}

test(
  "runner-vnc-002 lists the latest official desktop observation without reviving older failures",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const host = await enabledDesktop(owner);
    const run = await launch(owner);
    const time = now();
    mockNow(time + 30_000);
    const first = isoAt(time + 1000);
    const failedAgain = isoAt(time + 10_000);
    const recovered = isoAt(time + 20_000);
    const fromFuture = isoAt(time + 180_000);
    const createdAt = creationTime(await run.resolveResponse(host.id));

    expect((await ownerObservations(owner)).body.observations).toStrictEqual(
      [],
    );
    await expect(run.observe(host.id, createdAt, first)).resolves.toStrictEqual(
      { outcome: "recorded" },
    );
    const recorded = await ownerObservations(owner);
    expect(recorded.headers.get("cache-control")).toBe("no-store");
    expect(recorded.body.observations).toMatchObject([
      {
        connectionId: host.id,
        generation: 1,
        observedAt: first,
        failureReason: "authentication_failed",
      },
    ]);
    await expect(
      run.observe(host.id, createdAt, fromFuture),
    ).resolves.toStrictEqual({ outcome: "ignored" });
    await expect(
      run.observe(host.id, createdAt, first, {
        runnerIdentity: {
          ...run.runnerIdentity,
          heartbeatGeneration: run.runnerIdentity.heartbeatGeneration + 1,
        },
      }),
    ).resolves.toStrictEqual(unavailable);

    await Promise.all([
      run.observe(host.id, createdAt, failedAgain, {
        failureReason: "network_failure",
      }),
      run.observe(host.id, createdAt, recovered, { failureReason: null }),
    ]);
    await expect(run.observe(host.id, createdAt, first)).resolves.toStrictEqual(
      { outcome: "ignored" },
    );
    await expect(
      run.observe(host.id, createdAt, recovered, { failureReason: null }),
    ).resolves.toStrictEqual({ outcome: "ignored" });
    expect((await ownerObservations(owner)).body.observations).toMatchObject([
      {
        connectionId: host.id,
        generation: 1,
        observedAt: recovered,
        failureReason: null,
      },
    ]);
  },
);

test(
  "runner-vnc-003 (1/2) hides observations when the owner edits or deletes the desktop",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const host = await enabledDesktop(owner);
    const run = await launch(owner);
    const createdAt = creationTime(await run.resolveResponse(host.id));
    const observedAt = nowDate().toISOString();

    await expect(
      run.observe(host.id, createdAt, observedAt),
    ).resolves.toStrictEqual({ outcome: "recorded" });
    expect((await ownerObservations(owner)).body.observations).toHaveLength(1);
    const renamed = await updateDesktop(host, {
      displayName: "Renamed desktop",
    });
    expect(renamed.generation).toBe(2);
    expect((await ownerObservations(owner)).body.observations).toStrictEqual(
      [],
    );
    await expect(
      run.observe(host.id, createdAt, observedAt),
    ).resolves.toStrictEqual({ outcome: "ignored" });
    await expect(
      run.observe(host.id, createdAt, observedAt, { expectedGeneration: 2 }),
    ).resolves.toStrictEqual({ outcome: "recorded" });
    expect((await ownerObservations(owner)).body.observations).toMatchObject([
      { connectionId: host.id, generation: 2 },
    ]);

    await deleteDesktop(renamed);
    await expect(
      run.observe(host.id, createdAt, observedAt, { expectedGeneration: 2 }),
    ).resolves.toStrictEqual(unavailable);
    expect((await ownerObservations(owner)).body.observations).toStrictEqual(
      [],
    );
  },
);

test(
  "runner-vnc-003 (2/2) only lets a live Runner publish evidence for its owner's desktop",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const host = await enabledDesktop(owner);
    const peer = workspace();
    const peerHost = await enabledDesktop(peer);
    const peerRun = await launch(peer);
    const peerCreation = creationTime(
      await peerRun.resolveResponse(peerHost.id),
    );
    const observedAt = nowDate().toISOString();

    await expect(
      peerRun.observe(host.id, host.createdAt, observedAt),
    ).resolves.toStrictEqual(unavailable);
    await expect(
      peerRun.observe(peerHost.id, peerCreation, observedAt),
    ).resolves.toStrictEqual({ outcome: "recorded" });
    expect((await ownerObservations(owner)).body.observations).toStrictEqual(
      [],
    );
    expect((await ownerObservations(peer)).body.observations).toMatchObject([
      { connectionId: peerHost.id },
    ]);
  },
);

test(
  "runner-vnc-008 applies a changed desktop default to observations in an already-running chat",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const host = await enabledDesktop(owner);
    const run = await launch(owner);
    const createdAt = creationTime(await run.resolveResponse(host.id));
    const observedAt = nowDate().toISOString();

    await runtime.setDefault(owner, "vnc", host.id, false);
    await expect(
      run.observe(host.id, createdAt, observedAt),
    ).resolves.toStrictEqual(unavailable);
    expect((await ownerObservations(owner)).body.observations).toStrictEqual(
      [],
    );
    await runtime.enableDefault(owner, "vnc", host.id);
    await expect(run.resolve(host.id)).resolves.toMatchObject({
      outcome: "resolved_transport",
    });

    await expect(run.check(host.id, 1)).resolves.toStrictEqual(valid);
    await expect(
      run.observe(host.id, createdAt, observedAt),
    ).resolves.toStrictEqual({ outcome: "recorded" });
    expect((await ownerObservations(owner)).body.observations).toMatchObject([
      { connectionId: host.id, failureReason: "authentication_failed" },
    ]);
  },
);

function kerberosCredential(password: string) {
  return {
    method: "qemu_kerberos_password" as const,
    initiator: { realm: "EXAMPLE.INVALID", components: ["operator"] },
    password,
  };
}

function kerberosDesktop(
  transport: CreateVncConnectionRequest["transport"] = direct,
  kdcTransport: "direct" | { readonly connectionId: string } = "direct",
) {
  const kdc =
    kdcTransport === "direct"
      ? direct
      : { type: "ssh" as const, connectionId: kdcTransport.connectionId };
  return {
    id: randomUUID(),
    displayName: "Kerberos desk",
    host: transport.type === "ssh" ? "127.0.0.1" : "desk.example.com",
    transport,
    credential: {
      create: {
        name: "Kerberos login",
        authentication: kerberosCredential("synthetic-kerberos"),
      },
    },
    security: {
      type: "qemu_x509_gssapi" as const,
      trust,
      service: {
        realm: "EXAMPLE.INVALID",
        components: ["vnc", "desk.example.com"],
      },
      kdc: {
        host: kdc.type === "ssh" ? "127.0.0.1" : "kdc.example.com",
        port: 88,
        transport: kdc,
        ticketLifetimeSeconds: 1200,
        renewableLifetimeSeconds: 7200,
      },
    },
  };
}

function kerberosPasswordProfile(
  transportType: "direct" | "ssh",
  kdcTransportType: "direct" | "ssh",
): Profile {
  return {
    authMethod: "qemu_kerberos_password",
    securityType: "qemu_x509_gssapi",
    transportType,
    kdcTransportType,
  };
}

test(
  "runner-vnc-009 authorizes the exact Kerberos profile and invalidates a rotated password binding",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const host = await enabledDesktop(owner, kerberosDesktop());
    const run = await launch(owner);
    await expect(run.resolve(host.id)).resolves.toStrictEqual(unsupported);
    await expect(
      run.resolve(host.id, [kerberosPasswordProfile("direct", "direct")]),
    ).resolves.toMatchObject({
      outcome: "resolved_kerberos",
      credentialRevision: 1,
      authentication: kerberosCredential("synthetic-kerberos"),
      transport: direct,
    });
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(changed);
    const binding = {
      expectedCredentialRevision: 1,
      expectedKdcTransport: direct,
    };
    await expect(run.check(host.id, 1, direct, binding)).resolves.toStrictEqual(
      valid,
    );
    await rotate(host, kerberosCredential("rotated-kerberos"));
    await expect(run.check(host.id, 1, direct, binding)).resolves.toStrictEqual(
      changed,
    );
  },
);

test(
  "runner-vnc-013 requires independent authorization and revisions for both Kerberos gateways",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const display = await createGateway();
    const kdc = await createGateway();
    const displayHop = {
      type: "ssh" as const,
      connectionId: display.id,
      generation: 1,
    };
    const kdcHop = {
      type: "ssh" as const,
      connectionId: kdc.id,
      generation: 1,
    };
    const host = await enabledDesktop(
      owner,
      kerberosDesktop({ type: "ssh", connectionId: display.id }, kdcHop),
    );
    const run = await launch(owner);
    const profile = kerberosPasswordProfile("ssh", "ssh");
    const binding = {
      expectedCredentialRevision: 1,
      expectedKdcTransport: kdcHop,
    };

    await runtime.enableDefault(owner, "ssh", display.id);
    await expect(run.resolve(host.id, [profile])).resolves.toStrictEqual(
      unavailable,
    );
    await runtime.enableDefault(owner, "ssh", kdc.id);
    await expect(
      run.resolve(host.id, [kerberosPasswordProfile("ssh", "direct")]),
    ).resolves.toStrictEqual(unsupported);
    await expect(run.resolve(host.id, [profile])).resolves.toMatchObject({
      outcome: "resolved_kerberos",
      transport: displayHop,
      security: { kdc: { transport: kdcHop } },
      credentialRevision: 1,
    });
    await expect(
      run.check(host.id, 1, displayHop, binding),
    ).resolves.toStrictEqual(valid);

    await runtime.setDefault(owner, "ssh", display.id, false);
    await expect(
      run.check(host.id, 1, displayHop, binding),
    ).resolves.toStrictEqual(unavailable);
    await runtime.enableDefault(owner, "ssh", display.id);
    await runtime.setDefault(owner, "ssh", kdc.id, false);
    await expect(run.resolve(host.id, [profile])).resolves.toStrictEqual(
      unavailable,
    );
    await runtime.enableDefault(owner, "ssh", kdc.id);
    await expect(run.check(host.id, 1, kdcHop, binding)).resolves.toStrictEqual(
      changed,
    );
    await expect(
      run.check(host.id, 1, displayHop, {
        ...binding,
        expectedKdcTransport: { ...kdcHop, generation: 2 },
      }),
    ).resolves.toStrictEqual(changed);
    const renamed = await renameGateway(kdc, "Renamed Kerberos gateway");
    await expect(
      run.check(host.id, 1, displayHop, binding),
    ).resolves.toStrictEqual(changed);
    await expect(
      run.check(host.id, 1, displayHop, {
        ...binding,
        expectedKdcTransport: {
          ...kdcHop,
          generation: renamed.body.generation,
        },
      }),
    ).resolves.toStrictEqual(valid);
  },
);

function sampleKerberosMaterial(name: "service" | "keytab") {
  const vectors = readFileSync(
    new URL(
      "../../../../../../../crates/kerberos-credentials/tests/fixtures/conformance.tsv",
      import.meta.url,
    ),
    "utf8",
  );
  const vector = vectors.split("\n").find((line) => {
    return line.startsWith(`${name}\t`);
  });
  const hex = vector?.split("\t")[2];
  if (!hex) {
    throw new Error(`Missing synthetic Kerberos ${name} vector`);
  }
  return Buffer.from(hex, "hex").toString("base64");
}

const kerberosInitiator = Object.freeze({
  realm: "EXAMPLE.INVALID",
  components: ["alice"],
});
const ticketService = Object.freeze({
  realm: "EXAMPLE.INVALID",
  components: ["vnc", "host.example.invalid"],
});

async function whileDecrypting<T extends { readonly outcome: string }>(
  resolve: () => Promise<T>,
  change: () => Promise<unknown> | void,
) {
  const started = createDeferredPromise<void>(context.signal);
  const release = createDeferredPromise<void>(context.signal);
  useSecretKmsProbe(undefined, async () => {
    started.resolve();
    await release.promise;
    return Buffer.from("0123456789abcdef0123456789abcdef", "utf8");
  });
  const pending = resolve();
  const changed = await settleIncludingAbort(async () => {
    await expect(
      Promise.race([
        started.promise.then(() => {
          return "decrypting";
        }),
        pending.then(({ outcome }) => {
          return outcome;
        }),
      ]),
    ).resolves.toBe("decrypting");
    await change();
  });
  if (!release.settled()) {
    release.resolve();
  }
  const result = await settleIncludingAbort(() => {
    return pending;
  });
  useSecretKmsProbe();
  if (!changed.ok) {
    throw changed.error;
  }
  if (!result.ok) {
    throw result.error;
  }
  return result.value;
}

test(
  "runner-vnc-014 accepts the direct keytab profile with the exact KDC transport",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const authentication = {
      method: "qemu_kerberos_keytab" as const,
      initiator: kerberosInitiator,
      keytab: sampleKerberosMaterial("keytab"),
    };
    const host = await enabledDesktop(owner, {
      ...kerberosDesktop(),
      credential: { create: { name: "Test keytab", authentication } },
    });
    const run = await launch(owner);
    const exact = {
      authMethod: "qemu_kerberos_keytab",
      securityType: "qemu_x509_gssapi",
      transportType: "direct",
      kdcTransportType: "direct",
    } as const;

    await expect(
      run.resolve(host.id, [{ ...exact, kdcTransportType: "ssh" }]),
    ).resolves.toStrictEqual(unsupported);
    await expect(run.resolve(host.id, [exact])).resolves.toMatchObject({
      outcome: "resolved_kerberos",
      transport: direct,
      authentication: {
        method: authentication.method,
        initiator: kerberosInitiator,
        keytab: expect.any(String),
      },
      security: { kdc: { transport: direct } },
    });
    await expect(
      run.check(host.id, 1, direct, {
        expectedCredentialRevision: 1,
        expectedKdcTransport: direct,
      }),
    ).resolves.toStrictEqual(valid);
  },
);

test(
  "runner-vnc-018 refuses an expired offline service ticket including expiry during handoff",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const run = await launch(owner);
    await withMockNowForTest(200_000, async () => {
      const authentication = {
        method: "qemu_kerberos_ticket" as const,
        initiator: kerberosInitiator,
        service: ticketService,
        ticketCache: sampleKerberosMaterial("service"),
      };
      const host = await enabledDesktop(owner, {
        ...vncConnectionBody(),
        host: "host.example.invalid",
        credential: {
          create: { name: "Offline service ticket", authentication },
        },
        security: { type: "qemu_x509_gssapi", trust, service: ticketService },
      });
      const profile = {
        authMethod: authentication.method,
        securityType: "qemu_x509_gssapi",
        transportType: "direct",
        kdcTransportType: "none",
      } as const;
      const binding = { expectedCredentialRevision: 1 };
      await expect(run.resolve(host.id, [profile])).resolves.toMatchObject({
        outcome: "resolved_kerberos",
        authentication: {
          method: authentication.method,
          initiator: kerberosInitiator,
          service: ticketService,
          ticketCache: expect.any(String),
        },
        transport: direct,
      });
      await expect(
        run.check(host.id, 1, direct, binding),
      ).resolves.toStrictEqual(valid);

      mockNow(1_000_000);
      await expect(run.resolve(host.id, [profile])).resolves.toStrictEqual(
        unavailable,
      );
      await expect(
        run.check(host.id, 1, direct, binding),
      ).resolves.toStrictEqual(unavailable);

      mockNow(200_000);
      const expired = await whileDecrypting(
        () => {
          return run.resolve(host.id, [profile]);
        },
        () => {
          mockNow(1_000_000);
        },
      );
      expect(expired).toStrictEqual(unavailable);
      await expect(
        run.check(host.id, 1, direct, binding),
      ).resolves.toStrictEqual(unavailable);
    });
  },
);

test(
  "runner-vnc-020 observes current thread overrides for both the desktop and its SSH gateway",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const host = await createDesktop();
    const gateway = await createGateway();
    const run = await launch(owner);
    const access = setupApp({ context, routes: chatRemoteAccessRoutes })(
      chatRemoteAccessContract,
    );
    const setOverride = (protocol: "vnc" | "ssh", connectionId: string) => {
      return accept(
        access.setThreadOverride({
          headers: vncSessionHeaders,
          params: { threadId: run.threadId, protocol, connectionId },
          body: { enabled: false },
        }),
        [200],
      );
    };

    await expect(run.resolve(host.id)).resolves.toStrictEqual(unavailable);
    await runtime.enableDefault(owner, "vnc", host.id);
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(valid);
    expect((await setOverride("vnc", host.id)).body.enabled).toBeFalsy();
    await expect(run.resolve(host.id)).resolves.toStrictEqual(unavailable);
    await accept(
      access.clearThreadOverride({
        headers: vncSessionHeaders,
        params: {
          threadId: run.threadId,
          protocol: "vnc",
          connectionId: host.id,
        },
      }),
      [200],
    );

    const hop = { type: "ssh" as const, connectionId: gateway.id };
    const moved = await updateDesktop(host, {
      host: "127.0.0.1",
      transport: hop,
    });
    await expect(run.resolve(host.id)).resolves.toStrictEqual(unavailable);
    await runtime.enableDefault(owner, "ssh", gateway.id);
    await expect(run.resolve(host.id)).resolves.toMatchObject({
      outcome: "resolved_transport",
      transport: { ...hop, generation: 1 },
    });
    expect((await setOverride("ssh", gateway.id)).body.enabled).toBeFalsy();
    await expect(
      run.check(host.id, moved.generation, { ...hop, generation: 1 }),
    ).resolves.toStrictEqual(unavailable);
  },
);

test(
  "runner-vnc-022 keeps the password off the owner list and returns it only in a no-store handoff",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const host = await enabledDesktop(owner);
    const run = await launch(owner);

    const received = await run.resolveResponse(host.id);
    expect(received.headers.get("cache-control")).toBe("no-store");
    expect(received.body).toStrictEqual({
      outcome: "resolved_transport",
      host: host.host,
      port: host.port,
      generation: host.generation,
      serverName: host.host,
      transport: direct,
      authentication: { method: "vnc_password", password: vncPassword },
      security: vncSecurity,
    });
    const listing = await accept(
      runtime.connections().list({ headers: vncSessionHeaders }),
      [200],
    );
    expect(listing.body.connections).toMatchObject([
      { id: host.id, generation: host.generation },
    ]);
    expect(JSON.stringify(listing.body)).not.toContain(vncPassword);
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(valid);
    await expect(
      run.check(host.id, 1, {
        type: "ssh",
        connectionId: randomUUID(),
        generation: 1,
      }),
    ).resolves.toStrictEqual(changed);
  },
);

test(
  "runner-vnc-023 releases a credential-free desktop only for its current X509None profile",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const host = await enabledDesktop(owner);
    const changedHost = await updateDesktop(host, {
      credential: { type: "none" },
      security: noneSecurity,
    });
    const run = await launch(owner);

    await expect(run.resolve(host.id)).resolves.toStrictEqual(unsupported);
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(changed);
    await expect(
      run.resolve(host.id, [
        {
          authMethod: "none",
          securityType: "x509_none",
          transportType: "direct",
        },
      ]),
    ).resolves.toMatchObject({
      outcome: "resolved_transport",
      authentication: { method: "none" },
      security: noneSecurity,
      generation: changedHost.generation,
    });
    await expect(
      run.check(host.id, changedHost.generation),
    ).resolves.toStrictEqual(valid);
  },
);

test(
  "runner-vnc-024 restricts a client certificate identity to a compatible official Runner",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const host = await enabledDesktop(owner, {
      ...vncConnectionBody(),
      credential: {
        create: {
          name: "Certificate identity",
          authentication: {
            method: "client_certificate",
            certificateChain,
            privateKey,
          },
        },
      },
      security: noneSecurity,
    });
    const run = await launch(owner);

    await expect(run.resolve(host.id)).resolves.toStrictEqual(unsupported);
    await expect(
      run.resolve(host.id, [
        {
          authMethod: "client_certificate",
          securityType: "x509_none",
          transportType: "direct",
        },
      ]),
    ).resolves.toMatchObject({
      outcome: "resolved_transport",
      authentication: {
        method: "client_certificate",
        certificateChainDer: expect.arrayContaining([expect.any(String)]),
        privateKeyPkcs8Der: expect.any(String),
      },
      security: noneSecurity,
    });
    const listing = await accept(
      runtime.connections().list({ headers: vncSessionHeaders }),
      [200],
    );
    expect(listing.body.connections).toMatchObject([
      { id: host.id, clientCertificateAuthentication: "client_certificate" },
    ]);
    expect(JSON.stringify(listing.body)).not.toContain("privateKey");
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(valid);
  },
);

test(
  "runner-vnc-028 denies non-Runner credentials and binds authority to the current dispatch",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const host = await enabledDesktop(owner);
    const run = await launch(owner);
    const params = { runId: run.runId };
    const common = {
      connectionId: host.id,
      runnerIdentity: run.runnerIdentity,
    };
    const cli = await runs.createCliToken(owner);
    const rejected = [
      { headers: {}, status: 401 },
      { headers: vncSessionHeaders, status: 401 },
      { headers: { authorization: `Bearer ${run.sandboxToken}` }, status: 401 },
      { headers: { authorization: `Bearer ${cli.token}` }, status: 403 },
    ] as const;

    for (const { headers, status } of rejected) {
      const denied = await accept(
        runtime.runner().resolve({
          headers,
          params,
          body: { ...common, supportedProfiles: [...vncX509VncProfiles] },
        }),
        [status],
      );
      const checked = await accept(
        runtime.runner().check({
          headers,
          params,
          body: {
            ...common,
            expectedGeneration: 1,
            expectedTransport: direct,
          },
        }),
        [status],
      );
      expect(denied.headers.get("cache-control")).toBe("no-store");
      expect(checked.headers.get("cache-control")).toBe("no-store");
    }
    const mismatch = {
      ...common,
      runnerIdentity: { ...run.runnerIdentity, runnerId: randomUUID() },
    };
    const wrong = await accept(
      runtime.runner().resolve({
        headers: vncRunnerHeaders,
        params,
        body: { ...mismatch, supportedProfiles: [...vncX509VncProfiles] },
      }),
      [200],
    );
    expect(wrong.body).toStrictEqual(unavailable);
    await expect(run.check(randomUUID(), 1)).resolves.toStrictEqual(
      unavailable,
    );
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(valid);
  },
);

test(
  "runner-vnc-029 keeps a peer desktop out of the wrong owner’s official Run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const firstOwner = workspace();
    const first = await enabledDesktop(firstOwner);
    const firstRun = await launch(firstOwner);
    const secondOwner = workspace();
    const second = await enabledDesktop(secondOwner);
    const secondRun = await launch(secondOwner);

    await expect(firstRun.resolve(second.id)).resolves.toStrictEqual(
      unavailable,
    );
    await expect(firstRun.check(second.id, 1)).resolves.toStrictEqual(
      unavailable,
    );
    await expect(firstRun.check(first.id, 1)).resolves.toStrictEqual(valid);
    await expect(secondRun.check(second.id, 1)).resolves.toStrictEqual(valid);
  },
);

test(
  "runner-vnc-031 requires both host permissions and replaces an edited SSH gateway generation",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const gateway = await createGateway();
    const hop = { type: "ssh" as const, connectionId: gateway.id };
    const host = await enabledDesktop(owner, {
      ...vncConnectionBody(),
      transport: hop,
      host: "127.0.0.1",
    });
    const run = await launch(owner);
    const oldHop = { ...hop, generation: 1 };

    await expect(run.resolve(host.id)).resolves.toStrictEqual(unavailable);
    await expect(run.check(host.id, 1, oldHop)).resolves.toStrictEqual(
      unavailable,
    );
    await runtime.enableDefault(owner, "ssh", gateway.id);
    await expect(
      run.resolve(host.id, [
        {
          authMethod: "vnc_password",
          securityType: "x509_vnc",
          transportType: "direct",
        },
      ]),
    ).resolves.toStrictEqual(unsupported);
    await expect(run.resolve(host.id)).resolves.toMatchObject({
      outcome: "resolved_transport",
      transport: oldHop,
      host: host.host,
    });
    await expect(run.check(host.id, 1, oldHop)).resolves.toStrictEqual(valid);
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(changed);

    const inFlight = await whileDecrypting(
      () => {
        return run.resolve(host.id);
      },
      () => {
        return renameGateway(gateway, "Renamed SSH hop");
      },
    );
    expect(inFlight).toStrictEqual(unavailable);
    const currentHop = { ...hop, generation: gateway.generation + 1 };
    await expect(run.check(host.id, 1, oldHop)).resolves.toStrictEqual(changed);
    await expect(run.resolve(host.id)).resolves.toMatchObject({
      outcome: "resolved_transport",
      transport: currentHop,
    });
    await runtime.setDefault(owner, "ssh", gateway.id, false);
    await expect(run.check(host.id, 1, currentHop)).resolves.toStrictEqual(
      unavailable,
    );
  },
);

test(
  "runner-vnc-032 checks SCRAM capability and revokes the original direct handoff after rotation",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const authentication = {
      method: "qemu_scram_sha256",
      username: "operator",
      password: "synthetic-scram",
    } as const;
    const security = { type: "qemu_x509_sasl", trust } as const;
    const host = await enabledDesktop(owner, {
      ...vncConnectionBody(),
      credential: { create: { name: "SCRAM login", authentication } },
      security,
    });
    const run = await launch(owner);
    const profile = {
      authMethod: "qemu_scram_sha256",
      securityType: "qemu_x509_sasl",
      transportType: "direct",
    } as const;
    await expect(run.resolve(host.id)).resolves.toStrictEqual(unsupported);
    await expect(
      run.resolve(host.id, [{ ...profile, transportType: "ssh" }]),
    ).resolves.toStrictEqual(unsupported);
    await expect(run.resolve(host.id, [profile])).resolves.toMatchObject({
      outcome: "resolved_transport",
      authentication,
      security,
      transport: direct,
    });
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(valid);
    const replacement = { ...authentication, password: "rotated-scram" };
    await expect(rotate(host, replacement)).resolves.toMatchObject({
      revision: 2,
      username: "operator",
    });
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(changed);
    await expect(run.resolve(host.id, [profile])).resolves.toMatchObject({
      outcome: "resolved_transport",
      generation: 2,
      authentication: replacement,
    });
    const gateway = await createGateway();
    await runtime.enableDefault(owner, "ssh", gateway.id);
    const hop = { type: "ssh" as const, connectionId: gateway.id };
    const moved = await updateDesktop(
      { id: host.id, generation: 2 },
      {
        host: "127.0.0.1",
        transport: hop,
        security: { ...security, serverName: "qemu.internal" },
      },
    );
    await expect(run.resolve(host.id, [profile])).resolves.toStrictEqual(
      unsupported,
    );
    const sshProfile = { ...profile, transportType: "ssh" as const };
    await expect(run.resolve(host.id, [sshProfile])).resolves.toMatchObject({
      outcome: "resolved_transport",
      generation: moved.generation,
      host: "127.0.0.1",
      serverName: "qemu.internal",
      transport: { ...hop, generation: 1 },
      authentication: replacement,
    });
    await runtime.setDefault(owner, "ssh", gateway.id, false);
    await expect(run.resolve(host.id, [sshProfile])).resolves.toStrictEqual(
      unavailable,
    );
  },
);

type AppleAuthentication = Extract<
  VncAuthentication,
  {
    method:
      | "vnc_password"
      | "apple_dh_username_password"
      | "apple_srp_username_password"
      | "apple_rsa_srp_username_password";
  }
>;
type AppleSecurity =
  "apple_vnc_password" | "apple_dh" | "apple_srp" | "apple_rsa_srp";

async function appleFlow(
  authentication: AppleAuthentication,
  securityType: AppleSecurity,
  outcome: string,
  invalidHostCode: string,
) {
  const owner = workspace();
  const gateway = await createGateway();
  const transport = { type: "ssh" as const, connectionId: gateway.id };
  const body = {
    ...vncConnectionBody(),
    host: "127.0.0.1",
    transport,
    credential: { create: { name: "Mac login", authentication } },
    security: { type: securityType },
  };
  const invalid = await accept(
    runtime.connections().create({
      headers: vncSessionHeaders,
      body: { ...body, host: "mac.example.com", id: randomUUID() },
    }),
    [400],
  );
  const host = await enabledDesktop(owner, body);
  const run = await launch(owner);
  const profiles: Profile[] = [
    { authMethod: authentication.method, securityType, transportType: "ssh" },
  ];
  const hop = { ...transport, generation: 1 };

  expect(invalid.body.error.code).toBe(invalidHostCode);
  expect(JSON.stringify(host)).not.toContain(authentication.password);
  await expect(run.resolve(host.id, profiles)).resolves.toStrictEqual(
    unavailable,
  );
  await runtime.enableDefault(owner, "ssh", gateway.id);
  await expect(run.resolve(host.id)).resolves.toStrictEqual(unsupported);
  await expect(run.resolve(host.id, profiles)).resolves.toMatchObject({
    outcome,
    transport: hop,
    host: "127.0.0.1",
    authentication,
  });
  await expect(run.check(host.id, 1, hop)).resolves.toStrictEqual(valid);
  const replacement = { ...authentication, password: "new-pass" };
  const rotated = await rotate(host, replacement);
  expect(rotated.revision).toBe(2);
  expect(JSON.stringify(rotated)).not.toContain(replacement.password);
  await expect(run.check(host.id, 1, hop)).resolves.toStrictEqual(changed);
  await expect(run.resolve(host.id, profiles)).resolves.toMatchObject({
    outcome,
    generation: 2,
    authentication: replacement,
  });
  await runtime.setDefault(owner, "ssh", gateway.id, false);
  return await run.check(host.id, 2, hop);
}

test(
  "runner-vnc-033 requires authorized SSH loopback and exact classic Mac password capability",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const final = await appleFlow(
      { method: "vnc_password", password: "mac-pass" },
      "apple_vnc_password",
      "resolved_apple_vnc_password",
      "VNC_INVALID_APPLE_VNC_PASSWORD_ROUTE",
    );
    expect(final).toStrictEqual(unavailable);
  },
);

test(
  "runner-vnc-034 requires authorized SSH loopback and exact Apple DH capability",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const final = await appleFlow(
      {
        method: "apple_dh_username_password",
        username: "operator",
        password: "mac-pass",
      },
      "apple_dh",
      "resolved_apple_dh",
      "VNC_INVALID_APPLE_DH_ROUTE",
    );
    expect(final).toStrictEqual(unavailable);
  },
);

test(
  "runner-vnc-035 requires authorized SSH loopback and exact Apple SRP capability",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const final = await appleFlow(
      {
        method: "apple_srp_username_password",
        username: "operator",
        password: "mac-pass",
      },
      "apple_srp",
      "resolved_apple_srp",
      "VNC_INVALID_APPLE_SRP_ROUTE",
    );
    expect(final).toStrictEqual(unavailable);
  },
);

test(
  "runner-vnc-036 requires authorized SSH loopback and exact Apple RSA/SRP capability",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const final = await appleFlow(
      {
        method: "apple_rsa_srp_username_password",
        username: "operator",
        password: "mac-pass",
      },
      "apple_rsa_srp",
      "resolved_apple_rsa_srp",
      "VNC_INVALID_APPLE_RSA_SRP_ROUTE",
    );
    expect(final).toStrictEqual(unavailable);
  },
);

test(
  "runner-vnc-037 rejects an older capability list and hands off X509Plain to a compatible Runner",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const security = { type: "x509_plain", trust } as const;
    const authentication = {
      method: "username_password",
      username: "operator",
      password: "plain-test-secret",
    } as const;
    const host = await enabledDesktop(owner, {
      ...vncConnectionBody(),
      credential: { create: { name: "Plain login", authentication } },
      security,
    });
    const run = await launch(owner);
    await expect(run.resolve(host.id)).resolves.toStrictEqual(unsupported);
    await expect(
      run.resolve(host.id, [
        {
          authMethod: "username_password",
          securityType: "x509_plain",
          transportType: "direct",
        },
      ]),
    ).resolves.toMatchObject({
      outcome: "resolved_transport",
      transport: direct,
      authentication,
      security,
    });
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(valid);
  },
);

test(
  "runner-vnc-040 leaves a rejected profile edit intact and expires deleted and rotated generations",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = workspace();
    const host = await enabledDesktop(owner);
    const run = await launch(owner);

    const rejected = await accept(
      runtime.credentials().update({
        headers: vncSessionHeaders,
        params: { credentialId: savedCredential(host) },
        body: {
          expectedRevision: 1,
          authentication: {
            method: "client_certificate_vnc_password",
            certificateChain,
            privateKey,
            password: "new-pass",
          },
        },
      }),
      [400],
    );
    expect(rejected.body.error.code).toBe("VNC_PROFILE_MISMATCH");
    await expect(run.resolve(host.id)).resolves.toMatchObject({
      authentication: { password: vncPassword },
      generation: 1,
    });
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(valid);

    await rotate(host, { method: "vnc_password", password: "rotated" });
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(changed);
    await expect(run.check(host.id, 2)).resolves.toStrictEqual(valid);
    await deleteDesktop({ id: host.id, generation: 2 });
    await expect(run.check(host.id, 2)).resolves.toStrictEqual(unavailable);

    await enabledDesktop(owner, {
      ...vncConnectionBody(host.id),
      credential: {
        create: {
          name: "Replacement login",
          authentication: { method: "vnc_password", password: "new-pass" },
        },
      },
    });
    await expect(run.resolve(host.id)).resolves.toMatchObject({
      authentication: { password: "new-pass" },
      generation: 1,
    });
    await expect(run.check(host.id, 1)).resolves.toStrictEqual(valid);
    await expect(run.check(host.id, 2)).resolves.toStrictEqual(changed);
  },
);
