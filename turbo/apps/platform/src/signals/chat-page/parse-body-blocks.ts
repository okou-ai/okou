import { classifyMessageArtifact as classifyChatAttachment } from "@okouai/api-contracts/validators/message-artifact";
import { getDefaults, Lexer, Tokenizer, type Token, type Tokens } from "marked";
import { authenticatedWebFile, tryParseUrl } from "../../lib/message-url.ts";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { isArtifactPublicationFilePath } from "@okouai/api-contracts/contracts/artifact-delivery";
import {
  parseConnectorActionUrl,
  type ConnectorActionDescriptor,
} from "./connector-action-block.ts";
import {
  connectorAccountActionResourceKey,
  parseConnectorAccountActionUrl,
  type ConnectorAccountActionDescriptor,
} from "./connector-account-action-block.ts";
import {
  parseRemoteDeviceApprovalUrl,
  type RemoteDeviceApprovalDescriptor,
} from "./remote-device-approval-block.ts";
import type { ChatActionContext } from "./chat-action-context.ts";
import {
  parsePermissionBatchActionUrl,
  permissionBatchActionResourceKey,
  type PermissionBatchActionDescriptor,
} from "./permission-batch-action-block.ts";
import {
  parsePermissionActionUrl,
  permissionActionResourceKey,
  type PermissionActionDescriptor,
} from "./permission-action-block.ts";
import {
  bankingActionResourceKey,
  parseBankingActionUrl,
  type BankingActionDescriptor,
} from "./banking-action-block.ts";
import {
  parseWalletActionUrl,
  type WalletActionDescriptor,
} from "./wallet-action-block.ts";
import {
  parseComputerUseAuthorizationUrl,
  type ComputerUseAuthorizationDescriptor,
} from "./computer-use-authorization-block.ts";
import {
  parseBrowserAuthorizationUrl,
  type BrowserAuthorizationDescriptor,
} from "./browser-authorization-block.ts";
import {
  parseHostAuthorizationUrl,
  type HostAuthorizationDescriptor,
} from "./host-authorization-block.ts";
import {
  parseDesktopShellAuthorizationUrl,
  type DesktopShellAuthorizationDescriptor,
} from "./desktop-shell-authorization-block.ts";
import {
  parsePlanUpgradeUrl,
  type PlanUpgradeDescriptor,
} from "./plan-upgrade-block.ts";
import type { ArtifactKind } from "./artifact-card-signals.ts";
import { parseMailDraftUrl, type MailDraftDescriptor } from "./mail-draft.ts";
import {
  parseMailDraftBatchUrl,
  type MailDraftBatchDescriptor,
  type MailDraftBatchRefs,
} from "./mail-draft-batch-url.ts";
import {
  parseBrowserSessionUrl,
  type BrowserSessionDescriptor,
} from "./browser-session-block.ts";
import {
  browserUserActionResourceKey,
  parseBrowserUserActionUrl,
  type BrowserUserActionDescriptor,
} from "./browser-user-action-block.ts";
import { isTrustedPlatformHostname } from "./trusted-platform-url.ts";
import {
  isOfficialTemplatePreviewUrl,
  officialTemplatePreviewContentType,
} from "@okouai/core/official-template-preview";
import {
  parseSubscriptionResetUrl,
  subscriptionResetResourceKey,
  type SubscriptionResetDescriptor,
} from "./subscription-reset-block.ts";
import {
  elicitationActionResourceKey,
  parseElicitationActionUrl,
  type ElicitationActionDescriptor,
} from "./elicitation-action-block.ts";

import {
  resolveHostedSiteDomains,
  resolvePublicArtifactsBaseUrl,
} from "../../lib/platform-host.ts";

// ---------------------------------------------------------------------------
// Types
// ---------------------------------------------------------------------------

export type BodyPreviewKind = ArtifactKind;

export interface ParsedMarkdownBlock {
  type: "markdown";
  id: string;
  content: string;
}

