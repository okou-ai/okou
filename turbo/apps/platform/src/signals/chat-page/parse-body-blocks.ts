import { hostedPreviewRef } from "@okouai/core/hosted-site-preview";
import {
  parseIntegrationAction,
  type IntegrationActionDescriptor,
} from "./integration-action-block.ts";
import { gmailTriggerLink } from "@okouai/api-contracts/validators/gmail-trigger";
import { gmailAttachmentRequest } from "@okouai/api-contracts/validators/gmail-attachments";
import { classifyMessageArtifact as classifyChatAttachment } from "@okouai/api-contracts/validators/message-artifact";
import { isClosedFence } from "../../lib/markdown/pipeline.ts";
import { Lexer, Marked, type Token, type Tokens } from "marked";
import {
  createBareUrlExtension,
  hasBareUrlLeadingBoundary,
} from "../../lib/markdown/bare-url.ts";
import { createCjkEmphasisExtension } from "../../lib/markdown/cjk-emphasis.ts";
import { authenticatedWebFile, tryParseUrl } from "../../lib/message-url.ts";
import { ROUTES } from "../route-paths.ts";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { isArtifactPublicationFilePath } from "@okouai/api-contracts/contracts/artifact-delivery";
import {
  parseConnectorActionUrl,
  type ConnectorActionDescriptor,
} from "./connector-action-block.ts";
import {
  parseConnectorAccountActionUrl,
  type ConnectorAccountActionDescriptor,
} from "./connector-account-action-block.ts";
import {
  parseRemoteDeviceApprovalUrl,
  type RemoteDeviceApprovalDescriptor,
} from "./remote-device-approval-block.ts";
import type {
  ChatActionContext,
  ChatActionParseResult,
} from "./chat-action-context.ts";
import {
  parsePermissionBatchActionUrl,
  type PermissionBatchActionDescriptor,
} from "./permission-batch-action-block.ts";
import {
  parsePermissionActionUrl,
  type PermissionActionDescriptor,
} from "./permission-action-block.ts";
import {
  parseBankingActionUrl,
  type BankingActionDescriptor,
} from "./banking-action-block.ts";
import {
  parseWalletActionUrl,
  type WalletActionDescriptor,
} from "./wallet-action-block.ts";
import {
  parseBrowserAuthorizationUrl,
  type BrowserAuthorizationDescriptor,
} from "./browser-authorization-block.ts";
import {
  parsePlanUpgradeUrl,
  type PlanUpgradeDescriptor,
} from "./plan-upgrade-block.ts";
import type { ArtifactKind } from "./artifact-card-signals.ts";
import { parseMailDraftUrl, type MailDraftDescriptor } from "./mail-draft.ts";
import {
  parseMailDraftBatchUrl,
  type MailDraftBatchLink,
} from "./mail-draft-batch-url.ts";
import {
  parseBrowserSessionUrl,
  type BrowserSessionDescriptor,
} from "./browser-session-block.ts";
import {
  parseBrowserUserActionUrl,
  type BrowserUserActionDescriptor,
} from "./browser-user-action-block.ts";
import {
  isTrustedPlatformHostname,
  parseTrustedPlatformLink,
  type TrustedPlatformLink,
} from "./trusted-platform-url.ts";
import {
  isOfficialTemplatePreviewUrl,
  officialTemplatePreviewContentType,
} from "@okouai/core/official-template-preview";
import {
  parseSubscriptionResetUrl,
  type SubscriptionResetDescriptor,
} from "./subscription-reset-block.ts";
import {
  parseElicitationActionUrl,
  type ElicitationActionDescriptor,
} from "./elicitation-action-block.ts";
import {
  parseOptionsActionUrl,
  parseOptionsFence,
  type OptionsActionDescriptor,
} from "./options-action-block.ts";

import {
  resolveHostedSiteDomains,
  resolvePublicArtifactsBaseUrl,
} from "../../lib/platform-host.ts";

// ---------------------------------------------------------------------------
// Types
// ---------------------------------------------------------------------------

export type BodyPreviewKind = ArtifactKind;

export type CardDescriptorBlock =
  | { type: "integration-action"; descriptor: IntegrationActionDescriptor }
  | {
      type: "subscription-reset";
      descriptor: SubscriptionResetDescriptor;
    }
  | {
      type: "connector-action";
      descriptor: ConnectorActionDescriptor;
    }
  | {
      type: "connector-account-action";
      descriptor: ConnectorAccountActionDescriptor;
    }
  | {
      type: "remote-device-approval";
      descriptor: RemoteDeviceApprovalDescriptor;
    }
  | {
      type: "permission-action";
      descriptor: PermissionActionDescriptor;
    }
  | {
      type: "permission-batch-action";
      descriptor: PermissionBatchActionDescriptor;
    }
  | {
      type: "banking-action";
      descriptor: BankingActionDescriptor;
    }
  | {
      type: "wallet-action";
      descriptor: WalletActionDescriptor;
    }
  | {
      type: "unavailable-action";
      descriptor: { readonly originalUrl: string };
    }
  | {
      type: "browser-authorization";
      descriptor: BrowserAuthorizationDescriptor;
    }
  | {
      type: "plan-upgrade";
      descriptor: PlanUpgradeDescriptor;
    }
  | {
      type: "gmail-trigger";
      descriptor: import("./gmail-trigger.ts").GmailTriggerDescriptor;
    }
  | {
      type: "gmail-attachment";
      descriptor: import("./gmail-attachment.ts").GmailAttachmentDescriptor;
    }
  | {
      type: "mail-draft";
      descriptor: MailDraftDescriptor;
    }
  | {
      type: "browser-session";
      descriptor: BrowserSessionDescriptor;
    }
  | {
      type: "browser-user-action";
      descriptor: BrowserUserActionDescriptor;
    }
  | {
      type: "elicitation-action";
      descriptor: ElicitationActionDescriptor;
    }
  | {
      type: "options-action";
      descriptor: OptionsActionDescriptor;
    };

