import { useLastLoadable } from "ccstate-react";
import {
  builtinTemplateCatalog$,
  type BuiltinTemplateCatalog,
} from "../../signals/external/builtin-template-catalog.ts";

/** Returns the loaded built-in template catalog, or null while fetching. */
export function useBuiltinTemplateCatalog(): BuiltinTemplateCatalog | null {
  const catalog = useLastLoadable(builtinTemplateCatalog$);
  return catalog.state === "hasData" ? catalog.data : null;
}
