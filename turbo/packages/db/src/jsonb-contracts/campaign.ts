/**
 * JSONB contracts for People Search & Outreach Campaign tables.
 *
 * Every jsonb column in `src/schema/campaign.ts` references a named type from
 * this module so schema changes stay explicit and type-checked.
 */

export type PeopleFormFieldType = "text" | "number";

export interface PeopleFormField {
  readonly key: string;
  readonly label: string;
  readonly type: PeopleFormFieldType;
  readonly defaultValue?: string | number;
}

export type PeopleFormFields = readonly PeopleFormField[];

export type PeopleFormValues = Readonly<Record<string, string | number>>;

export interface CampaignPersona {
  readonly who?: string;
  readonly meta?: string;
  readonly focus?: string;
  readonly whyNow?: string;
  readonly offer?: string;
  readonly [key: string]: string | undefined;
}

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

export type CampaignContactEmailStatus = "valid" | "unverified" | "none";

export interface CampaignContactEvidence {
  readonly label: string;
  readonly url: string;
}

export interface CampaignContactProfile {
  readonly role?: string;
  readonly organization?: string;
  readonly location?: string;
  readonly profileUrl?: string;
  readonly emailStatus?: CampaignContactEmailStatus;
  readonly whyNow?: string;
  readonly whyMatch?: string;
  readonly evidence?: readonly CampaignContactEvidence[];
  readonly [key: string]: unknown;
}
