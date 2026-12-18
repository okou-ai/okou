import type {
  ChatOptionsAction,
  ChatOptionsOption,
} from "@okouai/api-contracts/validators/chat-options";
import {
  Button,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { AlertCircle, Check } from "lucide-react";
import { useTranslation } from "react-i18next";

import type {
  OptionsActionSignals,
  OptionsCardReceiptState,
} from "../../signals/chat-page/options-action-block.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, isAbortError, Reason } from "../../signals/utils.ts";
import { OptionsPreviewMarkdown } from "../components/options-preview-markdown.tsx";
import { ChatCard } from "./components/chat-card.tsx";

type OptionsReceiptViewState = "loading" | "error" | OptionsCardReceiptState;

function resolveReceiptViewState(
  receiptLoadable: ReturnType<typeof useLastLoadable<OptionsCardReceiptState>>,
): OptionsReceiptViewState {
  if (receiptLoadable.state === "hasData") {
    return receiptLoadable.data;
  }
  return receiptLoadable.state === "hasError" ? "error" : "loading";
}

function mutationFailed(mutation: {
  readonly state: string;
  readonly error?: unknown;
}): boolean {
  return mutation.state === "hasError" && !isAbortError(mutation.error);
}

function OptionsCardAlert({
  kind,
}: {
  readonly kind: "load" | "submit" | null;
}) {
  const { t } = useTranslation();
  if (kind === null) {
    return null;
  }
  return (
    <p
      data-testid="options-action-card-error"
      role="alert"
      className="mt-2 flex items-center gap-1.5 text-xs text-destructive"
    >
      <AlertCircle className="size-3.5 shrink-0" aria-hidden="true" />
      <span>
        {kind === "load"
          ? t(($) => {
              return $.chat.options.loadFailed;
            })
          : t(($) => {
              return $.chat.options.submitFailed;
            })}
      </span>
    </p>
  );
}

function OptionsHeader({
  title,
  options,
  selectedOption,
  disabled,
  onSelect,
}: {
  readonly title: string;
  readonly options: readonly ChatOptionsOption[];
  readonly selectedOption: ChatOptionsOption;
  readonly disabled: boolean;
  readonly onSelect: (optionId: string) => void;
}) {
  return (
    <div className="flex items-center justify-between gap-3">
      <h3 className="min-w-0 truncate text-sm font-semibold text-foreground">
        {title}
      </h3>
      {options.length > 1 && (
        <Select
          value={selectedOption.id}
          disabled={disabled}
          onValueChange={(nextValue) => {
            if (typeof nextValue === "string") {
              onSelect(nextValue);
            }
          }}
        >
          <SelectTrigger
            aria-label={title}
            className="w-auto max-w-[14rem] shrink-0"
          >
            <SelectValue>{selectedOption.label}</SelectValue>
          </SelectTrigger>
          <SelectContent align="end" className="w-72 sm:w-80">
            {options.map((option) => {
              return (
                <SelectItem key={option.id} value={option.id}>
                  <div className="flex min-w-0 flex-col gap-0.5 py-0.5">
                    <span className="text-sm font-medium leading-5 text-foreground">
                      {option.label}
                    </span>
                    {option.description && (
                      <span className="line-clamp-2 text-xs leading-4 text-muted-foreground">
                        {option.description}
                      </span>
                    )}
                  </div>
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
      )}
    </div>
  );
}

function OptionsPreview({
  preview,
  note,
}: {
  readonly preview: string;
  readonly note?: string;
}) {
  return (
    <div className="mt-3 rounded-xl bg-muted/40 p-4">
      <div className="max-h-80 overflow-y-auto text-sm leading-relaxed">
        <OptionsPreviewMarkdown source={preview} />
      </div>
      {note && <p className="mt-3 text-xs text-muted-foreground">{note}</p>}
    </div>
  );
}

function OptionsFooter({
  actions,
  isConfirmed,
  confirmedLabel,
  controlsDisabled,
  busy,
  alertKind,
  onFeedback,
  onConfirm,
}: {
  readonly actions: readonly ChatOptionsAction[];
  readonly isConfirmed: boolean;
  readonly confirmedLabel: string | null;
  readonly controlsDisabled: boolean;
  readonly busy: boolean;
  readonly alertKind: "load" | "submit" | null;
  readonly onFeedback: () => void;
  readonly onConfirm: () => void;
}) {
  const { t } = useTranslation();
  const feedbackAction = actions.find((action) => {
    return action.type === "feedback";
  });
  const confirmAction = actions.find((action) => {
    return action.type === "confirm";
  })!;

  return (
    <div className="mt-3">
      {isConfirmed ? (
        <div
          data-testid="options-action-card-confirmed"
          role="status"
          className="flex items-center gap-1.5 text-xs font-medium text-muted-foreground"
        >
          <Check
            className="size-3.5 shrink-0 text-brand-text"
            aria-hidden="true"
          />
          <span className="truncate">
            {confirmedLabel ??
              t(($) => {
                return $.chat.options.confirmed;
              })}
          </span>
        </div>
      ) : feedbackAction ? (
        <div className="grid grid-cols-2 gap-2.5 @max-xs:grid-cols-1">
          <Button
            type="button"
            variant="outline"
            className="w-full"
            disabled={controlsDisabled}
            onClick={onFeedback}
          >
            {feedbackAction.label}
          </Button>
          <Button
            type="button"
            className="w-full"
            disabled={controlsDisabled}
            pending={busy}
            onClick={onConfirm}
          >
            {confirmAction.label}
          </Button>
        </div>
      ) : (
        <Button
          type="button"
          className="w-full"
          disabled={controlsDisabled}
          pending={busy}
          onClick={onConfirm}
        >
          {confirmAction.label}
        </Button>
      )}
      <OptionsCardAlert kind={isConfirmed ? null : alertKind} />
    </div>
  );
}

export function OptionsActionCard({
  signals,
}: {
  readonly signals: OptionsActionSignals;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const selectedOption = useGet(signals.selectedOption$);
  const confirmedLabel = useGet(signals.confirmedLabel$);
  const answeredInTranscript = useGet(signals.answeredInTranscript$);
  const inFlight = useGet(signals.inFlight$);
  const selectOption = useSet(signals.selectOption$);
  const requestFeedback = useSet(signals.requestFeedback$);
  const [confirmOp, confirm] = useLoadableSet(signals.confirm$);
  const receiptState = resolveReceiptViewState(
    useLastLoadable(signals.receipt$),
  );

  const busy = inFlight || confirmOp.state === "loading";
  const isConfirmed = answeredInTranscript || receiptState === "submitted";
  const unavailable = receiptState === "unavailable";
  const controlsDisabled =
    busy || isConfirmed || receiptState === "loading" || unavailable;
  const alertKind = mutationFailed(confirmOp)
    ? "submit"
    : receiptState === "error"
      ? "load"
      : null;

  const { payload } = signals;

  return (
    <div className="@container w-full max-w-xl">
      <ChatCard
        data-testid="options-action-card"
        className="grid w-full items-start p-4 @max-3xs:px-2"
      >
        <div
          className="col-start-1 row-start-1 min-w-0 wrap-anywhere aria-hidden:invisible"
          aria-hidden={unavailable}
          inert={unavailable}
        >
          <OptionsHeader
            title={payload.title}
            options={payload.options}
            selectedOption={selectedOption}
            disabled={controlsDisabled}
            onSelect={selectOption}
          />
          <OptionsPreview
            preview={selectedOption.preview}
            note={payload.note}
          />
          <OptionsFooter
            actions={payload.actions}
            isConfirmed={isConfirmed}
            confirmedLabel={confirmedLabel}
            controlsDisabled={controlsDisabled}
            busy={busy}
            alertKind={alertKind}
            onFeedback={() => {
              if (!controlsDisabled) {
                requestFeedback();
              }
            }}
            onConfirm={() => {
              if (!controlsDisabled) {
                detach(confirm(pageSignal), Reason.DomCallback);
              }
            }}
          />
        </div>

        {unavailable && (
          <p
            className="col-start-1 row-start-1 text-sm text-muted-foreground"
            role="status"
          >
            {t(($) => {
              return $.chat.actionUnavailable.title;
            })}
          </p>
        )}
      </ChatCard>
    </div>
  );
}
