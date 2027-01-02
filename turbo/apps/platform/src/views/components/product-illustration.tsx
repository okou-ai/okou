import type { ComponentProps } from "react";
import { useGet } from "ccstate-react";
import {
  productIllustration,
  type ProductIllustrationName,
} from "../../lib/product-illustrations.ts";
import { theme$ } from "../../signals/theme.ts";

/**
 * One picture from the product illustration set, in the file drawn for the
 * current theme. It is decorative unless the caller names it with `alt`.
 */
export function ProductIllustration({
  name,
  alt = "",
  ...props
}: Omit<ComponentProps<"img">, "src" | "srcSet" | "width" | "height"> & {
  readonly name: ProductIllustrationName;
}) {
  const theme = useGet(theme$);
  return <img {...props} {...productIllustration(name, theme)} alt={alt} />;
}
