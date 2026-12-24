import { command, type Command } from "ccstate";
import type {
  OkouBrowserClient,
  NativeTab,
  NativeEvent,
} from "@okouai/browser-extension-client";
import { createDeferredPromise } from "../../utils.ts";
import type { CdpClient, CdpEvent } from "./client.ts";
import { CdpFault, isRecord } from "./errors.ts";

/** An established created target failed later publication; never create again. */
export class CreatedTabFault extends CdpFault {
  constructor(
    readonly targetId: string,
    cause: unknown,
  ) {
    super(
      cause instanceof CdpFault ? cause.kind : "tab",
      "The tab was created, but its view could not be prepared. Recover the existing tab.",
      cause instanceof CdpFault ? cause.code : undefined,
      cause instanceof CdpFault ? cause.request : undefined,
    );
    this.name = "CreatedTabFault";
    this.cause = cause;
  }
}

interface CreationOptions {
  readonly native: OkouBrowserClient;
  readonly windowId: number;
  readonly assertAvailable$: Command<void, [AbortSignal]>;
  readonly isClosed$: Command<boolean, [string]>;
  readonly assertMember$: Command<Promise<void>, [string, AbortSignal]>;
}
interface CreationResources extends CreationOptions {
  readonly client: CdpClient;
}

type CandidateListener = (targetId: string | undefined) => void;

/** Only nonce correlation, observations and acquired session receipts are local. */
function creationAttempt(onCandidate: CandidateListener, signal: AbortSignal) {
  const token = Array.from(
    crypto.getRandomValues(new Uint8Array(16)),
    (byte) => {
      return byte.toString(16).padStart(2, "0");
    },
  ).join("");
  const changed = createDeferredPromise<void>(signal);
  return {
    marker: `about:blank#okou-create-${token}`,
    onCandidate,
    destroyed: false,
    ambiguous: false,
    movedTabs: new Set<number>(),
    wake() {
      if (!changed.settled()) {
        changed.resolve();
      }
    },
    observed: Promise.allSettled([changed.promise]),
    receipt: undefined as NativeTab | undefined,
    attached: undefined as string | undefined,
    targetId: undefined as string | undefined,
    movementOverflow: false,
    preparing: false,
    pageChanged: false,
    tabSequence: 0,
  };
}
type CreationAttempt = ReturnType<typeof creationAttempt>;

function ownsMarker(attempt: CreationAttempt, tab: NativeTab | null): boolean {
  const { receipt, marker } = attempt;
  return (
    !!tab &&
    !!receipt &&
    Number.isSafeInteger(tab.id) &&
    Number.isSafeInteger(tab.windowId) &&
    tab.id === receipt.id &&
    tab.windowId === receipt.windowId &&
    (tab.pendingUrl ?? tab.url) === marker
  );
}

function inspectMarker(attempt: CreationAttempt, info: unknown): void {
  if (
    isRecord(info) &&
    info.type === "page" &&
    info.url === attempt.marker &&
    typeof info.targetId === "string" &&
    info.targetId
  ) {
    // Remember the candidate immediately. It can close before native create replies.
    if (!attempt.targetId) {
      attempt.targetId = info.targetId;
      attempt.onCandidate(info.targetId);
    } else if (attempt.targetId !== info.targetId && !attempt.ambiguous) {
      attempt.ambiguous = true;
      attempt.onCandidate(undefined);
    }
    attempt.wake();
  }
}

function observeTarget(attempt: CreationAttempt, event: CdpEvent): void {
  if (event.sessionId !== undefined) {
    return;
  }
  const info = event.params.targetInfo;
  if (attempt.targetId) {
    if (
      event.method === "Target.targetDestroyed" &&
      event.params.targetId === attempt.targetId
    ) {
      attempt.destroyed = true;
    }
    if (
      !attempt.preparing &&
      event.method === "Target.targetInfoChanged" &&
      isRecord(info) &&
      info.targetId === attempt.targetId &&
      info.url !== attempt.marker
    ) {
      attempt.pageChanged = true;
    }
  }
  if (
    ["Target.targetCreated", "Target.targetInfoChanged"].includes(event.method)
  ) {
    inspectMarker(attempt, info);
  }
}

