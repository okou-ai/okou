/**
 * JSONB contracts for People Search & Outreach Campaign tables.
 *
 * Every jsonb column in `src/schema/campaign.ts` references a named type from
 * this module so schema changes stay explicit and type-checked.
 */

export type PeopleFormFieldType =
  "text" | "number" | "single_select" | "multi_select" | "tags";

export type PeopleFormValue = string | number | readonly string[];

export interface PeopleFormFieldOption {
  readonly value: string;
  readonly label: string;
  readonly description?: string;
}

export interface PeopleFormField {
  readonly key: string;
  readonly label: string;
  readonly type: PeopleFormFieldType;
  readonly placeholder?: string;
  readonly required?: boolean;
  readonly options?: readonly PeopleFormFieldOption[];
  readonly allowCustom?: boolean;
  readonly defaultValue?: PeopleFormValue;
}

export type PeopleFormFields = readonly PeopleFormField[];

export type PeopleFormValues = Readonly<Record<string, PeopleFormValue>>;

export interface CampaignPersonaField {
  readonly key: string;
  readonly label: string;
  readonly value: string;
}

export type CampaignPersona = readonly CampaignPersonaField[];

export type CampaignFollowUpDays = readonly number[];

export interface CampaignEmailTemplate {
  readonly key: string;
  readonly label: string;
  readonly recommended?: boolean;
  readonly subject: string;
  readonly body: string;
  readonly attachment?: string;
}

export type CampaignEmailTemplates = readonly CampaignEmailTemplate[];

export type CampaignContactProfileValue = string | number | readonly string[];

export interface CampaignContactProfileField {
  readonly key: string;
  readonly label: string;
  readonly value: CampaignContactProfileValue;
}

export type CampaignContactProfile = readonly CampaignContactProfileField[];