export { classifyChatAttachment };

interface ChatAttachmentDescriptor {
  filename: string;
  url: string;
  contentType?: string;
}

type OpenMarkdownFence = {
  marker: "`" | "~";
  length: number;
};

interface EventBodyPlanOptions {
  /** A streaming bare URL needs a following boundary before becoming a card. */
  readonly requireUrlTerminator?: boolean;
  readonly chatActionContext?: ChatActionContext;
  readonly optionsFences?: boolean;
}

// ---------------------------------------------------------------------------
// Constants
// ---------------------------------------------------------------------------

const LEGACY_PLATFORM_FILE_PATH_PATTERN =
  /^\/(?:f|artifacts)\/[^/]+\/[^/]+\/[^/]+$/;
const SHORT_ARTIFACT_FILE_PATH_PATTERN = /^\/artifacts\/[0-9a-z]{10}\.[^/]+$/;
// CDN and short links are both durable public artifact contracts. Only the
// short origin uses the flat path, so keep its recognition origin-exact.
const OKOU_SHORT_ARTIFACT_FILE_PATH_PATTERN = /^\/[0-9a-z]{10}\.[^/]+$/;
const OKOU_SHORT_ARTIFACT_ORIGINS: readonly string[] = Object.freeze([
  "https://a.okou.io",
  "https://files.sites.vm7.io",
]);
function isPreviewFileHost(host: string) {
  const ref = hostedPreviewRef(host);
  return ref !== undefined && host === `files--${ref}.sites.vm7.io`;
}
const PLATFORM_FILE_CDN_HOSTS = [
  "cdn.vm0.io",
  "cdn.okou.io",
  "cdn.vm7.io",
] as const;
const HOSTED_SITE_SLUG_PATTERN = /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/u;
const URL_TOKEN_PATTERN = String.raw`(?:https?:\/\/|\/(?:agents|connectors|settings|elicitation|options|f|artifacts|browsers)\/|\/api\/web\/file-url\?|\/browser\/(?:actions|authorize)\/|\/subscriptions\/|\/chats\/[\da-fA-F-]+#gmail-|\/mail\/drafts\/|\/\?settings=billing&billingView=)[^\s<>"'()（）【】《》「」『』“”‘’，。；：！？、]+`;

// ---------------------------------------------------------------------------
// classifyChatAttachment helpers
// ---------------------------------------------------------------------------

function filenameFromUrl(url: string): string {
  const file = authenticatedWebFile(url);
  if (file?.filename) {
    return file.filename;
  }
  const path = url.split("?")[0].split("#")[0];
  const last = path.split("/").pop();
  if (!last || last.length === 0) {
    return "file";
  }
  return last;
}

export function contentTypeForBodyPreviewKind(kind: BodyPreviewKind): string {
  if (kind === "markdown") {
    return "text/markdown";
  }
  if (kind === "text") {
    return "text/plain";
  }
  if (kind === "json") {
    return "application/json";
  }
  if (kind === "csv") {
    return "text/csv";
  }
  if (kind === "pdf") {
    return "application/pdf";
  }
  if (kind === "html") {
    return "text/html";
  }
  if (kind === "image") {
    return "image/*";
  }
  if (kind === "audio") {
    return "audio/*";
  }
  if (kind === "file") {
    return "application/octet-stream";
  }
  return "video/*";
}

// ---------------------------------------------------------------------------
// URL / line parsing
// ---------------------------------------------------------------------------

type PlatformHostTarget = "api" | "www" | "app" | "platform";

function browserHost(): string | null {
  if (typeof location === "undefined" || !location.host) {
    return null;
  }
  return location.host;
}

function rewritePlatformHostname(
  hostname: string,
  target: PlatformHostTarget,
): string {
  return hostname.replace(/(^|-)(platform|app|www|api)\./, `$1${target}.`);
}

function addPlatformFileHostVariants(hosts: Set<string>, host: string | null) {
  if (!host) {
    return;
  }

  hosts.add(host);

  const hostUrl = `https://${host}`;
  const parsed = tryParseUrl(hostUrl);
  if (!parsed) {
    return;
  }

  for (const target of ["api", "www", "app", "platform"] as const) {
    parsed.hostname = rewritePlatformHostname(parsed.hostname, target);
    hosts.add(parsed.host);
  }
}

function platformFileHosts(): Set<string> {
  const hosts = new Set<string>();
  addPlatformFileHostVariants(hosts, browserHost());
  addPlatformFileHostVariants(
    hosts,
    artifactsCdnHost(resolvePublicArtifactsBaseUrl()),
  );
  return hosts;
}

function isPlatformFileHostname(hostname: string): boolean {
  if (isTrustedPlatformHostname(hostname)) {
    return true;
  }
  return PLATFORM_FILE_CDN_HOSTS.some((host) => {
    return hostname === host;
  });
}

function artifactsCdnHost(baseUrl: string | undefined): string | null {
  if (!baseUrl) {
    return null;
  }
  const url = tryParseUrl(baseUrl);
  if (!url) {
    return null;
  }
  return url.host;
}

function hasExplicitUrlOrigin(url: string): boolean {
  return /^[a-z][a-z\d+\-.]*:\/\//i.test(url);
}

