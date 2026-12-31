import { describe, expect, it } from "vitest";
import { replayArtifactPage } from "@okouai/core/artifact-replay";
import type { ArtifactSyncPage } from "@okouai/api-contracts/contracts/artifact-sync";
import { openArtifactCache } from "../../external/artifact-idb.ts";
import { localArtifactPage, replayFavorites } from "../owned-artifacts.ts";

describe("personal artifact directory", () => {
  const scope = { userId: "reader", orgId: "org" };
  const first = {
    ...scope,
    throughSeq: 3,
    reset: true,
    more: false,
    upserts: ["one", "two", "three"].map((id) => {
      return {
        threadId: id === "three" ? "other" : "chat",
        artifact: {
          id,
          title: "Report " + id,
          kind: "file" as const,
          thumbnail: { url: "https://files/" + id },
          category: "document" as const,
          createdAt: "2026-01-02",
          updatedAt: "2026-01-02",
        },
      };
    }),
    deletes: [],
  } satisfies ArtifactSyncPage;

  it("applies the source and keyword filter before cursor paging", () => {
    const query = {
      keyword: "REPORT",
      chatThreadId: "chat",
      limit: 1,
      direction: "asc" as const,
    };
    const page = localArtifactPage(first.upserts, query);
    expect(
      page.rows.map((row) => {
        return row.artifact.id;
      }),
    ).toStrictEqual(["two"]);
    expect(
      localArtifactPage(first.upserts, {
        ...query,
        cursor: page.nextCursor!,
      }).rows.map((row) => {
        return row.artifact.id;
      }),
    ).toStrictEqual(["one"]);
  });
  it("rejects cross-workspace and non-advancing pages and replaces an expired cursor", () => {
    const current = replayArtifactPage(scope, undefined, first);
    expect(() => {
      return replayArtifactPage(scope, current, { ...first, userId: "peer" });
    }).toThrow("Artifact sync scope changed");
    expect(() => {
      return replayArtifactPage(scope, current, {
        ...first,
        reset: false,
        more: true,
      });
    }).toThrow("Invalid artifact cursor");
    expect(
      replayArtifactPage(scope, current, {
        ...first,
        upserts: [],
        throughSeq: 0,
      }).rows,
    ).toStrictEqual([]);
  });
  it("restores relation-only rows after restart and protects both member keys from stale tabs", async () => {
    const signal = AbortSignal.any([]);
    const fresh = await openArtifactCache(scope, signal);
    const row = { artifactId: "one", createdAt: "2026-12-01T00:00:00.000000Z" };
    const snapshot = {
      reset: true,
      throughSeq: 2,
      more: false,
      upserts: [row],
      deletes: [],
    };
    const saved = replayFavorites(undefined, snapshot);
    await fresh.saveFavorites(undefined, saved);
    fresh.close();
    const restarted = await openArtifactCache(scope, signal);
    const restored = await restarted.readFavorites();
    expect(restored?.rows.get("one")).toBe(row.createdAt);
    expect(restored?.throughSeq).toBe(2);
    const otherUser = await openArtifactCache(
      { ...scope, userId: "another" },
      signal,
    );
    const otherOrg = await openArtifactCache(
      { ...scope, orgId: "another" },
      signal,
    );
    await expect(otherUser.readFavorites()).resolves.toBeUndefined();
    await expect(otherOrg.readFavorites()).resolves.toBeUndefined();
    otherUser.close();
    otherOrg.close();
    expect(() => {
      return replayFavorites(restored, {
        ...snapshot,
        reset: false,
        more: true,
      });
    }).toThrow("Non-advancing favorite cursor");
    const cleared = replayFavorites(restored, {
      ...snapshot,
      reset: false,
      throughSeq: 3,
      upserts: [],
      deletes: ["one"],
    });
    await restarted.saveFavorites(restored, cleared);
    const stale = await openArtifactCache(scope, signal);
    expect((await stale.saveFavorites(undefined, saved))?.rows.size).toBe(0);
    const replacement = replayFavorites(cleared, {
      ...snapshot,
      throughSeq: 1,
    });
    await restarted.saveFavorites(cleared, replacement);
    expect((await stale.readFavorites())?.throughSeq).toBe(1);
    await restarted.retire();
    await expect(stale.readFavorites()).resolves.toBeUndefined();
    stale.close();
  });

  it("persists rows and cursor together, isolates scopes and rejects stale writers", async () => {
    const signal = AbortSignal.any([]);
    const firstTab = await openArtifactCache(scope, signal);
    const second = await openArtifactCache(scope, signal);
    const other = await openArtifactCache({ ...scope, orgId: "other" }, signal);
    const current = replayArtifactPage(scope, undefined, first);
    await firstTab.save(undefined, current);
    const restored = await second.read();
    expect(restored?.throughSeq).toBe(3);
    expect(restored?.rows).toStrictEqual(expect.arrayContaining(current.rows));
    await expect(other.read()).resolves.toBeUndefined();
    const changed = replayArtifactPage(scope, current, {
      ...first,
      reset: false,
      throughSeq: 5,
      upserts: [],
      deletes: ["one", "three"],
    });
    await second.save(current, changed);
    await expect(firstTab.save(current, current)).resolves.toStrictEqual(
      changed,
    );
    await second.retire();
    await expect(firstTab.read()).resolves.toBeUndefined();
    firstTab.close();
    other.close();
  });
});
