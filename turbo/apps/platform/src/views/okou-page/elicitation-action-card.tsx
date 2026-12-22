import {
  GoogleApprovalButtons,
  type GoogleChoiceProps,
  workspaceChoices,
  useGoogleRemediation,
} from "./google-approval.tsx";
import {
  MCP_ELICITATION_MAX_STRING_VALUE_LENGTH,
  isSingleSelectEnumField,
  mcpElicitationFieldOptions,
  type McpElicitationContentValue,
  type McpElicitationField,
  type McpElicitationFieldIssue,
  type McpElicitationPayload,
  type McpElicitationStringFormat,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import {
  Badge,
  Button,
  Checkbox,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  Input,
  Radio,
  RadioGroup,
  ScrollArea,
  ScrollBar,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Skeleton,
  cn,
} from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  AlertCircle,
  ArrowRight,
  CheckCircle2,
  ArrowLeft,
  Ellipsis,
  ClipboardList,
  Loader2,
} from "lucide-react";
import type { FormEvent, KeyboardEvent } from "react";
import { useTranslation } from "react-i18next";

import {
  WORKSPACE_SOURCE,
  type ElicitationActionSignals,
  type ElicitationFormSignals,
  type ElicitationInFlightAction,
  type ElicitationResponseAction,
  type ElicitationCardReceiptState,
} from "../../signals/chat-page/elicitation-action-block.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { detach, isAbortError, Reason } from "../../signals/utils.ts";
import { Link } from "../router/link.tsx";
import {
  ConnectorIcon,
  connectorCatalogIcon,
} from "./components/settings/connector-icons.tsx";
import { PermissionGrantDurationSelect } from "../components/permission-grant-duration-select.tsx";
import { ChatCard } from "./components/chat-card.tsx";
import {
  gmailActionName,
  isGmail,
  workspaceAction,
} from "./google-approval-copy.ts";
import { GmailApprovalSummary } from "./gmail-approval-summary.tsx";

export type ElicitationActionCardVariant = "inline" | "standalone" | "question";

const COMPACT_RADIO_OPTION_LIMIT = 5;
const DEFAULT_QUESTION_MESSAGE =
  "Answer below or reply in chat with your own response.";

export function ElicitationActionCard({
  signals,
  variant = "inline",
}: {
  readonly signals: ElicitationActionSignals;
  readonly variant?: ElicitationActionCardVariant;
}) {
  const provider = signals.member && !signals.grant;
  return (
    <div
      className={
        variant === "standalone"
          ? "@container w-full"
          : "@container w-full max-w-xl"
      }
    >
      <ChatCard
        data-testid="elicitation-action-card"
        className={cn(
          "grid w-full items-start @max-3xs:px-2",
          provider && "h-96 @max-lg:h-112",
          variant === "standalone" ? "p-5 sm:p-6" : "p-4",
        )}
      >
        {provider ? (
          <ScrollArea.Root className="h-full min-h-0 min-w-0">
            <ScrollArea.Viewport focusable={false} className="h-full w-full">
              <ScrollArea.Content className="grid min-w-0">
                <ElicitationFormResource signals={signals} variant={variant} />
              </ScrollArea.Content>
            </ScrollArea.Viewport>
            <ScrollBar />
          </ScrollArea.Root>
        ) : (
          <ElicitationFormResource signals={signals} variant={variant} />
        )}
      </ChatCard>
    </div>
  );
}

function ElicitationFormResource({
  signals,
  variant,
}: {
  readonly signals: ElicitationActionSignals;
  readonly variant: ElicitationActionCardVariant;
}) {
  const request = useLoadable(signals.form$);
  const form = request.state === "hasData" ? request.data : undefined;
  const status = (
    <ElicitationFormLoading
      signals={signals}
      unavailable={form === null}
      failed={request.state === "hasError"}
    />
  );
  if (signals.grant) {
    return (
      <ToolGrantCard
        grant={signals.grant}
        signals={signals}
        form={form}
        status={status}
        standalone={variant === "standalone"}
      />
    );
  }
  return form ? (
    <ElicitationActionCardBody signals={form} variant={variant} />
  ) : (
    status
  );
}

function ElicitationFormLoading({
  signals,
  unavailable,
  failed,
}: {
  readonly signals: ElicitationActionSignals;
  readonly unavailable: boolean;
  readonly failed: boolean;
}) {
  const { t } = useTranslation();
  const answered = useGet(signals.answeredInTranscript$);
  const pageSignal = useGet(pageSignal$);
  const load = useSet(signals.load$);
  if (answered || unavailable) {
    return (
      <p role="status" className="text-sm text-muted-foreground">
        {answered
          ? t(($) => {
              return $.chat.elicitation.submitted;
            })
          : t(($) => {
              return $.chat.actionUnavailable.title;
            })}
      </p>
    );
  }
  if (!failed && signals.grant) {
    return (
      <Loader2
        role="status"
        aria-busy="true"
        aria-label={t(($) => {
          return $.chat.elicitation.loading;
        })}
        className="m-1 size-5 animate-spin text-muted-foreground"
      />
    );
  }
  if (!failed) {
    return (
      <div
        className="grid gap-4"
        role="status"
        aria-label={t(($) => {
          return $.chat.elicitation.loading;
        })}
        aria-busy="true"
      >
        <div className="flex items-center gap-3" aria-hidden="true">
          <Skeleton className="size-9 shrink-0" />
          <Skeleton className="h-4 w-40" />
        </div>
        <div className="grid gap-2" aria-hidden="true">
          <Skeleton className="h-4 w-3/5" />
          <Skeleton className="h-4 w-full" />
          <Skeleton className="h-4 w-4/5" />
        </div>
        <div className="grid gap-2" aria-hidden="true">
          <Skeleton className="h-10 w-full" />
          <Skeleton className="h-10 w-full" />
          <Skeleton className="h-10 w-full" />
        </div>
      </div>
    );
  }
  return (
    <div className="flex items-center gap-3" role="alert">
      <ClipboardList
        className="size-5 shrink-0 text-muted-foreground"
        aria-hidden="true"
      />
      <span className="min-w-0 flex-1 text-sm font-medium">
        {t(($) => {
          return $.chat.elicitation.loadFailed;
        })}
      </span>
      <Button
        size="sm"
        onClick={() => {
          load(pageSignal);
        }}
      >
        {t(($) => {
          return $.chat.workspace.retry;
        })}
      </Button>
    </div>
  );
}

