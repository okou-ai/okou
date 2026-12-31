import { PersonalSubscriptionDialogs } from "./subscription-linking.tsx";
import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import { buttonVariants } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { Loader2 } from "lucide-react";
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
    <Link pathname="/connectors" className="no-underline text-foreground">
      <ProductBrandMark size="compact" />
    </Link>
  );
}

export function ConnectorReturnLink({
  threadId,
}: {
  readonly threadId: string | null;
}) {
  const { t } = useTranslation();
  return (
    <Link
      pathname={threadId ? ROUTES.chat : ROUTES.home}
      options={threadId ? { pathParams: { threadId } } : undefined}
      className={buttonVariants()}
    >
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

export function DirectedCardShell({
  icon,
  title,
  description,
  isLoading,
  children,
}: {
  readonly icon: ReactNode;
  readonly title: string;
  readonly description: string;
  readonly isLoading: boolean;
  readonly children: ReactNode;
}) {
  return (
    <div className="fixed inset-0 flex h-viewport flex-col items-center overflow-y-auto pt-safe-offset-8 pr-safe-offset-6 pb-safe-offset-8 pl-safe-offset-6">
      <div className="my-auto flex w-[430px] max-w-full shrink-0 flex-col items-center gap-12 rounded-[20px] border border-border bg-background px-6 py-12 text-center">
        <ProductBrandMarkLink />
        <div className="flex w-full flex-col gap-4">
          <div className="flex flex-col items-center gap-2.5">
            {isLoading ? (
              <Loader2 size={20} className="animate-spin" />
            ) : (
              <>
                <h1 className="text-lg font-medium text-foreground">{title}</h1>
                <div className="flex items-center justify-center rounded-[10px] bg-muted p-2.5">
                  {icon}
                </div>
                <p className="w-60 max-w-full text-sm text-muted-foreground">
                  {description}
                </p>
              </>
            )}
          </div>
          {!isLoading && children}
        </div>
      </div>
    </div>
  );
}
