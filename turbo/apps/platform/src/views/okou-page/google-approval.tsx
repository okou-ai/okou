import {
  workspaceLabel,
  type WorkspaceAction,
} from "./google-approval-copy.ts";
import { googleRemediationSwitch } from "@okouai/core/feature-switch-key";
import type { WorkspaceApproval } from "../../signals/chat-page/workspace-approval.ts";
import { useTranslation } from "react-i18next";
import { useLastResolved } from "ccstate-react";
import { DropdownMenuItem } from "@okouai/ui";
import { PermissionDecisionButtons } from "./components/permission-card.tsx";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";

export function useGoogleRemediation(source?: string) {
  return (
    useLastResolved(featureSwitches$)?.[googleRemediationSwitch(source)] ===
    true
  );
}

interface GoogleChoiceProps {
  readonly choices: WorkspaceApproval;
  readonly action?: WorkspaceAction;
  readonly choose: (value: string) => void;
  readonly submitting?: string;
}

export function GoogleApprovalActions({
  inline = false,
  choices,
  action,
  choose,
  busy,
  submitting,
}: GoogleChoiceProps & { readonly busy: boolean; readonly inline?: boolean }) {
  const { t } = useTranslation();
  const once =
    choices.allow.label === "Allow once" ||
    choices.allow.label === choices.allow.value
      ? t(($) => {
          return $.chat.elicitation.gmail.allowOnce;
        })
      : choices.allow.label;
  const denyLabel = choices.deny.label;
  const denying = submitting === choices.deny.value;
  return (
    <PermissionDecisionButtons
      inline={inline}
      disabled={busy}
      pending={submitting ? (denying ? "deny" : "allow") : undefined}
      denyLabel={
        denyLabel === "Don't allow" || denyLabel === choices.deny.value
          ? undefined
          : denyLabel
      }
      allowLabel={once}
      allowMenu={
        choices.persistent.length > 0 && (
          <>
            {choices.persistent.map((item) => {
              return (
                <DropdownMenuItem
                  key={item.value}
                  className="wrap-anywhere"
                  onClick={() => {
                    choose(item.value);
                  }}
                >
                  {workspaceLabel(item, action, t)}
                </DropdownMenuItem>
              );
            })}
            <p className="px-2 pb-1.5 pt-1 text-xs leading-4 text-muted-foreground">
              {t(($) => {
                return $.chat.elicitation.savedApprovalNote;
              })}
            </p>
          </>
        )
      }
      deny={() => {
        choose(choices.deny.value);
      }}
      allow={() => {
        choose(choices.allow.value);
      }}
    />
  );
}
