import { useLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { accountProfileRef$ } from "../../../../../signals/auth.ts";

export function AccountSection() {
  const { t } = useTranslation();
  const profile = useLoadable(accountProfileRef$);

  if (profile.state === "loading") {
    return (
      <p role="status">
        {t(($) => {
          return $.settings.shared.loading;
        })}
      </p>
    );
  }
  if (profile.state === "hasError") {
    return (
      <p role="alert">
        {t(($) => {
          return $.shared.errorBoundary.title;
        })}
      </p>
    );
  }
  return <div ref={profile.data} className="flex flex-col gap-8" />;
}