export function isPlatformFileUrl(url: string): boolean {
  const host = browserHost();
  const baseUrl = host ? `https://${host}` : "https://relative.invalid";
  const parsed = tryParseUrl(url, baseUrl);
  if (!parsed) {
    return false;
  }
  if (authenticatedWebFile(url)) {
    return true;
  }
  const isLegacyPath = LEGACY_PLATFORM_FILE_PATH_PATTERN.test(parsed.pathname);
  const isShortArtifactPath = SHORT_ARTIFACT_FILE_PATH_PATTERN.test(
    parsed.pathname,
  );
  const isOkouShortArtifactPath =
    (OKOU_SHORT_ARTIFACT_ORIGINS.includes(parsed.origin) ||
      (parsed.protocol === "https:" && isPreviewFileHost(parsed.host))) &&
    parsed.username === "" &&
    parsed.password === "" &&
    (OKOU_SHORT_ARTIFACT_FILE_PATH_PATTERN.test(parsed.pathname) ||
      isArtifactPublicationFilePath(parsed.pathname));
  if (!isLegacyPath && !isShortArtifactPath && !isOkouShortArtifactPath) {
    return false;
  }
  if (!hasExplicitUrlOrigin(url)) {
    return isLegacyPath;
  }
  return (
    isOkouShortArtifactPath ||
    platformFileHosts().has(parsed.host) ||
    isPlatformFileHostname(parsed.hostname)
  );
}

function hostedSitePublicSlug(hostname: string): string | null {
  const normalizedHostname = hostname.toLowerCase();
  if (
    normalizedHostname === "files.sites.vm7.io" ||
    isPreviewFileHost(normalizedHostname)
  ) {
    return null;
  }
  for (const domain of resolveHostedSiteDomains()) {
    const suffix = `.${domain}`;
    if (!normalizedHostname.endsWith(suffix)) {
      continue;
    }
    const slug = normalizedHostname.slice(0, -suffix.length);
    if (HOSTED_SITE_SLUG_PATTERN.test(slug)) {
      return slug;
    }
  }
  return null;
}

export function isHostedSiteUrl(url: string): boolean {
  if (!hasExplicitUrlOrigin(url)) {
    return false;
  }

  const host = browserHost();
  const baseUrl = host ? `https://${host}` : "https://relative.invalid";
  const parsed = tryParseUrl(url, baseUrl);
  if (!parsed) {
    return false;
  }

  if (parsed.protocol !== "https:" && parsed.protocol !== "http:") {
    return false;
  }

  return hostedSitePublicSlug(parsed.hostname) !== null;
}

function hostedSiteAttachment(
  url: string,
  title?: string,
): ChatAttachmentDescriptor | null {
  const host = browserHost();
  const baseUrl = host ? `https://${host}` : "https://relative.invalid";
  const parsed = tryParseUrl(url, baseUrl);
  if (!parsed) {
    return null;
  }

  const publicSlug = hostedSitePublicSlug(parsed.hostname);
  if (!publicSlug) {
    return null;
  }

  return {
    filename: title?.trim() || url,
    url,
    contentType: "text/html",
  };
}

export function isPreviewableChatUrl(url: string): boolean {
  return (
    Boolean(
      parseArtifactReference(
        url,
        typeof location === "undefined" ? undefined : location.origin,
      ),
    ) ||
    isOfficialTemplatePreviewUrl(url) ||
    isPlatformFileUrl(url) ||
    isHostedSiteUrl(url)
  );
}

export function previewAttachmentFromUrl(
  url: string,
  title?: string,
): ChatAttachmentDescriptor {
  const filename = filenameFromUrl(url);
  const officialContentType = officialTemplatePreviewContentType(url);
  if (officialContentType) {
    return { filename, url, contentType: officialContentType };
  }
  const hosted = hostedSiteAttachment(url, title);
  if (hosted) {
    return hosted;
  }

  const trimmedTitle = title?.trim();
  if (trimmedTitle && /\.(?:html|htm)$/i.test(filename)) {
    return { filename: trimmedTitle, url, contentType: "text/html" };
  }
  return { filename, url };
}

function nextMarkdownFence(
  line: string,
  openFence: OpenMarkdownFence | null,
): OpenMarkdownFence | null {
  const fence = line.trim().match(/^(`{3,}|~{3,})/)?.[1];
  if (!fence) {
    return openFence;
  }
  const marker = fence.startsWith("`") ? "`" : "~";
  if (!openFence) {
    return { marker, length: fence.length };
  }
  return openFence.marker === marker && fence.length >= openFence.length
    ? null
    : openFence;
}

function stripMarkdownLineDecorations(value: string): string {
  let candidate = value
    .trim()
    .replace(/^(?:>\s*)+/, "")
    .replace(/^(?:[-*+]\s+|\d+[.)]\s+)/, "")
    .trim();
  const wrappers: [string, string][] = [
    ["**", "**"],
    ["__", "__"],
    ["*", "*"],
    ["_", "_"],
    ["~~", "~~"],
    ["`", "`"],
    ["<", ">"],
    ["(", ")"],
    ["（", "）"],
  ];

  let changed = true;
  while (changed) {
    changed = false;
    for (const [prefix, suffix] of wrappers) {
      if (candidate.startsWith(prefix) && candidate.endsWith(suffix)) {
        candidate = candidate
          .slice(prefix.length, candidate.length - suffix.length)
          .trim();
        changed = true;
        break;
      }
    }
  }

  return candidate;
}

function trimPreviewUrl(value: string): string {
  // A closed wallet destination may end in signature data that looks like
  // prose punctuation. The wallet tokenizer owns bare-link boundaries.
  if (createWalletActionBlock(value)) {
    return value;
  }
  let url = value.trim();
  let previous = "";
  while (url !== previous) {
    previous = url;
    url = url
      .replace(/[*_~`]+$/g, "")
      .replace(/[)\]}>.,，。；;:：!！?？]+$/g, "");
  }
  return url;
}

function hasUrlTokenBoundary(value: string, index: number): boolean {
  return hasBareUrlLeadingBoundary(value.slice(0, index));
}

