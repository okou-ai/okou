import type { McpElicitationPayload } from "@okouai/api-contracts/validators/mcp-elicitation";
import { ChevronRight } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  ConnectorIcon,
  connectorCatalogIcon,
} from "./components/settings/connector-icons.tsx";

const GENERIC_POLICY_MESSAGE =
  "This agent needs your permission to read content from outside its approved list based on your organization's policy. Do you want to allow this?";

interface GmailApprovalSummaryProps {
  readonly context: string;
  readonly message: string;
  readonly prompt?: string;
}

export function GmailApprovalSummary({
  context,
  message,
  prompt,
}: GmailApprovalSummaryProps) {
  const { t } = useTranslation();
  // This display string is assembled by the authenticated tool-form API.
  // Only the exact Gmail shape gets a friendlier label; unknown context stays visible.
  const parts = context.split(" · ");
  const gmailContext = parts.length === 4 && parts[0] === "google-gmail-mcp";
  const tool = gmailContext ? parts[1] : undefined;
  const account = gmailContext ? parts[3] : context;
  const toolTitle =
    tool === "search_threads"
      ? t(($) => {
          return $.chat.elicitation.gmail.searchEmails;
        })
      : tool === "get_thread"
        ? t(($) => {
            return $.chat.elicitation.gmail.readConversation;
          })
        : tool === "get_message"
          ? t(($) => {
              return $.chat.elicitation.gmail.readEmail;
            })
          : undefined;
  const genericPrompt =
    prompt !== undefined &&
    tool !== undefined &&
    prompt.endsWith(` to use ${tool}?`) &&
    prompt.startsWith("Allow ");
  const title =
    (toolTitle && (!prompt || genericPrompt) ? toolTitle : prompt) ??
    t(($) => {
      return $.chat.elicitation.gmail.reviewRequest;
    });
  // Keep specific provider requests intact. The original policy wording is
  // also available in request details when its generic explanation is shortened.
  const explanation =
    message.replaceAll("’", "'") === GENERIC_POLICY_MESSAGE
      ? t(($) => {
          return $.chat.elicitation.gmail.policyReason;
        })
      : message;

  return (
    <div className="grid min-w-0 gap-4">
      <div className="flex min-w-0 items-center gap-3">
        <div className="flex size-10 shrink-0 items-center justify-center rounded-xl bg-gray-50">
          <ConnectorIcon
            icon={connectorCatalogIcon("google-gmail-mcp")}
            size={22}
          />
        </div>
        <div className="min-w-0 space-y-0.5">
          <p className="text-sm font-medium leading-5 text-foreground">
            {t(($) => {
              return $.chat.elicitation.gmail.name;
            })}
          </p>
          <p className="wrap-anywhere text-xs leading-5 text-muted-foreground">
            {account}
          </p>
        </div>
      </div>
      <div className="space-y-2">
        <h3 className="text-base font-medium leading-6 text-foreground">
          {title}
        </h3>
        <p className="whitespace-pre-wrap wrap-anywhere text-sm leading-6 text-muted-foreground">
          {explanation}
        </p>
      </div>
    </div>
  );
}

export function GmailApprovalDetails({
  context,
  payload,
  prompt,
}: {
  readonly context?: string;
  readonly payload: McpElicitationPayload;
  readonly prompt?: string;
}) {
  const { t } = useTranslation();
  const { source, message, title } = payload;
  if (source !== "google-gmail-mcp" || !context) {
    return null;
  }
  return (
    <details className="group min-w-0 text-xs leading-5 text-muted-foreground">
      <summary className="flex w-fit cursor-default list-none items-center gap-1 rounded-md py-1 pr-2 hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring [&::-webkit-details-marker]:hidden">
        <ChevronRight
          aria-hidden="true"
          className="size-3.5 shrink-0 motion-safe:transition-transform group-open:rotate-90"
        />
        {t(($) => {
          return $.chat.elicitation.gmail.requestDetails;
        })}
      </summary>
      <div className="mt-2 grid gap-3 rounded-xl bg-gray-50 p-3">
        <p className="whitespace-pre-wrap wrap-anywhere font-mono">{context}</p>
        {(prompt || title) && (
          <p className="whitespace-pre-wrap wrap-anywhere font-medium text-foreground">
            {prompt ?? title}
          </p>
        )}
        <p className="whitespace-pre-wrap wrap-anywhere">{message}</p>
      </div>
    </details>
  );
}
