import type { TFunction } from "i18next";
import {
  gmailActionName,
  gmailActionQuestion,
  isGmail,
  workspaceAction,
} from "./google-approval-copy.ts";
import { useGoogleRemediation } from "./google-approval.tsx";
import {
  gmailApprovalFields,
  gmailPunctuation,
} from "./gmail-approval-fields.ts";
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

// Keep quoted subjects and draft previews intact. The decision buttons
// already ask the provider's closing question.
export function approvalPrompt(text: string) {
  if (text.startsWith("To:")) {
    return text;
  }
  return text
    .replace(/^(?:To answer your request, )?(?:this|the) agent\b/iu, "Okou")
    .replace(
      /^(?:To answer your request, )?the agents (need|want)\b/iu,
      "Okou $1s",
    )
    .replace(
      /^(Okou needs permission to read )\*\*(\d+ external items)\*\*:/u,
      "$1$2:",
    )
    .replace(/\.\s+Do you want to allow this\?\s*$/u, ".");
}

// Keep all subjects in the details. Use a count only for a complete Gmail search list.
function externalResults(
  t: TFunction<"common">,
  tool: string | undefined,
  message?: string,
) {
  if (tool !== "search_threads" || !message) {
    return;
  }
  const match =
    /^Okou needs permission to read (\d+) external items: \*\*"(.+)"\*\*\.$/u.exec(
      approvalPrompt(message),
    );
  if (!match) {
    return;
  }
  const subjects = match[2]!.split('"**, **"');
  if (
    subjects.length !== Number(match[1]) ||
    subjects.some((subject) => {
      return !subject || subject.includes('"**') || subject.includes('**"');
    })
  ) {
    return;
  }
  return t(
    ($) => {
      return $.chat.elicitation.gmail.externalResults;
    },
    { total: subjects.length },
  );
}

function requestTitle(
  t: TFunction<"common">,
  gmail: boolean,
  tool?: string,
  prompt?: string,
  operation?: string,
) {
  if (!gmail || !tool) {
    return prompt;
  }
  // Simplify generic prompts only. A provider may name a specific recipient or resource.
  const question = prompt?.replace(
    /^Allow okou-cli to use /u,
    "Allow Okou to use ",
  );
  const base = `Allow Okou to use ${tool}`;
  const generic =
    !question ||
    question === `${base}?` ||
    ((tool === "get_message" || tool === "get_thread") &&
      question === `${base} for this email?`) ||
    (tool === "get_thread" && question === `${base} for this conversation?`);
  return (generic && (operation ?? gmailActionName(tool, t))) || prompt;
}

export interface ProviderSummary {
  readonly gmail?: boolean;
  readonly externalResults?: string;
  readonly operation?: string;
  /** The operation as a question, once its request is verified. */
  readonly question?: string;
  readonly forward?: boolean;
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
    verifiedTool:
      form?.toolContext && form.payload.source
        ? workspaceAction(form.payload.source, form.toolContext)?.toolName
        : recordedTool,
    prompt: prompt && approvalPrompt(prompt),
    account: parts?.length === 4 ? parts[3] : form?.toolContext,
  };
}

function gmailOperation(tool: string | undefined, t: TFunction<"common">) {
  if (tool === "forward") {
    return t(($) => {
      return $.chat.elicitation.gmail.forwardEmail;
    });
  }
  if (tool === "trash_message") {
    return t(($) => {
      return $.chat.mail.gmailTrash;
    });
  }
  return gmailActionName(tool, t);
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
  const gmail = source !== undefined && isGmail(source);
  const { tool, verifiedTool, prompt, account } = providerContext(
    form,
    recorded?.toolName,
  );
  const remediation = useGoogleRemediation();
  const gmailTool = remediation && gmail ? verifiedTool : undefined;
  const operation = gmailOperation(gmailTool, t);
  return {
    gmail,
    externalResults: gmail
      ? externalResults(t, verifiedTool, form?.payload.message)
      : undefined,
    forward: gmailTool === "forward",
    operation,
    question: gmailActionQuestion(gmailTool, t),
    name: gmail
      ? t(($) => {
          return $.chat.elicitation.gmail.name;
        })
      : (metadata?.label ?? source),
    icon: metadata?.icon ?? (source ? connectorCatalogIcon(source) : undefined),
    account,
    title:
      requestTitle(t, gmail, tool, prompt, operation) ??
      (gmail
        ? t(($) => {
            return $.chat.elicitation.gmail.reviewRequest;
          })
        : tool),
  };
}