function createWalletActionBlock(url: string): CardDescriptorBlock | null {
  const parsedUrl = tryParseUrl(url);
  const walletAction = parsedUrl ? parseWalletActionUrl(parsedUrl, url) : null;
  if (walletAction) {
    return {
      type: "wallet-action",
      descriptor: walletAction,
    };
  }
  return null;
}

function lexMarkdownBlocks(content: string): readonly Token[] {
  // Instantiate per call: Tiptap adds editor tokenizers to global Marked.
  const parser = new Marked(
    createBareUrlExtension(),
    createCjkEmphasisExtension({ math: false }),
  );
  return parser.lexer(content);
}

function lexActionInline(source: string): readonly Token[] {
  // Preserve trailing underscores in Link wallet signatures while keeping
  // bare-URL and CJK-emphasis boundaries aligned with Markdown rendering.
  const parser = new Marked(
    createBareUrlExtension({
      keepTrailingUnderscore: (candidate) => {
        return createWalletActionBlock(candidate) !== null;
      },
    }),
    createCjkEmphasisExtension({ math: false }),
  );
  return Lexer.lexInline(source, parser.defaults);
}

function actionCard<Kind extends string, Descriptor>(
  type: Kind,
  result: ChatActionParseResult<Descriptor>,
) {
  if (result.status === "invalid") {
    return {
      type: "unavailable-action" as const,
      descriptor: { originalUrl: result.originalUrl },
    };
  }
  return result.status === "valid"
    ? { type, descriptor: result.descriptor }
    : null;
}

function gmailActionCard(
  link: TrustedPlatformLink,
  context: ChatActionContext | undefined,
): CardDescriptorBlock | null {
  if (!context?.gmailActionsEnabled || !context.eventId) {
    return null;
  }
  const sourceUrl = gmailTriggerLink(link.value, context.threadId);
  if (sourceUrl) {
    return {
      type: "gmail-trigger",
      descriptor: {
        originalUrl: sourceUrl,
        threadId: context.threadId,
        sourceEventId: context.eventId,
      },
    };
  }
  const request = gmailAttachmentRequest(link.value, context.threadId);
  if (!request) {
    return null;
  }
  return {
    type: "gmail-attachment",
    descriptor: {
      ...request,
      threadId: context.threadId,
      sourceEventId: context.eventId,
    },
  };
}

function platformCard(
  link: TrustedPlatformLink,
  context: ChatActionContext | undefined,
): CardDescriptorBlock | null {
  const action =
    actionCard("integration-action", parseIntegrationAction(link, context)) ??
    actionCard(
      "connector-account-action",
      parseConnectorAccountActionUrl(link, context),
    ) ??
    actionCard(
      "remote-device-approval",
      parseRemoteDeviceApprovalUrl(link, context),
    ) ??
    actionCard(
      "permission-batch-action",
      parsePermissionBatchActionUrl(link, context),
    ) ??
    actionCard("permission-action", parsePermissionActionUrl(link, context)) ??
    actionCard("banking-action", parseBankingActionUrl(link, context)) ??
    actionCard(
      "browser-user-action",
      parseBrowserUserActionUrl(link, context),
    ) ??
    actionCard(
      "elicitation-action",
      parseElicitationActionUrl(link, context),
    ) ??
    actionCard("options-action", parseOptionsActionUrl(link, context));
  if (action) {
    return action;
  }
  const gmail = gmailActionCard(link, context);
  if (gmail) {
    return gmail;
  }
  const authorization = parseBrowserAuthorizationUrl(link);
  if (authorization) {
    return { type: "browser-authorization", descriptor: authorization };
  }
  const upgrade = parsePlanUpgradeUrl(link);
  if (upgrade) {
    return { type: "plan-upgrade", descriptor: upgrade };
  }
  const mail = parseMailDraftUrl(link);
  if (mail) {
    return { type: "mail-draft", descriptor: mail };
  }
  const session = parseBrowserSessionUrl(link);
  if (session && session.threadId === context?.threadId) {
    return { type: "browser-session", descriptor: session };
  }
  return null;
}

function createActionBlockFromUrl(
  value: string,
  context: ChatActionContext | undefined,
): CardDescriptorBlock | null {
  // Connectors and wallet links have their own origin policies. Only the
  // platform recognizers share the decision for this particular candidate.
  const link = parseTrustedPlatformLink(value);
  return (
    (link &&
      actionCard("subscription-reset", parseSubscriptionResetUrl(link))) ??
    actionCard("connector-action", parseConnectorActionUrl(value, context)) ??
    (link && platformCard(link, context)) ??
    createWalletActionBlock(value)
  );
}

interface ActionLinkMatch {
  readonly source: string;
  readonly keepStandaloneLabel?: boolean;
  readonly block: CardDescriptorBlock;
}

interface ActionText {
  readonly markdown: string;
  readonly matches: readonly ActionLinkMatch[];
}

function isLinkToken(token: Token): token is Tokens.Link {
  return token.type === "link";
}

function isEmphasisToken(
  token: Token,
): token is Tokens.Strong | Tokens.Em | Tokens.Del {
  return token.type === "strong" || token.type === "em" || token.type === "del";
}

function retainedActionLabel(tokens: readonly Token[]): string {
  return tokens
    .map((token) => {
      if (isEmphasisToken(token)) {
        const start = token.raw.indexOf(token.text);
        return (
          token.raw.slice(0, start) +
          retainedActionLabel(token.tokens) +
          token.raw.slice(start + token.text.length)
        );
      }
      // Link labels are already tokenized in a link's context. Their text must
      // not turn into headings, reference links or autolinks when moved out.
      return token.type === "text"
        ? token.raw.replace(
            /&#(?:[0-9]{1,7}|[xX][0-9a-fA-F]{1,6});|[\\`*_[\]{}()#+\-.!<>~|:@$=]/gu,
            (character) => {
              // Preserve existing entities; newly encoded punctuation must not
              // create backslash-delimited chat math syntax.
              return character.startsWith("&")
                ? character
                : `&#${character.charCodeAt(0)};`;
            },
          )
        : token.raw;
    })
    .join("");
}

