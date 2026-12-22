import { describe, expect, it } from "vitest";
import { chatThreadEventSchema } from "@okouai/api-contracts/contracts/chat-threads";
import {
  createChatThreadReplay,
  replayChatThreadEvents,
} from "../chat-thread-event-replay";

const created = chatThreadEventSchema.parse({
  id: "00000000-0000-4000-8000-000000000001",
  seqId: 1,
  kind: "created",
  chatThreadId: "00000000-0000-4000-8000-000000000002",

  title: null,
  selectedModel: "claude-sonnet-5",
  modelSettings: { "claude-sonnet-5": { effort: "high" } },
  createdAt: "2026-09-09T00:00:00.000Z",
});
const selected = {
  ...created,
  id: "00000000-0000-4000-8000-000000000004",
  seqId: 2,
  kind: "model_selection_updated" as const,
  selectedModel: "claude-opus-4-8",
  modelSettingsPatch: {
    model: "claude-opus-4-8" as const,
    effort: "extra" as const,
  },
  createdAt: "2026-09-09T00:00:01.000Z",
};

describe("model settings event replay", () => {
  it("replays a selection received before its creation event", () => {
    expect(replayChatThreadEvents([], [selected, created])[0]).toMatchObject({
      selectedModel: "claude-opus-4-8",
      modelSettings: {
        "claude-sonnet-5": { effort: "high" },
        "claude-opus-4-8": { effort: "extra" },
      },
    });
  });

  it("preserves snapshots across model updates without a settings patch", () => {
    const snapshot = replayChatThreadEvents([], [created, selected]);
    const updateWithoutPatch = {
      ...created,
      kind: "model_selection_updated" as const,
      seqId: 3,
      createdAt: "2026-09-09T00:00:02.000Z",
    };
    expect(
      replayChatThreadEvents(snapshot, [updateWithoutPatch])[0],
    ).toMatchObject({
      modelSettings: {
        "claude-sonnet-5": { effort: "high" },
        "claude-opus-4-8": { effort: "extra" },
      },
    });
    expect(replayChatThreadEvents([], [created])[0]).toMatchObject({
      modelSettings: { "claude-sonnet-5": { effort: "high" } },
    });
  });
});

it("preserves draft indicators through compaction and clears them without changing recency", () => {
  const initial = replayChatThreadEvents([], [created]);
  const edit = chatThreadEventSchema.parse({
    ...created,
    kind: "sort_touched",
    hasDraft: true,
    createdAt: "2026-09-10T01:00:00.000Z",
  });
  const saved = replayChatThreadEvents(initial, [edit]);
  expect(saved[0]).toEqual({ ...initial[0], hasDraft: true });
  expect(replayChatThreadEvents(saved, [])).toEqual(saved);
  expect(replayChatThreadEvents(saved, [{ ...edit, hasDraft: false }])).toEqual(
    initial,
  );
});

describe("mute event replay", () => {
  it("replays mute payloads without touching ordering or archive and preserves snapshots", () => {
    const initial = replayChatThreadEvents([], [created]);
    const muted = {
      ...created,
      kind: "sort_touched" as const,
      muted: true,
      createdAt: "2026-09-09T01:00:00.000Z",
    };
    const projection = replayChatThreadEvents(initial, [muted]);
    expect(projection[0]).toEqual({ ...initial[0], muted: true });
    expect(replayChatThreadEvents(projection, [])[0]).toEqual(projection[0]);
    expect(
      replayChatThreadEvents(projection, [{ ...muted, muted: false }])[0],
    ).toEqual(initial[0]);
    const projectedThread = projection[0];
    if (!projectedThread) {
      throw new Error("Expected the created thread in the mute projection");
    }
    const { muted: omitted, ...legacySnapshot } = projectedThread;
    expect(omitted).toBe(true);
    expect(replayChatThreadEvents([legacySnapshot], [])[0]).toEqual(initial[0]);
  });
});

