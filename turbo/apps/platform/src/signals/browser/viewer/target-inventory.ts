import { CdpFault } from "../cdp/errors.ts";
import type { ViewerInventory, ViewerTarget } from "./types.ts";

// Retained UTF-16 text plus an allowance for each entry's bookkeeping. This is
// resource accounting, not a heap measurement or a browser target-count limit.
const inventoryBudgetBytes = 16 * 1024 * 1024;

interface Membership {
  readonly order: number;
  /** A failed background read is unavailable, not proof of foreign membership. */
  readonly member: boolean | null;
  /** Retain the key for action feedback until target retirement. Never a scope proof. */
  readonly seenInWindow: boolean;
}

interface InventoryEntry {
  readonly generation: number;
  readonly target: ViewerTarget | null;
  readonly metadataOrder: number;
  readonly membership: Membership | null;
}

export interface InventoryRound {
  readonly order: number;
  readonly epoch: number;
  readonly changed: ReadonlySet<string>;
  readonly changedBytes: number;
}

export interface TargetObservation {
  readonly id: string;
  readonly generation: number;
  readonly epoch: number;
  readonly order: number;
}

export interface TargetInventory {
  readonly sequence: number;
  readonly epoch: number;
  /** Null reserves a confirmed close until CDP delivers targetDestroyed. */
  readonly entries: ReadonlyMap<string, InventoryEntry | null>;
  readonly round: InventoryRound | null;
  /** Publication proof; round identity separately fences asynchronous observations. */
  readonly coverage: "pending" | "partial" | "complete";
}

export type InventoryEvent =
  | { readonly type: "reset" | "order" | "invalidate-round" | "begin-round" }
  | {
      readonly type: "listed";
      readonly round: InventoryRound;
      readonly targets: readonly ViewerTarget[];
    }
  | {
      readonly type: "admit-round" | "complete-round";
      readonly round: InventoryRound;
    }
  | {
      readonly type: "metadata";
      readonly target: ViewerTarget;
    }
  | { readonly type: "closed" | "retired"; readonly id: string }
  | {
      readonly type: "begin-creation";
      readonly id: string;
    }
  | {
      readonly type: "membership";
      readonly observation: TargetObservation;
      readonly member: boolean | null;
    }
  | {
      readonly type: "created";
      readonly observation: TargetObservation;
      readonly target: ViewerTarget;
    };

export function initialInventory(): TargetInventory {
  return {
    sequence: 0,
    epoch: 0,
    entries: new Map(),
    round: null,
    coverage: "pending",
  };
}

export function currentRound(
  state: TargetInventory,
  round: InventoryRound,
): boolean {
  return state.epoch === round.epoch && state.round?.order === round.order;
}

export function currentObservation(
  state: TargetInventory,
  observation: TargetObservation,
): boolean {
  const entry = state.entries.get(observation.id);
  return (
    state.epoch === observation.epoch &&
    entry?.generation === observation.generation &&
    (entry.membership?.order ?? -1) <= observation.order
  );
}

export function inventorySnapshot(state: TargetInventory): {
  readonly inventory: ViewerInventory;
  readonly tabKeys: readonly string[];
} {
  if (state.coverage === "pending") {
    return {
      inventory: { status: "pending", targets: Object.freeze([]) },
      tabKeys: [],
    };
  }
  const targets: ViewerTarget[] = [];
  const tabKeys: string[] = [];
  let unproved = false;
  for (const [id, entry] of state.entries) {
    if (!entry?.target) {
      continue;
    }
    if (!entry.membership) {
      unproved = true;
      continue;
    }
    if (entry.membership.seenInWindow) {
      tabKeys.push(id);
    }
    if (entry.membership.member) {
      targets.push(entry.target);
    }
  }
  return {
    inventory: {
      status:
        state.coverage === "complete" && !unproved ? "complete" : "partial",
      targets: Object.freeze(targets),
    },
    tabKeys,
  };
}

function journal(state: TargetInventory, id: string): InventoryRound | null {
  const round = state.round;
  if (!round || round.changed.has(id)) {
    return round;
  }
  const changedBytes = round.changedBytes + 64 + id.length * 2;
  if (changedBytes > inventoryBudgetBytes) {
    throw new CdpFault(
      "protocol",
      "Browser target changes exceed the discovery memory budget.",
    );
  }
  return { ...round, changed: new Set(round.changed).add(id), changedBytes };
}

function bounded(entries: TargetInventory["entries"]): void {
  let bytes = 0;
  for (const [id, entry] of entries) {
    bytes += 256 + (id.length + (entry?.target?.title.length ?? 0)) * 2;
    if (bytes > inventoryBudgetBytes) {
      throw new CdpFault(
        "protocol",
        "Browser target inventory exceeds the discovery memory budget.",
      );
    }
  }
}