// Only the quoted emphasis used for subject lines is formatted. Treat all
// remaining provider text as plain text, including HTML, URLs and other Markdown.
function subjectLines(message: string, unescapeSubject = false) {
  const output: ReactNode[] = [];
  let start = 0;
  for (const match of message.matchAll(/\*\*"[^"\n]+"\*\*/gu)) {
    output.push(message.slice(start, match.index));
    output.push(
      <strong key={match.index} className="font-medium text-foreground">
        {unescapeSubject
          ? gmailPunctuation(match[0].slice(2, -2))
          : match[0].slice(2, -2)}
      </strong>,
    );
    start = match.index + match[0].length;
  }
  output.push(message.slice(start));
  return output;
}

function useExplanation(provider: ProviderSummary, message: string) {
  const { t } = useTranslation();
  // A send review also uses this component and owns its draft preview.
  // Parse only an identified Gmail operation from the approval card.
  const formatFields = !!provider.operation;
  if (
    provider.gmail &&
    message.replaceAll("’", "'") === GENERIC_POLICY_MESSAGE
  ) {
    return t(($) => {
      return $.chat.elicitation.gmail.policyReason;
    });
  }
  const fields = formatFields && gmailApprovalFields(message);
  return fields ? (
    <>
      {fields.intro && subjectLines(approvalPrompt(fields.intro), true)}
      {fields.rows.map(({ label, start, value }) => {
        return (
          <span key={start} className="mt-1.5 block wrap-anywhere first:mt-0">
            <span className="font-medium text-foreground">{label}</span>{" "}
            <bdi
              className={/^attachments?$/iu.test(label) ? "block" : undefined}
            >
              {value}
            </bdi>
          </span>
        );
      })}
    </>
  ) : (
    subjectLines(approvalPrompt(message), formatFields)
  );
}

/** Everything the provider said, for the card whose lines only sum it up. */
export function ProviderDetails({
  provider,
  message,
  description,
}: {
  readonly provider: ProviderSummary;
  readonly message: string;
  readonly description?: string;
}) {
  const explanation = useExplanation(provider, message);
  return (
    <>
      {provider.title && <p className="font-medium">{provider.title}</p>}
      {provider.account && (
        <bdi className="block text-muted-foreground">{provider.account}</bdi>
      )}
      <p className="whitespace-pre-wrap text-muted-foreground">{explanation}</p>
      {description && <p>{approvalPrompt(description)}</p>}
    </>
  );
}

/** The provider's message in the open, with the whole of it a press away. */
export function ProviderMessage({
  provider,
  message,
  description,
}: {
  readonly provider: ProviderSummary;
  readonly message: string;
  readonly description?: string;
}) {
  const { t } = useTranslation();
  const explanation = useExplanation(provider, message);
  return (
    <Popover>
      <PopoverTrigger
        render={
          <button
            type="button"
            className="flex max-w-full items-start gap-1 rounded text-left text-sm text-muted-foreground hover:bg-state-hover hover:text-foreground"
            aria-label={t(($) => {
              return $.authorization.permissionBatch.details;
            })}
          >
            <span className="line-clamp-3 min-w-0 whitespace-pre-wrap wrap-anywhere">
              {explanation}
              {description && (
                <span className="block">{approvalPrompt(description)}</span>
              )}
            </span>
            <Info size={13} className="h-5 shrink-0" aria-hidden />
          </button>
        }
      />
      <PopoverContent
        align="start"
        className="max-h-(--available-height) w-80 max-w-(--available-width) space-y-2 overflow-y-auto p-3 text-sm wrap-anywhere"
      >
        <ProviderDetails
          provider={provider}
          message={message}
          description={description}
        />
      </PopoverContent>
    </Popover>
  );
}

/** What the request is about. The card's title already names the operation. */
export function approvalTarget(provider: ProviderSummary, message: string) {
  const fields = provider.operation ? gmailApprovalFields(message) : undefined;
  const quoted = /\*\*"([^"\n]+)"\*\*/u.exec(fields?.intro ?? message)?.[1];
  const subject =
    provider.externalResults ??
    (fields?.subject ||
      (quoted && (provider.operation ? gmailPunctuation(quoted) : quoted)));
  if (provider.question) {
    return subject;
  }
  if (subject && provider.title) {
    return (
      <>
        {provider.title} · {subject}
      </>
    );
  }
  if (
    fields ||
    (provider.gmail && message.replaceAll("’", "'") === GENERIC_POLICY_MESSAGE)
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
          {explanation}
        </p>
      </div>
    </div>
  );
}