describe("archive event replay", () => {
  const archived = {
    ...created,
    id: "00000000-0000-4000-8000-000000000005",
    seqId: 2,
    kind: "archived" as const,
    createdAt: "2026-09-09T00:00:01.000Z",
  };
  const unarchived = {
    ...created,
    id: "00000000-0000-4000-8000-000000000006",
    seqId: 3,
    kind: "unarchived" as const,
    createdAt: "2026-09-09T00:00:02.000Z",
  };

  it("toggles the archived flag without moving the thread", () => {
    expect(replayChatThreadEvents([], [created])[0]).toMatchObject({
      archived: false,
    });
    expect(replayChatThreadEvents([], [created, archived])[0]).toMatchObject({
      archived: true,
      sortAt: created.createdAt,
    });
    expect(
      replayChatThreadEvents([], [created, archived, unarchived])[0],
    ).toMatchObject({ archived: false });
  });
});

describe("thread activity touches", () => {
  it("touches an existing thread without resetting its conversation metadata", () => {
    const renamed = {
      ...created,
      kind: "renamed" as const,
      title: "An existing conversation",
      createdAt: "2026-09-09T00:00:01.000Z",
    };
    const pinned = {
      ...created,
      kind: "pinned" as const,
      pinOrder: "a",
      createdAt: "2026-09-09T00:00:02.000Z",
    };
    const archived = {
      ...created,
      kind: "archived" as const,
      createdAt: "2026-09-09T00:00:03.000Z",
    };
    const snapshot = replayChatThreadEvents(
      [],
      [created, renamed, pinned, archived],
    );
    const rebound = {
      ...created,
      kind: "sort_touched" as const,

      createdAt: "2026-09-09T00:00:04.000Z",
    };

    const expected = {
      title: renamed.title,
      createdAt: created.createdAt,
      renamedAt: renamed.createdAt,
      pinnedAt: pinned.createdAt,
      pinOrder: pinned.pinOrder,
      archived: true,
      selectedModel: created.selectedModel,
      modelSettings: created.modelSettings,
      sortAt: rebound.createdAt,
    };
    expect(replayChatThreadEvents(snapshot, [rebound])[0]).toMatchObject(
      expected,
    );
    expect(
      replayChatThreadEvents(
        [],
        [created, renamed, pinned, archived, rebound],
      )[0],
    ).toMatchObject(expected);
  });

  it("applies model selections after an activity touch", () => {
    const rebound = {
      ...created,
      kind: "sort_touched" as const,

      createdAt: "2026-09-09T00:00:04.000Z",
    };
    expect(
      replayChatThreadEvents([], [created, rebound, selected])[0],
    ).toMatchObject({
      selectedModel: selected.selectedModel,
    });
  });

  it.each(["2026-09-09T00:00:03.000Z", "2026-09-09T00:00:05.000Z"])(
    "uses the latest activity timestamp on a later committed touch at %s",
    (createdAt) => {
      const rebound = {
        ...created,
        seqId: 2,
        kind: "sort_touched" as const,

        createdAt: "2026-09-09T00:00:04.000Z",
      };
      const lateActivity = {
        ...created,
        seqId: 3,
        kind: "sort_touched" as const,
        createdAt,
      };
      const expected = {
        sortAt: createdAt > rebound.createdAt ? createdAt : rebound.createdAt,
      };
      expect(
        replayChatThreadEvents([], [created, rebound, lateActivity])[0],
      ).toMatchObject(expected);
      expect(
        replayChatThreadEvents(replayChatThreadEvents([], [created, rebound]), [
          lateActivity,
        ])[0],
      ).toMatchObject(expected);
    },
  );
});

