import type { Namespace, SelectorParam, TOptions } from "i18next";
import type common from "./locales/en-US/common.json";

// Derive the same paths as the selector API. Plain leaves are strings,
// while i18next brands plural leaves so they require a numeric count.
type LabelPaths<T, Plural extends boolean> = {
  [K in keyof T & string]: T[K] extends string
    ? (string extends T[K] ? false : true) extends Plural
      ? K
      : never
    : `${K}.${LabelPaths<T[K], Plural>}`;
}[keyof T & string];

type Labels = Parameters<SelectorParam<"common">>[0];

// Direct keys use the shipped namespace and return text, even with interpolation.
type LabelOptions = TOptions & {
  defaultValue?: string;
  keyPrefix?: never;
  keySeparator?: ".";
  nsSeparator?: ":";
  returnDetails?: false;
  returnObjects?: false;
};

declare module "i18next" {
  interface CustomTypeOptions {
    enableSelector: true;
    defaultNS: "common";
    resources: {
      common: typeof common;
    };
    returnNull: false;
  }

  interface TFunction<Ns extends Namespace, KPrefix> {
    (
      key: KPrefix extends undefined ? LabelPaths<Labels, false> : never,
      options?: LabelOptions,
    ): string;
    (
      key: KPrefix extends undefined ? LabelPaths<Labels, true> : never,
      options: LabelOptions & { count: number },
    ): string;
  }
}
