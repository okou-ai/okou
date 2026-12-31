import { describe, expect, it } from "vitest";
import {
  irohHostTransportSchema,
  nodeTunnelContract,
  threadNodeRegistrationSchema,
  threadNodeConnectSchema,
  threadNodeBrowserConnectSchema,
  threadNodeRegistrationResponseSchema,
  threadNodeConnectResponseSchema,
} from "../node-tunnel";

describe("iroh relay registration", () => {
  it("accepts up to 16 relay URLs from a host", () => {
    const relayUrls = Array.from({ length: 16 }, (_, i) => {
      return `https://${i}.relay.example.com`;
    });
    const transport = {
      endpointId: "a".repeat(64),
      endpointProof: "b".repeat(86),
      proofTimestamp: 1,
      relayUrls,
    };
    expect(irohHostTransportSchema.parse(transport).relayUrls).toStrictEqual(
      relayUrls,
    );
    expect(
      irohHostTransportSchema.safeParse({
        ...transport,
        relayUrls: [...relayUrls, "https://extra.relay.example.com"],
      }).success,
    ).toBe(false);
  });
});

describe("Interactive device requests", () => {
  it("normalizes a previous device field and rejects missing or ambiguous targets", () => {
    const request = nodeTunnelContract.authorizeStream.body;
    const deviceId = crypto.randomUUID();
    const fields = { operation: "agent", sessionId: crypto.randomUUID() };
    expect(request.parse({ ...fields, connectionId: deviceId })).toStrictEqual({
      ...fields,
      deviceId,
    });
    expect(request.safeParse(fields).success).toBe(false);
    expect(
      request.safeParse({
        ...fields,
        connectionId: crypto.randomUUID(),
        deviceId,
      }).success,
    ).toBe(false);
  });
});

describe("Thread node requests", () => {
  const threadId = "55d1ed24-f204-49bb-bc09-0d20591424d1";
  it("registers an endpoint without accepting a client-selected owner or service list", () => {
    const irohTransport = {
      endpointId: "a".repeat(64),
      endpointProof: "b".repeat(86),
      proofTimestamp: 1,
    };
    expect(
      threadNodeRegistrationSchema.parse({ irohTransport }).irohTransport,
    ).toStrictEqual({
      ...irohTransport,
      relayUrls: [],
      directAddrs: [],
    });
    for (const extra of [
      { threadId },
      { runId: threadId },
      { runnerId: threadId },
      { targets: ["svc:agent"] },
    ]) {
      expect(
        threadNodeRegistrationSchema.safeParse({ irohTransport, ...extra })
          .success,
      ).toBe(false);
    }
  });

  it("keeps browser access limited to built-in Context", () => {
    const request = { threadId, target: "svc:agent:context" };
    expect(threadNodeBrowserConnectSchema.parse(request)).toStrictEqual(
      request,
    );
    for (const target of ["svc:agent", "svc:network", "svc:fs", "svc:exec"]) {
      expect(
        threadNodeBrowserConnectSchema.safeParse({ threadId, target }).success,
      ).toBe(false);
    }
  });

  it("identifies the Run separately from the Thread on registration and dial", () => {
    const runId = "fc87b568-04ae-43b9-a012-8867302b33a5";
    const registration = {
      runId,
      nodeId: threadId,
      v3Channel: "presence",
      relayOnDemand: true,
      keys: [{ kid: "v1", publicKey: "a".repeat(43) }],
      subject: "org:user",
      irohRelays: ["https://relay.example.com"],
      irohRelayToken: "relay-token",
    };
    expect(
      threadNodeRegistrationResponseSchema.parse(registration),
    ).toStrictEqual(registration);
    const target = {
      nodeId: threadId,
      endpointId: "a".repeat(64),
      relayUrls: registration.irohRelays,
      directAddrs: [],
    };
    const dial = { ticket: "ticket", ticketExp: 123, target };
    expect(threadNodeConnectResponseSchema.safeParse(dial).success).toBe(false);
    const resolved = { ...dial, target: { ...target, runId } };
    expect(threadNodeConnectResponseSchema.parse(resolved)).toStrictEqual(
      resolved,
    );
    const current = {
      ...dial,
      target: { ...target, runId, publicationEpoch: "b".repeat(32) },
    };
    expect(threadNodeConnectResponseSchema.parse(current)).toStrictEqual(
      current,
    );
  });

  it("selects a single service on the current instance", () => {
    for (const target of [
      "svc:agent:context",
      "svc:agent",
      "svc:network",
      "svc:fs",
      "svc:exec",
    ]) {
      expect(threadNodeConnectSchema.parse({ threadId, target })).toStrictEqual(
        { threadId, target },
      );
    }
    for (const target of ["svc:control", "svc:terminal", "tcp"]) {
      expect(
        threadNodeConnectSchema.safeParse({ threadId, target }).success,
      ).toBe(false);
    }
    for (const extra of [
      { deviceId: threadId },
      { runId: threadId },
      { services: ["tcp"] },
    ]) {
      expect(
        threadNodeConnectSchema.safeParse({
          threadId,
          target: "svc:agent:context",
          ...extra,
        }).success,
      ).toBe(false);
    }
  });
});