function lostNativeOwnership(attempt: CreationAttempt): boolean {
  return (
    attempt.movementOverflow ||
    (attempt.receipt !== undefined && attempt.movedTabs.has(attempt.receipt.id))
  );
}

function observeNative(attempt: CreationAttempt, event: NativeEvent): void {
  if (
    attempt.receipt &&
    (event.tabId === attempt.receipt.id ||
      event.removedTabId === attempt.receipt.id)
  ) {
    attempt.tabSequence = event.sequence;
  }
  if (
    !["tab-detached", "tab-attached", "tab-removed", "tab-replaced"].includes(
      event.kind,
    )
  ) {
    return;
  }
  for (const id of [event.tabId, event.removedTabId]) {
    if (id === undefined) {
      continue;
    }
    if (attempt.movedTabs.size >= 256) {
      attempt.movementOverflow = true;
    } else {
      attempt.movedTabs.add(id);
    }
  }
  // A lost tab may never publish its marker. Let the waiting opener recheck.
  if (lostNativeOwnership(attempt)) {
    attempt.wake();
  }
}

function createCreationEvidence(resources: CreationResources) {
  const retired$ = command(({ set }, attempt: CreationAttempt) => {
    return (
      !attempt.ambiguous &&
      !!attempt.targetId &&
      (attempt.destroyed || set(resources.isClosed$, attempt.targetId))
    );
  });
  const check$ = command(
    (
      { set },
      attempt: CreationAttempt,
      sequence: number | undefined,
      signal: AbortSignal,
    ) => {
      set(resources.assertAvailable$, signal);
      resources.native.signal.throwIfAborted();
      resources.client.signal.throwIfAborted();
      if (attempt.ambiguous) {
        throw new CdpFault(
          "tab",
          "The new tab could not be identified unambiguously.",
        );
      }
      if (set(retired$, attempt)) {
        throw new DOMException("The browser target was removed.", "AbortError");
      }
      if (
        lostNativeOwnership(attempt) ||
        attempt.pageChanged ||
        (sequence !== undefined && attempt.tabSequence > sequence)
      ) {
        throw new CdpFault(
          "tab",
          "The new tab moved or navigated before it was ready.",
        );
      }
    },
  );
  const detach$ = command((_context, value: unknown) => {
    if (isRecord(value) && typeof value.sessionId === "string") {
      resources.client.notify("Target.detachFromTarget", {
        sessionId: value.sessionId,
      });
    }
  });
  const watch$ = command(
    (_context, attempt: CreationAttempt, signal: AbortSignal) => {
      const { native, client } = resources;
      signal.throwIfAborted();
      const releases = [
        native.onEvent((event) => {
          observeNative(attempt, event);
        }),
        client.onEvent((event) => {
          observeTarget(attempt, event);
        }),
        client.onDisconnected(attempt.wake),
      ];
      return () => {
        for (const release of releases) {
          release();
        }
        attempt.wake();
      };
    },
  );
  return { check$, detach$, watch$, retired$ };
}
type CreationEvidence = ReturnType<typeof createCreationEvidence>;

