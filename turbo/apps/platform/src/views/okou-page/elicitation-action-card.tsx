import type { WorkspaceApproval } from "../../signals/chat-page/workspace-approval.ts";
import {
  GoogleApprovalActions,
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
import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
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
  idleGrantStatus$,
  type ElicitationActionSignals,
  type ElicitationFormSignals,
  type ElicitationInFlightAction,
  type ElicitationResponseAction,
  type ElicitationCardReceiptState,
} from "../../signals/chat-page/elicitation-action-block.ts";
import type { PlatformConnectorPermissionMetadata } from "../../signals/connector-domain.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { ROUTES } from "../../signals/route-paths.ts";
import { detach, isAbortError, Reason } from "../../signals/utils.ts";
import { Link } from "../router/link.tsx";
import { connectorCatalogIcon } from "./components/settings/connector-icons.tsx";
import {
  DEFAULT_USER_PERMISSION_GRANT_EXPIRES_IN,
  USER_PERMISSION_GRANT_EXPIRES_IN_OPTIONS,
  parseUserPermissionGrantExpiresIn,
  permissionGrantExpiryText,
} from "../../signals/permission-allow/permission-grant-expiration.ts";
import { allowDurationMenuLabel } from "../computer-access-duration.ts";
import { AllowDurationItems } from "./components/allow-duration.tsx";
import {
  PermissionCard,
  PermissionDecisionButtons,
  PermissionResult,
  ProviderReviewDialog,
} from "./components/permission-card.tsx";
import { now } from "../../lib/time.ts";
import { useCardReceiptLabel } from "./use-card-receipt.ts";
import { ChatActionCardFacts } from "./components/chat-action-card.tsx";
import {
  preventActivationOnSelection,
  startControlSelection,
} from "../components/selects-control-text.ts";
import { ChatCard } from "./components/chat-card.tsx";
import {
  ProviderApprovalSummary,
  ProviderDetails,
  approvalTarget,
  approvalPrompt,
  type ProviderSummary,
  useProviderSummary,
} from "./provider-approval-summary.tsx";
import {
  gmailActionName,
  approvalConnectorName,
  isGmail,
  workspaceAction,
} from "./google-approval-copy.ts";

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
  if (signals.grant) {
    return (
      <div className="@container w-full">
        <ToolGrantCard
          grant={signals.grant}
          signals={signals}
          standalone={variant === "standalone"}
        />
      </div>
    );
  }
  if (signals.member) {
    return (
      <div className="@container w-full">
        <ProviderPermissionCard signals={signals} variant={variant} />
      </div>
    );
  }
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
          variant === "standalone" ? "p-5 sm:p-6" : "p-4",
        )}
      >
        <ElicitationFormResource signals={signals} variant={variant} />
      </ChatCard>
    </div>
  );
}

function useMemberForm(signals: ElicitationActionSignals) {
  const request = useLoadable(signals.form$);
  const form = request.state === "hasData" ? request.data : undefined;
  const answered = useGet(signals.answeredInTranscript$);
  const failed = !answered && request.state === "hasError";
  const loading = !answered && form === undefined && !failed;
  return { form, answered, loading, failed };
}

function usePermissionError(save: boolean) {
  const { t } = useTranslation();
  return t(($) => {
    return save
      ? $.authorization.permission.errors.updateFailed
      : $.chat.elicitation.loadFailed;
  });
}

function PermissionError({ save = false }: { readonly save?: boolean }) {
  const error = usePermissionError(save);
  return (
    <span
      role="alert"
      className="flex items-center gap-1.5 text-xs leading-4 text-destructive"
    >
      <AlertCircle className="size-3.5 shrink-0" aria-hidden />
      <span className="whitespace-normal">{error}</span>
    </span>
  );
}

function useProviderCard(signals: ElicitationActionSignals) {
  const member = useMemberForm(signals);
  const { form } = member;
  const provider = useProviderSummary(signals, form);
  const choices = useWorkspaceChoices(form);
  const status = useGet(form?.grantStatus$ ?? idleGrantStatus$);
  const verify = !!choices && status?.verify === true;
  return { ...member, provider, choices, status, verify };
}