/** Pure transitions: titles, target lifetimes and scope proofs have separate authority. */
export function transitionInventory(
  state: TargetInventory,
  event: InventoryEvent,
): TargetInventory {
  const order = state.sequence + 1;
  switch (event.type) {
    case "reset": {
      return { ...initialInventory(), sequence: order, epoch: state.epoch + 1 };
    }
    case "order": {
      return { ...state, sequence: order };
    }
    case "invalidate-round": {
      return {
        ...state,
        sequence: order,
        round: null,
        coverage: state.coverage === "pending" ? "pending" : "partial",
      };
    }
    case "begin-round": {
      return {
        ...state,
        sequence: order,
        coverage: state.coverage === "pending" ? "pending" : "partial",
        round: {
          order,
          epoch: state.epoch,
          changed: new Set(),
          changedBytes: 0,
        },
      };
    }
    case "metadata": {
      return updateInventoryMetadata(state, event);
    }
    case "begin-creation": {
      return beginCreation(state, event);
    }
    case "closed":
    case "retired": {
      const entries = new Map(state.entries);
      if (event.type === "closed") {
        entries.set(event.id, null);
      } else {
        entries.delete(event.id);
      }
      return {
        ...state,
        sequence: order,
        entries,
        round: journal(state, event.id),
      };
    }
    case "listed": {
      return listInventory(state, event);
    }
    case "admit-round":
    case "complete-round": {
      return currentRound(state, event.round)
        ? {
            ...state,
            sequence: order,
            round: event.type === "complete-round" ? null : state.round,
            coverage: event.type === "complete-round" ? "complete" : "partial",
          }
        : state;
    }
    case "membership":
    case "created": {
      return updateInventoryMembership(state, event);
    }
  }
}

function updateInventoryMetadata(
  state: TargetInventory,
  event: Extract<InventoryEvent, { type: "metadata" }>,
): TargetInventory {
  const order = state.sequence + 1;
  const previous = state.entries.get(event.target.id);
  const entries = new Map(state.entries);
  entries.set(event.target.id, {
    generation: previous?.generation ?? order,
    target: event.target,
    metadataOrder: order,
    membership: previous?.membership ?? null,
  });
  bounded(entries);
  return {
    ...state,
    sequence: order,
    entries,
    round: previous ? state.round : journal(state, event.target.id),
  };
}

function beginCreation(
  state: TargetInventory,
  event: Extract<InventoryEvent, { type: "begin-creation" }>,
): TargetInventory {
  const order = state.sequence + 1;
  if (state.entries.has(event.id)) {
    return { ...state, sequence: order, round: journal(state, event.id) };
  }
  const entries = new Map(state.entries);
  entries.set(event.id, {
    generation: order,
    target: null,
    metadataOrder: 0,
    membership: null,
  });
  bounded(entries);
  return {
    ...state,
    sequence: order,
    entries,
    round: journal(state, event.id),
  };
}

function listInventory(
  state: TargetInventory,
  event: Extract<InventoryEvent, { type: "listed" }>,
): TargetInventory {
  const order = state.sequence + 1;
  if (!currentRound(state, event.round)) {
    return state;
  }
  const entries = new Map(state.entries);
  const ids = new Set(
    event.targets.map((target) => {
      return target.id;
    }),
  );
  const changed = state.round!.changed;
  removeMissingInventory(entries, ids, event.round);
  let sequence = order;
  for (const target of event.targets) {
    const previous = entries.get(target.id);
    if (previous === null || (!previous && changed.has(target.id))) {
      continue;
    }
    entries.set(target.id, {
      generation: previous?.generation ?? ++sequence,
      target:
        previous && previous.metadataOrder > event.round.order
          ? previous.target
          : target,
      metadataOrder: Math.max(previous?.metadataOrder ?? 0, event.round.order),
      membership: previous?.membership ?? null,
    });
  }
  bounded(entries);
  return { ...state, sequence, entries };
}

function updateInventoryMembership(
  state: TargetInventory,
  event: Extract<InventoryEvent, { type: "membership" | "created" }>,
): TargetInventory {
  const order = state.sequence + 1;
  const observation = event.observation;
  const previous = state.entries.get(observation.id);
  if (
    state.epoch !== observation.epoch ||
    previous?.generation !== observation.generation
  ) {
    return state;
  }
  const current = currentObservation(state, observation);
  if (event.type === "membership" && !current) {
    return state;
  }
  const member = event.type === "created" || event.member;
  const entries = new Map(state.entries);
  entries.set(observation.id, {
    ...previous,
    target:
      event.type === "created" && previous.metadataOrder <= observation.order
        ? event.target
        : previous.target,
    metadataOrder:
      event.type === "created"
        ? Math.max(previous.metadataOrder, observation.order)
        : previous.metadataOrder,
    membership: current
      ? {
          order: observation.order,
          member,
          seenInWindow:
            member === true || previous.membership?.seenInWindow === true,
        }
      : previous.membership,
  });
  if (event.type === "created") {
    bounded(entries);
  }
  return {
    ...state,
    sequence: order,
    entries,
    round: event.type === "created" ? null : state.round,
    coverage:
      event.type === "created" && state.coverage !== "pending"
        ? "partial"
        : state.coverage,
  };
}

function removeMissingInventory(
  entries: Map<string, InventoryEntry | null>,
  ids: ReadonlySet<string>,
  round: InventoryRound,
): void {
  const changed = round.changed;
  for (const [id, entry] of entries) {
    if (
      !ids.has(id) &&
      !changed.has(id) &&
      (!entry ||
        (entry.metadataOrder <= round.order &&
          (entry.membership?.order ?? 0) <= round.order))
    ) {
      entries.delete(id);
    }
  }
}