function hasStreamingUrlBoundary(source: string, end: number): boolean {
  // A bare URL at the current stream tail can still gain a path or query.
  // Whitespace and closing wrappers terminate it; punctuation such as `.`
  // alone does not, even when Marked excludes it from an autolink token.
  const remaining = source.slice(end);
  return (
    /^[\s)）\]}>]/u.test(remaining) ||
    /^[.,，。；;:：!！?？]+\s/u.test(remaining)
  );
}

function isTerminatedActionLink(
  token: Tokens.Link,
  source: string,
  offset: number,
  requireUrlTerminator: boolean,
): boolean {
  return (
    !requireUrlTerminator ||
    token.raw.startsWith("[") ||
    token.raw.startsWith("<") ||
    hasStreamingUrlBoundary(source, offset + token.raw.length)
  );
}

export interface MarkdownMailDraftBatchLink {
  /** Marked's destination, before HAST URI normalization. */
  readonly href: string;
  /** Null retains a malformed or still-streaming occurrence as a link. */
  readonly descriptor: MailDraftBatchLink | null;
  readonly standalone: boolean;
}

function isStandaloneBatchLink(
  tokens: readonly Token[],
  text: string,
): boolean {
  const meaningful = tokens.filter((token) => {
    return token.type !== "text" || token.raw.trim() !== "";
  });
  return (
    (meaningful.length === 1 && meaningful[0]?.type === "link") ||
    (/^\S+$/u.test(text.trim()) && parseMailDraftBatchUrl(text.trim()) !== null)
  );
}

/** Source-aware batch recognition; HAST alone can trim invalid URL suffixes. */
export function markdownMailDraftBatchLinks(
  content: string,
  requireUrlTerminator: boolean,
): readonly MarkdownMailDraftBatchLink[] {
  const links: MarkdownMailDraftBatchLink[] = [];
  if (!content.includes("/mail/drafts/batch")) {
    return links;
  }
  const inline = (
    source: string,
    tokens: readonly Token[],
    requireTerminator: boolean,
    standalone: boolean,
  ): void => {
    let offset = 0;
    for (const token of tokens) {
      if (isLinkToken(token)) {
        const bare = !token.raw.startsWith("[") && !token.raw.startsWith("<");
        const candidate = bare
          ? new RegExp(`^${URL_TOKEN_PATTERN}`).exec(source.slice(offset))?.[0]
          : token.href;
        if (token.href.includes("/mail/drafts/batch")) {
          links.push({
            href: token.href,
            descriptor:
              candidate !== undefined &&
              isTerminatedActionLink(token, source, offset, requireTerminator)
                ? (parseMailDraftBatchUrl(candidate) ??
                  // A batch ID never absorbs the sentence's punctuation.
                  (bare ? parseMailDraftBatchUrl(token.href) : null))
                : null,
            standalone,
          });
        }
      } else if (isEmphasisToken(token)) {
        inline(token.text, token.tokens, false, false);
      } else if (isInlineBlockToken(token) && token.tokens) {
        inline(token.text, token.tokens, requireTerminator, standalone);
      }
      offset += token.raw.length;
    }
  };
  const blocks = (
    tokens: readonly Token[],
    requireTerminator: boolean,
    top: boolean,
  ): void => {
    for (const [index, token] of tokens.entries()) {
      const tail =
        requireTerminator &&
        index === tokens.length - 1 &&
        !/\s$/u.test(token.raw);
      if (isInlineBlockToken(token) && token.tokens) {
        const standalone =
          top &&
          token.type === "paragraph" &&
          isStandaloneBatchLink(token.tokens, token.text);
        inline(token.text, token.tokens, tail, standalone);
      } else if (isMarkdownContainer(token)) {
        if (token.type === "list") {
          for (const [itemIndex, item] of token.items.entries()) {
            blocks(
              item.tokens,
              tail && itemIndex === token.items.length - 1,
              false,
            );
          }
        } else {
          blocks(token.tokens, tail, false);
        }
      } else if (isMarkdownTable(token)) {
        const rows = [token.header, ...token.rows];
        for (const [rowIndex, row] of rows.entries()) {
          for (const [cellIndex, cell] of row.entries()) {
            inline(
              cell.text,
              cell.tokens,
              tail &&
                !token.raw.endsWith("|") &&
                rowIndex === rows.length - 1 &&
                cellIndex === row.length - 1,
              false,
            );
          }
        }
      }
    }
  };
  blocks(lexMarkdownBlocks(content), requireUrlTerminator, true);
  return links;
}

function retainedActionEmphasis(
  token: Tokens.Strong | Tokens.Em | Tokens.Del,
  inner: ActionText,
): string {
  const start = token.raw.indexOf(token.text);
  if (inner.matches.length > 0) {
    const text = inner.markdown.trim();
    // Removing a bare URL can empty the emphasis or leave whitespace at
    // its edges. Keep the remaining prose formatted, without orphan marks.
    return text
      ? inner.markdown.slice(0, inner.markdown.indexOf(text)) +
          token.raw.slice(0, start) +
          text +
          token.raw.slice(start + token.text.length) +
          inner.markdown.slice(inner.markdown.indexOf(text) + text.length)
      : inner.markdown;
  }
  return (
    token.raw.slice(0, start) +
    inner.markdown +
    token.raw.slice(start + token.text.length)
  );
}

interface ActionLinkOptions {
  readonly requireUrlTerminator: boolean;
  readonly allowMailDraftCard: boolean;
}

