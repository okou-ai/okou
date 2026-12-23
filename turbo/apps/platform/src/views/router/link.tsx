import { useSet } from "ccstate-react";
import type { MouseEvent, Ref } from "react";
import { generateRouterPath, navigateFromLink$ } from "../../signals/route.ts";
import { shouldHandleLinkClick } from "./link-click.ts";

type PathName = Parameters<typeof generateRouterPath>[0];
type PathParams = Parameters<typeof generateRouterPath>[1];

interface NavigationOptions {
  pathParams?: PathParams;
  searchParams?: URLSearchParams;
  hash?: string;
}

function buildHref(
  path: string,
  searchParams?: URLSearchParams,
  hash?: string,
): string {
  const search = searchParams?.toString();
  const fragment = hash ? (hash.startsWith("#") ? hash : `#${hash}`) : "";
  return `${search ? `${path}?${search}` : path}${fragment}`;
}

// ---------------------------------------------------------------------------
// Link component
// ---------------------------------------------------------------------------

interface LinkProps extends React.AnchorHTMLAttributes<HTMLAnchorElement> {
  pathname: PathName;
  options?: NavigationOptions;
  /** Runs only for a navigation accepted by the in-app router. */
  beforeNavigate?: (() => void) | undefined;
  ref?: Ref<HTMLAnchorElement>;
}

export function Link({
  pathname,
  options,
  children,
  onClick,
  beforeNavigate,
  ref,
  ...rest
}: LinkProps) {
  const navigate = useSet(navigateFromLink$);
  const path = generateRouterPath(pathname, options?.pathParams);
  const href = buildHref(path, options?.searchParams, options?.hash);

  const handleClick = (e: MouseEvent<HTMLAnchorElement>) => {
    // Composed anchor controls can still cancel the native event.
    onClick?.(e);
    if (!shouldHandleLinkClick(e)) {
      return;
    }

    e.preventDefault();
    navigate(pathname, options, beforeNavigate);
  };

  return (
    <a ref={ref} href={href} onClick={handleClick} {...rest}>
      {children}
    </a>
  );
}