function createCreationVerification(
  resources: CreationResources,
  evidence: CreationEvidence,
) {
  return command(
    async (
      { set },
      attempt: CreationAttempt,
      signal: AbortSignal,
    ): Promise<number> => {
      const { client, native } = resources;
      const { check$ } = evidence;
      set(check$, attempt, undefined, signal);
      const id = attempt.targetId;
      if (!id) {
        throw new CdpFault("tab", "The new page is unavailable.");
      }
      const { targetInfo } = await client.request(
        "Target.getTargetInfo",
        { targetId: id },
        undefined,
        undefined,
        signal,
      );
      set(check$, attempt, undefined, signal);
      if (
        targetInfo.type !== "page" ||
        targetInfo.url !== attempt.marker ||
        targetInfo.targetId !== id
      ) {
        throw new CdpFault("tab", "The new page changed before it was ready.");
      }
      const window = await client.request(
        "Browser.getWindowForTarget",
        { targetId: id },
        undefined,
        undefined,
        signal,
      );
      set(check$, attempt, undefined, signal);
      const created = attempt.receipt;
      if (!created || window.windowId !== created.windowId) {
        throw new CdpFault("tab", "The new page moved before it was ready.");
      }
      // Native destination is last: pendingUrl may precede a CDP URL change.
      const observation = await native.call(
        "getTab",
        { tabId: created.id },
        signal,
      );
      signal.throwIfAborted();
      set(check$, attempt, observation.startedSequence, signal);
      if (!ownsMarker(attempt, observation.value)) {
        throw new CdpFault(
          "tab",
          "The new tab moved or navigated before it was ready.",
        );
      }
      return observation.startedSequence;
    },
  );
}
type CreationVerification = ReturnType<typeof createCreationVerification>;

function createCreationPreparation(
  resources: CreationResources,
  evidence: CreationEvidence,
  verify$: CreationVerification,
) {
  return command(
    async (
      { set },
      attempt: CreationAttempt,
      signal: AbortSignal,
    ): Promise<number> => {
      const { client, native } = resources;
      const { check$, detach$ } = evidence;
      await set(verify$, attempt, signal);
      const session = await client.request(
        "Target.attachToTarget",
        { targetId: attempt.targetId!, flatten: true },
        undefined,
        {
          late: (value) => {
            set(detach$, value);
          },
        },
        signal,
      );
      // Retain the real acquisition before a cancellation check so finally detaches it.
      if (typeof session.sessionId !== "string" || !session.sessionId) {
        throw new CdpFault(
          "tab",
          "The browser returned an invalid new-tab session.",
        );
      }
      attempt.attached = session.sessionId;
      set(check$, attempt, undefined, signal);
      const verified = await set(verify$, attempt, signal);
      set(check$, attempt, verified, signal);
      attempt.preparing = true;
      const navigation = await client.request(
        "Page.navigate",
        { url: "about:blank" },
        attempt.attached,
        undefined,
        signal,
      );
      set(check$, attempt, undefined, signal);
      if (navigation.errorText) {
        throw new CdpFault("tab", "The new tab could not be prepared.");
      }
      const created = attempt.receipt;
      if (!created) {
        throw new CdpFault("tab", "The native new-tab receipt is unavailable.");
      }
      const observation = await native.call(
        "getTab",
        { tabId: created.id },
        signal,
      );
      signal.throwIfAborted();
      set(check$, attempt, observation.startedSequence, signal);
      const tab = observation.value;
      if (
        tab?.id !== created.id ||
        tab.windowId !== created.windowId ||
        (tab.pendingUrl ?? tab.url) !== "about:blank"
      ) {
        throw new CdpFault("tab", "The new tab changed before it was ready.");
      }
      return observation.startedSequence;
    },
  );
}
type CreationPreparation = ReturnType<typeof createCreationPreparation>;