function terminatedActionLinkUrl(
  source: string,
  token: Tokens.Link,
  offset: number,
  options: ActionLinkOptions,
): string | null {
  if (
    !isTerminatedActionLink(token, source, offset, options.requireUrlTerminator)
  ) {
    return null;
  }
  const isBareLink = !token.raw.startsWith("[") && !token.raw.startsWith("<");
  // `lexActionInline` uses `createBareUrlExtension` (including wallet trailing
  // underscore preservation), so bare tokens already end at their URL boundary.
  if (isBareLink) {
    return token.raw;
  }
  // Inside a closed link, punctuation belongs to the attempt ID and must
  // reach validation unchanged. Only bare URLs can end in prose punctuation.
  return token.href.includes(ROUTES.connectorOAuthConfirm)
    ? token.href
    : trimPreviewUrl(token.href);
}

function actionLinkFromToken(
  source: string,
  token: Tokens.Link,
  offset: number,
  chatActionContext: ChatActionContext | undefined,
  options: ActionLinkOptions,
): ActionText {
  const unchanged: ActionText = { markdown: token.raw, matches: [] };
  // Batch links retain their labels and are registered on their own occurrences.
  if (token.href.includes("/mail/drafts/batch")) {
    return unchanged;
  }
  const url = terminatedActionLinkUrl(source, token, offset, options);
  if (url === null) {
    return unchanged;
  }
  const isBareLink = !token.raw.startsWith("[") && !token.raw.startsWith("<");
  const block = createActionBlockFromUrl(url, chatActionContext);
  if (block?.type === "mail-draft" && !options.allowMailDraftCard) {
    // Keep the existing bare-URL boundary without extracting the link
    // from its paragraph. Marked otherwise includes adjacent CJK prose.
    return {
      markdown: isBareLink
        ? cardSlotMarkdown(url) + token.raw.slice(url.length)
        : token.raw,
      matches: [],
    };
  }
  if (!block) {
    return unchanged;
  }
  const suffix = isBareLink ? token.raw.slice(url.length) : "";
  return {
    markdown:
      (token.raw.startsWith("[") ? retainedActionLabel(token.tokens) : "") +
      suffix,
    matches: [
      {
        source: token.raw.slice(0, token.raw.length - suffix.length),
        // The URL carries only an attempt ID. Keep any account instructions.
        keepStandaloneLabel:
          block.type === "connector-action" &&
          block.descriptor.kind === "oauth-confirmation" &&
          token.raw.startsWith("[") &&
          token.text !== url,
        block,
      },
    ],
  };
}

function actionLinksFromText(
  source: string,
  text: string,
  offset: number,
  chatActionContext: ChatActionContext | undefined,
  options: ActionLinkOptions,
): ActionText {
  const matches: ActionLinkMatch[] = [];
  // Bare relative platform paths are text to Markdown, but remain valid
  // action candidates. Never scan code spans, images, or ordinary links.
  const markdown = text.replace(
    new RegExp(URL_TOKEN_PATTERN, "g"),
    (match: string, index: number) => {
      if (
        !hasUrlTokenBoundary(source, offset + index) ||
        (options.requireUrlTerminator &&
          !hasStreamingUrlBoundary(source, offset + index + match.length))
      ) {
        return match;
      }
      if (match.includes("/mail/drafts/batch")) {
        return parseMailDraftBatchUrl(match) ? cardSlotMarkdown(match) : match;
      }
      const url = trimPreviewUrl(match);
      const block = createActionBlockFromUrl(url, chatActionContext);
      if (!block) {
        return match;
      }
      if (block.type === "mail-draft" && !options.allowMailDraftCard) {
        return cardSlotMarkdown(url) + match.slice(url.length);
      }
      matches.push({ source: url, block });
      return match.slice(url.length);
    },
  );
  return { markdown, matches };
}

function actionLinksFromTokens(
  source: string,
  tokens: readonly Token[],
  chatActionContext: ChatActionContext | undefined,
  options: ActionLinkOptions,
): ActionText {
  const matches: ActionLinkMatch[] = [];
  const parts: string[] = [];
  let offset = 0;
  for (const token of tokens) {
    let retained = token.raw;
    if (isLinkToken(token)) {
      // Explicit links, `<url>` autolinks, and `createBareUrlExtension` bare
      // URLs already enforce their leading boundaries (including after bold
      // punctuation/CJK such as `**请审批：**https://...`).
      const link = actionLinkFromToken(
        source,
        token,
        offset,
        chatActionContext,
        options,
      );
      matches.push(...link.matches);
      retained = link.markdown;
    } else if (isEmphasisToken(token)) {
      const inner = actionLinksFromTokens(
        token.text,
        token.tokens,
        chatActionContext,
        {
          ...options,
          // A complete emphasis token closes the contained URL.
          requireUrlTerminator: false,
          allowMailDraftCard: false,
        },
      );
      matches.push(...inner.matches);
      retained = retainedActionEmphasis(token, inner);
    } else if (token.type === "text") {
      const text = actionLinksFromText(
        source,
        token.raw,
        offset,
        chatActionContext,
        options,
      );
      matches.push(...text.matches);
      retained = text.markdown;
    }
    parts.push(retained);
    offset += token.raw.length;
  }
  return { markdown: parts.join(""), matches };
}

function actionLinksFromMarkdown(
  source: string,
  chatActionContext: ChatActionContext | undefined,
  options: ActionLinkOptions,
): ActionText {
  if (!new RegExp(URL_TOKEN_PATTERN).test(source)) {
    return { markdown: source, matches: [] };
  }
  return actionLinksFromTokens(
    source,
    lexActionInline(source),
    chatActionContext,
    options,
  );
}

