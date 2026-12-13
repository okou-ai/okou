import type { CSSProperties, ReactNode } from "react";
import { cn } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { PageScrollArea } from "./page-scroll-area.tsx";

const DETAIL_PAGE_CONTENT_CLASS = "mx-auto w-full max-w-[900px]";

export function DetailPageShell({
  children,
  className,
  scroll = true,
  style,
}: {
  readonly children: ReactNode;
  readonly className?: string;
  readonly scroll?: boolean;
  readonly style?: CSSProperties;
}) {
  return (
    <div
      data-slot={scroll ? "detail-page-scroll" : undefined}
      className={cn(
        "flex min-h-0 flex-1 flex-col",
        scroll ? "overflow-auto [scrollbar-gutter:stable]" : "",
        className,
      )}
      style={style}
    >
      {children}
    </div>
  );
}

export function DetailPageBreadcrumbBar({
  children,
  className,
}: {
  readonly children: ReactNode;
  readonly className?: string;
}) {
  const { t } = useTranslation();
  return (
    <nav
      aria-label={t(($) => {
        return $.shared.breadcrumb;
      })}
      className={cn(
        "hidden shrink-0 items-center gap-1 px-4 pt-4 text-sm text-muted-foreground md:flex",
        className,
      )}
    >
      {children}
    </nav>
  );
}

export function DetailPageHeader({
  children,
  className,
  contentClassName,
}: {
  readonly children: ReactNode;
  readonly className?: string;
  readonly contentClassName?: string;
}) {
  return (
    <header
      className={cn(
        "shrink-0 bg-transparent px-4 pt-6 pb-0 sm:px-6",
        className,
      )}
    >
      <div className={cn(DETAIL_PAGE_CONTENT_CLASS, contentClassName)}>
        {children}
      </div>
    </header>
  );
}

export function DetailPageMain({
  children,
  className,
  contentClassName,
  constrainContent = false,
  scrollable = false,
}: {
  readonly children: ReactNode;
  readonly className?: string;
  readonly contentClassName?: string;
  readonly constrainContent?: boolean;
  readonly scrollable?: boolean;
}) {
  const content = constrainContent ? (
    <div className={cn(DETAIL_PAGE_CONTENT_CLASS, contentClassName)}>
      {children}
    </div>
  ) : (
    children
  );
  const padding = "px-4 pt-4 pb-safe-or-16 sm:px-6 sm:pt-6";
  // A scrollable main is the page's own scroll region under a header that
  // stays put, so it takes the shared region rather than a native scroller.
  return scrollable ? (
    <main className="flex min-h-0 flex-1 flex-col">
      <PageScrollArea className={cn(padding, className)}>
        {content}
      </PageScrollArea>
    </main>
  ) : (
    <main className={cn("shrink-0", padding, className)}>{content}</main>
  );
}