function createNativeCreation(
  resources: CreationResources,
  evidence: CreationEvidence,
  prepare$: CreationPreparation,
) {
  return command(
    async (
      { set },
      attempt: CreationAttempt,
      signal: AbortSignal,
    ): Promise<string> => {
      const { native, client } = resources;
      const windowId = resources.windowId;
      const { check$ } = evidence;
      set(check$, attempt, undefined, signal);
      // Keep a real receipt even when cancellation arrived while native create ran.
      attempt.receipt = (
        await native.call("createTab", {
          windowId,
          url: attempt.marker,
        })
      ).value;
      signal.throwIfAborted();
      set(check$, attempt, undefined, signal);
      const receipt = attempt.receipt;
      if (
        !Number.isSafeInteger(receipt.id) ||
        !Number.isSafeInteger(receipt.windowId) ||
        receipt.windowId !== windowId
      ) {
        throw new CdpFault("tab", "The native new-tab receipt is invalid.");
      }
      if (!attempt.targetId) {
        const targets = await client.request(
          "Target.getTargets",
          undefined,
          undefined,
          undefined,
          signal,
        );
        set(check$, attempt, undefined, signal);
        for (const info of targets.targetInfos) {
          inspectMarker(attempt, info);
        }
      }
      const [notification] = await attempt.observed;
      signal.throwIfAborted();
      if (notification.status === "rejected") {
        throw notification.reason;
      }
      set(check$, attempt, undefined, signal);
      const id = attempt.targetId;
      if (!id) {
        throw new CdpFault(
          "tab",
          "The new tab could not be identified unambiguously.",
        );
      }
      const prepared = await set(prepare$, attempt, signal);
      await set(resources.assertMember$, id, signal);
      set(check$, attempt, prepared, signal);
      return id;
    },
  );
}

function createCreationCleanup(
  resources: CreationResources,
  evidence: CreationEvidence,
) {
  // The final signal is the ORIGINAL native resource lifetime, not admission.
  return command(
    async (
      { set },
      attempt: CreationAttempt,
      signal: AbortSignal,
    ): Promise<void> => {
      const { native } = resources;
      signal.throwIfAborted();
      const receipt = attempt.receipt;
      if (!receipt || set(evidence.retired$, attempt)) {
        return;
      }
      const observation = await native.call(
        "getTab",
        { tabId: receipt.id },
        signal,
      );
      signal.throwIfAborted();
      if (
        attempt.tabSequence <= observation.startedSequence &&
        !attempt.pageChanged &&
        !set(evidence.retired$, attempt) &&
        ownsMarker(attempt, observation.value) &&
        !lostNativeOwnership(attempt)
      ) {
        // CDP correlation may be ambiguous; this native receipt still owns only
        // the exact unchanged tab created by this call, never a marker duplicate.
        await native.call("closeTab", { tabId: receipt.id });
        signal.throwIfAborted();
      }
    },
  );
}

/** Preconstructed commands; an ID alone never confers created-tab authority. */
export function createTabCreation(client: CdpClient, options: CreationOptions) {
  const resources = { client, ...options };
  const evidence = createCreationEvidence(resources);
  const verify$ = createCreationVerification(resources, evidence);
  const prepare$ = createCreationPreparation(resources, evidence, verify$);
  const create$ = createNativeCreation(resources, evidence, prepare$);
  const cleanup$ = createCreationCleanup(resources, evidence);
  const open$ = command(
    async (
      { set },
      onCandidate: CandidateListener,
      signal: AbortSignal,
    ): Promise<string> => {
      const { native } = resources;
      const attempt = creationAttempt(onCandidate, signal);
      using _subscriptions = {
        [Symbol.dispose]: set(evidence.watch$, attempt, signal),
      };
      let established = false;
      await using _cleanup = {
        async [Symbol.asyncDispose]() {
          if (attempt.attached) {
            set(evidence.detach$, { sessionId: attempt.attached });
          }
          if (!established) {
            // Genuine cleanup belongs to the unchanged original native lifetime,
            // not this finite observer's potentially cancelled admission.
            await Promise.allSettled([set(cleanup$, attempt, native.signal)]);
          }
        },
      };
      const [created] = await Promise.allSettled([
        set(create$, attempt, signal),
      ]);
      signal.throwIfAborted();
      if (created.status === "rejected") {
        // A rejected request skips the normal ownership check after the await.
        set(evidence.check$, attempt, undefined, signal);
        throw created.reason;
      }
      established = true;
      return created.value;
    },
  );
  return { open$ };
}