/** Only a complete top-level paragraph can promote a mail link to a card. */
function standaloneMailDraftRows(content: string): ReadonlySet<number> {
  const rows = new Set<number>();
  if (!content.includes("/mail/drafts/")) {
    return rows;
  }
  let row = 0;
  for (const token of lexMarkdownBlocks(content)) {
    if (token.type === "paragraph") {
      const meaningful = token.tokens?.filter((child) => {
        return child.type !== "text" || child.raw.trim() !== "";
      });
      const child = meaningful?.length === 1 ? meaningful[0] : undefined;
      const url =
        child?.type === "link"
          ? child.href
          : child?.type === "text"
            ? child.text.trim()
            : undefined;
      const link = url && parseTrustedPlatformLink(url);
      if (link && parseMailDraftUrl(link)) {
        rows.add(row);
      }
    }
    row += token.raw.split("\n").length - 1;
  }
  return rows;
}

function retainedActionMarkdown(
  line: string,
  actionLine: ActionText,
): string | null {
  const first = actionLine.matches[0];
  if (
    actionLine.matches.length === 1 &&
    first &&
    !first.keepStandaloneLabel &&
    stripMarkdownLineDecorations(line) ===
      stripMarkdownLineDecorations(first.source)
  ) {
    return null;
  }

  return actionLine.markdown;
}

function isMarkdownContainer(
  token: Token,
): token is Tokens.List | Tokens.Blockquote {
  return token.type === "list" || token.type === "blockquote";
}

function isInlineBlockToken(
  token: Token,
): token is Tokens.Paragraph | Tokens.Heading | Tokens.Text {
  return (
    token.type === "paragraph" ||
    token.type === "heading" ||
    token.type === "text"
  );
}

function isMarkdownTable(token: Token): token is Tokens.Table {
  return token.type === "table";
}

function hasMultilineCodeSpan(tokens: readonly Token[]): boolean {
  return tokens.some((token) => {
    if (token.type === "codespan") {
      return token.raw.includes("\n");
    }
    return (
      (isEmphasisToken(token) || isLinkToken(token)) &&
      hasMultilineCodeSpan(token.tokens)
    );
  });
}

interface OptionsFence {
  readonly endRow: number;
  readonly descriptor: OptionsActionDescriptor | undefined;
}

function markdownCodeBoundaries(
  content: string,
  options: EventBodyPlanOptions,
) {
  const fences = new Map<number, OptionsFence>();
  const context =
    options.optionsFences && content.includes("okou-options")
      ? options.chatActionContext
      : undefined;
  let fenceIndex = 0;
  const rows = new Set<number>();
  const inlineBlockEndRows = new Map<number, number>();
  if (
    !context &&
    ((!/^(?: {4}| {0,3}[\t>])/mu.test(content) &&
      !(content.includes("`") && content.includes("\n"))) ||
      !new RegExp(URL_TOKEN_PATTERN).test(content))
  ) {
    return { rows, inlineBlockEndRows, fences };
  }

  // Indentation alone cannot distinguish nested list prose from code. Block
  // tokens retain line breaks even when a container removes its line prefixes.
  const topLevel = lexMarkdownBlocks(content);
  const visit = (tokens: readonly Token[], firstRow: number): void => {
    let row = firstRow;
    for (const token of tokens) {
      const lineBreaks = token.raw.split("\n").length - 1;
      if (token.type === "code") {
        const count = lineBreaks + (token.raw.endsWith("\n") ? 0 : 1);
        if (
          context &&
          tokens === topLevel &&
          token.lang === "okou-options" &&
          typeof token.text === "string"
        ) {
          const index = fenceIndex++;
          const closed = isClosedFence(token.raw);
          const descriptor = closed
            ? parseOptionsFence(token.text, index, context)
            : undefined;
          // Hide partial live JSON only. Invalid final blocks stay readable as code.
          if (descriptor || (!closed && options.requireUrlTerminator)) {
            fences.set(row, { endRow: row + count - 1, descriptor });
            row += lineBreaks;
            continue;
          }
        }
        for (let index = 0; index < count; index += 1) {
          rows.add(row + index);
        }
      } else if (isMarkdownContainer(token)) {
        if (token.type === "list") {
          let itemRow = row;
          for (const item of token.items) {
            visit(item.tokens, itemRow);
            itemRow += item.raw.split("\n").length - 1;
          }
        } else {
          visit(token.tokens, row);
        }
      } else if (
        isInlineBlockToken(token) &&
        token.tokens &&
        hasMultilineCodeSpan(token.tokens)
      ) {
        // Keep the containing inline block together so the line scanner cannot
        // turn a URL inside a multiline code span into an action. Real actions
        // before or after the span are still recognized within the same block.
        inlineBlockEndRows.set(
          row,
          row + lineBreaks - (token.raw.endsWith("\n") ? 1 : 0),
        );
      }
      row += lineBreaks;
    }
  };
  visit(topLevel, 0);
  return { rows, inlineBlockEndRows, fences };
}

function splitMarkdownTableRow(line: string): string[] | null {
  const trimmed = line.trim();
  if (!trimmed.includes("|")) {
    return null;
  }

  const cells: string[] = [];
  let current = "";
  let escaped = false;
  for (const char of trimmed) {
    if (escaped) {
      current += char;
      escaped = false;
      continue;
    }
    if (char === "\\") {
      current += char;
      escaped = true;
      continue;
    }
    if (char === "|") {
      cells.push(current.trim());
      current = "";
      continue;
    }
    current += char;
  }
  cells.push(current.trim());

  if (cells[0] === "") {
    cells.shift();
  }
  if (cells.at(-1) === "") {
    cells.pop();
  }

  return cells.length >= 2 ? cells : null;
}

function isMarkdownTableSeparator(line: string): boolean {
  const cells = splitMarkdownTableRow(line);
  return (
    cells !== null &&
    cells.every((cell) => {
      return /^:?-{3,}:?$/.test(cell.replace(/\s+/g, ""));
    })
  );
}

