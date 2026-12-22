import type { McpElicitationOption } from "@okouai/api-contracts/validators/mcp-elicitation";
import type { TFunction } from "i18next";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { WorkspaceApproval } from "../../signals/chat-page/workspace-approval.ts";
import { useTranslation } from "react-i18next";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { PermissionSelect } from "../components/permission-grant-duration-select.tsx";
import { PermissionDecisionButtons } from "./components/permission-card.tsx";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";

export function useGoogleRemediation() {
  return (
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.GoogleOAuthRemediation
    ] === true
  );
}

// Custom policy labels can narrow a scope. Translate only known pairs.
function scopeLabel(
  { value, label }: McpElicitationOption,
  t: TFunction<"common">,
) {
  if (value === "ALLOW_RESOURCE_ALWAYS") {
    if (label === "Always allow for this email") {
      return t(($) => {
        return $.chat.permissions.allowEmail;
      });
    }
    if (label === "Always allow for this conversation") {
      return t(($) => {
        return $.chat.permissions.allowConversation;
      });
    }
    if (label === "Always allow this file") {
      return t(($) => {
        return $.chat.permissions.allowFile;
      });
    }
  }
  if (value === "ALLOW_TOOL_ALWAYS" && label === "Always allow this tool") {
    return t(($) => {
      return $.chat.permissions.allowTool;
    });
  }
  if (
    value === "ALLOW_AUDIENCE_ALWAYS" &&
    label === "Always allow for this recipient"
  ) {
    return t(($) => {
      return $.chat.permissions.allowRecipient;
    });
  }
  return label;
}

interface GoogleChoiceProps {
  readonly choices: WorkspaceApproval;
  readonly choose: (value: string) => void;
  readonly submitting?: string;
}

export function GoogleApprovalActions({
  choices,
  choose,
  busy,
  submitting,
}: GoogleChoiceProps & { readonly busy: boolean }) {
  const { t } = useTranslation();
  const scope = useGet(choices.selection$);
  const select = useSet(choices.selection$);
  const once = t(($) => {
    return $.chat.elicitation.gmail.allowOnce;
  });
  const allow =
    choices.allow.label === "Allow once" ||
    choices.allow.label === choices.allow.value
      ? { value: choices.allow.value, label: once }
      : choices.allow;
  const shortOnce =
    scope === allow.value && allow.label === once
      ? t(($) => {
          return $.chat.permissions.once;
        })
      : undefined;
  const multiple = choices.persistent.length > 0;
  const denyLabel = choices.deny.label;
  return (
    <div className="flex w-full min-w-0 items-center gap-2 text-sm @max-xs:gap-1">
      {multiple && (
        <PermissionSelect
          items={[
            allow,
            ...choices.persistent.map((item) => {
              return { value: item.value, label: scopeLabel(item, t) };
            }),
          ]}
          value={scope}
          ariaLabel={t(($) => {
            return $.chat.permissions.scope;
          })}
          valueLabel={shortOnce}
          wide={!shortOnce}
          disabled={busy}
          onValueChange={select}
        />
      )}
      <PermissionDecisionButtons
        disabled={busy}
        pending={
          submitting
            ? submitting === choices.deny.value
              ? "deny"
              : "allow"
            : undefined
        }
        denyLabel={
          denyLabel === "Don't allow" || denyLabel === choices.deny.value
            ? undefined
            : denyLabel
        }
        allowLabel={multiple ? undefined : allow.label}
        deny={() => {
          choose(choices.deny.value);
        }}
        allow={() => {
          choose(scope);
        }}
      />
    </div>
  );
}
