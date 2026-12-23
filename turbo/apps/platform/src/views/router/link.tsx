import { useGet, useSet } from "ccstate-react";
import type { MouseEvent, Ref } from "react";
import {
  generateRouterPath,
  routeHref$,
  type NavigateToOptions,
  detachedNavigateTo$,
} from "../../signals/route.ts";
import { shouldHandleLinkClick } from "./link-click.ts";

type PathName = Parameters<typeof generateRouterPath>[0];
interface LinkProps extends React.AnchorHTMLAttributes<HTMLAnchorElement> {
  pathname: PathName;
  options?: NavigateToOptions;
  ref?: Ref<HTMLAnchorElement>;
}

export function Link({
  pathname,
  options,
  children,
  onClick,
  ref,
  ...rest
}: LinkProps) {
  const navigate = useSet(detachedNavigateTo$);
  const href = useGet(routeHref$)(pathname, options);

  const handleClick = (e: MouseEvent<HTMLAnchorElement>) => {
    onClick?.(e);
    if (!shouldHandleLinkClick(e)) {
      return;
    }

    e.preventDefault();
    navigate(pathname, options);
  };

  return (
    <a ref={ref} href={href} onClick={handleClick} {...rest}>
      {children}
    </a>
  );
}
