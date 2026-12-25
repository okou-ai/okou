import { command, state, type State } from "ccstate";
import type { ProtocolMapping } from "devtools-protocol/types/protocol-mapping";
import {
  createDeferredPromise,
  detach,
  Reason,
  type DeferredPromise,
} from "../../utils.ts";
import type { CdpClient } from "../cdp/client.ts";
import { CdpFault, requestDetails } from "../cdp/errors.ts";

type Method =
  | "Input.dispatchKeyEvent"
  | "Input.dispatchMouseEvent"
  | "Input.insertText"
  | "Input.imeSetComposition"
  | "Page.navigate"
  | "Page.reload"
  | "Page.navigateToHistoryEntry";
type Params<M extends Method> = ProtocolMapping.Commands[M]["paramsType"][0];
export type InputOperation<M extends Method = Method> = {
  [K in M]: { readonly method: K; readonly params: Params<K> };
}[M];
type EffectPhase = "input" | "cleanup";
type CompletionPhase = "completion" | "suspension" | "retirement";

export function isNeutralHover(
  operation: InputOperation,
  phase: EffectPhase = "input",
): boolean {
  return (
    phase === "input" &&
    operation.method === "Input.dispatchMouseEvent" &&
    operation.params.type === "mouseMoved" &&
    operation.params.button === "none" &&
    operation.params.buttons === 0 &&
    operation.params.modifiers === 0
  );
}

function isUnconfirmedNeutralHover(
  operation: InputOperation,
  phase: EffectPhase,
  error: unknown,
): boolean {
  return (
    isNeutralHover(operation, phase) &&
    error instanceof CdpFault &&
    (error.kind === "target-unavailable" || error.kind === "connection")
  );
}

/** Copy only finite protocol facts, never native error messages or input data. */
function receiptFault(
  method: Method,
  phase: EffectPhase,
  error: unknown,
): CdpFault {
  const code =
    error instanceof CdpFault &&
    error.code !== undefined &&
    Number.isSafeInteger(error.code)
      ? error.code
      : undefined;
  return new CdpFault(
    "input",
    `Original ${phase} receipt failed: ${method}${code === undefined ? "" : ` (CDP ${code})`}.`,
    code,
    Object.freeze({ method, ...(code === undefined ? {} : { code }) }),
    // CDP faults contain bounded diagnostics. Keep their incident identity for
    // cleanup deduplication without retaining arbitrary native error payloads.
    error instanceof CdpFault ? { cause: error } : undefined,
  );
}

interface PendingEffect {
  readonly done: DeferredPromise<void>;
  readonly neutralHover: boolean;
}

function pendingRequiredReceipts(
  receipts: ReadonlySet<PendingEffect>,
): readonly Promise<void>[] {
  return [...receipts.values()]
    .filter((receipt) => {
      return !receipt.neutralHover;
    })
    .map((receipt) => {
      return receipt.done.promise;
    });
}

interface EffectState {
  readonly client: CdpClient;
  readonly sessionId: string;
  readonly receipts$: State<ReadonlySet<PendingEffect>>;
  readonly failed$: State<CdpFault | null>;
  readonly imeSupported$: State<boolean>;
  readonly imeUnsupported$: State<CdpFault | null>;
}

