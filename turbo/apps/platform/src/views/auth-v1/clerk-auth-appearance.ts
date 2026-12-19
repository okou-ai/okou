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
    modalContent: "my-auto",
    rootBox:
      "mx-auto flex w-full max-w-[var(--okou-auth-card-max-width)] flex-col",
    cardBox: cn(cardClassName, "w-full shadow-none"),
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

// The settings dialog supplies the outer frame. Keep Clerk's own navigation
// and scroll container within the available space, including on mobile.
export const clerkAccountAppearance = {
  theme: "simple",
  elements: {
    rootBox: "h-full w-full",
    cardBox: "h-full w-full max-w-full border-0 shadow-none",
    scrollBox: "m-0 border-0 shadow-none",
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
): ClerkAppearance {
  const appearance = getClerkAuthAppearance(homeUrl, theme);
  return {
    ...appearance,
    variables: {
      ...appearance.variables,
      colorPrimary: "hsl(var(--primary))",
      colorPrimaryForeground: "hsl(var(--primary-foreground))",
    },
  };
}
