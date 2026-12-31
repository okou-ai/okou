import type { ReactNode } from "react";
import { cn } from "@okouai/ui";
import { useTranslation } from "react-i18next";

const DETAIL_PAGE_CONTENT_CLASS = "mx-auto w-full max-w-[900px]";

export function DetailPageShell({
  children,
  scroll = true,
}: {
  readonly children: ReactNode;
  readonly scroll?: boolean;
}) {
  return (
    <div
      data-slot={scroll ? "detail-page-scroll" : undefined}
      className={cn(
        "flex min-h-0 flex-1 flex-col",
        scroll ? "overflow-auto [scrollbar-gutter:stable]" : "",
      )}
    >
      {children}
    </div>
  );
}

export function DetailPageBreadcrumbBar({
  children,
}: {
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <nav
      aria-label={t(($) => {
        return $.shared.breadcrumb;
      })}
      className="hidden shrink-0 items-center gap-1 px-4 pt-4 text-sm text-muted-foreground md:flex mac-window:[app-region:drag] mac-control:[app-region:no-drag]"
    >
      {children}
    </nav>
  );
}

export function DetailPageHeader({
  children,
  className,
}: {
  readonly children: ReactNode;
  readonly className?: string;
}) {
  return (
    <header
      className={cn(
        "shrink-0 bg-transparent px-4 pt-6 pb-0 sm:px-6",
        className,
      )}
    >
      <div className={DETAIL_PAGE_CONTENT_CLASS}>{children}</div>
    </header>
  );
}

export function DetailPageMain({ children }: { readonly children: ReactNode }) {
  return (
    <main className="shrink-0 px-4 pt-4 pb-safe-or-16 sm:px-6 sm:pt-6">
      {children}
    </main>
  );
}
