import { command, computed, state, type Computed, type State } from "ccstate";
import {
  createDeferredPromise,
  detach,
  Reason,
  throwIfAbort,
  type DeferredPromise,
} from "../../utils.ts";
import { writeToClipboard } from "../../okou-page/clipboard.ts";
import { CdpFault } from "../cdp/errors.ts";
import { clipboardTextLimit } from "./selection.ts";
import type { InputBinding, InputIngress } from "./ingress.ts";
import type { NativeInputPort } from "./port.ts";

export interface ClipboardRecovery {
  readonly message: string;
  readonly text: string | null;
}
const recoveryMessage =
  "Automatic copy is unavailable. Select the text below and use your browser's Copy command, or try Copy text.";
const unavailableMessage =
  "Copy is unavailable for this selection. Use selected page text or a supported text control.";
interface ClipboardOrigin {
  readonly input: NativeInputPort;
  readonly epoch: number;
  readonly transition: { readonly id: number } | null;
}
interface CopyAttempt extends ClipboardOrigin {
  readonly data: DeferredPromise<Blob>;
  readonly binding: InputBinding;
  readonly text: string | null;
}

/** Clipboard snapshots and their original input identity are private atoms. */
interface ClipboardSnapshots {
  readonly attempt$: State<CopyAttempt | null>;
  readonly internalRecovery$: State<
    (ClipboardOrigin & { readonly value: ClipboardRecovery }) | null
  >;
}

function createClipboardObservation(
  surface$: Computed<HTMLElement | null>,
  input$: Computed<NativeInputPort | null>,
  ingress: InputIngress,
  snapshots: ClipboardSnapshots,
) {
  const { attempt$, internalRecovery$ } = snapshots;
  // This projection invalidates recovery eagerly when remote input changes,
  // without a Store subscription or a callback back into the session graph.
  const recovery$ = computed((get): ClipboardRecovery | null => {
    const recovery = get(internalRecovery$);
    const input = get(input$);
    if (!recovery || input !== recovery.input || !get(input.available$)) {
      return null;
    }
    const epoch = get(input.clipboardEpoch$);
    const transition = get(input.transition$);
    // A focus handoff invalidates an unfinished read, not recovered plain text.
    const blurred =
      epoch === recovery.epoch + 1 &&
      transition?.reason === "blur" &&
      transition.id === (recovery.transition?.id ?? 0) + 1;
    return epoch === recovery.epoch || blurred ? recovery.value : null;
  });
  const reset$ = command(({ get, set }, keepRecovery = false) => {
    const attempt = get(attempt$);
    set(attempt$, null);
    if (attempt && !attempt.data.settled()) {
      attempt.data.reject(new DOMException("Copy cancelled", "AbortError"));
    }
    const recovery = get(internalRecovery$);
    if (keepRecovery && recovery && get(recovery$)) {
      set(internalRecovery$, {
        ...recovery,
        epoch: get(recovery.input.clipboardEpoch$),
        transition: get(recovery.input.transition$),
      });
    } else {
      set(internalRecovery$, null);
    }
  });
  const synchronize$ = command(({ get, set }) => {
    const input = get(input$);
    const attempt = get(attempt$);
    if (
      attempt &&
      (input !== attempt.input ||
        !get(attempt.binding.owner$) ||
        get(attempt.input.clipboardEpoch$) !== attempt.epoch)
    ) {
      set(attempt$, null);
      if (!attempt.data.settled()) {
        attempt.data.reject(new DOMException("Copy cancelled", "AbortError"));
      }
    }
    // Retire the actual private text, not merely its public projection. A later
    // authority/epoch change must never resurrect a previously invalid recovery.
    const recovery = get(internalRecovery$);
    if (recovery && !get(recovery$)) {
      set(internalRecovery$, null);
    }
  });
  const focused$ = command(
    ({ get, set }, event?: Event): InputBinding | null => {
      const surface = get(surface$);
      return surface?.contains(document.activeElement)
        ? event
          ? set(ingress.boundary$, event)
          : set(ingress.current$)
        : null;
    },
  );
  const currentAttempt$ = command(
    ({ get, set }, data: DeferredPromise<Blob>): CopyAttempt | null => {
      const attempt = get(attempt$);
      const input = get(input$);
      return attempt?.data === data &&
        input === attempt.input &&
        get(input.clipboardEpoch$) === attempt.epoch &&
        set(focused$) === attempt.binding &&
        get(attempt.binding.owner$)
        ? attempt
        : null;
    },
  );
  const failed$ = command(({ set }, data: DeferredPromise<Blob>) => {
    const attempt = set(currentAttempt$, data);
    if (!attempt) {
      return;
    }
    if (attempt.text !== null) {
      set(internalRecovery$, {
        input: attempt.input,
        epoch: attempt.epoch,
        transition: attempt.transition,
        value: { message: recoveryMessage, text: attempt.text },
      });
      set(
        attempt.binding.clipboardError$,
        "Local clipboard access failed. Use the copy recovery controls.",
      );
    }
  });
  return {
    recovery$,
    reset$,
    synchronize$,
    focused$,
    currentAttempt$,
    failed$,
  };
}
type ClipboardObservation = ClipboardSnapshots &
  ReturnType<typeof createClipboardObservation>;

