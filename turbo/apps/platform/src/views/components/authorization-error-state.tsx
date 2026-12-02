import { ProductBrandMarkLink } from "../okou-page/directed-shared.tsx";
import { BrandedErrorPage } from "./branded-error-page.tsx";

export function AuthorizationErrorState({
  title,
  description,
}: {
  title: string;
  description: string;
}) {
  return (
    <BrandedErrorPage
      title={title}
      description={description}
      brand={<ProductBrandMarkLink />}
    />
  );
}
