import { describe, expect, it } from "vitest";
import type { ConnectorSyncPage } from "@okouai/api-contracts/contracts/connector-sync";
import { connectorCache } from "../external/connector-idb.ts";
import { localAccountPolicies, indexGrants } from "../connector-directory.ts";

describe("member connector directory", () => {
  const owner = { userId: "user", orgId: "workspace" };
  const first: ConnectorSyncPage = {
    ...owner,
    accounts: {
      throughSeq: 2,
      reset: true,
      deletes: [],
      upserts: ["work", "personal"].map((id) => {
        return {
          id,
          connectorSlug: "gitlab",
          displayName: id,
          externalEmail: null,
          externalUsername: null,
          externalId: null,
          authMethod: "api-token",
          isDefault: id === "work",
          needsReconnect: false,
          reconnectReason: null,
          chatAccessAllowed: true,
          chatAccessExpiresAt:
            id === "personal" ? "2001-01-01T00:00:00Z" : null,
          createdAt: "2026-12-01",
          updatedAt: "2026-12-01",
        };
      }),
    },
    permissions: {
      throughSeq: 1,
      reset: true,
      deletes: [],
      upserts: [
        {
          id: "rule",
          connectorSlug: "gitlab",
          permission: "read",
          action: "deny",
          expiresAt: null,
        },
      ],
    },
  };
  it("preserves an open draft across unrelated updates but publishes a grant revocation", () => {
    const initial = indexGrants(first);
    const changed = indexGrants(
      {
        ...first,
        accounts: {
          ...first.accounts,
          upserts: first.accounts.upserts.slice(1),
        },
      },
      initial,
    );
    expect(changed.get("gitlab")).toBe(initial.get("gitlab"));
    const revoked = indexGrants(
      { ...first, permissions: { ...first.permissions, upserts: [] } },
      changed,
    );
    expect(revoked.get("gitlab")).toStrictEqual([]);
    expect(revoked.get("gitlab")).not.toBe(initial.get("gitlab"));
  });

  it("restores both streams offline and keeps an independent newer cursor from each tab", async () => {
    const signal = AbortSignal.any([]);
    const one = connectorCache(owner, signal);
    const two = connectorCache(owner, signal);
    const other = connectorCache({ ...owner, orgId: "another" }, signal);
    await one.save(undefined, first);
    await expect(other.read()).resolves.toBeUndefined();
    await expect(other.save(undefined, first)).rejects.toThrow(
      "Connector directory owner changed",
    );
    const restored = await two.read();
    expect(restored).toStrictEqual(first);
    expect(localAccountPolicies(first, "gitlab")).toMatchObject([
      { enabled: true },
      { enabled: false },
    ]);
    expect(indexGrants(first).get("gitlab")).toMatchObject([
      { action: "deny" },
    ]);
    await two.save(restored, {
      ...first,
      permissions: {
        throughSeq: 2,
        reset: false,
        upserts: [],
        deletes: ["rule"],
      },
    });
    await one.save(first, {
      ...first,
      accounts: { throughSeq: 3, reset: false, upserts: [], deletes: ["work"] },
    });
    const latest = await two.read();
    expect(latest).toMatchObject({
      accounts: { throughSeq: 3, upserts: [{ id: "personal" }] },
      permissions: { throughSeq: 2, upserts: [] },
    });
    await two.save(latest, {
      ...first,
      accounts: { throughSeq: 0, reset: true, upserts: [], deletes: [] },
      permissions: { throughSeq: 2, reset: false, upserts: [], deletes: [] },
    });
    await expect(one.read()).resolves.toMatchObject({
      accounts: { throughSeq: 0, upserts: [] },
      permissions: { throughSeq: 2, upserts: [] },
    });
    await two.retire();
    await one.save(latest, first);
    await expect(one.read()).resolves.toBeUndefined();
    await one.close();
    await other.close();
  });
});