/** Starts inside the trusted gesture; an unavailable API rejects like a denial. */
async function writeClipboardData(data: Promise<Blob>): Promise<void> {
  await navigator.clipboard.write([new ClipboardItem({ "text/plain": data })]);
}

/** Trusted activation starts local writing before the ordered remote read. */
function createClipboardTransfer(observation: ClipboardObservation) {
  const {
    attempt$,
    internalRecovery$,
    currentAttempt$,
    failed$,
    synchronize$,
  } = observation;
  const readSelection$ = command(
    async (
      { get, set },
      binding: InputBinding,
      data: DeferredPromise<Blob>,
      signal: AbortSignal,
    ): Promise<void> => {
      const owner = get(binding.owner$);
      if (!owner) {
        if (!data.settled()) {
          data.reject(new DOMException("Copy cancelled", "AbortError"));
        }
        return;
      }
      // A failed read must release ClipboardItem's consumer even when the
      // browser has already denied local clipboard permission.
      using _supply = {
        [Symbol.dispose]: () => {
          if (!data.settled()) {
            data.reject(new DOMException("Copy cancelled", "AbortError"));
          }
        },
      };
      const selection = set(binding.selection$, owner, signal);
      // The session increments its clipboard epoch synchronously when admitting
      // this read. Retain that epoch, not the pre-admission copy gesture epoch.
      const admitted = get(attempt$);
      if (admitted?.data === data) {
        set(attempt$, {
          ...admitted,
          epoch: get(binding.target.clipboardEpoch$),
          transition: get(binding.target.transition$),
        });
      }
      // The trusted copy gesture adopts its admission epoch before native
      // reconciliation can retire stale clipboard state.
      set(synchronize$);
      const result = await selection;
      signal.throwIfAborted();
      const attempt = set(currentAttempt$, data);
      if (!attempt) {
        return;
      }
      if (result.status !== "ok" || !result.text) {
        set(attempt$, null);
        if (!data.settled()) {
          data.reject(new Error("No supported selection"));
        }
        if (result.status !== "empty") {
          const message =
            result.status === "too-large"
              ? "Selected text exceeds the supported clipboard size."
              : result.status === "stale"
                ? "The selection changed while copying. Select the text again."
                : unavailableMessage;
          set(binding.clipboardError$, message);
          set(internalRecovery$, {
            input: attempt.input,
            epoch: attempt.epoch,
            transition: attempt.transition,
            value: { message, text: null },
          });
        }
        return;
      }
      set(attempt$, { ...attempt, text: result.text });
      if (!data.settled()) {
        data.resolve(new Blob([result.text], { type: "text/plain" }));
      }
    },
  );
  const transfer$ = command(
    async (
      { get, set },
      binding: InputBinding,
      data: DeferredPromise<Blob>,
      signal: AbortSignal,
    ) => {
      // Start both sides in the trusted gesture. Permission can fail before
      // the remote selection arrives, in which case its text is recoverable.
      const [write, read] = await Promise.allSettled([
        writeClipboardData(data.promise),
        set(readSelection$, binding, data, signal),
      ]);
      signal.throwIfAborted();
      if (read.status === "rejected") {
        throwIfAbort(read.reason);
        if (!(read.reason instanceof CdpFault)) {
          throw read.reason;
        }
        if (set(currentAttempt$, data)) {
          set(attempt$, null);
          set(
            binding.clipboardError$,
            "Copy could not be completed. Select the text and try again.",
          );
        }
        return;
      }
      if (get(attempt$)?.data !== data) {
        return;
      }
      if (write.status === "rejected") {
        throwIfAbort(write.reason);
        set(failed$, data);
        return;
      }
      set(attempt$, null);
      set(internalRecovery$, null);
    },
  );
  return transfer$;
}

