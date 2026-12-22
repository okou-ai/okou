import {
  isSingleSelectEnumField,
  mcpElicitationFieldOptions,
  type McpElicitationPayload,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { useTranslation } from "react-i18next";
import {
  workspaceLabel,
  type workspaceAction,
} from "./google-approval-copy.ts";
import { Button } from "@okouai/ui";
import { useLastResolved } from "ccstate-react";
import { ArrowRight, ShieldCheck } from "lucide-react";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";

export function useGoogleRemediation() {
  return (
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.GoogleOAuthRemediation
    ] === true
  );
}

// Never infer grants from the tool name or cache choices from earlier calls.
export function workspaceChoices(payload: McpElicitationPayload) {
  const persistentScopes = new Set([
    "ALLOW_RESOURCE_ALWAYS",
    "ALLOW_TOOL_ALWAYS",
    "ALLOW_AUDIENCE_ALWAYS",
    "ALLOW_OWNER_ALWAYS",
  ]);

  const { properties } = payload.requestedSchema;
  const field = properties.approval_choice;
  if (
    !field ||
    Object.keys(properties).length !== 1 ||
    !isSingleSelectEnumField(field)
  ) {
    return;
  }
  const options = mcpElicitationFieldOptions(field);
  if (!options) {
    return;
  }
  const allow = options.find((option) => {
    return option.value === "ALLOW_ONCE";
  });
  const deny = options.find((option) => {
    return option.value === "DENY_ONCE";
  });
  const persistent = options.filter((option) => {
    return persistentScopes.has(option.value);
  });
  if (!allow || !deny || persistent.length + 2 !== options.length) {
    return;
  }
  return {
    allow,
    deny,
    persistent,
    title: field.title,
    description: field.description,
  };
}

export interface GoogleChoiceProps {
  readonly choices: NonNullable<ReturnType<typeof workspaceChoices>>;
  readonly choose: (value: string) => void;
  readonly submitting?: string;
  readonly showTitle?: boolean;
  readonly action?: ReturnType<typeof workspaceAction>;
}

export function GoogleApprovalButtons({
  choices,
  choose,
  busy,
  submitting,
  showTitle = true,
  action,
}: GoogleChoiceProps & { readonly busy: boolean }) {
  const { t } = useTranslation();
  const options = [choices.allow, ...choices.persistent, choices.deny];
  return (
    <>
      {showTitle && (
        <div className="flex w-full min-w-0 items-start gap-2 text-sm font-medium">
          <ShieldCheck
            aria-hidden
            className="mt-0.5 size-4 shrink-0 text-brand-text"
          />
          {choices.title}
        </div>
      )}
      <div className="grid w-full min-w-0 gap-2">
        {options.map((option) => {
          return (
            <Button
              key={option.value}
              type="button"
              variant={
                option.value === choices.allow.value
                  ? "default"
                  : option.value === choices.deny.value
                    ? "quiet"
                    : "neutral"
              }
              className="h-auto min-h-11 w-full justify-between gap-3 whitespace-normal break-words px-3 py-2.5 text-left leading-5"
              disabled={busy}
              pending={submitting === option.value}
              onClick={() => {
                choose(option.value);
              }}
            >
              <span className="min-w-0">
                {workspaceLabel(option, action, t)}
              </span>
              <ArrowRight aria-hidden className="shrink-0" />
            </Button>
          );
        })}
      </div>
    </>
  );
}
