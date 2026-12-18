import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export interface MailDraftDescriptor {
  readonly mailDraftId: string;
  readonly originalUrl: string;
  readonly href: string;
}

export function parseMailDraftUrl({
  url,
  value,
}: TrustedPlatformLink): MailDraftDescriptor | null {
  const match = url.pathname.match(
    /^\/mail\/drafts\/([0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12})\/?$/iu,
  );
  const mailDraftId = match?.[1];
  if (!mailDraftId) {
    return null;
  }
  return {
    mailDraftId: mailDraftId.toLowerCase(),
    originalUrl: value,
    href: `/mail/drafts/${mailDraftId}`,
  };
}
