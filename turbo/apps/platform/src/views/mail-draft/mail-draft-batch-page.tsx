import { buttonVariants } from "@okouai/ui";

import type { MailDraftBatchSignals } from "../../signals/chat-page/mail-draft-batch.ts";
import { ProductBrandMark } from "../components/product-brand-mark.tsx";
import { AttachmentLightbox } from "../okou-page/attachment-chips.tsx";
import { MailDraftBatchPanel } from "../okou-page/mail-draft-batch.tsx";
import { Link } from "../router/link.tsx";
import { MailDraftPage } from "./mail-draft-page.tsx";

export function MailDraftBatchPage({
  signals,
  available,
}: {
  readonly available: boolean;
  readonly signals: MailDraftBatchSignals | null;
}) {
  if (!available || !signals) {
    return <MailDraftPage signals={null} validBatchLink={signals !== null} />;
  }
  return (
    <main className="fixed inset-0 box-border flex h-viewport max-h-viewport min-h-viewport flex-col overflow-hidden bg-background p-safe">
      <header className="flex h-14 shrink-0 items-center border-b border-border/60 px-2">
        <Link
          pathname="/"
          target="_blank"
          rel="noopener noreferrer"
          className={buttonVariants({ variant: "quiet", size: "sm" })}
        >
          <ProductBrandMark size="compact" />
        </Link>
      </header>
      <div className="mx-auto flex min-h-0 w-full max-w-3xl flex-1 flex-col overflow-hidden sm:my-6 sm:rounded-xl sm:border sm:border-border/60">
        <MailDraftBatchPanel signals={signals} showCloseButton={false} />
      </div>
      <AttachmentLightbox />
    </main>
  );
}
