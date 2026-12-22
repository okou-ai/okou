import { i18n } from "../../i18n/index.ts";
import { useTranslation } from "react-i18next";
import { useGet, useLoadable } from "ccstate-react";
import { Popover, PopoverContent, PopoverTrigger } from "@okouai/ui";
import { Info } from "lucide-react";
import type { ReactNode } from "react";
import type { PlatformConnectorPermissionMetadata } from "../../signals/connector-domain.ts";
import type {
  ElicitationActionSignals,
  ElicitationFormSignals,
} from "../../signals/chat-page/elicitation-action-block.ts";
import { PermissionIcon } from "./components/permission-card.tsx";
import { connectorCatalogIcon } from "./components/settings/connector-icons.tsx";

const GENERIC_POLICY_MESSAGE =
  "This agent needs your permission to read content from outside its approved list based on your organization's policy. Do you want to allow this?";

export function gmailToolTitle(tool: string) {
  switch (tool) {
    case "create_draft": {
      return i18n.t(($) => {
        return $.chat.elicitation.gmail.createDraft;
      });
    }
    case "search_threads": {
      return i18n.t(($) => {
        return $.chat.elicitation.gmail.searchEmails;
      });
    }
    case "get_thread": {
      return i18n.t(($) => {
        return $.chat.elicitation.gmail.readConversation;
      });
    }
    case "get_message": {
      return i18n.t(($) => {
        return $.chat.elicitation.gmail.readEmail;
      });
    }
    default: {
      return undefined;
    }
  }
}

// Keep quoted subjects and draft previews intact. The decision buttons
// already ask the provider's closing question.
export function approvalPrompt(text: string) {
  if (text.startsWith("To:")) {
    return text;
  }
  return text
    .replace(/^This agent\b/iu, "Okou")
    .replace(/\.\s+Do you want to allow this\?\s*$/u, ".");
}

function requestTitle(gmail: boolean, tool?: string, prompt?: string) {
  if (!gmail || !tool) {
    return prompt;
  }
  // Simplify generic prompts only. A provider may name a specific recipient or resource.
  const generic =
    !prompt ||
    (prompt.startsWith("Allow ") && prompt.endsWith(` to use ${tool}?`)) ||
    (prompt === "Allow okou-cli to use get_message for this email?" &&
      tool === "get_message");
  return (generic && gmailToolTitle(tool)) || prompt;
}

export interface ProviderSummary {
  readonly gmail?: boolean;
  readonly name?: string;
  readonly icon?: PlatformConnectorPermissionMetadata["icon"];
  readonly account?: string;
  readonly title?: string;
}

function providerContext(
  form: ElicitationFormSignals | null | undefined,
  recordedTool?: string,
) {
  // Only authenticated forms have toolContext. Preserve unrecognized contexts verbatim.
  const parts = form?.toolContext?.split(" · ");
  const tool = parts?.length === 4 ? parts[1] : recordedTool;
  const prompt = form
    ? (form.workspaceApproval?.title ?? form.payload.title)
    : undefined;
  return {
    tool,
    prompt: prompt && approvalPrompt(prompt),
    account: parts?.length === 4 ? parts[3] : form?.toolContext,
  };
}

export function useProviderSummary(
  signals: ElicitationActionSignals,
  form?: ElicitationFormSignals | null,
): ProviderSummary {
  const { t } = useTranslation();
  const recorded = useGet(signals.toolReceipt$);
  const meta = useLoadable(signals.providerMetadata$);
  const metadata = meta.state === "hasData" ? meta.data : null;
  const source = form?.payload.source ?? recorded?.slug;
  const gmail = source === "google-gmail-mcp" || source === "gmail";
  const { tool, prompt, account } = providerContext(form, recorded?.toolName);
  return {
    gmail,
    name: gmail
      ? t(($) => {
          return $.chat.elicitation.gmail.name;
        })
      : (metadata?.label ?? source),
    icon: metadata?.icon ?? (source ? connectorCatalogIcon(source) : undefined),
    account,
    title:
      requestTitle(gmail, tool, prompt) ??
      (gmail
        ? t(($) => {
            return $.chat.elicitation.gmail.reviewRequest;
          })
        : tool),
  };
}