type Grant = NonNullable<ElicitationActionSignals["grant"]>;

function ToolGrantCard({
  signals,
  grant,
  form,
  status,
  standalone,
}: {
  readonly grant: Grant;
  readonly signals: ElicitationActionSignals;
  readonly form: ElicitationFormSignals | null | undefined;
  readonly status: React.ReactNode;
  readonly standalone: boolean;
}) {
  const { t } = useTranslation();
  const { slug, toolName } = grant.target;
  const gmail = isGmail(slug);
  const decided = useGet(form?.decided$ ?? signals.answeredInTranscript$);
  const locked = useGet(form?.locked$ ?? signals.answeredInTranscript$);
  return (
    <div className="min-w-0 space-y-3 wrap-anywhere">
      <h3 className="text-base font-medium leading-5">
        {t(
          ($) => {
            return $.chat.elicitation.grantTitle;
          },
          {
            slug: gmail
              ? t(($) => {
                  return $.chat.elicitation.gmail.name;
                })
              : slug,
            toolName: (gmail && gmailActionName(toolName, t)) || toolName,
          },
        )}
      </h3>
      <p className="text-sm text-muted-foreground">
        {t(($) => {
          return $.chat.elicitation.grantScope;
        })}
      </p>
      <div className="flex h-28 overflow-y-auto @xs:h-24 @md:h-14">
        <div className="my-auto flex w-full min-w-0 flex-wrap items-center justify-between gap-2">
          {!decided && form !== null && (
            <GrantDuration grant={grant} disabled={locked} />
          )}
          {form ? <GrantActions grant={grant} form={form} /> : status}
        </div>
      </div>
      {standalone && form && <ConversationLink threadId={form.threadId} />}
    </div>
  );
}

