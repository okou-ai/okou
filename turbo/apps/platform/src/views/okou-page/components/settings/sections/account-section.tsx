import { UserProfile } from "@clerk/react";
import { useLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { clerkUi$ } from "../../../../../signals/auth.ts";
import { clerkAccountAppearance } from "../../../../auth-v1/clerk-auth-appearance.ts";

export function AccountSection() {
  const { t } = useTranslation();
  const ui = useLoadable(clerkUi$);

  if (ui.state === "hasError") {
    return (
      <p role="alert">
        {t(($) => {
          return $.shared.errorBoundary.title;
        })}
      </p>
    );
  }

  const loading = (
    <p role="status">
      {t(($) => {
        return $.settings.shared.loading;
      })}
    </p>
  );
  if (ui.state === "loading") {
    return loading;
  }

  return (
    <UserProfile
      routing="hash"
      apiKeysProps={{ hide: true }}
      appearance={clerkAccountAppearance}
      fallback={loading}
    />
  );
}
