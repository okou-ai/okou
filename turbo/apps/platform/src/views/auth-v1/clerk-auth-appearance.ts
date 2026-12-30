import { cardClassName, cn } from "@okouai/ui";
import type { SignIn } from "@clerk/react";
import type { ComponentProps } from "react";
import { platformOkouWordmarkLightImg } from "../../lib/static-assets.ts";

type ClerkAppearance = NonNullable<ComponentProps<typeof SignIn>["appearance"]>;

const CLERK_AUTH_PRIMARY_ACTION_CLASS =
  "border-transparent bg-primary text-primary-foreground hover:bg-primary-hover active:bg-primary-pressed";

// Clerk owns the field geometry and behavior. Keep the public input slot on
// the application's standard control boundary so fields remain distinguishable
// from the card surface in every theme.
const CLERK_AUTH_TEXT_INPUT_CLASS =
  "border border-[hsl(var(--gray-400))] bg-input shadow-none focus:border-primary focus:ring-[3px] focus:ring-primary/10 aria-invalid:border-destructive aria-invalid:focus:border-destructive";

// Clerk's OTP slots are visual divs; its accessible textbox owns focus. Match
// the shared Input boundary while adapting focus and error states through the
// public attributes that Clerk exposes on each slot.
const CLERK_AUTH_OTP_INPUT_CLASS =
  "border border-[hsl(var(--gray-400))] bg-input shadow-none data-[focus-within=true]:border-primary data-[focus-within=true]:ring-[3px] data-[focus-within=true]:ring-primary/10 aria-invalid:border-destructive data-[focus-within=true]:aria-invalid:border-destructive";

const CLERK_AUTH_APPEARANCE_BASE = {
  theme: "simple",
  options: {
    elevation: "raised",
    socialButtonsPlacement: "top",
  },
  elements: {
    // Center hosted dialogs inside the safe viewport. Keep Clerk's vertical
    // gutter beyond the insets, with auto margins yielding to short-screen scroll.
    modalBackdrop: "h-viewport p-safe pt-safe-offset-10 pb-safe-offset-10",
    // Let Clerk size the card. The flex row lets it shrink inside the safe
    // area without making the dialog width depend on the translated text.
    modalContent: "my-auto max-w-full",
    rootBox: "mx-auto flex max-w-full",
    cardBox: cn(cardClassName, "shadow-none"),
    card: "m-0 w-full rounded-none border-0 bg-card px-[var(--okou-auth-card-padding-inline)] py-[var(--okou-auth-card-padding-block)] shadow-none",
    // Clerk owns the header rhythm; only the wordmark keeps its brand width.
    logoImage: "h-auto w-[76px]",
    // Clerk shares colorPrimary between links and filled controls. Keep the
    // accessible link color at provider level, then give only the CTA the
    // application's semantic filled-action colors.
    formButtonPrimary: CLERK_AUTH_PRIMARY_ACTION_CLASS,
    formFieldInput: CLERK_AUTH_TEXT_INPUT_CLASS,
    otpCodeFieldInput: CLERK_AUTH_OTP_INPUT_CLASS,
  },
} satisfies ClerkAppearance;

export const clerkAccountAppearance = {
  theme: "simple",
  elements: {
    // Billing lives in Okou workspace settings. Omit the duplicate Clerk link.
    navbarButton__billing: "hidden",
    formButtonPrimary: CLERK_AUTH_PRIMARY_ACTION_CLASS,
    formFieldInput: CLERK_AUTH_TEXT_INPUT_CLASS,
    otpCodeFieldInput: CLERK_AUTH_OTP_INPUT_CLASS,
  },
} satisfies ClerkAppearance;

// An open Okou dialog already dims the page. Keep Clerk's backdrop mounted
// for outside clicks, and leave its default color alone on standalone prompts.
export const clerkUserVerificationAppearance = {
  elements: {
    modalBackdrop:
      "in-has-[[data-slot=dialog-overlay][data-open]]:bg-transparent",
  },
} satisfies ClerkAppearance;

/** Keep every hosted auth entry point on one Clerk appearance contract. */
export function getClerkAuthAppearance(
  homeUrl: string,
  theme: "light" | "dark",
): ClerkAppearance {
  return {
    ...CLERK_AUTH_APPEARANCE_BASE,
    options: {
      ...CLERK_AUTH_APPEARANCE_BASE.options,
      logoImageUrl: theme === "dark" ? platformOkouWordmarkLightImg : undefined,
      logoLinkUrl: homeUrl,
    },
  };
}

/** Match OAuth consent's un-slotted Allow action to the hosted auth CTA. */
export function getClerkOAuthConsentAppearance(
  homeUrl: string,
  theme: "light" | "dark",
  embedded = false,
): ClerkAppearance {
  const appearance = getClerkAuthAppearance(homeUrl, theme);
  // The split layout supplies the frame around the embedded consent form.
  if (embedded) {
    // Clerk loads this small, square badge with anonymous CORS. Use the
    // same-origin app icon so the mark also loads on preview domains.
    appearance.options = {
      ...appearance.options,
      logoImageUrl: "/icons/icon-192.png",
    };
    appearance.elements = {
      ...CLERK_AUTH_APPEARANCE_BASE.elements,
      logoImage: "size-5",
      rootBox: "flex w-full min-w-0",
      cardBox: "w-full max-w-full rounded-none border-0 bg-card shadow-none",
      card: cn(
        CLERK_AUTH_APPEARANCE_BASE.elements.card,
        // Keep Allow and Deny visible on short laptop screens without
        // reducing the permission list or hiding the trust warning.
        "gap-4 p-6 max-sm:p-4",
      ),
    };
  }
  return {
    ...appearance,
    variables: {
      ...appearance.variables,
      colorPrimary: "hsl(var(--primary))",
      colorPrimaryForeground: "hsl(var(--primary-foreground))",
    },
  };
}