function GrantDuration({
  grant,
  disabled,
}: {
  readonly grant: Grant;
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const duration = useGet(grant.duration$);
  const setDuration = useSet(grant.duration$);
  return (
    <PermissionGrantDurationSelect
      value={duration}
      onValueChange={setDuration}
      disabled={disabled}
      ariaLabel={t(($) => {
        return $.chat.permissions.duration;
      })}
    />
  );
}

function GrantActions({
  grant,
  form,
}: {
  readonly grant: Grant;
  readonly form: ElicitationFormSignals;
}) {
  const { t } = useTranslation();
  const duration = useGet(grant.duration$);
  const receipt = resolveReceiptViewState(useLoadable(form.receipt$));
  const {
    pageSignal,
    respond,
    inFlightAction: pending,
    savedDecision: saved,
    isAnswered,
    unavailable,
    controlsDisabled: busy,
    alertKind,
  } = useElicitationResponse(form, receipt);
  if (isAnswered || unavailable) {
    return (
      <p role="status" className="text-sm text-muted-foreground">
        {receipt === "unavailable"
          ? t(($) => {
              return $.chat.actionUnavailable.title;
            })
          : t(($) => {
              return $.chat.elicitation.submitted;
            })}
      </p>
    );
  }
  return (
    <>
      {saved ? (
        <NotifyButton
          saved={saved}
          busy={busy}
          pending={pending === "notify"}
          onClick={() => {
            detach(
              respond({ action: "notify" }, pageSignal),
              Reason.DomCallback,
            );
          }}
        />
      ) : (
        <div className="ml-auto flex flex-wrap gap-2">
          <Button
            size="sm"
            variant="neutral"
            disabled={busy}
            pending={pending === "decline"}
            onClick={() => {
              detach(
                respond({ action: "decline" }, pageSignal),
                Reason.DomCallback,
              );
            }}
          >
            {t(($) => {
              return $.chat.elicitation.gmail.denySend;
            })}
          </Button>
          <Button
            size="sm"
            disabled={busy}
            pending={pending === "accept"}
            onClick={() => {
              detach(
                respond({ action: "accept", duration }, pageSignal),
                Reason.DomCallback,
              );
            }}
          >
            {t(($) => {
              return $.chat.elicitation.allowAndContinue;
            })}
          </Button>
        </div>
      )}
      {alertKind && <ElicitationFormAlert kind={alertKind} />}
    </>
  );
}

type ElicitationReceiptViewState =
  "loading" | "error" | ElicitationCardReceiptState;

function resolveReceiptViewState(
  receiptLoadable: ReturnType<typeof useLoadable<ElicitationCardReceiptState>>,
): ElicitationReceiptViewState {
  if (receiptLoadable.state === "hasData") {
    return receiptLoadable.data;
  }
  return receiptLoadable.state === "hasError" ? "error" : "loading";
}

function ElicitationActionCardBody({
  signals,
  variant,
}: {
  readonly signals: ElicitationFormSignals;
  readonly variant: ElicitationActionCardVariant;
}) {
  const { t } = useTranslation();
  const receiptState = resolveReceiptViewState(useLoadable(signals.receipt$));
  return (
    <>
      <ElicitationCardContent
        signals={signals}
        variant={variant}
        receiptState={receiptState}
      />
      {receiptState === "unavailable" && (
        <p
          className="col-start-1 row-start-1 text-sm text-muted-foreground"
          role="status"
        >
          {t(($) => {
            return $.chat.actionUnavailable.title;
          })}
        </p>
      )}
    </>
  );
}

function ElicitationCardHeader({
  workspaceContext,
  payload,
  message,
  approvalPrompt,
}: {
  readonly workspaceContext?: string;
  readonly payload: McpElicitationPayload;
  readonly message: string;
  readonly approvalPrompt?: string;
}) {
  const { source, title } = payload;
  if (source === "google-gmail-mcp" && workspaceContext) {
    return (
      <GmailApprovalSummary
        context={workspaceContext}
        message={message}
        prompt={approvalPrompt ?? title}
      />
    );
  }
  return (
    <div className="flex items-start gap-3">
      <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40 text-muted-foreground @max-3xs:hidden">
        {workspaceContext && source ? (
          <ConnectorIcon icon={connectorCatalogIcon(source)} size={20} />
        ) : (
          <ClipboardList className="h-4 w-4" aria-hidden="true" />
        )}
      </div>
      <div className="min-w-0 flex-1 space-y-1">
        {(title || source) && (
          <div className="flex flex-wrap items-center gap-2">
            {title && (
              <h3 className="text-[0.9375rem] font-medium leading-5 text-foreground">
                {title}
              </h3>
            )}
            {source && (
              <Badge className="max-w-full whitespace-normal text-xs font-medium text-muted-foreground">
                {source}
              </Badge>
            )}
          </div>
        )}
        {workspaceContext && (
          <p className="whitespace-pre-wrap text-xs text-muted-foreground">
            {workspaceContext}
          </p>
        )}
        <p
          className={cn(
            "whitespace-pre-wrap break-words text-sm leading-5",
            workspaceContext ? "text-foreground" : "text-muted-foreground",
          )}
        >
          {message}
        </p>
      </div>
    </div>
  );
}

interface ElicitationFormButtonsProps {
  readonly google?: GoogleChoiceProps;
  readonly savedDecision: "approved" | "refused" | null;
  readonly pendingAction: ElicitationInFlightAction;
  readonly hasFields: boolean;
  readonly needsChoice: boolean;
  readonly question?: QuestionPage;
  readonly busy: boolean;
  readonly onRespond: (action: "decline" | "cancel") => void;
}

function NotifyButton({
  saved,
  busy,
  pending,
  onClick,
}: {
  readonly saved: "approved" | "refused";
  readonly busy: boolean;
  readonly pending: boolean;
  readonly onClick?: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Button
      type={onClick ? "button" : "submit"}
      size="sm"
      className="h-auto min-h-8 min-w-0 whitespace-normal break-words py-1"
      disabled={busy}
      pending={pending}
      onClick={onClick}
    >
      {saved === "refused"
        ? t(($) => {
            return $.chat.elicitation.notifyRefusal;
          })
        : t(($) => {
            return $.chat.elicitation.notifyApproval;
          })}
    </Button>
  );
}

type QuestionPage = NonNullable<ReturnType<typeof useQuestionPage>["question"]>;

function QuestionButtons({
  question,
  busy,
  needsChoice,
  pendingAction,
}: {
  readonly question: QuestionPage;
} & Pick<
  ElicitationFormButtonsProps,
  "busy" | "needsChoice" | "pendingAction"
>) {
  const { t } = useTranslation();
  const { step, hasNext, moveStep, optional, hasAnswer, skipAll } = question;
  const skip = optional && !hasAnswer;
  const primary = !skipAll && !(skip && hasNext);
  return (
    <>
      {step > 0 && (
        <Button
          type="button"
          size="sm"
          variant="quiet"
          className="mr-auto rounded-full @max-sm:px-2"
          disabled={busy}
          onClick={() => {
            moveStep("previous");
          }}
        >
          <ArrowLeft className="@max-sm:hidden" />
          {t(($) => {
            return $.chat.elicitation.previous;
          })}
        </Button>
      )}
      {optional && hasAnswer && (
        <Button
          type="button"
          size="sm"
          variant="quiet"
          className="rounded-full @max-sm:px-2"
          disabled={busy}
          onClick={() => {
            moveStep("skip");
          }}
        >
          {hasNext
            ? t(($) => {
                return $.chat.elicitation.skip;
              })
            : t(($) => {
                return $.chat.elicitation.clear;
              })}
        </Button>
      )}
      <Button
        type="submit"
        size="sm"
        variant={primary ? "default" : "neutral"}
        className="rounded-full @max-sm:px-2"
        disabled={busy || needsChoice}
        pending={pendingAction !== null}
      >
        {hasNext ? (
          <>
            {skip
              ? t(($) => {
                  return $.chat.elicitation.skip;
                })
              : t(($) => {
                  return $.chat.elicitation.nextQuestion;
                })}
            <ArrowRight className="@max-sm:hidden" />
          </>
        ) : skipAll ? (
          t(($) => {
            return $.chat.elicitation.skipForm;
          })
        ) : skip ? (
          t(($) => {
            return $.chat.elicitation.submitAnswers;
          })
        ) : (
          t(($) => {
            return $.chat.elicitation.submit;
          })
        )}
      </Button>
    </>
  );
}

function ElicitationFormButtons({
  google,
  savedDecision,
  pendingAction,
  busy,
  needsChoice,
  question,
  hasFields,
  onRespond,
}: ElicitationFormButtonsProps) {
  const { t } = useTranslation();
  if (savedDecision) {
    return (
      <NotifyButton
        saved={savedDecision}
        busy={busy}
        pending={pendingAction === "notify"}
      />
    );
  }
  if (google) {
    return <GoogleApprovalButtons {...google} busy={busy} />;
  }
  if (question) {
    return (
      <QuestionButtons
        question={question}
        busy={busy}
        needsChoice={needsChoice}
        pendingAction={pendingAction}
      />
    );
  }
  const submitting = pendingAction === "accept";
  const submit = (
    <Button
      type="submit"
      size="sm"
      disabled={busy || needsChoice}
      pending={submitting}
      aria-label={
        submitting
          ? t(($) => {
              return $.chat.elicitation.submitting;
            })
          : undefined
      }
    >
      {t(($) => {
        return $.chat.elicitation.submit;
      })}
    </Button>
  );
  return (
    <>
      {submit}
      <Button
        type="button"
        size="sm"
        variant="neutral"
        className="h-auto min-h-8 min-w-0 whitespace-normal break-words py-1"
        disabled={busy}
        pending={pendingAction === "decline"}
        onClick={() => {
          onRespond("decline");
        }}
      >
        {hasFields
          ? t(($) => {
              return $.chat.elicitation.declineAnswer;
            })
          : t(($) => {
              return $.chat.elicitation.decline;
            })}
      </Button>
      <Button
        type="button"
        size="sm"
        variant="quiet"
        className="h-auto min-h-8 min-w-0 whitespace-normal break-words py-1"
        disabled={busy}
        pending={pendingAction === "cancel"}
        onClick={() => {
          onRespond("cancel");
        }}
      >
        {t(($) => {
          return $.chat.elicitation.cancelRequest;
        })}
      </Button>
    </>
  );
}

function ConversationLink({ threadId }: { readonly threadId: string }) {
  const { t } = useTranslation();
  return (
    <Link
      pathname={ROUTES.chat}
      options={{ pathParams: { threadId } }}
      className="shrink-0 text-xs font-medium text-link underline-offset-4 hover:text-link-hover hover:underline"
    >
      {t(($) => {
        return $.chat.elicitation.openConversation;
      })}
    </Link>
  );
}

function ElicitationFormFooter({
  answered,
  alertKind,
  threadId,
  variant,
  ...buttonProps
}: ElicitationFormButtonsProps & {
  readonly answered: boolean;
  readonly alertKind: "load" | "submit" | null;
  readonly threadId: string;
  readonly variant: ElicitationActionCardVariant;
}) {
  const { t } = useTranslation();
  return (
    <div
      className={
        buttonProps.google
          ? "flex flex-col items-start gap-2"
          : "flex flex-col items-start gap-2 pt-1 @md:flex-row @md:items-center"
      }
    >
      <div className="flex w-full min-w-0 flex-1 flex-wrap items-center gap-2">
        {/* Both states size the same grid cell, including when translated actions wrap. */}
        <div
          className={cn(
            "grid min-w-0 items-center",
            (buttonProps.google || buttonProps.question) && "w-full",
          )}
        >
          <div
            aria-hidden={answered}
            inert={answered}
            className={cn(
              "col-start-1 row-start-1 flex flex-wrap items-center gap-2 aria-hidden:invisible",
              buttonProps.question && "justify-end gap-1",
            )}
          >
            <ElicitationFormButtons {...buttonProps} />
          </div>
          <div
            data-testid={
              answered ? "elicitation-action-card-submitted" : undefined
            }
            role={answered ? "status" : undefined}
            aria-hidden={!answered}
            className="col-start-1 row-start-1 flex items-center gap-2 text-sm text-foreground aria-hidden:invisible"
          >
            <CheckCircle2
              className="size-4 shrink-0 text-brand-text"
              aria-hidden="true"
            />
            {t(($) => {
              return $.chat.elicitation.submitted;
            })}
          </div>
        </div>
        <ElicitationFormAlert kind={answered ? null : alertKind} />
      </div>
      {variant === "standalone" && <ConversationLink threadId={threadId} />}
    </div>
  );
}

const FORMAT_ERROR_KEYS = {
  email: "invalidEmail",
  uri: "invalidUrl",
  date: "invalidDate",
  "date-time": "invalidDateTime",
} as const satisfies Record<McpElicitationStringFormat, string>;

const FIELD_ERROR_KEYS = {
  required: "required",
  invalid_number: "invalidNumber",
  invalid_integer: "invalidInteger",
  number_too_small: "minNumber",
  number_too_large: "maxNumber",
  string_too_short: "minLength",
  string_too_long: "maxLength",
  invalid_option: "invalidOption",
  too_few_options: "minItems",
  select_at_least_one: "selectAtLeastOne",
  too_many_options: "maxItems",
  invalid_boolean: "invalidValue",
  invalid_text: "invalidValue",
  invalid_option_list: "invalidValue",
  duplicate_options: "invalidValue",
} as const satisfies Record<
  Exclude<McpElicitationFieldIssue["code"], "invalid_format">,
  string
>;

function ElicitationFieldError({
  issue,
  answered,
}: {
  readonly issue: McpElicitationFieldIssue;
  readonly answered: boolean;
}) {
  const { t } = useTranslation();
  const key =
    issue.code === "invalid_format"
      ? FORMAT_ERROR_KEYS[issue.format]
      : FIELD_ERROR_KEYS[issue.code];
  return (
    <p
      className="text-xs text-destructive aria-hidden:invisible"
      role={answered ? undefined : "alert"}
      aria-hidden={answered}
    >
      {t(($) => {
        return $.chat.elicitation.validation[key];
      }, issue)}
    </p>
  );
}

function ElicitationFormAlert({
  kind,
}: {
  readonly kind: "load" | "submit" | null;
}) {
  const { t } = useTranslation();
  return (
    <span
      data-testid={
        kind === "load" ? "elicitation-action-card-error" : undefined
      }
      className="grid min-w-0 flex-[1_1_9rem] grid-cols-[auto_minmax(0,1fr)] items-center gap-x-1.5 text-xs text-destructive aria-hidden:invisible"
      aria-hidden={kind === null}
      role={kind === null ? undefined : "alert"}
    >
      <AlertCircle className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
      <span
        aria-hidden={kind !== "load"}
        className="col-start-2 row-start-1 aria-hidden:invisible"
      >
        {t(($) => {
          return $.chat.elicitation.loadFailed;
        })}
      </span>
      <span
        aria-hidden={kind !== "submit"}
        className="col-start-2 row-start-1 aria-hidden:invisible"
      >
        {t(($) => {
          return $.chat.elicitation.submitFailed;
        })}
      </span>
    </span>
  );
}

function mutationFailed(mutation: {
  readonly state: string;
  readonly error?: unknown;
}): boolean {
  return mutation.state === "hasError" && !isAbortError(mutation.error);
}

function preventComposingEnter(event: KeyboardEvent<HTMLFormElement>) {
  if (
    event.key === "Enter" &&
    (event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229)
  ) {
    event.preventDefault();
  }
}

function useWorkspaceApproval(
  signals: ElicitationFormSignals,
  disabled: boolean,
  onAccept: (approvalChoice: string) => void,
) {
  const { payload, toolContext } = signals;
  const inFlightAction = useGet(signals.inFlightAction$);
  const remediation = useGoogleRemediation();
  // toolContext only comes from an authenticated tool form, never from chat text.
  const choices =
    (remediation || payload.source === "google-gmail-mcp") &&
    toolContext &&
    payload.source &&
    WORKSPACE_SOURCE.test(payload.source)
      ? workspaceChoices(payload)
      : undefined;
  const selected = useGet(signals.draft$).approval_choice;
  const google: GoogleChoiceProps | undefined = choices
    ? {
        choices,
        action:
          toolContext && payload.source
            ? workspaceAction(payload.source, toolContext)
            : undefined,
        showTitle: payload.source !== "google-gmail-mcp",
        submitting:
          inFlightAction === "accept" && typeof selected === "string"
            ? selected
            : undefined,
        choose(value) {
          if (disabled) {
            return;
          }
          onAccept(value);
        },
      }
    : undefined;
  return {
    google,
    approvalPrompt: choices?.title,
    workspaceContext: choices ? toolContext : undefined,
    message:
      toolContext && !choices
        ? toolContext + "\n" + payload.message
        : payload.message,
  };
}

function ElicitationFields({
  entries,
  paged,
  autoAdvance,
  signals,
  google,
  answered,
  disabled,
}: {
  readonly signals: ElicitationFormSignals;
  readonly entries: readonly [string, McpElicitationField][];
  readonly autoAdvance: boolean;
  readonly paged: boolean;
  readonly google?: GoogleChoiceProps;
  readonly answered: boolean;
  readonly disabled: boolean;
}) {
  const { payload } = signals;
  const draft = useGet(signals.draft$);
  const numericText = useGet(signals.numericText$);
  const validation = useGet(signals.validation$);
  const showValidation = useGet(signals.showValidation$);
  const updateFieldValue = useSet(signals.updateFieldValue$);
  const setNumericText = useSet(signals.setNumericText$);
  const toggleMultiOption = useSet(signals.toggleMultiOption$);
  const requiredSet = new Set(payload.requestedSchema.required ?? []);
  // A reply from another client can arrive while local errors occupy space.
  const fieldIssues =
    showValidation && !validation.valid ? validation.fieldIssues : undefined;

  return (
    <>
      {google?.choices.description && (
        <p className="text-sm text-muted-foreground">
          {google.choices.description}
        </p>
      )}
      {!google && entries.length > 0 && (
        <div className="space-y-3">
          {entries.map(([key, field]) => {
            return (
              <ElicitationFormField
                key={key}
                fieldKey={key}
                paged={paged}
                field={field}
                required={requiredSet.has(key)}
                value={draft[key]}
                answered={answered}
                numericText={
                  !answered && Object.hasOwn(numericText, key)
                    ? numericText[key]!
                    : ""
                }
                issue={
                  fieldIssues && Object.hasOwn(fieldIssues, key)
                    ? fieldIssues[key]
                    : undefined
                }
                disabled={disabled}
                onValueChange={(nextValue) => {
                  updateFieldValue(key, nextValue, autoAdvance);
                }}
                onNumericTextChange={(nextText) => {
                  setNumericText(key, nextText);
                }}
                onToggleMultiOption={(optionValue, checked) => {
                  toggleMultiOption(key, optionValue, checked);
                }}
              >
                {paged && (
                  <QuestionWriteIn
                    signals={signals}
                    fieldKey={key}
                    multiple={field.type === "array"}
                    answered={answered}
                    disabled={disabled}
                    invalid={Boolean(
                      fieldIssues && Object.hasOwn(fieldIssues, key),
                    )}
                  />
                )}
              </ElicitationFormField>
            );
          })}
        </div>
      )}
    </>
  );
}

function QuestionHeader({
  signals,
  entry,
  total,
  controlsDisabled,
  onSkipAll,
}: {
  readonly signals: ElicitationFormSignals;
  readonly entry: [string, McpElicitationField];
  readonly total: number;
  readonly controlsDisabled: boolean;
  readonly onSkipAll: () => void;
}) {
  const { t } = useTranslation();
  const { title, source, message } = signals.payload;
  const [key, field] = entry;
  const step = useGet(signals.currentStep$);
  const progress = (
    <div className="ml-auto flex shrink-0 items-center gap-2">
      {total > 1 && (
        <span
          className="text-xs tabular-nums text-muted-foreground"
          aria-live="polite"
        >
          {step + 1} / {total}
        </span>
      )}
      <DropdownMenu>
        <DropdownMenuTrigger
          disabled={controlsDisabled}
          aria-label={t(($) => {
            return $.chat.elicitation.more;
          })}
          render={
            <Button
              type="button"
              variant="quiet"
              size="icon-sm"
              highlightWhenOpen
            />
          }
        >
          <Ellipsis />
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end">
          <DropdownMenuItem disabled={controlsDisabled} onClick={onSkipAll}>
            {t(($) => {
              return $.chat.elicitation.skipForm;
            })}
          </DropdownMenuItem>
        </DropdownMenuContent>
      </DropdownMenu>
    </div>
  );
  return (
    <div className="space-y-2">
      {(title || source) && (
        <div className="flex min-w-0 flex-wrap items-center gap-2">
          {title && <h3 className="text-sm font-medium">{title}</h3>}
          {source && (
            <Badge className="max-w-full whitespace-normal break-words">
              {source}
            </Badge>
          )}
          {progress}
        </div>
      )}
      {message !== DEFAULT_QUESTION_MESSAGE && (
        <p className="whitespace-pre-wrap text-sm text-muted-foreground">
          {message}
        </p>
      )}
      <div className="flex items-start gap-2">
        {field.type !== "boolean" && (
          <h3
            className="min-w-0 py-1 text-sm font-medium leading-5"
            aria-live="polite"
          >
            {field.title ?? key}
            {field.type === "array" && (
              <span className="ml-2 text-xs font-normal text-muted-foreground">
                {t(($) => {
                  return $.chat.elicitation.multi;
                })}
              </span>
            )}
          </h3>
        )}
        {!title && !source && progress}
      </div>
    </div>
  );
}

function useQuestionPage(
  signals: ElicitationFormSignals,
  variant: ElicitationActionCardVariant,
) {
  const { payload } = signals;
  const validation = useGet(signals.validation$);
  const propertyEntries = Object.entries(payload.requestedSchema.properties);
  const step = useGet(signals.currentStep$);
  const setPointerInput = useSet(signals.setPointerInput$);
  const moveStep = useSet(signals.moveStep$);
  const answered = useGet(signals.answeredKeys$);

  // A receipt can arrive from another tab. Lock the current page in place.
  const paged = variant === "question";
  const entries = paged
    ? propertyEntries.slice(step, step + 1)
    : propertyEntries;
  const hasNext = paged && step < propertyEntries.length - 1;
  const key = entries[0]?.[0];
  const question =
    paged && key !== undefined
      ? {
          step,
          moveStep,
          hasNext,
          optional: !payload.requestedSchema.required?.includes(key),
          hasAnswer: answered.has(key),
          skipAll: !hasNext && answered.size === 0 && validation.valid,
        }
      : undefined;
  const needsChoice =
    entries.length === 1 &&
    isSingleSelectEnumField(entries[0]![1]) &&
    !validation.valid &&
    Object.hasOwn(validation.fieldIssues, entries[0]![0]);
  return {
    entries,
    total: propertyEntries.length,
    question,
    paged,
    needsChoice,
    inputHandlers: paged
      ? {
          tabIndex: -1,
          onPointerDownCapture: () => {
            setPointerInput(true);
          },
          onKeyDownCapture: (event: KeyboardEvent<HTMLFormElement>) => {
            setPointerInput(false);
            // Finishing the last answer should not implicitly submit or skip the form.
            if (
              !hasNext &&
              event.key === "Enter" &&
              event.target instanceof HTMLInputElement
            ) {
              event.preventDefault();
            }
          },
        }
      : {},
  };
}

function useElicitationResponse(
  signals: ElicitationFormSignals,
  receiptState: ElicitationReceiptViewState,
) {
  const pageSignal = useGet(pageSignal$);
  const answeredInTranscript = useGet(signals.answeredInTranscript$);
  const inFlightAction = useGet(signals.inFlightAction$);
  const [responseOp, respond] = useLoadableSet(signals.respond$);
  const decision = useGet(signals.savedDecision$);

  const busy = inFlightAction !== null || responseOp.state === "loading";
  // Keep the original action visible until both writes settle.
  const savedDecision = busy && inFlightAction !== "notify" ? null : decision;
  const isAnswered = answeredInTranscript || receiptState === "submitted";
  const unavailable = receiptState === "unavailable";
  const controlsDisabled =
    busy || isAnswered || receiptState === "loading" || unavailable;
  const alertKind: "submit" | "load" | null = mutationFailed(responseOp)
    ? "submit"
    : receiptState === "error"
      ? "load"
      : null;

  return {
    pageSignal,
    respond,
    inFlightAction,
    busy,
    savedDecision,
    isAnswered,
    unavailable,
    controlsDisabled,
    alertKind,
  };
}

function ElicitationCardContent({
  signals,
  variant,
  receiptState,
}: {
  readonly signals: ElicitationFormSignals;
  readonly variant: ElicitationActionCardVariant;
  readonly receiptState: ElicitationReceiptViewState;
}) {
  const {
    pageSignal,
    respond,
    inFlightAction,
    busy,
    savedDecision,
    isAnswered,
    unavailable,
    controlsDisabled,
    alertKind,
  } = useElicitationResponse(signals, receiptState);
  const { entries, total, question, paged, needsChoice, inputHandlers } =
    useQuestionPage(signals, variant);
  const spacing = paged ? "space-y-2" : "space-y-4";

  const { payload } = signals;
  const { google, approvalPrompt, workspaceContext, message } =
    useWorkspaceApproval(
      signals,
      controlsDisabled || savedDecision !== null,
      (approvalChoice) => {
        detach(
          respond({ action: "accept", approvalChoice }, pageSignal),
          Reason.DomCallback,
        );
      },
    );
  const handleResponse = (action: ElicitationResponseAction) => {
    if (!controlsDisabled && (action !== "accept" || !needsChoice)) {
      detach(respond({ action }, pageSignal), Reason.DomCallback);
    }
  };

  const handleSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (controlsDisabled || (google && !savedDecision)) {
      return;
    }
    if (question?.hasNext) {
      if (question.moveStep("next")) {
        event.currentTarget.focus({ preventScroll: true });
      }
      return;
    }
    handleResponse(
      savedDecision ? "notify" : question?.skipAll ? "decline" : "accept",
    );
  };

  return (
    <div
      className={cn(
        "col-start-1 row-start-1 min-w-0 wrap-anywhere aria-hidden:invisible",
        spacing,
      )}
      aria-hidden={unavailable}
      inert={unavailable}
    >
      {paged ? (
        <QuestionHeader
          signals={signals}
          entry={entries[0]!}
          total={total}
          onSkipAll={() => {
            handleResponse("decline");
          }}
          controlsDisabled={controlsDisabled}
        />
      ) : (
        <ElicitationCardHeader
          workspaceContext={workspaceContext}
          payload={payload}
          message={message}
          approvalPrompt={approvalPrompt}
        />
      )}
      <form
        {...inputHandlers}
        onSubmit={handleSubmit}
        onKeyDown={preventComposingEnter}
        aria-busy={receiptState === "loading" || busy}
        noValidate
        className={spacing}
      >
        <ElicitationFields
          entries={entries}
          paged={paged}
          autoAdvance={Boolean(question?.hasNext) && !controlsDisabled}
          signals={signals}
          google={google}
          answered={isAnswered || savedDecision !== null}
          disabled={controlsDisabled || savedDecision !== null}
        />
        <ElicitationFormFooter
          google={google}
          answered={isAnswered}
          savedDecision={google && isAnswered ? null : savedDecision}
          pendingAction={isAnswered ? null : inFlightAction}
          hasFields={total > 0}
          question={question}
          needsChoice={needsChoice}
          busy={controlsDisabled}
          alertKind={alertKind}
          threadId={signals.threadId}
          variant={variant}
          onRespond={handleResponse}
        />
      </form>
    </div>
  );
}