function createEffectReceipts(graph: EffectState) {
  const {
    client,
    sessionId,
    receipts$,
    failed$,
    imeSupported$,
    imeUnsupported$,
  } = graph;
  const receive$ = command(
    async (
      { get, set },
      receipt: PendingEffect,
      operation: InputOperation,
      phase: EffectPhase,
      signal: AbortSignal,
    ): Promise<unknown> => {
      using _receipt = {
        [Symbol.dispose]: () => {
          const remaining = new Set(get(receipts$));
          remaining.delete(receipt);
          if (!receipt.done.settled()) {
            receipt.done.resolve();
          }
          set(receipts$, remaining);
        },
      };
      const result = await client.exchange(
        operation.method,
        operation.params,
        sessionId,
        undefined,
        signal,
      );
      signal.throwIfAborted();
      if (result instanceof CdpFault) {
        const fault = result;
        if (
          operation.method === "Input.imeSetComposition" &&
          fault.code === -32_601
        ) {
          set(
            imeUnsupported$,
            get(imeUnsupported$) ??
              receiptFault(operation.method, phase, fault),
          );
        } else {
          const rejectedNavigation =
            (operation.method === "Page.navigate" ||
              operation.method === "Page.reload" ||
              operation.method === "Page.navigateToHistoryEntry") &&
            fault.code !== undefined;
          // Neither a rejected navigation nor a lost neutral hover leaves
          // held input. Every earlier failed release remains sticky.
          if (
            !rejectedNavigation &&
            !isUnconfirmedNeutralHover(operation, phase, fault)
          ) {
            set(
              failed$,
              get(failed$) ?? receiptFault(operation.method, phase, fault),
            );
          }
        }
        return fault;
      }
      if (operation.method === "Input.imeSetComposition") {
        set(imeSupported$, true);
      }
      return result;
    },
  );
  const issue$ = command(
    (
      { get, set },
      operation: InputOperation,
      phase: EffectPhase,
    ): Promise<unknown> => {
      if (get(receipts$).size >= 128) {
        set(
          failed$,
          get(failed$) ??
            new CdpFault(
              "input",
              `Original ${phase} effect was not sent: pending input limit reached (${operation.method}).`,
              undefined,
              Object.freeze({ method: operation.method }),
            ),
        );
        const error = new CdpFault("input", "Too many pending input effects.");
        client.close(error);
        return Promise.reject(error);
      }
      // The drain tracks native lifetime only. The actual response belongs
      // to the issuer and may reject before a later cleanup joins this set.
      const receipt = {
        done: createDeferredPromise<void>(graph.client.signal),
        neutralHover: isNeutralHover(operation),
      };
      set(receipts$, new Set(get(receipts$)).add(receipt));
      return set(receive$, receipt, operation, phase, graph.client.signal);
    },
  );
  return { issue$ };
}

function createEffectRequests(
  graph: EffectState,
  receipts: ReturnType<typeof createEffectReceipts>,
) {
  const { receipts$, failed$, imeSupported$, imeUnsupported$ } = graph;
  const { issue$ } = receipts;
  const request$ = command(
    ({ set }, operation: InputOperation): Promise<unknown> => {
      return set(issue$, operation, "input");
    },
  );
  const notify$ = command(({ set }, operation: InputOperation): void => {
    detach(
      set(issue$, operation, "cleanup"),
      Reason.DomCallback,
      "browser input protocol receipt",
    );
  });
  const awaitCompletion$ = command(
    async (
      { get },
      phase: CompletionPhase,
      signal: AbortSignal,
    ): Promise<void | CdpFault> => {
      while (get(receipts$).size) {
        await Promise.all(
          [...get(receipts$).values()].map((receipt) => {
            return receipt.done.promise;
          }),
        );
        signal.throwIfAborted();
      }
      signal.throwIfAborted();
      const failure =
        get(failed$) ?? (get(imeSupported$) ? get(imeUnsupported$) : null);
      if (failure) {
        return new CdpFault(
          "input",
          "Original input cleanup is unconfirmed.",
          undefined,
          requestDetails(failure),
          {
            cause: new Error(
              `Original input ${phase} failed${get(failed$) ? "" : " after mixed IME support"}.`,
              { cause: failure },
            ),
          },
        );
      }
    },
  );
  const requireCompletion$ = command(
    async ({ set }, phase: CompletionPhase, signal: AbortSignal) => {
      const fault = await set(awaitCompletion$, phase, signal);
      signal.throwIfAborted();
      if (fault) {
        throw fault;
      }
    },
  );
  const completion$ = command(
    ({ set }, phase: CompletionPhase = "completion"): Promise<void> => {
      return set(requireCompletion$, phase, graph.client.signal);
    },
  );
  const suspension$ = command(({ set }) => {
    return set(awaitCompletion$, "suspension", graph.client.signal);
  });
  const awaitDrain$ = command(
    async ({ get }, signal: AbortSignal): Promise<void> => {
      for (
        let required = pendingRequiredReceipts(get(receipts$));
        required.length > 0;
        required = pendingRequiredReceipts(get(receipts$))
      ) {
        await Promise.all(required);
        signal.throwIfAborted();
      }
      signal.throwIfAborted();
    },
  );
  const drain$ = command(({ set }): Promise<void> => {
    return set(awaitDrain$, graph.client.signal);
  });
  return { request$, notify$, completion$, suspension$, drain$ };
}

/** Native receipts retain their original session, independently of input admission. */
export function createInputEffects(client: CdpClient, sessionId: string) {
  const graph: EffectState = {
    client,
    sessionId,
    receipts$: state(new Set()),
    failed$: state(null),
    imeSupported$: state(false),
    imeUnsupported$: state(null),
  };
  const receipts = createEffectReceipts(graph);
  return createEffectRequests(graph, receipts);
}
export type InputEffects = ReturnType<typeof createInputEffects>;