describe("independently committed activity touches", () => {
  it("keeps maximum activity time when sequence order differs from commit time", () => {
    const later = {
      ...created,
      kind: "sort_touched" as const,
      id: "00000000-0000-4000-8000-000000000021",
      seqId: 2,
      createdAt: "2026-09-09T00:00:10.000Z",
    };
    const older = {
      ...later,
      id: "00000000-0000-4000-8000-000000000022",
      seqId: 3,
      createdAt: "2026-09-09T00:00:05.000Z",
    };
    expect(replayChatThreadEvents([], [created, later, older])[0]?.sortAt).toBe(
      later.createdAt,
    );
    const snapshot = replayChatThreadEvents([], [created, later]);
    expect(replayChatThreadEvents(snapshot, [older])[0]?.sortAt).toBe(
      later.createdAt,
    );
  });

  it("still applies explicit pin order independently of activity time", () => {
    const pinned = {
      ...created,
      id: "00000000-0000-4000-8000-000000000023",
      seqId: 2,
      kind: "pinned" as const,
      pinOrder: "b",
      createdAt: "2026-09-09T00:00:10.000Z",
    };
    const moved = {
      ...pinned,
      id: "00000000-0000-4000-8000-000000000024",
      seqId: 3,
      kind: "sort_touched" as const,
      pinOrder: "a",
      createdAt: "2026-09-09T00:00:01.000Z",
    };
    expect(
      replayChatThreadEvents([], [created, pinned, moved])[0],
    ).toMatchObject({
      pinOrder: "a",
      pinnedAt: pinned.createdAt,
      sortAt: created.createdAt,
    });
  });
});

describe("sidebar snapshot replay", () => {
  it("keeps only visible conversations across hidden creation and later updates", () => {
    const visible = {
      ...created,
      chatThreadId: "00000000-0000-4000-8000-000000000003",
    };
    const expected = replayChatThreadEvents([], [visible]);
    const hidden = { ...created, hidden: true };
    const snapshot = replayChatThreadEvents([], [visible, hidden, selected]);
    expect(snapshot).toEqual(expected);
    expect(
      replayChatThreadEvents(snapshot, [
        selected,
        { ...created, kind: "renamed", title: "Private" },
      ]),
    ).toEqual(expected);
  });

  it("drops hidden legacy rows and honors previously published hide events", () => {
    const original = replayChatThreadEvents([], [created]);
    const thread = original[0];
    if (!thread) throw new Error("Expected visible thread");
    expect(
      replayChatThreadEvents([{ ...thread, hidden: true }], [selected]),
    ).toEqual([]);
    expect(
      replayChatThreadEvents(original, [
        { ...created, kind: "sort_touched", hidden: true },
        selected,
      ]),
    ).toEqual([]);
  });

  it("normalizes UTC SQL timestamps before applying older touches and comparing ties", () => {
    const thread = replayChatThreadEvents([], [created])[0];
    if (!thread) throw new Error("Expected visible thread");
    const stored = "2026-09-09T01:02:03.123456";
    const canonical = "2026-09-09T01:02:03.123Z";
    const peer = {
      ...created,
      createdAt: canonical,
      chatThreadId: "00000000-0000-4000-8000-000000000003",
    };
    const result = replayChatThreadEvents(
      [
        {
          ...thread,
          sortAt: stored,
          createdAt: stored,
          updatedAt: stored,
          renamedAt: stored,
        },
      ],
      [peer, { ...created, kind: "sort_touched" }],
    );
    expect(
      result.map((row) => {
        return row.id;
      }),
    ).toEqual([peer.chatThreadId, thread.id]);
    expect(result[1]).toMatchObject({
      sortAt: canonical,
      createdAt: canonical,
      updatedAt: canonical,
      renamedAt: canonical,
    });
  });

  it("agrees across page and snapshot boundaries with sequence gaps and an older rename timestamp", () => {
    const first = {
      ...created,
      kind: "renamed" as const,
      seqId: 4,
      title: "First",
      createdAt: selected.createdAt,
    };
    const last = {
      ...first,
      seqId: 9,
      title: "Final",
      createdAt: created.createdAt,
    };
    const all = replayChatThreadEvents([], [created, selected, first, last]);
    const replay = createChatThreadReplay(
      replayChatThreadEvents([], [created, selected]),
    );
    replay.apply(first);
    replay.apply(last);
    expect(replay.finish()).toEqual(all);
    expect(all[0]).toMatchObject({
      title: "Final",
      renamedAt: created.createdAt,
      selectedModel: selected.selectedModel,
    });
  });
});