function ElicitationBooleanField({
  label,
  description,
  hasError,
  required,
  checked,
  disabled,
  onCheckedChange,
}: {
  readonly label: string;
  readonly description?: string;
  readonly hasError: boolean;
  readonly required: boolean;
  readonly checked: boolean;
  readonly disabled: boolean;
  readonly onCheckedChange: (checked: boolean) => void;
}) {
  return (
    <>
      <label className="flex cursor-default items-start gap-2.5 text-sm text-foreground has-data-disabled:cursor-not-allowed">
        <Checkbox
          checked={checked}
          disabled={disabled}
          aria-description={description}
          aria-invalid={hasError || undefined}
          className="mt-0.5"
          onCheckedChange={(nextChecked) => {
            onCheckedChange(nextChecked === true);
          }}
        />
        <span className="min-w-0 flex-1 font-medium leading-5">
          {label}
          {required && (
            <span aria-hidden="true" className="ml-0.5 text-destructive">
              *
            </span>
          )}
        </span>
      </label>
      {description && (
        <p className="pl-[1.625rem] text-xs leading-4 text-muted-foreground">
          {description}
        </p>
      )}
    </>
  );
}

function QuestionWriteIn({
  signals,
  fieldKey,
  multiple,
  answered,
  disabled,
  invalid,
}: {
  readonly signals: ElicitationFormSignals;
  readonly fieldKey: string;
  readonly multiple: boolean;
  readonly answered: boolean;
  readonly disabled: boolean;
  readonly invalid: boolean;
}) {
  const { t } = useTranslation();
  const customText = useGet(signals.customText$);
  const setCustomText = useSet(signals.setCustomText$);
  const placeholder = multiple
    ? t(($) => {
        return $.chat.elicitation.addAnswer;
      })
    : t(($) => {
        return $.chat.elicitation.writeIn;
      });
  return (
    <Input
      type="text"
      className="mt-3"
      disabled={disabled}
      maxLength={MCP_ELICITATION_MAX_STRING_VALUE_LENGTH}
      value={
        !answered && Object.hasOwn(customText, fieldKey)
          ? customText[fieldKey]
          : ""
      }
      aria-label={placeholder}
      aria-invalid={(!answered && invalid) || undefined}
      placeholder={placeholder}
      onChange={(event) => {
        setCustomText(fieldKey, event.target.value);
      }}
    />
  );
}