export type ParsedBodyBlock =
  | ParsedMarkdownBlock
  | {
      type: "subscription-reset";
      resourceKey: string;
      descriptor: SubscriptionResetDescriptor;
    }
  | {
      type: "connector-action";
      resourceKey: string;
      descriptor: ConnectorActionDescriptor;
    }
  | {
      type: "connector-account-action";
      resourceKey: string;
      descriptor: ConnectorAccountActionDescriptor;
    }
  | {
      type: "remote-device-approval";
      resourceKey: string;
      descriptor: RemoteDeviceApprovalDescriptor;
    }
  | {
      type: "permission-action";
      resourceKey: string;
      descriptor: PermissionActionDescriptor;
    }
  | {
      type: "permission-batch-action";
      resourceKey: string;
      descriptor: PermissionBatchActionDescriptor;
    }
  | {
      type: "banking-action";
      resourceKey: string;
      descriptor: BankingActionDescriptor;
    }
  | {
      type: "wallet-action";
      resourceKey: string;
      descriptor: WalletActionDescriptor;
    }
  | {
      type: "unavailable-action";
      resourceKey: string;
      descriptor: { readonly originalUrl: string };
    }
  | {
      type: "browser-authorization";
      resourceKey: string;
      descriptor: BrowserAuthorizationDescriptor;
    }
  | {
      type: "computer-use-authorization";
      resourceKey: string;
      descriptor: ComputerUseAuthorizationDescriptor;
    }
  | {
      type: "ssh-authorization" | "vnc-authorization";
      resourceKey: string;
      descriptor: HostAuthorizationDescriptor;
    }
  | {
      type: "desktop-shell-authorization";
      resourceKey: string;
      descriptor: DesktopShellAuthorizationDescriptor;
    }
  | {
      type: "plan-upgrade";
      resourceKey: string;
      descriptor: PlanUpgradeDescriptor;
    }
  | {
      type: "mail-draft-batch";
      resourceKey: string;
      descriptor: MailDraftBatchDescriptor;
    }
  | {
      type: "mail-draft";
      resourceKey: string;
      descriptor: MailDraftDescriptor;
    }
  | {
      type: "browser-session";
      resourceKey: string;
      descriptor: BrowserSessionDescriptor;
    }
  | {
      type: "browser-user-action";
      resourceKey: string;
      descriptor: BrowserUserActionDescriptor;
    }
  | {
      type: "elicitation-action";
      resourceKey: string;
      descriptor: ElicitationActionDescriptor;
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

interface ParseBodyBlocksOptions {
  readonly previews?: boolean;
  /** A streaming bare URL needs a following boundary before becoming a card. */
  readonly requireUrlTerminator?: boolean;
  readonly chatActionContext?: ChatActionContext;
  readonly mailDraftBatchEnabled?: boolean;
  /** Stored batches already read for this body's short review links. */
  readonly mailDraftBatchRefs?: MailDraftBatchRefs;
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
const PLATFORM_FILE_CDN_HOSTS = [
  "cdn.vm0.io",
  "cdn.okou.io",
  "cdn.vm7.io",
] as const;
const HOSTED_SITE_SLUG_PATTERN = /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/u;
const URL_TOKEN_PATTERN = String.raw`(?:https?:\/\/|\/(?:agents|connectors|elicitation|f|artifacts|browsers|computer-use)\/|\/api\/web\/file-url\?|\/browser\/(?:actions|authorize)\/|\/subscriptions\/|\/mail\/drafts\/|\/\?settings=billing&billingView=)[^\s<>"'()（）【】《》「」『』“”‘’，。；：！？、]+`;
const URL_TOKEN_TYPOGRAPHIC_DELIMITER_PATTERN =
  /^[\p{Pd}\p{Pe}\p{Pf}\p{Pi}\p{Po}\p{Ps}\p{Sm}\p{So}]$/u;
const URL_TOKEN_EMBEDDING_DELIMITER_PATTERN = /^[-./\\_*;~=&%+@#?]$/u;
const URL_TOKEN_PRECEDING_GRAPHEME_BASE_PATTERN = /([\s\S])[\p{M}\p{Sk}]*$/u;
const URL_TOKEN_TRAILING_EMOJI_SEQUENCE_PATTERN =
  /(?:[#*0-9]\uFE0F?\u20E3|\u{1F3F4}[\u{E0061}-\u{E007A}]+\u{E007F})$/u;
const MARKDOWN_LINK_TOKEN_PREFIX_PATTERN = /\[[^\]\n]+\]\($/u;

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

function isPlatformFileUrl(url: string): boolean {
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
    OKOU_SHORT_ARTIFACT_ORIGINS.includes(parsed.origin) &&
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
  if (normalizedHostname === "files.sites.vm7.io") {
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
  const prefix = value.slice(0, index);
  if (MARKDOWN_LINK_TOKEN_PREFIX_PATTERN.test(prefix)) {
    return true;
  }

  // Keycaps and subdivision flags end in enclosing or tag characters whose
  // bases are deliberately not general delimiters. Accept only their complete
  // standard sequences instead of treating arbitrary digits or controls as a
  // boundary.
  if (URL_TOKEN_TRAILING_EMOJI_SEQUENCE_PATTERN.test(prefix)) {
    return true;
  }

  // Presentation selectors, combining marks, and skin-tone modifiers belong
  // to the preceding grapheme. Classifying its base keeps composite emoji as
  // delimiters without treating a decomposed letter as punctuation.
  const previousCodePoint =
    URL_TOKEN_PRECEDING_GRAPHEME_BASE_PATTERN.exec(prefix)?.[1] ?? "";
  if (!previousCodePoint || /\s/u.test(previousCodePoint)) {
    return true;
  }

  // Marked splits both `label：https://...` and `prefixhttps://...` into a
  // text token followed by a link token. Accept language-independent
  // typographic delimiters, but keep identifier, path, glob, assignment,
  // query and address connectors embedded in their original content.
  return (
    URL_TOKEN_TYPOGRAPHIC_DELIMITER_PATTERN.test(previousCodePoint) &&
    !URL_TOKEN_EMBEDDING_DELIMITER_PATTERN.test(previousCodePoint)
  );
}

function createBrowserUserActionBlock(
  url: string,
  chatActionContext: ChatActionContext | undefined,
): Extract<
  ParsedBodyBlock,
  { type: "browser-user-action" | "unavailable-action" }
> | null {
  const result = parseBrowserUserActionUrl(url, chatActionContext);
  if (result.status === "valid") {
    return {
      type: "browser-user-action",
      resourceKey: browserUserActionResourceKey(result.descriptor),
      descriptor: result.descriptor,
    };
  }
  if (result.status === "invalid") {
    return {
      type: "unavailable-action",
      resourceKey: result.originalUrl,
      descriptor: { originalUrl: result.originalUrl },
    };
  }
  return null;
}

function createElicitationActionBlock(
  url: string,
  chatActionContext: ChatActionContext | undefined,
): Extract<
  ParsedBodyBlock,
  { type: "elicitation-action" | "unavailable-action" }
> | null {
  const result = parseElicitationActionUrl(url, chatActionContext);
  if (result.status === "valid") {
    return {
      type: "elicitation-action",
      resourceKey: elicitationActionResourceKey(result.descriptor),
      descriptor: result.descriptor,
    };
  }
  if (result.status === "invalid") {
    return {
      type: "unavailable-action",
      resourceKey: result.originalUrl,
      descriptor: { originalUrl: result.originalUrl },
    };
  }
  return null;
}

function createWalletActionBlock(url: string): CardDescriptorBlock | null {
  const parsedUrl = tryParseUrl(url);
  const walletAction = parsedUrl ? parseWalletActionUrl(parsedUrl, url) : null;
  if (walletAction) {
    return {
      type: "wallet-action",
      resourceKey: walletAction.originalUrl,
      descriptor: walletAction,
    };
  }
  return null;
}

class WalletActionTokenizer extends Tokenizer {
  override url(source: string): Tokens.Link | undefined {
    const candidate = new RegExp(`^${URL_TOKEN_PATTERN}`).exec(source)?.[0];
    // Marked's GFM autolinker removes trailing underscores. Keep URL data in
    // wallet signatures while leaving sentence punctuation outside bare links.
    const url = candidate?.replace(/[)\]}>.,，。；;:：!！?？]+$/gu, "");
    if (!url || !createWalletActionBlock(url)) {
      return super.url(source);
    }
    return {
      type: "link",
      raw: url,
      href: url,
      text: url,
      tokens: [{ type: "text", raw: url, text: url }],
    };
  }
}

function createComputerAuthorizationBlock(
  url: string,
): CardDescriptorBlock | null {
  const browserAuthorization = parseBrowserAuthorizationUrl(url);
  if (browserAuthorization) {
    return {
      type: "browser-authorization",
      resourceKey: browserAuthorization.originalUrl,
      descriptor: browserAuthorization,
    };
  }

  const vncAuthorization = parseHostAuthorizationUrl("vnc", url);
  if (vncAuthorization) {
    return {
      type: "vnc-authorization",
      resourceKey: vncAuthorization.id,
      descriptor: vncAuthorization,
    };
  }
  const sshAuthorization = parseHostAuthorizationUrl("ssh", url);
  if (sshAuthorization) {
    return {
      type: "ssh-authorization",
      resourceKey: sshAuthorization.id,
      descriptor: sshAuthorization,
    };
  }
  const desktopShellAuthorization = parseDesktopShellAuthorizationUrl(url);
  if (desktopShellAuthorization) {
    return {
      type: "desktop-shell-authorization",
      resourceKey: desktopShellAuthorization.originalUrl,
      descriptor: desktopShellAuthorization,
    };
  }

  const computerUseAuthorization = parseComputerUseAuthorizationUrl(url);
  if (computerUseAuthorization) {
    return {
      type: "computer-use-authorization",
      resourceKey: computerUseAuthorization.href,
      descriptor: computerUseAuthorization,
    };
  }

  return null;
}

function createPermissionActionBlock(
  url: string,
  chatActionContext: ChatActionContext | undefined,
): CardDescriptorBlock | null {
  const batch = parsePermissionBatchActionUrl(url, chatActionContext);
  if (batch.status === "valid") {
    return {
      type: "permission-batch-action",
      resourceKey: permissionBatchActionResourceKey(batch.descriptor),
      descriptor: batch.descriptor,
    };
  }
  if (batch.status === "invalid") {
    return {
      type: "unavailable-action",
      resourceKey: batch.originalUrl,
      descriptor: { originalUrl: batch.originalUrl },
    };
  }

  const permissionAction = parsePermissionActionUrl(url, chatActionContext);
  if (permissionAction.status === "valid") {
    return {
      type: "permission-action",
      resourceKey: permissionActionResourceKey(permissionAction.descriptor),
      descriptor: permissionAction.descriptor,
    };
  }
  if (permissionAction.status === "invalid") {
    return {
      type: "unavailable-action",
      resourceKey: permissionAction.originalUrl,
      descriptor: { originalUrl: permissionAction.originalUrl },
    };
  }
  return null;
}

function createRemoteDeviceApprovalBlock(
  url: string,
  context: ChatActionContext | undefined,
): CardDescriptorBlock | null {
  const approval = parseRemoteDeviceApprovalUrl(url, context);
  if (approval.status === "valid") {
    return {
      type: "remote-device-approval",
      resourceKey: url,
      descriptor: approval.descriptor,
    };
  }
  if (approval.status === "invalid") {
    return {
      type: "unavailable-action",
      resourceKey: url,
      descriptor: { originalUrl: url },
    };
  }
  return null;
}

function createMailDraftActionBlock(
  url: string,
  mailDraftBatchRefs: MailDraftBatchRefs | undefined,
): CardDescriptorBlock | null {
  const mailDraftBatch = parseMailDraftBatchUrl(url, mailDraftBatchRefs);
  if (mailDraftBatch) {
    return {
      type: "mail-draft-batch",
      resourceKey: JSON.stringify([
        mailDraftBatch.mailDraftIds,
        mailDraftBatch.title,
      ]),
      descriptor: mailDraftBatch,
    };
  }

  const mailDraft = parseMailDraftUrl(url);
  if (mailDraft) {
    return {
      type: "mail-draft",
      resourceKey: mailDraft.mailDraftId,
      descriptor: mailDraft,
    };
  }
  return null;
}

function createActionBlockFromUrl(
  url: string,
  chatActionContext: ChatActionContext | undefined,
  mailDraftBatchRefs: MailDraftBatchRefs | undefined,
): CardDescriptorBlock | null {
  const subscriptionReset = parseSubscriptionResetUrl(url);
  if (subscriptionReset.status === "valid") {
    return {
      type: "subscription-reset",
      resourceKey: subscriptionResetResourceKey(subscriptionReset.descriptor),
      descriptor: subscriptionReset.descriptor,
    };
  }
  if (subscriptionReset.status === "invalid") {
    return {
      type: "unavailable-action",
      resourceKey: subscriptionReset.originalUrl,
      descriptor: { originalUrl: subscriptionReset.originalUrl },
    };
  }
  const connectorAction = parseConnectorActionUrl(url, chatActionContext);
  if (connectorAction.status === "valid") {
    return {
      type: "connector-action",
      resourceKey: connectorAction.descriptor.originalUrl,
      descriptor: connectorAction.descriptor,
    };
  }
  if (connectorAction.status === "invalid") {
    return {
      type: "unavailable-action",
      resourceKey: connectorAction.originalUrl,
      descriptor: { originalUrl: connectorAction.originalUrl },
    };
  }

  const connectorAccountAction = parseConnectorAccountActionUrl(
    url,
    chatActionContext,
  );
  if (connectorAccountAction.status === "valid") {
    return {
      type: "connector-account-action",
      resourceKey: connectorAccountActionResourceKey(
        connectorAccountAction.descriptor,
      ),
      descriptor: connectorAccountAction.descriptor,
    };
  }
  if (connectorAccountAction.status === "invalid") {
    return {
      type: "unavailable-action",
      resourceKey: connectorAccountAction.originalUrl,
      descriptor: { originalUrl: connectorAccountAction.originalUrl },
    };
  }

  const remoteDeviceApproval = createRemoteDeviceApprovalBlock(
    url,
    chatActionContext,
  );
  if (remoteDeviceApproval) {
    return remoteDeviceApproval;
  }

  const permissionAction = createPermissionActionBlock(url, chatActionContext);
  if (permissionAction) {
    return permissionAction;
  }

  const bankingAction = parseBankingActionUrl(url, chatActionContext);
  if (bankingAction.status === "valid") {
    return {
      type: "banking-action",
      resourceKey: bankingActionResourceKey(bankingAction.descriptor),
      descriptor: bankingAction.descriptor,
    };
  }
  if (bankingAction.status === "invalid") {
    return {
      type: "unavailable-action",
      resourceKey: bankingAction.originalUrl,
      descriptor: { originalUrl: bankingAction.originalUrl },
    };
  }

  const browserUserAction = createBrowserUserActionBlock(
    url,
    chatActionContext,
  );
  if (browserUserAction) {
    return browserUserAction;
  }

  const elicitationAction = createElicitationActionBlock(
    url,
    chatActionContext,
  );
  if (elicitationAction) {
    return elicitationAction;
  }

  const computerAuthorization = createComputerAuthorizationBlock(url);
  if (computerAuthorization) {
    return computerAuthorization;
  }

  const planUpgrade = parsePlanUpgradeUrl(url);
  if (planUpgrade) {
    return {
      type: "plan-upgrade",
      resourceKey: planUpgrade.presentationRunId ?? planUpgrade.href,
      descriptor: planUpgrade,
    };
  }

  const mailDraft = createMailDraftActionBlock(url, mailDraftBatchRefs);
  if (mailDraft) {
    return mailDraft;
  }

  const browserSession = parseBrowserSessionUrl(url);
  if (
    browserSession &&
    browserSession.threadId === chatActionContext?.threadId
  ) {
    return {
      type: "browser-session",
      resourceKey: browserSession.href,
      descriptor: browserSession,
    };
  }

  return createWalletActionBlock(url);
}

interface ActionLinkMatch {
  readonly source: string;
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
  readonly descriptor: MailDraftBatchDescriptor | null;
  readonly standalone: boolean;
}

function isStandaloneBatchLink(
  tokens: readonly Token[],
  text: string,
  mailDraftBatchRefs: MailDraftBatchRefs | undefined,
): boolean {
  const meaningful = tokens.filter((token) => {
    return token.type !== "text" || token.raw.trim() !== "";
  });
  return (
    (meaningful.length === 1 && meaningful[0]?.type === "link") ||
    (/^\S+$/u.test(text.trim()) &&
      parseMailDraftBatchUrl(text.trim(), mailDraftBatchRefs) !== null)
  );
}

/** Source-aware batch recognition; HAST alone can trim invalid URL suffixes. */
export function markdownMailDraftBatchLinks(
  content: string,
  requireUrlTerminator: boolean,
  mailDraftBatchRefs?: MailDraftBatchRefs,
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
                ? (parseMailDraftBatchUrl(candidate, mailDraftBatchRefs) ??
                  // A batch ID never absorbs the sentence's punctuation.
                  (bare
                    ? parseMailDraftBatchUrl(token.href, mailDraftBatchRefs)
                    : null))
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
          isStandaloneBatchLink(token.tokens, token.text, mailDraftBatchRefs);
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
  blocks(Lexer.lex(content, getDefaults()), requireUrlTerminator, true);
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
  readonly mailDraftBatchEnabled: boolean;
  readonly mailDraftBatchRefs: MailDraftBatchRefs | undefined;
}

function terminatedActionLinkUrl(
  source: string,
  token: Tokens.Link,
  offset: number,
  options: ActionLinkOptions,
): string | null {
  const isBareLink = !token.raw.startsWith("[") && !token.raw.startsWith("<");
  // GFM autolinks can include adjacent Chinese punctuation and prose.
  // Keep the established URL boundary when extracting a bare action.
  const candidate = isBareLink
    ? new RegExp(`^${URL_TOKEN_PATTERN}`).exec(token.raw)?.[0]
    : token.href;
  if (
    candidate === undefined ||
    !isTerminatedActionLink(token, source, offset, options.requireUrlTerminator)
  ) {
    return null;
  }
  const fullCandidate = isBareLink
    ? new RegExp(`^${URL_TOKEN_PATTERN}`).exec(source.slice(offset))?.[0]
    : candidate;
  if (
    fullCandidate?.includes("/mail/drafts/batch") &&
    (!options.mailDraftBatchEnabled ||
      !parseMailDraftBatchUrl(fullCandidate, options.mailDraftBatchRefs) ||
      fullCandidate !== candidate)
  ) {
    return null;
  }
  return parseMailDraftBatchUrl(candidate, options.mailDraftBatchRefs)
    ? candidate
    : trimPreviewUrl(candidate);
}

function actionLinkFromToken(
  source: string,
  token: Tokens.Link,
  offset: number,
  chatActionContext: ChatActionContext | undefined,
  options: ActionLinkOptions,
): ActionText {
  const unchanged: ActionText = { markdown: token.raw, matches: [] };
  const url = terminatedActionLinkUrl(source, token, offset, options);
  if (url === null) {
    return unchanged;
  }
  const isBareLink = !token.raw.startsWith("[") && !token.raw.startsWith("<");
  const block = createActionBlockFromUrl(
    url,
    chatActionContext,
    options.mailDraftBatchRefs,
  );
  if (block?.type === "mail-draft-batch" && !options.mailDraftBatchEnabled) {
    return unchanged;
  }
  if (
    (block?.type === "mail-draft" || block?.type === "mail-draft-batch") &&
    !options.allowMailDraftCard
  ) {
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
      const batch = parseMailDraftBatchUrl(match, options.mailDraftBatchRefs);
      if (match.includes("/mail/drafts/batch") && !batch) {
        return match;
      }
      const url = batch ? match : trimPreviewUrl(match);
      const block = createActionBlockFromUrl(
        url,
        chatActionContext,
        options.mailDraftBatchRefs,
      );
      if (
        !block ||
        (block.type === "mail-draft-batch" && !options.mailDraftBatchEnabled)
      ) {
        return match;
      }
      if (
        (block.type === "mail-draft" || block.type === "mail-draft-batch") &&
        !options.allowMailDraftCard
      ) {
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
    if (
      isLinkToken(token) &&
      (token.raw.startsWith("[") ||
        hasUrlTokenBoundary(
          source,
          offset + (token.raw.startsWith("<") ? 1 : 0),
        ))
    ) {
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
  // Use original defaults: Tiptap adds editor tokenizers to global Marked.
  return actionLinksFromTokens(
    source,
    Lexer.lexInline(source, {
      ...getDefaults(),
      tokenizer: new WalletActionTokenizer(),
    }),
    chatActionContext,
    options,
  );
}

/** Only a complete top-level paragraph can promote a mail link to a card. */
function standaloneMailDraftRows(
  content: string,
  mailDraftBatchRefs: MailDraftBatchRefs | undefined,
): ReadonlySet<number> {
  const rows = new Set<number>();
  if (!content.includes("/mail/drafts/")) {
    return rows;
  }
  let row = 0;
  for (const token of Lexer.lex(content, getDefaults())) {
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
      if (
        url &&
        (parseMailDraftBatchUrl(url, mailDraftBatchRefs) ||
          parseMailDraftUrl(url))
      ) {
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

function markdownCodeBoundaries(content: string): {
  readonly rows: ReadonlySet<number>;
  readonly inlineBlockEndRows: ReadonlyMap<number, number>;
} {
  const rows = new Set<number>();
  const inlineBlockEndRows = new Map<number, number>();
  if (
    (!/^(?: {4}| {0,3}[\t>])/mu.test(content) &&
      !(content.includes("`") && content.includes("\n"))) ||
    !new RegExp(URL_TOKEN_PATTERN).test(content)
  ) {
    return { rows, inlineBlockEndRows };
  }

  // Indentation alone cannot distinguish nested list prose from code. Block
  // tokens retain line breaks even when a container removes its line prefixes.
  const visit = (tokens: readonly Token[], firstRow: number): void => {
    let row = firstRow;
    for (const token of tokens) {
      const lineBreaks = token.raw.split("\n").length - 1;
      if (token.type === "code") {
        const count = lineBreaks + (token.raw.endsWith("\n") ? 0 : 1);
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
  visit(Lexer.lex(content, getDefaults()), 0);
  return { rows, inlineBlockEndRows };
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

function parseBodyBlocks(
  content: string,
  options: ParseBodyBlocksOptions = {},
): {
  cleanContent: string;
  blocks: ParsedBodyBlock[];
} {
  const previews = options.previews ?? true;
  const blocks: ParsedBodyBlock[] = [];
  const lines = content.split("\n");
  const tableRowIndexes = markdownTableRowIndexes(lines);
  const codeBoundaries = markdownCodeBoundaries(content);
  const mailDraftRows = standaloneMailDraftRows(
    content,
    options.mailDraftBatchRefs,
  );
  const keptLines: string[] = [];
  const markdownBuffer: string[] = [];
  let firstMarkdownLineIsCode: boolean | null = null;
  let blockSequence = 0;
  let openFence: OpenMarkdownFence | null = null;
  const nextMarkdownBlockId = () => {
    blockSequence += 1;
    return `markdown-${blockSequence}`;
  };

  const flushMarkdownBuffer = () => {
    const source = markdownBuffer.join("\n");
    // Code must keep its indentation. Retained list prose starts a new
    // Markdown fragment after a card and keeps the existing dedenting behavior.
    const joined = firstMarkdownLineIsCode
      ? source.replace(/^(?:[ \t]*\r?\n)+/u, "").trimEnd()
      : source.trim();
    if (joined) {
      blocks.push({
        type: "markdown",
        id: nextMarkdownBlockId(),
        content: joined,
      });
    }
    markdownBuffer.length = 0;
    firstMarkdownLineIsCode = null;
  };

  const pushMarkdownLines = (nextLines: readonly string[], isCode = false) => {
    if (
      firstMarkdownLineIsCode === null &&
      nextLines.some((line) => {
        return /\S/u.test(line);
      })
    ) {
      firstMarkdownLineIsCode = isCode;
    }
    markdownBuffer.push(...nextLines);
    keptLines.push(...nextLines);
  };

  for (let lineIndex = 0; lineIndex < lines.length; lineIndex += 1) {
    const line = lines[lineIndex]!;
    if (codeBoundaries.rows.has(lineIndex)) {
      pushMarkdownLines([line], true);
      continue;
    }
    const nextFence = nextMarkdownFence(line, openFence);
    if (openFence !== null || nextFence !== null) {
      openFence = nextFence;
      pushMarkdownLines([line]);
      continue;
    }

    const inlineBlockEnd = codeBoundaries.inlineBlockEndRows.get(lineIndex);
    if (inlineBlockEnd === undefined && tableRowIndexes.has(lineIndex)) {
      pushMarkdownLines([line]);
      continue;
    }

    const actionSource =
      inlineBlockEnd === undefined
        ? line
        : lines.slice(lineIndex, inlineBlockEnd + 1).join("\n");
    if (inlineBlockEnd !== undefined) {
      lineIndex = inlineBlockEnd;
    }
    const actionLine = previews
      ? actionLinksFromMarkdown(actionSource, options.chatActionContext, {
          requireUrlTerminator:
            options.requireUrlTerminator === true &&
            lineIndex === lines.length - 1,
          allowMailDraftCard: mailDraftRows.has(lineIndex),
          mailDraftBatchEnabled: options.mailDraftBatchEnabled === true,
          mailDraftBatchRefs: options.mailDraftBatchRefs,
        })
      : null;
    if (actionLine && actionLine.matches.length > 0) {
      const retainedMarkdown = retainedActionMarkdown(actionSource, actionLine);
      if (retainedMarkdown) {
        pushMarkdownLines([retainedMarkdown]);
      }
      flushMarkdownBuffer();
      blocks.push(
        ...actionLine.matches.map((match) => {
          return match.block;
        }),
      );
      continue;
    }

    pushMarkdownLines([actionLine?.markdown ?? actionSource]);
  }

  flushMarkdownBuffer();

  const cleanContent = keptLines.join("\n").trim();

  return {
    cleanContent,
    blocks,
  };
}

// ---------------------------------------------------------------------------
// Event body plan
// ---------------------------------------------------------------------------

export type CardDescriptorBlock = Exclude<ParsedBodyBlock, ParsedMarkdownBlock>;

/** The URL a card's slot stands on, and the key its signals are looked up by. */
export function cardSlotUrl(block: CardDescriptorBlock): string {
  if (block.type === "plan-upgrade" || block.type === "browser-session") {
    return block.descriptor.href;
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

/**
 * Plans one event body. The line scanner in `parseBodyBlocks` stays the sole
 * authority on action-card slots. Artifact links and images stay in the
 * original Markdown; their resources are registered on the parsed nodes.
 */
export function eventBodyPlan(
  content: string,
  options: ParseBodyBlocksOptions = {},
): EventBodyPlan {
  const { blocks } = parseBodyBlocks(content, options);
  const descriptors: CardDescriptorBlock[] = [];
  const parts = blocks.map((block) => {
    if (block.type === "markdown") {
      return block.content;
    }
    descriptors.push(block);
    return cardSlotMarkdown(cardSlotUrl(block));
  });
  return { treeSource: parts.join("\n\n"), descriptors };
}
