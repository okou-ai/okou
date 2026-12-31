import { processShortcut, type KeyboardEventLike } from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { isMobileTextInputDevice } from "../../lib/visual-viewport-keyboard.ts";
import type {
  ComposerPrimaryAction,
  ComposerSignals,
} from "../../signals/okou-page/composer-signals.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { sendMode$ } from "../../signals/send-mode.ts";
import { detach, Reason } from "../../signals/utils.ts";

export type ComposerActions = ReturnType<typeof useComposerActions>;

/** One submission invocation owner shared by the editor and send control. */
export function useComposerActions(signals: ComposerSignals) {
  const bindVoiceShortcut = useSet(signals.voice.setRootRef$);
  const [submissionLoadable, submit] = useLoadableSet(
    signals.submission.activatePrimaryAction$,
  );
  const [sendOperation, sendRecording] = useLoadableSet(
    signals.submission.sendRecording$,
  );
  const invocation = useGet(signals.submission.currentInvocation$);
  return {
    bind: bindVoiceShortcut,
    submit,
    sendRecording,
    sendOperation,
    pendingAction:
      submissionLoadable.state === "loading" ||
      sendOperation.state === "loading"
        ? invocation
        : null,
  };
}

export function useComposerPrimaryAction(
  signals: ComposerSignals,
  actions: ComposerActions,
): ComposerPrimaryAction {
  const voiceDraft = useLoadable(signals.voice.state$);
  // Keep Stop mounted while the thread's events resync.
  const choices = useLastResolved(signals.submission.actionsByInput$);
  const input = useGet(signals.submission.inputState$);
  const action = choices?.[input] ?? "disabled";
  const uploads = useLoadable(signals.draft.usableAttachments$);
  const sending = useGet(signals.submission.sending$);
  const availableAction =
    uploads.state === "hasData" ? action : sending ? "stop" : "disabled";
  const selectedModelOauthAvailable =
    useLastResolved(signals.model.selectedModelOauthAvailable$) ?? true;
  return selectedModelOauthAvailable &&
    (actions.pendingAction === null ||
      (availableAction === "stop" && actions.pendingAction !== "stop")) &&
    voiceDraft.state === "hasData" &&
    voiceDraft.data.status === "idle"
    ? availableAction
    : "disabled";
}

/** Own keyboard availability beside the controls, not the editor subtree. */
export function useComposerKeyboard(
  signals: ComposerSignals,
  actions: ComposerActions,
) {
  const primaryAction = useComposerPrimaryAction(signals, actions);
  const rootSignal = useGet(rootSignal$);
  const sendModeLoadable = useLastLoadable(sendMode$);
  const sendMode =
    sendModeLoadable.state === "hasData" ? sendModeLoadable.data : "enter";
  const submit = () => {
    if (primaryAction !== "disabled" && primaryAction !== "stop") {
      detach(actions.submit(primaryAction, rootSignal), Reason.DomCallback);
    }
  };
  return (event: KeyboardEventLike) => {
    const isTouchDevice = window.matchMedia("(pointer: coarse)").matches;
    if (isMobileTextInputDevice()) {
      processShortcut({ "mod+enter": submit }, event);
      return;
    }
    processShortcut(
      {
        ...(sendMode === "enter" ? { enter: submit } : { "mod+enter": submit }),
        ...(isTouchDevice && sendMode === "enter"
          ? { "mod+enter": submit }
          : {}),
        escape: () => {
          (event.target as HTMLElement).blur();
        },
      },
      event,
    );
  };
}