function ElicitationFormField({
  fieldKey,
  children,
  paged,
  field,
  required,
  value: draftValue,
  answered,
  numericText,
  issue,
  disabled,
  onValueChange,
  onNumericTextChange,
  onToggleMultiOption,
}: {
  readonly fieldKey: string;
  readonly children?: React.ReactNode;
  readonly paged: boolean;
  readonly field: McpElicitationField;
  readonly required: boolean;
  readonly value: McpElicitationContentValue | undefined;
  readonly answered: boolean;
  readonly numericText: string;
  readonly issue?: McpElicitationFieldIssue;
  readonly disabled: boolean;
  readonly onValueChange: (
    next: McpElicitationContentValue | undefined,
  ) => void;
  readonly onNumericTextChange: (next: string) => void;
  readonly onToggleMultiOption: (optionValue: string, checked: boolean) => void;
}) {
  const label = field.title ?? fieldKey;
  const value = answered ? undefined : draftValue;
  const hasError = !answered && issue !== undefined;
  const error = issue && (
    <ElicitationFieldError issue={issue} answered={answered} />
  );

  if (field.type === "boolean") {
    return (
      <div className="space-y-1">
        <ElicitationBooleanField
          label={label}
          description={field.description}
          hasError={hasError}
          required={required}
          checked={value === true}
          disabled={disabled}
          onCheckedChange={(checked) => {
            onValueChange(checked);
          }}
        />
        {error}
      </div>
    );
  }

  const header = paged ? (
    field.description && (
      <span className="block text-xs leading-4 text-muted-foreground">
        {field.description}
      </span>
    )
  ) : (
    <span className="block space-y-0.5">
      <span className="block text-sm font-medium leading-5 text-foreground">
        {label}
        {required && (
          <span aria-hidden="true" className="ml-0.5 text-destructive">
            *
          </span>
        )}
      </span>
      {field.description && (
        <span className="block text-xs leading-4 text-muted-foreground">
          {field.description}
        </span>
      )}
    </span>
  );

  const singleSelect = isSingleSelectEnumField(field);
  const control = singleSelect ? (
    <ElicitationSingleSelectControl
      paged={paged}
      label={label}
      description={field.description}
      field={field}
      value={draftValue}
      answered={answered}
      hasError={hasError}
      disabled={disabled}
      onValueChange={onValueChange}
    />
  ) : (
    <ElicitationFieldControl
      label={label}
      description={field.description}
      field={field}
      value={value}
      numericText={numericText}
      hasError={hasError}
      disabled={disabled}
      onValueChange={onValueChange}
      onNumericTextChange={onNumericTextChange}
      onToggleMultiOption={onToggleMultiOption}
    />
  );

  return (
    <div className="space-y-1.5">
      {singleSelect || field.type === "array" ? (
        <>
          {header}
          {control}
          {children}
        </>
      ) : (
        <label className="block space-y-1.5">
          {header}
          {control}
        </label>
      )}

      {error}
    </div>
  );
}