type ProviderCardState = ReturnType<typeof useProviderCard>;

function ProviderDecision({
  inline,
  signals,
  card,
  form,
  choices,
}: {
  readonly inline: boolean;
  readonly signals: ElicitationActionSignals;
  readonly card: ProviderCardState;
  readonly form: ElicitationFormSignals;
  readonly choices: NonNullable<ProviderCardState["choices"]>;
}) {
  return (
    <div className="flex w-full min-w-0 items-center justify-end gap-2 text-sm">
      {card.verify ? (
        <ElicitationFormLoading
          signals={signals}
          unavailable={false}
          failed
          compact
        />
      ) : (
        <GrantActions
          inline={inline}
          signals={signals}
          form={form}
          choices={choices}
          forward={card.provider.forward}
        />
      )}
    </div>
  );
}

function ProviderPermissionCard({
  signals,
  variant,
}: {
  readonly signals: ElicitationActionSignals;
  readonly variant: ElicitationActionCardVariant;
}) {
  const card = useProviderCard(signals);
  if (variant !== "standalone") {
    return <InlineProviderCard signals={signals} card={card} />;
  }
  const { form, provider, choices, verify } = card;
  return (
    <ChatCard
      data-testid="elicitation-action-card"
      className="grid w-full min-w-0 items-start p-5 sm:p-6"
    >
      {form && choices ? (
        <div className="grid min-w-0 gap-4">
          <ProviderApprovalSummary
            provider={provider}
            message={form.payload.message}
          />
          {choices.description && (
            <p className="text-sm text-muted-foreground wrap-anywhere mac-window:select-text">
              {approvalPrompt(choices.description)}
            </p>
          )}
          {verify && <PermissionError save />}
          <ProviderDecision
            inline={false}
            signals={signals}
            card={card}
            form={form}
            choices={choices}
          />
          <ConversationLink threadId={form.threadId} />
        </div>
      ) : (
        <ElicitationFormResource
          signals={signals}
          variant={variant}
          provider={provider}
        />
      )}
    </ChatCard>
  );
}

/** What the request is about, when its title has not already said so. */
function providerTarget({ form, provider, choices }: ProviderCardState) {
  if (form && choices) {
    return (
      approvalTarget(provider, form.payload.message) ||
      (provider.question && provider.name)
    );
  }
  return provider.question
    ? provider.name
    : (provider.title ?? form?.payload.message);
}

function InlineProviderCard({
  signals,
  card,
}: {
  readonly signals: ElicitationActionSignals;
  readonly card: ProviderCardState;
}) {
  const { form, answered, loading, failed, provider, choices, status, verify } =
    card;
  const { t } = useTranslation();
  const error = usePermissionError(verify);
  const target = providerTarget(card);
  const missingDetails =
    answered && !form && !provider.question && !provider.name && !target;
  return (
    <PermissionCard
      testId="elicitation-action-card"
      busy={loading || !!(status?.locked && !status.decided)}
      icon={provider.icon}
      connectorName={provider.name}
      question={
        missingDetails
          ? t(($) => {
              return $.chat.elicitation.grantHistory;
            })
          : provider.question
      }
      description={
        missingDetails ? (
          t(($) => {
            return $.chat.elicitation.grantDetailsUnavailable;
          })
        ) : (
          <ChatActionCardFacts facts={[target, provider.account]} />
        )
      }
      details={
        form &&
        choices && (
          <ProviderDetails
            provider={provider}
            message={form.payload.message}
            description={choices.description}
          />
        )
      }
      error={(failed || verify) && error}
    >
      {form && choices ? (
        <ProviderDecision
          inline
          signals={signals}
          card={card}
          form={form}
          choices={choices}
        />
      ) : form ? (
        <ProviderReview form={form} signals={signals} provider={provider} />
      ) : answered ? (
        <GrantReceipt signals={signals} forward={provider.forward} />
      ) : (
        <ElicitationFormLoading
          signals={signals}
          unavailable={form === null}
          failed={failed}
          compact
        />
      )}
    </PermissionCard>
  );
}

