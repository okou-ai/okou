import { useTranslation } from "react-i18next";

export function ArtifactEditingUnavailable() {
  const { t } = useTranslation();
  return (
    <main className="mx-auto max-w-xl px-5 py-12">
      <h1 className="text-xl font-semibold">
        {t(($) => {
          return $.artifacts.editor.unavailable;
        })}
      </h1>
    </main>
  );
}