function ElicitationMultiSelectControl({
  label,
  description,
  field,
  value,
  hasError,
  disabled,
  onToggleMultiOption,
}: {
  readonly label: string;
  readonly description?: string;
  readonly field: Extract<McpElicitationField, { type: "array" }>;
  readonly value: McpElicitationContentValue | undefined;
  readonly hasError: boolean;
  readonly disabled: boolean;
  readonly onToggleMultiOption: (optionValue: string, checked: boolean) => void;
}) {
  const options = mcpElicitationFieldOptions(field) ?? [];
  const selected = new Set(Array.isArray(value) ? value : []);
  return (
    <div
      role="group"
      aria-label={label}
      aria-description={description}
      aria-invalid={hasError || undefined}
      className="space-y-2 pt-0.5"
    >
      {options.map((option) => {
        return (
          <label
            key={option.value}
            className="flex cursor-default items-center gap-2.5 text-sm text-foreground has-data-disabled:cursor-not-allowed"
          >
            <Checkbox
              checked={selected.has(option.value)}
              disabled={disabled}
              onCheckedChange={(checked) => {
                onToggleMultiOption(option.value, checked === true);
              }}
            />
            <span className="min-w-0 break-words leading-5">
              {option.label}
            </span>
          </label>
        );
      })}
    </div>
  );
}

