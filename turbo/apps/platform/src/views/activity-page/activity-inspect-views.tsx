import { Loader2 } from "lucide-react";
import {
  surfaceVariants,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";
import {
  MODEL_PROVIDER_LABELS,
  modelProviderTypeSchema,
  type ModelProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import { formatRunFailureForExternalSurface } from "@okouai/api-contracts/contracts/errors";
import {
  getTriggerSourceLabel,
  type LogStatus,
  type TriggerSource,
  type AgentEvent,
  type LogDetail,
} from "../../signals/okou-page/log-types.ts";
import {
  eventGroupKey,
  type EventGroup,
} from "../../signals/activity-page/log-detail-utils";
import { localizedRunError } from "../../lib/run-error.ts";
import { Markdown } from "../components/markdown.tsx";
import { DiscordMark } from "../okou-page/components/discord-mark.tsx";
import { EventGroupCard } from "../okou-page/components/log-views/event-group-card.tsx";
import { StatusBadge } from "../okou-page/components/log-views/status-badge.tsx";
import { StatusDot } from "../okou-page/components/log-views/status-dot.tsx";

function RunFailureBanner({
  detail,
}: {
  detail: Pick<LogDetail, "status" | "modelProvider" | "failureReason">;
}) {
  const { t } = useTranslation();
  const modelProviderType = modelProviderTypeSchema.safeParse(
    detail.modelProvider,
  ).data;
  const message =
    detail.status === "timeout"
      ? t(($) => {
          return $.activity.statuses.timeout;
        })
      : formatRunFailureForExternalSurface({
          failureReason: detail.failureReason,
          modelProviderType,
          claudeCodeCredentialRecovery: {
            modelProviderType,
            modelProvidersUrl: "/?settings=model",
          },
        });
  return (
    <div className="mt-2 rounded-lg bg-destructive/10 px-3 py-2 text-sm text-destructive break-words whitespace-pre-wrap">
      {localizedRunError(message)}
    </div>
  );
}

// oxlint-disable-next-line max-lines-per-function
export function ActivityHeaderCard({
  displayName,
  status,
  triggerSource,
  detail,
  duration,
  time,
  showModelDetail,
}: {
  displayName: string;
  status: LogStatus;
  triggerSource: TriggerSource | null;
  detail: {
    id: string;
    modelProvider?: string | null;
    selectedModel?: string | null;
    framework?: string | null;
    failureReason?: LogDetail["failureReason"];
  };
  duration: string | null | undefined;
  time: string;
  events?: AgentEvent[];
  showModelDetail: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div className={surfaceVariants({ className: "shrink-0 px-4 py-3" })}>
      <div className="flex flex-col gap-1.5">
        <div className="flex items-center gap-2">
          <h2 className="text-base font-semibold tracking-tight text-foreground truncate min-w-0 flex-1">
            {displayName}
          </h2>
        </div>
        <div className="flex flex-wrap items-center gap-y-1 text-sm">
          <div className="flex items-center gap-1.5 pr-3">
            <span className="text-muted-foreground shrink-0">
              {t(($) => {
                return $.activity.detail.fields.status;
              })}
            </span>
            <StatusBadge status={status} shellStyle />
          </div>
          <span
            className="w-px h-3.5 shrink-0 bg-divider self-center"
            aria-hidden
          />
          {triggerSource && (
            <>
              <div className="flex items-center gap-1.5 px-3">
                <span className="text-muted-foreground shrink-0">
                  {t(($) => {
                    return $.activity.detail.fields.source;
                  })}
                </span>
                <span className="inline-flex items-center gap-1.5 text-foreground whitespace-nowrap">
                  {triggerSource === "discord" && <DiscordMark size={15} />}
                  {getTriggerSourceLabel(triggerSource)}
                </span>
              </div>
              <span
                className="w-px h-3.5 shrink-0 bg-divider self-center"
                aria-hidden
              />
            </>
          )}
          {(detail.modelProvider || detail.framework) && (
            <>
              <div className="flex items-center gap-1.5 px-3">
                <span className="text-muted-foreground shrink-0">
                  {t(($) => {
                    return $.activity.detail.fields.model;
                  })}
                </span>
                {showModelDetail && detail.selectedModel ? (
                  <TooltipProvider>
                    <Tooltip>
                      <TooltipTrigger
                        render={
                          <span className="text-foreground whitespace-nowrap cursor-default">
                            {detail.selectedModel}
                          </span>
                        }
                      />
                      <TooltipContent>
                        {t(
                          ($) => {
                            return $.activity.detail.modelProvidedBy;
                          },
                          {
                            model: detail.selectedModel,
                            provider: detail.modelProvider
                              ? (MODEL_PROVIDER_LABELS[
                                  detail.modelProvider as ModelProviderType
                                ] ?? detail.modelProvider)
                              : detail.framework,
                          },
                        )}
                      </TooltipContent>
                    </Tooltip>
                  </TooltipProvider>
                ) : (
                  <span className="text-foreground whitespace-nowrap">
                    {detail.modelProvider
                      ? (MODEL_PROVIDER_LABELS[
                          detail.modelProvider as ModelProviderType
                        ] ?? detail.modelProvider)
                      : detail.framework}
                  </span>
                )}
              </div>
              <span
                className="w-px h-3.5 shrink-0 bg-divider self-center"
                aria-hidden
              />
            </>
          )}
          <div className="flex items-center gap-1.5 px-3">
            <span className="text-muted-foreground shrink-0">
              {t(($) => {
                return $.activity.detail.fields.duration;
              })}
            </span>
            <span className="text-foreground whitespace-nowrap">
              {duration ?? "—"}
            </span>
          </div>
          <span
            className="w-px h-3.5 shrink-0 bg-divider self-center"
            aria-hidden
          />
          <div className="flex items-center gap-1.5 px-3">
            <span className="text-muted-foreground shrink-0">
              {t(($) => {
                return $.activity.detail.fields.time;
              })}
            </span>
            <span className="text-foreground whitespace-nowrap">{time}</span>
          </div>
        </div>
      </div>
      {(status === "failed" || status === "timeout") && (
        <RunFailureBanner
          detail={{
            status,
            modelProvider: detail.modelProvider ?? null,
            failureReason: detail.failureReason,
          }}
        />
      )}
    </div>
  );
}

export function StepsList({
  prompt,
  appendSystemPrompt,
  groups,
  stepSearch,
  isLoading,
  startedAt,
}: {
  prompt: string;
  appendSystemPrompt: string;
  groups: EventGroup[];
  stepSearch: string;
  isLoading: boolean;
  startedAt?: string | null;
}) {
  const { t } = useTranslation();
  const normalizedStepSearch = stepSearch.trim();
  const hasSystemPrompt = appendSystemPrompt.trim().length > 0;
  const hasPrompt = prompt.trim().length > 0;
  const hasContent = hasSystemPrompt || hasPrompt || groups.length > 0;
  return (
    <div className="min-w-0">
      {hasSystemPrompt && (
        <PromptCard
          label={t(($) => {
            return $.activity.detail.steps.systemPrompt;
          })}
          prompt={appendSystemPrompt}
          showConnector={hasPrompt || groups.length > 0}
        />
      )}
      {hasPrompt && (
        <PromptCard
          label={t(($) => {
            return $.activity.detail.steps.userPrompt;
          })}
          prompt={prompt}
          showConnector={groups.length > 0}
        />
      )}
      {isLoading ? (
        <div className="flex justify-center py-8">
          <Loader2 size={20} className="animate-spin text-muted-foreground" />
        </div>
      ) : groups.length === 0 && !hasContent ? (
        <div className="py-8 text-center text-muted-foreground">
          {t(($) => {
            return $.activity.detail.steps.noEvents;
          })}
        </div>
      ) : (
        groups.map((group, index) => {
          return (
            <EventGroupCard
              key={eventGroupKey(group)}
              group={group}
              searchTerm={normalizedStepSearch}
              showConnector={index < groups.length - 1}
              startedAt={startedAt}
            />
          );
        })
      )}
    </div>
  );
}

function summarizePrompt(prompt: string): string {
  const lines = prompt.split("\n");
  for (let i = lines.length - 1; i >= 0; i--) {
    const line = lines[i].trim();
    if (
      line.length > 0 &&
      !line.startsWith("#") &&
      !line.startsWith("---") &&
      !line.startsWith("- ") &&
      !line.startsWith("[file]") &&
      !line.startsWith("[Web file]") &&
      !line.startsWith("[Slack file]") &&
      !line.startsWith("[ID]") &&
      !line.startsWith("[Dimensions]") &&
      !line.startsWith("[URL]")
    ) {
      return line.length > 80 ? `${line.slice(0, 77)}...` : line;
    }
  }
  const first =
    lines
      .find((l) => {
        return l.trim().length > 0;
      })
      ?.trim() ?? "";
  return first.length > 80 ? `${first.slice(0, 77)}...` : first;
}

function PromptCard({
  label,
  prompt,
  showConnector,
}: {
  label?: string;
  prompt: string;
  showConnector: boolean;
}) {
  const summary = summarizePrompt(prompt);

  return (
    <div className="relative">
      {showConnector && (
        <div
          className="absolute left-[3px] top-6 bottom-[-8px] w-[1px] bg-divider/70"
          aria-hidden="true"
        />
      )}
      <details className="group relative py-2">
        <summary className="cursor-default list-none">
          <div className="flex gap-2 items-center">
            <StatusDot variant="neutral" />
            <span className="font-semibold text-sm text-foreground shrink-0">
              {label}
            </span>
            <span className="text-sm text-muted-foreground truncate">
              {summary}
            </span>
          </div>
        </summary>
        <div className="absolute left-[2px] top-[2.25rem] bottom-0 w-[1px] bg-divider/70 group-open:block hidden" />
        <div className="ml-[18px] mt-2">
          <Markdown source={prompt} />
        </div>
      </details>
    </div>
  );
}
