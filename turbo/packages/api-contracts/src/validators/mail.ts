export const MAIL_RATE_LIMITED_CODE = "MAIL_RATE_LIMITED" as const;

/**
 * The provider declined a send without sending the email. The draft is
 * unchanged and can be sent again.
 */
export const MAIL_SEND_TEMPORARILY_REJECTED_CODE =
  "MAIL_SEND_TEMPORARILY_REJECTED" as const;