function QuestionOption({
  value,
  label,
  index,
}: {
  readonly value: string;
  readonly label: string;
  readonly index: number;
}) {
  return (
    <label className="group relative flex min-h-10 cursor-default items-center gap-2.5 rounded-xl px-2 py-1.5 text-sm hover:bg-state-hover has-data-checked:bg-muted has-data-disabled:cursor-not-allowed">
      <Radio value={value} className="absolute size-6 opacity-0" />
      <span
        aria-hidden="true"
        className="flex size-6 shrink-0 items-center justify-center rounded-full border border-border bg-muted text-xs tabular-nums text-muted-foreground peer-data-checked:border-foreground peer-data-checked:bg-foreground peer-data-checked:text-background peer-focus-visible:ring-2 peer-focus-visible:ring-ring"
      >
        {index + 1}
      </span>
      <span className="min-w-0 break-words leading-5">{label}</span>
      <ArrowRight
        aria-hidden="true"
        className="ml-auto size-4 shrink-0 text-muted-foreground opacity-0 group-hover:opacity-100 peer-focus-visible:opacity-100"
      />
    </label>
  );
}

function ElicitationSingleSelectControl({
  paged,
  label,
  description,
  field,
  value,
  answered,
  hasError,
  disabled,
  onValueChange,
}: {
  readonly paged: boolean;
  readonly label: string;
  readonly description?: string;
  readonly field: McpElicitationField;
  readonly value: McpElicitationContentValue | undefined;
  readonly answered: boolean;
  readonly hasError: boolean;
  readonly disabled: boolean;
  readonly onValueChange: (
    next: McpElicitationContentValue | undefined,
  ) => void;
}) {
  const { t } = useTranslation();
  const options = mcpElicitationFieldOptions(field) ?? [];
  const currentValue = !answered && typeof value === "string" ? value : null;
  if (options.length <= COMPACT_RADIO_OPTION_LIMIT) {
    return (
      <RadioGroup
        value={currentValue ?? ""}
        disabled={disabled}
        aria-label={label}
        aria-description={description}
        aria-invalid={hasError || undefined}
        className="space-y-1 pt-0.5"
        onValueChange={(nextValue) => {
          if (typeof nextValue === "string") {
            onValueChange(nextValue);
          }
        }}
      >
        {options.map((option, index) => {
          if (paged) {
            return (
              <QuestionOption
                key={option.value}
                value={option.value}
                label={option.label}
                index={index}
              />
            );
          }
          return (
            <label
              key={option.value}
              className={cn(
                "flex min-h-10 cursor-default items-center gap-2.5 rounded-lg border px-3 py-2 text-sm text-foreground has-data-disabled:cursor-not-allowed @max-3xs:gap-1.5 @max-3xs:px-1.5",
                currentValue === option.value
                  ? "border-primary bg-muted"
                  : "border-border",
                !disabled && "hover:bg-state-hover",
              )}
            >
              <Radio value={option.value} />
              <span className="min-w-0 break-words leading-5">
                {option.label}
              </span>
            </label>
          );
        })}
      </RadioGroup>
    );
  }

  // Disabling the trigger alone leaves an open menu covering the receipt.
  return (
    <Select
      key={answered ? "answered" : "pending"}
      items={options}
      value={currentValue}
      disabled={disabled}
      onValueChange={(nextValue) => {
        onValueChange(nextValue ?? undefined);
      }}
    >
      <SelectTrigger
        className="grid h-auto min-h-9 grid-cols-[minmax(0,1fr)_auto] py-1.5"
        aria-label={label}
        aria-description={description}
        aria-invalid={hasError || undefined}
      >
        <SelectValue
          className={cn(
            "col-start-1 row-start-1",
            currentValue !== null && "line-clamp-none",
          )}
          placeholder={t(($) => {
            return $.chat.elicitation.selectPlaceholder;
          })}
        />
        {/* Keep the height of the local draft even if another client answered. */}
        {answered && value !== undefined && (
          <span
            aria-hidden="true"
            className="invisible col-start-1 row-start-1"
          >
            {
              options.find((option) => {
                return option.value === value;
              })?.label
            }
          </span>
        )}
      </SelectTrigger>
      <SelectContent className="min-w-(--anchor-width) max-w-(--available-width) wrap-anywhere">
        {options.map((option) => {
          return (
            <SelectItem key={option.value} value={option.value}>
              {option.label}
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
}

function ElicitationTextInputControl({
  label,
  description,
  format,
  value,
  hasError,
  disabled,
  onValueChange,
}: {
  readonly label: string;
  readonly description?: string;
  readonly format?: string;
  readonly value: McpElicitationContentValue | undefined;
  readonly hasError: boolean;
  readonly disabled: boolean;
  readonly onValueChange: (
    next: McpElicitationContentValue | undefined,
  ) => void;
}) {
  const { t } = useTranslation();
  const inputType =
    format === "email"
      ? "email"
      : format === "uri"
        ? "url"
        : format === "date"
          ? "date"
          : "text";

  return (
    <Input
      type={inputType}
      value={typeof value === "string" ? value : ""}
      disabled={disabled}
      placeholder={
        format === "date-time"
          ? t(($) => {
              return $.chat.elicitation.dateTimePlaceholder;
            })
          : undefined
      }
      aria-label={label}
      aria-description={description}
      aria-invalid={hasError || undefined}
      onChange={(event) => {
        onValueChange(event.target.value);
      }}
    />
  );
}

function ElicitationFieldControl({
  label,
  description,
  field,
  value,
  numericText,
  hasError,
  disabled,
  onValueChange,
  onNumericTextChange,
  onToggleMultiOption,
}: {
  readonly label: string;
  readonly description?: string;
  readonly field: Exclude<McpElicitationField, { type: "boolean" }>;
  readonly value: McpElicitationContentValue | undefined;
  readonly numericText: string;
  readonly hasError: boolean;
  readonly disabled: boolean;
  readonly onValueChange: (
    next: McpElicitationContentValue | undefined,
  ) => void;
  readonly onNumericTextChange: (next: string) => void;
  readonly onToggleMultiOption: (optionValue: string, checked: boolean) => void;
}) {
  if (field.type === "array") {
    return (
      <ElicitationMultiSelectControl
        label={label}
        description={description}
        field={field}
        value={value}
        hasError={hasError}
        disabled={disabled}
        onToggleMultiOption={onToggleMultiOption}
      />
    );
  }

  if (field.type === "number" || field.type === "integer") {
    return (
      <Input
        type="number"
        inputMode={field.type === "integer" ? "numeric" : "decimal"}
        step={field.type === "integer" ? 1 : "any"}
        min={field.minimum}
        max={field.maximum}
        value={numericText}
        disabled={disabled}
        aria-label={label}
        aria-description={description}
        aria-invalid={hasError || undefined}
        onChange={(event) => {
          onNumericTextChange(event.target.value);
        }}
      />
    );
  }

  return (
    <ElicitationTextInputControl
      label={label}
      description={description}
      format={"format" in field ? field.format : undefined}
      value={value}
      hasError={hasError}
      disabled={disabled}
      onValueChange={onValueChange}
    />
  );
}