// Only the quoted emphasis used for subject lines is formatted. Treat all
// remaining provider text as plain text, including HTML, URLs and other Markdown.
function subjectLines(message: string) {
  const output: ReactNode[] = [];
  let start = 0;
  for (const match of message.matchAll(/\*\*"[^"\n]+"\*\*/gu)) {
    output.push(message.slice(start, match.index));
    output.push(
      <strong key={match.index} className="font-medium text-foreground">
        {match[0].slice(2, -2)}
      </strong>,
    );
    start = match.index + match[0].length;
  }
  output.push(message.slice(start));
  return output;
}

function useExplanation(provider: ProviderSummary, message: string) {
  const { t } = useTranslation();
  return provider.gmail &&
    message.replaceAll("’", "'") === GENERIC_POLICY_MESSAGE
    ? t(($) => {
        return $.chat.elicitation.gmail.policyReason;
      })
    : approvalPrompt(message);
}

// The card already shows the account. Expand just the request and its reason.
export function ProviderDetails({
  provider,
  message,
  description,
  showMessage = false,
}: {
  readonly provider: ProviderSummary;
  readonly message: string;
  readonly description?: string;
  readonly showMessage?: boolean;
}) {
  const { t } = useTranslation();
  const explanation = useExplanation(provider, message);
  return (
    <Popover>
      <PopoverTrigger
        render={
          <button
            type="button"
            className={
              showMessage
                ? "flex max-w-full items-start gap-1 rounded text-left text-sm text-muted-foreground hover:bg-state-hover hover:text-foreground"
                : "flex h-5 max-w-full items-center gap-1 rounded text-xs text-muted-foreground hover:bg-state-hover hover:text-foreground"
            }
            aria-label={t(($) => {
              return $.authorization.permissionBatch.details;
            })}
          >
            {showMessage ? (
              <span className="line-clamp-3 min-w-0 whitespace-pre-wrap wrap-anywhere">
                {subjectLines(explanation)}
                {description && (
                  <span className="block">{approvalPrompt(description)}</span>
                )}
              </span>
            ) : (
              <span className="truncate">
                {provider.account ?? provider.title}
              </span>
            )}
            <Info size={13} className="h-5 shrink-0" aria-hidden />
          </button>
        }
      />
      <PopoverContent
        align="start"
        className="max-h-(--available-height) w-80 max-w-(--available-width) space-y-2 overflow-y-auto p-3 text-sm wrap-anywhere"
      >
        {provider.title && <p className="font-medium">{provider.title}</p>}
        <p className="whitespace-pre-wrap text-muted-foreground">
          {subjectLines(explanation)}
        </p>
        {description && <p>{approvalPrompt(description)}</p>}
      </PopoverContent>
    </Popover>
  );
}

export function approvalTarget(provider: ProviderSummary, message: string) {
  const subject = /\*\*"([^"\n]+)"\*\*/u.exec(message)?.[1];
  if (subject && provider.title) {
    return (
      <>
        {provider.title} · {subject}
      </>
    );
  }
  if (
    provider.gmail &&
    message.replaceAll("’", "'") === GENERIC_POLICY_MESSAGE
  ) {
    return provider.title;
  }
  return subjectLines(approvalPrompt(message));
}

export function ProviderApprovalSummary({
  provider,
  message,
  children,
}: {
  readonly provider: ProviderSummary;
  readonly message: string;
  readonly children?: ReactNode;
}) {
  const explanation = useExplanation(provider, message);
  const { name, icon, account, title } = provider;
  return (
    <div className="grid min-w-0 gap-4 wrap-anywhere">
      {(name || account) && (
        <div className="flex min-w-0 items-center gap-3">
          <PermissionIcon icon={icon} />
          <div className="min-w-0 space-y-0.5">
            {name && (
              <p className="text-[0.9375rem] font-medium leading-5 text-foreground">
                {name}
              </p>
            )}
            {account && (
              <p className="text-sm leading-5 text-muted-foreground">
                {account}
              </p>
            )}
          </div>
        </div>
      )}
      <div className="space-y-2">
        {title && (
          <h3 className="text-base font-medium leading-6 text-foreground">
            {title}
          </h3>
        )}
        {children}
        <p className="whitespace-pre-wrap text-sm leading-6 text-muted-foreground">
          {subjectLines(explanation)}
        </p>
      </div>
    </div>
  );
}
