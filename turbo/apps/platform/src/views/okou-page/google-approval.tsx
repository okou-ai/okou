import {
  isSingleSelectEnumField,
  mcpElicitationFieldOptions,
  type McpElicitationPayload,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  Button,
  DropdownMenu,
  DropdownMenuTrigger,
  DropdownMenuContent,
  DropdownMenuItem,
  cn,
} from "@okouai/ui";
import { useLastResolved } from "ccstate-react";
import { ChevronDown, ShieldCheck } from "lucide-react";
import { useTranslation } from "react-i18next";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";

export function useGoogleRemediation() {
  return (
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.GoogleOAuthRemediation
    ] === true
  );
}

export const approvalButtonClass =
  "bg-foreground text-background hover:bg-foreground-hover active:bg-foreground-pressed";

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
}

export function GoogleApprovalButtons({
  choices,
  choose,
  busy,
  submitting,
}: GoogleChoiceProps & { readonly busy: boolean }) {
  const { t } = useTranslation();
  const split = choices.persistent.length > 0;
  const menuLabel = t(($) => {
    return $.chat.elicitation.selectPlaceholder;
  });
  return (
    <>
      <div className="mr-auto flex min-w-0 items-center gap-2 text-sm font-medium">
        <ShieldCheck aria-hidden className="size-4 shrink-0 text-brand-text" />
        {choices.title}
      </div>
      <div className="ml-auto flex max-w-full flex-wrap items-center justify-end gap-2">
        <Button
          type="button"
          variant="quiet"
          size="sm"
          className="h-auto min-h-8 whitespace-normal break-words text-foreground"
          disabled={busy}
          pending={submitting === choices.deny.value}
          onClick={() => {
            choose(choices.deny.value);
          }}
        >
          {choices.deny.label}
        </Button>
        <div className="flex max-w-full">
          <Button
            type="button"
            size="sm"
            className={cn(
              approvalButtonClass,
              "h-auto min-h-8 min-w-0 whitespace-normal break-words",
              split ? "min-w-20 rounded-r-none" : "min-w-28",
            )}
            disabled={busy}
            pending={!!submitting && submitting !== choices.deny.value}
            onClick={() => {
              choose(choices.allow.value);
            }}
          >
            {choices.allow.label}
          </Button>
          {split && (
            <DropdownMenu disabled={busy}>
              <DropdownMenuTrigger
                aria-label={menuLabel}
                render={
                  <Button
                    type="button"
                    size="sm"
                    className={cn(
                      approvalButtonClass,
                      "h-auto min-h-8 w-8 shrink-0 rounded-l-none border-l border-background/30 px-0",
                    )}
                  />
                }
              >
                <ChevronDown aria-hidden />
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end" aria-label={menuLabel}>
                {choices.persistent.map((option) => {
                  return (
                    <DropdownMenuItem
                      key={option.value}
                      className="max-w-72 whitespace-normal wrap-anywhere"
                      onClick={() => {
                        choose(option.value);
                      }}
                    >
                      {option.label}
                    </DropdownMenuItem>
                  );
                })}
              </DropdownMenuContent>
            </DropdownMenu>
          )}
        </div>
      </div>
    </>
  );
}
