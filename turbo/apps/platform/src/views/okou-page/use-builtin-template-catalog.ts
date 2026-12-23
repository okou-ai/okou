import { useLoadable } from "ccstate-react";
import {
  builtinTemplateCatalog$,
  type BuiltinTemplateCatalog,
} from "../../signals/external/builtin-template-catalog.ts";

export interface BuiltinTemplateCatalogState {
  readonly catalog: BuiltinTemplateCatalog | null;
  readonly isLoading: boolean;
}

/** Returns the built-in template catalog and whether a fetch is in flight. */
export function useBuiltinTemplateCatalog(): BuiltinTemplateCatalogState {
  const catalog = useLoadable(builtinTemplateCatalog$);
  if (catalog.state === "hasData") {
    return { catalog: catalog.data, isLoading: false };
  }
  return { catalog: null, isLoading: catalog.state === "loading" };
}