function createClipboardActions(
  observation: ClipboardObservation,
  transfer$: ReturnType<typeof createClipboardTransfer>,
  ingress: InputIngress,
  composing$: Computed<boolean>,
) {
  const { attempt$, recovery$, reset$, focused$ } = observation;
  const paste$ = command(({ get, set }, event: ClipboardEvent) => {
    event.preventDefault();
    event.stopPropagation();
    const input = set(focused$, event);
    const owner = input ? get(input.owner$) : null;
    if (!event.isTrusted || !input || !owner) {
      return;
    }
    if (get(composing$)) {
      set(input.clipboardError$, "Finish composing text before pasting.");
      return;
    }
    const text = event.clipboardData?.getData("text/plain") ?? "";
    if (text.length > clipboardTextLimit) {
      set(input.clipboardError$, "Clipboard text exceeds the supported size.");
      return;
    }
    if (
      !text &&
      event.clipboardData?.types.length &&
      !event.clipboardData.types.includes("text/plain")
    ) {
      set(
        input.clipboardError$,
        "Only plain-text clipboard transfer is supported.",
      );
      return;
    }
    if (text) {
      set(input.text$, text, owner);
    }
  });
  const copy$ = command(
    ({ get, set }, event: ClipboardEvent, signal: AbortSignal) => {
      event.preventDefault();
      event.stopPropagation();
      const binding = set(focused$, event);
      const owner = binding ? get(binding.owner$) : null;
      if (!event.isTrusted || !binding || !owner || signal.aborted) {
        return;
      }
      set(reset$);
      if (get(composing$)) {
        set(binding.clipboardError$, "Finish composing text before copying.");
        return;
      }
      const data = createDeferredPromise<Blob>(signal);
      set(attempt$, {
        data,
        binding,
        input: binding.target,
        epoch: get(binding.target.clipboardEpoch$),
        transition: get(binding.target.transition$),
        text: null,
      });
      detach(
        set(transfer$, binding, data, signal),
        Reason.DomCallback,
        "browser copy",
      );
    },
  );
  const copyRecovery$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      signal.throwIfAborted();
      const recovery = get(recovery$);
      if (!recovery || recovery.text === null) {
        return;
      }
      const copied = await writeToClipboard(recovery.text);
      signal.throwIfAborted();
      if (get(recovery$) !== recovery) {
        return;
      }
      if (copied) {
        set(reset$);
      } else {
        const input = set(ingress.current$);
        if (input) {
          set(
            input.clipboardError$,
            "Use your browser's Copy command on the selected recovery text.",
          );
        }
      }
    },
  );
  const bind$ = command(({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(reset$);
    signal.addEventListener(
      "abort",
      () => {
        set(reset$);
      },
      { once: true },
    );
  });
  const dismiss$ = command(({ set }) => {
    set(reset$);
  });
  return { bind$, copy$, paste$, copyRecovery$, dismiss$ };
}

/** Local clipboard effects retain the original gesture, selection and owner. */
export function createNativeClipboard(
  surface$: Computed<HTMLElement | null>,
  input$: Computed<NativeInputPort | null>,
  ingress: InputIngress,
  composing$: Computed<boolean>,
) {
  const snapshots: ClipboardSnapshots = {
    attempt$: state(null),
    internalRecovery$: state(null),
  };
  const observation = {
    ...snapshots,
    ...createClipboardObservation(surface$, input$, ingress, snapshots),
  };
  const transfer = createClipboardTransfer(observation);
  const actions = createClipboardActions(
    observation,
    transfer,
    ingress,
    composing$,
  );
  return {
    ...actions,
    reset$: observation.reset$,
    synchronize$: observation.synchronize$,
    recovery$: observation.recovery$,
  };
}
