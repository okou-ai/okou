import { PersonalSubscriptionDialogs } from "./subscription-linking.tsx";
import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import { buttonVariants } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { ArrowLeft } from "lucide-react";
import { ROUTES } from "../../signals/route-paths.ts";
import { ProductBrandMark } from "../components/product-brand-mark.tsx";
import { Link } from "../router/link.tsx";
import { CreditPurchaseConfirmDialog } from "./components/org-manage/credit-purchase-confirm-dialog.tsx";
import { SubscriptionPurchaseConfirmDialog } from "./components/org-manage/subscription-purchase-confirm-dialog.tsx";
import { SettingsDialogMount } from "./components/settings/settings-dialog.tsx";
import {
  paletteColorTheme$,
  shellDocumentAttributesRef$,
} from "../../signals/theme.ts";
import { isAbortError } from "../../signals/utils.ts";

export function StandaloneLayout({ children }: { children: ReactNode }) {
  const paletteColorTheme = useGet(paletteColorTheme$);
  const shellDocumentAttributesRef = useSet(shellDocumentAttributesRef$);

  return (
    <div
      ref={shellDocumentAttributesRef}
      className="box-border flex h-full max-h-full min-h-full w-full flex-col overflow-hidden bg-background pb-safe"
      data-gradient-color-themes={
        paletteColorTheme === undefined ? undefined : true
      }
      data-color-theme={paletteColorTheme}
    >
      <SettingsDialogMount />
      <PersonalSubscriptionDialogs />
      <CreditPurchaseConfirmDialog />
      <SubscriptionPurchaseConfirmDialog />
      {children}
    </div>
  );
}

export function ProductBrandMarkLink() {
  return (
    <Link
      pathname="/connectors"
      className="block transition-opacity hover:opacity-75 focus-visible:opacity-75"
    >
      <ProductBrandMark size="compact" />
    </Link>
  );
}

export function ConnectorReturnLink({
  threadId,
  secondary = false,
}: {
  readonly threadId: string | null;
  readonly secondary?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <Link
      pathname={threadId ? ROUTES.chat : ROUTES.home}
      options={threadId ? { pathParams: { threadId } } : undefined}
      className={buttonVariants({ variant: secondary ? "quiet" : "default" })}
    >
      {secondary && <ArrowLeft aria-hidden />}
      {t(($) => {
        return $.connectors.actions.returnToOkou;
      })}
    </Link>
  );
}

/** A cancelled attempt is the user's choice, not a failure of the action. */
export function DirectedActionError({
  loadable,
}: {
  readonly loadable:
    | { readonly state: "idle" | "loading" | "hasData" }
    | { readonly state: "hasError"; readonly error: unknown };
}) {
  if (loadable.state !== "hasError" || isAbortError(loadable.error)) {
    return null;
  }
  return (
    <p role="alert" className="text-sm text-destructive">
      {String(loadable.error)}
    </p>
  );
}
