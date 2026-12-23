import { useGet, useSet } from "ccstate-react";
import type { MouseEvent, Ref } from "react";
import {
  generateRouterPath,
  routeHref$,
  type NavigateToOptions,
  navigateFromLink$,
} from "../../signals/route.ts";
import { shouldHandleLinkClick } from "./link-click.ts";

type PathName = Parameters<typeof generateRouterPath>[0];
interface LinkProps extends React.AnchorHTMLAttributes<HTMLAnchorElement> {
  pathname: PathName;
  options?: NavigateToOptions;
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
  const href = useGet(routeHref$)(pathname, options);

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
