import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { buttonVariants } from "@okouai/ui";
import { useLastLoadable } from "ccstate-react";

import type { MailDraftBatchSignals } from "../../signals/chat-page/mail-draft-batch.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { ProductBrandMark } from "../components/product-brand-mark.tsx";
import { AttachmentLightbox } from "../okou-page/attachment-chips.tsx";
import { MailDraftBatchPanel } from "../okou-page/mail-draft-batch.tsx";
import { Link } from "../router/link.tsx";
import { MailDraftPage } from "./mail-draft-page.tsx";

export function MailDraftBatchPage({
  signals,
}: {
  readonly signals: MailDraftBatchSignals | null;
}) {
  const features = useLastLoadable(featureSwitches$);
  if (
    !signals ||
    features.state !== "hasData" ||
    !features.data[FeatureSwitchKey.MailBatchSend]
  ) {
    return <MailDraftPage signals={null} />;
  }
  return (
    <main className="fixed inset-0 box-border flex h-viewport max-h-viewport min-h-viewport flex-col overflow-hidden bg-background p-safe">
      <header className="flex h-14 shrink-0 items-center border-b border-border/60 px-2">
        <Link
          pathname="/"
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