function ProviderReview({
  provider,
  form,
  signals,
}: {
  readonly provider: ProviderSummary;
  readonly form: ElicitationFormSignals;
  readonly signals: ElicitationActionSignals;
}) {
  const { t } = useTranslation();
  const receipt = resolveReceiptViewState(useLoadable(form.receipt$));
  const decision = useGet(form.savedDecision$);
  const answered = useGet(form.answeredInTranscript$);
  if (answered || receipt === "submitted") {
    return (
      <GrantReceipt
        signals={signals}
        decision={decision}
        forward={provider.forward}
      />
    );
  }
  if (receipt === "unavailable") {
    return (
      <span role="status" className="text-sm text-muted-foreground">
        {t(($) => {
          return $.chat.actionUnavailable.title;
        })}
      </span>
    );
  }
  // Keep the request in the thread registry while its review is dismissed.
  return (
    <ProviderReviewDialog resume={decision !== null}>
      <div className="@container grid min-w-0">
        <ElicitationCardContent
          signals={form}
          provider={provider}
          variant="inline"
          receiptState={receipt}
        />
      </div>
    </ProviderReviewDialog>
  );
}

function ElicitationFormResource({
  signals,
  provider,
  variant,
}: {
  readonly provider?: ProviderSummary;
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
  return form ? (
    <ElicitationActionCardBody
      signals={form}
      variant={variant}
      provider={provider}
    />
  ) : (
    status
  );
}

function ElicitationFormLoading({
  signals,
  unavailable,
  failed,
  compact,
}: {
  readonly signals: ElicitationActionSignals;
  readonly unavailable: boolean;
  readonly failed: boolean;
  readonly compact?: boolean;
}) {
  const { t } = useTranslation();
  const answered = useGet(signals.answeredInTranscript$);
  const viewSignal = useViewSignal();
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
  if (!failed && signals.member) {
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
  const retry = (
    <Button
      variant="neutral"
      className="shrink-0 px-3"
      onClick={() => {
        load(viewSignal);
      }}
    >
      {t(($) => {
        return $.chat.workspace.retry;
      })}
    </Button>
  );
  return compact ? (
    retry
  ) : (
    <div className="flex items-center gap-3" role="alert">
      <AlertCircle className="size-5 shrink-0 text-destructive" aria-hidden />
      <span className="min-w-0 flex-1 text-sm font-medium">
        {t(($) => {
          return $.chat.elicitation.loadFailed;
        })}
      </span>
      {retry}
    </div>
  );
}

type Grant = NonNullable<ElicitationActionSignals["grant"]>;

function useGrantSummary(
  grant: Grant,
  metadata: PlatformConnectorPermissionMetadata | null,
) {
  const { t } = useTranslation();
  const { slug, toolName } = grant.target;
  const gmail = isGmail(slug);
  const remediation = useGoogleRemediation(slug);
  const name = gmail
    ? t(($) => {
        return $.chat.elicitation.gmail.name;
      })
    : approvalConnectorName(slug, metadata?.label, remediation);
  const description =
    (gmail && gmailActionName(toolName, t)) ||
    metadata?.permissions.find((item) => {
      return item.name === toolName;
    })?.description ||
    t(
      ($) => {
        return $.chat.permissions.actionDescription;
      },
      {
        action: t(($) => {
          return $.chat.permissions.allow;
        }),
        permissionName: toolName,
      },
    );

  return { name, description };
}

function ToolGrantCard({
  signals,
  grant,
  standalone,
}: {
  readonly grant: Grant;
  readonly signals: ElicitationActionSignals;
  readonly standalone: boolean;
}) {
  const { t } = useTranslation();
  const { form, answered, loading, failed } = useMemberForm(signals);
  const meta = useLoadable(grant.metadata$);
  const metadata = meta.state === "hasData" ? meta.data : null;
  const { slug } = grant.target;
  const { name, description } = useGrantSummary(grant, metadata);
  const status = useGet(form?.grantStatus$ ?? grant.history$);
  const { locked, decided, approved, verify } = status;
  const error = usePermissionError(verify);
  const scope = t(($) => {
    return $.chat.elicitation.grantScopeSummary;
  });
  const lifetime = approved ? (
    <GrantExpiry grant={grant} fallback={scope} />
  ) : (
    scope
  );
  return (
    <>
      <PermissionCard
        testId="elicitation-action-card"
        busy={loading || (locked && !decided)}
        icon={metadata?.icon ?? connectorCatalogIcon(slug)}
        question={t(
          ($) => {
            return $.chat.permissions.toolTitle;
          },
          { connectorName: name },
        )}
        description={<ChatActionCardFacts facts={[description, lifetime]} />}
        details={
          <>
            <p className="font-medium">{description}</p>
            <p className="text-muted-foreground">
              {t(($) => {
                return $.chat.elicitation.grantScope;
              })}
            </p>
          </>
        }
        error={(failed || verify) && error}
      >
        <div className="flex w-full min-w-0 items-center justify-end gap-2 text-sm">
          {form && !verify ? (
            <GrantActions inline={!standalone} signals={signals} form={form} />
          ) : answered ? (
            <GrantReceipt signals={signals} />
          ) : (
            <ElicitationFormLoading
              signals={signals}
              unavailable={form === null}
              failed={failed || verify}
              compact
            />
          )}
        </div>
      </PermissionCard>
      {standalone && form && <ConversationLink threadId={form.threadId} />}
    </>
  );
}

function GrantReceipt({
  signals,
  decision,
  forward,
}: {
  readonly forward?: boolean;
  readonly signals: ElicitationActionSignals;
  readonly decision?: "approved" | "refused" | null;
}) {
  const { t } = useTranslation();
  const recorded = useGet(signals.toolReceipt$);
  const followup = useGet(signals.followup$);
  const failure = useCardReceiptLabel(followup === "sent" ? null : followup);
  const result =
    decision ?? (recorded && (recorded.refused ? "refused" : "approved"));
  if (!result) {
    return (
      <span role="status" className="text-sm text-muted-foreground">
        {failure ??
          t(($) => {
            return $.chat.elicitation.grantAnswered;
          })}
      </span>
    );
  }
  const allowed = result === "approved";
  return (
    <div className="ml-auto flex min-w-0 flex-col items-end">
      <PermissionResult allowed={allowed}>
        {t(($) => {
          return !allowed
            ? $.chat.permissions.denied
            : forward
              ? // The callback authorizes a resume. Only Gmail can confirm the forward.
                $.chat.elicitation.gmail.forwardAllowed
              : $.chat.permissions.allowed;
        })}
      </PermissionResult>
      {failure && <span className="text-xs text-destructive">{failure}</span>}
    </div>
  );
}

function GrantExpiry({
  grant,
  fallback,
}: {
  readonly grant: Grant;
  readonly fallback: string;
}) {
  const expiresAt = useLoadable(grant.expiresAt$);
  const expiry =
    expiresAt.state === "hasData" && expiresAt.data
      ? permissionGrantExpiryText(expiresAt.data, now())
      : null;
  return expiry ? (
    <span className="text-amber-700 dark:text-amber-400">{expiry}</span>
  ) : (
    fallback
  );
}

function SavedDecisionAlert({
  saved,
}: {
  readonly saved: "approved" | "refused";
}) {
  const { t } = useTranslation();
  return (
    <span role="alert" className="text-xs leading-4 text-destructive">
      {t(($) => {
        return saved === "approved"
          ? $.authorization.permissionBatch.continueFailed
          : $.chat.elicitation.notifyRefusalFailed;
      })}
    </span>
  );
}

function SavedGrantActions({
  saved,
  alertKind,
  pending,
  busy,
  notify,
}: {
  readonly saved: "approved" | "refused";
  readonly alertKind: "load" | "submit" | null;
  readonly pending: boolean;
  readonly busy: boolean;
  readonly notify: () => void;
}) {
  const { t } = useTranslation();
  return (
    <>
      {alertKind === "submit" && <SavedDecisionAlert saved={saved} />}
      {alertKind === "load" && <ElicitationFormAlert kind={alertKind} />}
      <Button
        variant="neutral"
        className="shrink-0 px-3"
        pending={pending}
        disabled={busy}
        onClick={notify}
      >
        {alertKind
          ? t(($) => {
              return $.chat.workspace.retry;
            })
          : t(($) => {
              return saved === "approved"
                ? $.chat.elicitation.notifyApproval
                : $.chat.elicitation.notifyRefusal;
            })}
      </Button>
    </>
  );
}

function GrantActions({
  inline,
  form,
  signals,
  choices,
  forward,
}: {
  readonly inline: boolean;
  readonly forward?: boolean;
  readonly signals: ElicitationActionSignals;
  readonly form: ElicitationFormSignals;
  readonly choices?: WorkspaceApproval;
}) {
  const { t } = useTranslation();
  const selected = useGet(form.draft$).approval_choice;
  const receipt = resolveReceiptViewState(useLoadable(form.receipt$));
  const {
    viewSignal,
    respond,
    inFlightAction: pending,
    savedDecision: saved,
    isAnswered,
    unavailable,
    controlsDisabled: busy,
    alertKind,
  } = useElicitationResponse(form, receipt);
  if (isAnswered) {
    return (
      <GrantReceipt signals={signals} decision={saved} forward={forward} />
    );
  }
  if (unavailable) {
    return (
      <span role="status" className="text-muted-foreground">
        {t(($) => {
          return $.chat.actionUnavailable.title;
        })}
      </span>
    );
  }
  if (saved) {
    return (
      <SavedGrantActions
        saved={saved}
        alertKind={alertKind}
        busy={busy}
        pending={pending === "notify"}
        notify={() => {
          detach(respond({ action: "notify" }, viewSignal), Reason.DomCallback);
        }}
      />
    );
  }
  if (alertKind) {
    return (
      <>
        <PermissionError save={alertKind === "submit"} />
        <ElicitationFormLoading
          signals={signals}
          unavailable={false}
          failed
          compact
        />
      </>
    );
  }
  if (choices) {
    return (
      <GoogleApprovalActions
        inline={inline}
        choices={choices}
        action={
          form.payload.source && form.toolContext
            ? workspaceAction(form.payload.source, form.toolContext)
            : undefined
        }
        busy={busy}
        submitting={
          pending === "accept" && typeof selected === "string"
            ? selected
            : undefined
        }
        choose={(approvalChoice) => {
          detach(
            respond({ action: "accept", approvalChoice }, viewSignal),
            Reason.DomCallback,
          );
        }}
      />
    );
  }
  return (
    signals.grant && (
      <ToolGrantButtons
        inline={inline}
        form={form}
        busy={busy}
        pending={pending}
        deny={() => {
          detach(
            respond({ action: "decline" }, viewSignal),
            Reason.DomCallback,
          );
        }}
        allow={(duration) => {
          detach(
            respond({ action: "accept", duration }, viewSignal),
            Reason.DomCallback,
          );
        }}
      />
    )
  );
}

function ToolGrantButtons({
  inline,
  form,
  busy,
  pending,
  deny,
  allow,
}: {
  readonly inline: boolean;
  readonly form: ElicitationFormSignals;
  readonly busy: boolean;
  readonly pending: ElicitationInFlightAction;
  readonly deny: () => void;
  readonly allow: (duration: UserPermissionGrantExpiresIn) => void;
}) {
  // The answer being sent, or the last one that failed, keeps its duration.
  const chosen = useGet(form.draft$).duration;
  const updateFieldValue = useSet(form.updateFieldValue$);
  const duration =
    parseUserPermissionGrantExpiresIn(
      typeof chosen === "string" ? chosen : null,
    ) ?? DEFAULT_USER_PERMISSION_GRANT_EXPIRES_IN;
  return (
    <PermissionDecisionButtons
      inline={inline}
      disabled={busy}
      pending={
        pending === "decline"
          ? "deny"
          : pending === "accept"
            ? "allow"
            : undefined
      }
      deny={deny}
      allowLabel={allowDurationMenuLabel(duration)}
      allowMenu={
        <AllowDurationItems
          options={USER_PERMISSION_GRANT_EXPIRES_IN_OPTIONS}
          value={duration}
          select={(value) => {
            updateFieldValue("duration", value, false);
          }}
          allow={allow}
        />
      }
      allow={() => {
        allow(duration);
      }}
    />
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
  provider,
  variant,
}: {
  readonly provider?: ProviderSummary;
  readonly signals: ElicitationFormSignals;
  readonly variant: ElicitationActionCardVariant;
}) {
  const { t } = useTranslation();
  const receiptState = resolveReceiptViewState(useLoadable(signals.receipt$));
  return (
    <>
      <ElicitationCardContent
        provider={provider}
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
  payload,
}: {
  readonly payload: McpElicitationPayload;
}) {
  const { source, title, message } = payload;
  return (
    <div className="flex items-start gap-3">
      <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40 text-muted-foreground @max-3xs:hidden">
        <ClipboardList className="h-4 w-4" aria-hidden="true" />
      </div>
      <div className="min-w-0 flex-1 space-y-1">
        {(title || source) && (
          <div className="flex flex-wrap items-center gap-2">
            {title && (
              <h3 className="text-[0.9375rem] font-medium leading-5 text-foreground mac-window:select-text">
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
        <p className="whitespace-pre-wrap break-words text-sm leading-5 text-muted-foreground mac-window:select-text">
          {message}
        </p>
      </div>
    </div>
  );
}

interface ElicitationFormButtonsProps {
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
  decision,
  answered,
  alertKind,
  threadId,
  variant,
  ...buttonProps
}: ElicitationFormButtonsProps & {
  readonly decision?: "approved" | "refused" | null;
  readonly answered: boolean;
  readonly alertKind: "load" | "submit" | null;
  readonly threadId: string;
  readonly variant: ElicitationActionCardVariant;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col items-start gap-2 pt-1 @md:flex-row @md:items-center">
      <div className="flex w-full min-w-0 flex-1 flex-wrap items-center gap-2">
        {/* Both states size the same grid cell, including when translated actions wrap. */}
        <div
          className={cn(
            "grid min-w-0 items-center",
            buttonProps.question && "w-full",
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
            role={answered && !decision ? "status" : undefined}
            aria-hidden={!answered}
            className="col-start-1 row-start-1 flex items-center gap-2 text-sm text-foreground aria-hidden:invisible"
          >
            {decision ? (
              <PermissionResult allowed={decision === "approved"}>
                {t(($) => {
                  return decision === "approved"
                    ? $.chat.permissions.allowed
                    : $.chat.permissions.denied;
                })}
              </PermissionResult>
            ) : (
              <>
                <CheckCircle2
                  className="size-4 shrink-0 text-brand-text"
                  aria-hidden="true"
                />
                {t(($) => {
                  return $.chat.elicitation.submitted;
                })}
              </>
            )}
          </div>
        </div>
        {!answered && buttonProps.savedDecision && alertKind === "submit" ? (
          <SavedDecisionAlert saved={buttonProps.savedDecision} />
        ) : (
          <ElicitationFormAlert kind={answered ? null : alertKind} />
        )}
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

function useWorkspaceChoices(form: ElicitationFormSignals | null | undefined) {
  const remediation = useGoogleRemediation(form?.payload.source);
  // The tool context comes from the authenticated confirmation, never from chat text.
  if (!form?.toolContext) {
    return;
  }
  const { payload } = form;
  return remediation && payload.source && WORKSPACE_SOURCE.test(payload.source)
    ? form.workspaceApproval
    : undefined;
}

function ElicitationFields({
  entries,
  paged,
  autoAdvance,
  signals,
  answered,
  disabled,
}: {
  readonly signals: ElicitationFormSignals;
  readonly entries: readonly [string, McpElicitationField][];
  readonly autoAdvance: boolean;
  readonly paged: boolean;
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
      {entries.length > 0 && (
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
          {title && (
            <h3 className="text-sm font-medium mac-window:select-text">
              {title}
            </h3>
          )}
          {source && (
            <Badge className="max-w-full whitespace-normal break-words">
              {source}
            </Badge>
          )}
          {progress}
        </div>
      )}
      {message !== DEFAULT_QUESTION_MESSAGE && (
        <p className="whitespace-pre-wrap text-sm text-muted-foreground mac-window:select-text">
          {message}
        </p>
      )}
      <div className="flex items-start gap-2">
        {field.type !== "boolean" && (
          <h3
            className="min-w-0 py-1 text-sm font-medium leading-5 mac-window:select-text"
            aria-live="polite"
          >
            {field.title ?? key}
            {field.type === "array" && (
              <span className="ml-2 text-xs font-normal text-muted-foreground mac-window:select-none">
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
  const viewSignal = useViewSignal();
  const answeredInTranscript = useGet(signals.answeredInTranscript$);
  const inFlightAction = useGet(signals.inFlightAction$);
  const [responseOp, respond] = useLoadableSet(signals.respond$);
  const decision = useGet(signals.savedDecision$);

  const busy = inFlightAction !== null || responseOp.state === "loading";
  const isAnswered = answeredInTranscript || receiptState === "submitted";
  // Keep the original action visible until both writes settle.
  const savedDecision =
    !isAnswered && busy && inFlightAction !== "notify" ? null : decision;
  const unavailable = receiptState === "unavailable";
  const controlsDisabled =
    busy || isAnswered || receiptState === "loading" || unavailable;
  const alertKind: "submit" | "load" | null = mutationFailed(responseOp)
    ? "submit"
    : receiptState === "error"
      ? "load"
      : null;

  return {
    viewSignal,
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
  provider,
  variant,
  receiptState,
}: {
  readonly provider?: ProviderSummary;
  readonly signals: ElicitationFormSignals;
  readonly variant: ElicitationActionCardVariant;
  readonly receiptState: ElicitationReceiptViewState;
}) {
  const {
    viewSignal,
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
  const handleResponse = (action: ElicitationResponseAction) => {
    if (!controlsDisabled && (action !== "accept" || !needsChoice)) {
      detach(respond({ action }, viewSignal), Reason.DomCallback);
    }
  };

  const handleSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (controlsDisabled) {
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
      ) : provider ? (
        <ProviderApprovalSummary
          provider={provider}
          message={payload.message}
        />
      ) : (
        <ElicitationCardHeader payload={payload} />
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
          answered={isAnswered || savedDecision !== null}
          disabled={controlsDisabled || savedDecision !== null}
        />
        <ElicitationFormFooter
          decision={provider && isAnswered ? savedDecision : undefined}
          answered={isAnswered}
          savedDecision={savedDecision}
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
      <label
        onPointerDown={startControlSelection}
        onClick={preventActivationOnSelection}
        className="flex cursor-default items-start gap-2.5 text-sm text-foreground has-data-disabled:cursor-not-allowed"
      >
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
        <span className="min-w-0 flex-1 font-medium leading-5 mac-window:select-text">
          {label}
          {required && (
            <span aria-hidden="true" className="ml-0.5 text-destructive">
              *
            </span>
          )}
        </span>
      </label>
      {description && (
        <p className="pl-[1.625rem] text-xs leading-4 text-muted-foreground mac-window:select-text">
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
      <span className="block text-xs leading-4 text-muted-foreground mac-window:select-text">
        {field.description}
      </span>
    )
  ) : (
    <span className="block space-y-0.5 mac-window:select-text">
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
        <label
          onPointerDown={startControlSelection}
          onClick={preventActivationOnSelection}
          className="block space-y-1.5"
        >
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