describe("project membership event replay", () => {
  const projectA = "00000000-0000-4000-8000-000000000071";
  const projectB = "00000000-0000-4000-8000-000000000072";
  const membership = (projectId: string | null, seqId: number) => {
    return {
      ...created,
      id: `00000000-0000-4000-8000-${String(seqId).padStart(12, "0")}`,
      kind: "project_updated" as const,
      projectId,
      seqId,
      createdAt: "2026-09-09T02:00:00.000Z",
    };
  };

  it("replays join, move, and leave across snapshots without changing Agent or activity", () => {
    const original = replayChatThreadEvents([], [created]);
    const joined = replayChatThreadEvents(original, [membership(projectA, 10)]);
    const moved = replayChatThreadEvents(joined, [membership(projectB, 11)]);
    expect(moved[0]).toMatchObject({
      projectId: projectB,

      sortAt: created.createdAt,
      title: created.title,
      selectedModel: created.selectedModel,
    });
    expect(replayChatThreadEvents(moved, [])[0]).toEqual(moved[0]);
    expect(
      replayChatThreadEvents(moved, [membership(null, 12)])[0],
    ).toMatchObject({
      projectId: null,

      sortAt: created.createdAt,
    });
  });

  it("preserves created membership and a deferred membership update", () => {
    expect(
      replayChatThreadEvents([], [{ ...created, projectId: projectA }])[0]
        ?.projectId,
    ).toBe(projectA);
    expect(
      replayChatThreadEvents([], [membership(projectB, 10), created])[0]
        ?.projectId,
    ).toBe(projectB);
    expect(replayChatThreadEvents([], [created])[0]?.projectId).toBeNull();
  });
});

describe("workspace event replay", () => {
  const workspaceA = {
    connectionId: "00000000-0000-4000-8000-000000000081",
    path: "~/code/okou",
  };
  const workspaceB = {
    connectionId: "00000000-0000-4000-8000-000000000082",
    path: "~/Downloads/coffee",
  };

  it("replays workspace creation, update, and clear without changing sortAt", () => {
    const initial = replayChatThreadEvents(
      [],
      [{ ...created, workspace: workspaceA }],
    );
    expect(initial[0]).toMatchObject({
      workspace: workspaceA,
      sortAt: created.createdAt,
    });
    expect(replayChatThreadEvents(initial, [])[0]).toEqual(initial[0]);

    const updated = replayChatThreadEvents(initial, [
      {
        ...created,
        id: "00000000-0000-4000-8000-000000000083",
        kind: "sort_touched",
        workspace: workspaceB,
        createdAt: "2026-09-09T01:00:00.000Z",
      },
    ]);
    expect(updated[0]).toEqual({
      ...initial[0],
      workspace: workspaceB,
    });

    // Omitting workspace on a normal sort_touched leaves workspace unchanged.
    const activity = replayChatThreadEvents(updated, [
      {
        ...created,
        id: "00000000-0000-4000-8000-000000000084",
        kind: "sort_touched",
        createdAt: "2026-09-09T02:00:00.000Z",
      },
    ]);
    expect(activity[0]).toMatchObject({
      workspace: workspaceB,
      sortAt: "2026-09-09T02:00:00.000Z",
    });

    // Explicit null clears workspace without moving sortAt.
    const cleared = replayChatThreadEvents(activity, [
      {
        ...created,
        id: "00000000-0000-4000-8000-000000000085",
        kind: "sort_touched",
        workspace: null,
        createdAt: "2026-09-09T03:00:00.000Z",
      },
    ]);
    expect(cleared[0]).toEqual({
      ...activity[0],
      workspace: null,
    });
  });

  it("replays a deferred workspace update received before its creation event", () => {
    const replayed = replayChatThreadEvents(
      [],
      [
        {
          ...created,
          id: "00000000-0000-4000-8000-000000000086",
          kind: "sort_touched",
          workspace: workspaceB,
          createdAt: "2026-09-09T00:05:00.000Z",
        },
        created,
      ],
    );
    expect(replayed[0]).toMatchObject({
      id: created.chatThreadId,
      workspace: workspaceB,
      sortAt: created.createdAt,
    });
  });
});
