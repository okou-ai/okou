import { describe, expect, it } from "vitest";
import {
  irohHostTransportSchema,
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
    for (const target of ["svc:agent", "tcp://127.0.0.1:3000"]) {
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
  });

  it("selects one service and only allows a canonical legacy TCP port", () => {
    for (const target of [
      "svc:agent:context",
      "svc:agent",
      "tcp",
      "tcp://127.0.0.1:1",
      "tcp://127.0.0.1:65535",
    ]) {
      expect(threadNodeConnectSchema.parse({ threadId, target })).toStrictEqual(
        { threadId, target },
      );
    }
    for (const target of [
      "svc:exec",
      "tcp://localhost:80",
      "tcp://127.0.0.1:0",
      "tcp://127.0.0.1:65536",
      "tcp://127.0.0.1:080",
    ]) {
      expect(
        threadNodeConnectSchema.safeParse({ threadId, target }).success,
      ).toBe(false);
    }
    for (const legacyTarget of [
      "svc:agent",
      "svc:agent:context",
      "tcp://127.0.0.1:65536",
    ]) {
      expect(
        threadNodeConnectSchema.safeParse({
          threadId,
          target: "tcp",
          legacyTarget,
        }).success,
      ).toBe(false);
    }
    for (const extra of [
      { connectionId: threadId },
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