function isMarkdownTableContentRow(line: string): boolean {
  const cells = splitMarkdownTableRow(line);
  return (
    cells !== null &&
    cells.some((cell) => {
      return cell.length > 0;
    })
  );
}

function markdownTableRowIndexes(lines: string[]): Set<number> {
  const indexes = new Set<number>();
  for (let index = 0; index < lines.length - 1; index += 1) {
    if (
      isMarkdownTableContentRow(lines[index]!) &&
      isMarkdownTableSeparator(lines[index + 1]!)
    ) {
      indexes.add(index);
      indexes.add(index + 1);

      for (
        let rowIndex = index + 2;
        rowIndex < lines.length && isMarkdownTableContentRow(lines[rowIndex]!);
        rowIndex += 1
      ) {
        indexes.add(rowIndex);
      }
    }
  }
  return indexes;
}

// ---------------------------------------------------------------------------
// Block parsing
// ---------------------------------------------------------------------------

/** The URL a card's slot stands on, and the key its signals are looked up by. */
export function cardSlotUrl(block: CardDescriptorBlock): string {
  if (block.type === "plan-upgrade" || block.type === "browser-session") {
    return block.descriptor.href;
  }
  if (block.type === "options-action") {
    // A local Markdown slot only. The transcript keeps the original JSON.
    return (
      block.descriptor.originalUrl ??
      `#okou-options-${block.descriptor.requestId}`
    );
  }
  return block.descriptor.originalUrl;
}

function cardSlotMarkdown(url: string): string {
  const label = url
    .replace(/\\/g, String.raw`\\`)
    .replace(/\]/g, String.raw`\]`);
  return `[${label}](<${url}>)`;
}

interface EventBodyPlan {
  /**
   * The event body as one markdown document. Where the scanner recognized a
   * card, the prose carries a link to the card's URL standing alone in a
   * paragraph; the tree pass swaps those paragraphs for the cards registered
   * under the same URL and leaves any it cannot resolve as ordinary links.
   */
  readonly treeSource: string;
  /** The recognized cards, in the order their slots appear in the source. */
  readonly descriptors: readonly CardDescriptorBlock[];
}

/** Plan the Markdown and its card slots together, preserving source order. */
export function eventBodyPlan(
  content: string,
  options: EventBodyPlanOptions = {},
): EventBodyPlan {
  const descriptors: CardDescriptorBlock[] = [];
  const parts: string[] = [];
  const lines = content.split("\n");
  const tableRowIndexes = markdownTableRowIndexes(lines);
  const codeBoundaries = markdownCodeBoundaries(content, options);
  const mailDraftRows = standaloneMailDraftRows(content);
  const markdownBuffer: string[] = [];
  let firstMarkdownLineIsCode: boolean | null = null;
  let openFence: OpenMarkdownFence | null = null;
  const flushMarkdownBuffer = () => {
    const source = markdownBuffer.join("\n");
    // Code must keep its indentation. Retained list prose starts a new
    // Markdown fragment after a card and keeps the existing dedenting behavior.
    const joined = firstMarkdownLineIsCode
      ? source.replace(/^(?:[ \t]*\r?\n)+/u, "").trimEnd()
      : source.trim();
    if (joined) {
      parts.push(joined);
    }
    markdownBuffer.length = 0;
    firstMarkdownLineIsCode = null;
  };

  const pushMarkdownLine = (line: string, isCode = false) => {
    if (firstMarkdownLineIsCode === null && /\S/u.test(line)) {
      firstMarkdownLineIsCode = isCode;
    }
    markdownBuffer.push(line);
  };

  for (let lineIndex = 0; lineIndex < lines.length; lineIndex += 1) {
    const line = lines[lineIndex]!;
    const fence = codeBoundaries.fences.get(lineIndex);
    if (fence) {
      if (fence.descriptor) {
        flushMarkdownBuffer();
        const block = {
          type: "options-action",
          descriptor: fence.descriptor,
        } as const;
        descriptors.push(block);
        parts.push(cardSlotMarkdown(cardSlotUrl(block)));
      }
      lineIndex = fence.endRow;
      continue;
    }
    if (codeBoundaries.rows.has(lineIndex)) {
      pushMarkdownLine(line, true);
      continue;
    }
    const nextFence = nextMarkdownFence(line, openFence);
    if (openFence !== null || nextFence !== null) {
      openFence = nextFence;
      pushMarkdownLine(line);
      continue;
    }

    const inlineBlockEnd = codeBoundaries.inlineBlockEndRows.get(lineIndex);
    if (inlineBlockEnd === undefined && tableRowIndexes.has(lineIndex)) {
      pushMarkdownLine(line);
      continue;
    }

    const actionSource =
      inlineBlockEnd === undefined
        ? line
        : lines.slice(lineIndex, inlineBlockEnd + 1).join("\n");
    if (inlineBlockEnd !== undefined) {
      lineIndex = inlineBlockEnd;
    }
    const actionLine = actionLinksFromMarkdown(
      actionSource,
      options.chatActionContext,
      {
        requireUrlTerminator:
          options.requireUrlTerminator === true &&
          lineIndex === lines.length - 1,
        allowMailDraftCard: mailDraftRows.has(lineIndex),
      },
    );
    if (actionLine.matches.length > 0) {
      const retainedMarkdown = retainedActionMarkdown(actionSource, actionLine);
      if (retainedMarkdown) {
        pushMarkdownLine(retainedMarkdown);
      }
      flushMarkdownBuffer();
      for (const { block } of actionLine.matches) {
        descriptors.push(block);
        parts.push(cardSlotMarkdown(cardSlotUrl(block)));
      }
      continue;
    }

    pushMarkdownLine(actionLine.markdown);
  }

  flushMarkdownBuffer();

  return { treeSource: parts.join("\n\n"), descriptors };
}
