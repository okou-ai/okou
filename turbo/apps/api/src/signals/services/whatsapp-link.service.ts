import {
  whatsappConnectionCodes,
  whatsappUserLinks,
} from "@okouai/db/schema/whatsapp";
import { command } from "ccstate";
import { and, eq, getTableColumns, or, sql } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import {
  consumeActiveConnectionCodeSql,
  existingPhoneLinkResult,
  findUniqueActiveConnectionCode$,
} from "./agentphone-link.service";
import type { AgentPhoneUserLink } from "./agentphone-shared.service";
import { whatsappEnabled$ } from "./whatsapp-config";

const resolveWhatsappLinkConflict$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly phoneHandle: string;
    },
    signal: AbortSignal,
  ): Promise<
    | { readonly kind: "linked"; readonly userLink: AgentPhoneUserLink }
    | {
        readonly kind: "conflict";
        readonly reason: "phone-handle-linked" | "org-linked" | "conflict";
      }
  > => {
    const existing = await set(writeDb$)
      .select()
      .from(whatsappUserLinks)
      .where(
        or(
          eq(whatsappUserLinks.phoneHandle, args.phoneHandle),
          and(
            eq(whatsappUserLinks.userId, args.userId),
            eq(whatsappUserLinks.orgId, args.orgId),
          ),
        ),
      )
      .limit(2);
    signal.throwIfAborted();
    const resolved = existingPhoneLinkResult(existing, args, args.phoneHandle);
    if (resolved && resolved.kind !== "invalid") {
      return resolved;
    }
    return { kind: "conflict", reason: "org-linked" };
  },
);

export const linkWhatsappIdentity$ = command(
  async (
    { set },
    args: { readonly codeHash: string; readonly phoneHandle: string },
    signal: AbortSignal,
  ): Promise<
    | { readonly kind: "invalid" }
    | {
        readonly kind: "conflict";
        readonly reason: "phone-handle-linked" | "org-linked" | "conflict";
      }
    | { readonly kind: "linked"; readonly userLink: AgentPhoneUserLink }
  > => {
    const db = set(writeDb$);
    const at = nowDate();
    const candidate = await set(
      findUniqueActiveConnectionCode$,
      { table: whatsappConnectionCodes, codeHash: args.codeHash, at },
      signal,
    );
    if (
      !candidate ||
      !(await set(whatsappEnabled$, candidate.orgId, candidate.userId, signal))
    ) {
      return { kind: "invalid" };
    }

    const consumed = db
      .$with("consumed_whatsapp_code", {
        orgId: whatsappConnectionCodes.orgId,
        userId: whatsappConnectionCodes.userId,
      })
      .as(
        consumeActiveConnectionCodeSql({
          table: whatsappConnectionCodes,
          candidate,
          codeHash: args.codeHash,
          phoneHandle: args.phoneHandle,
          at,
        }),
      );
    const links = whatsappUserLinks;
    const inserted = db.$with("inserted_whatsapp_link", getTableColumns(links))
      .as(sql`
    INSERT INTO ${links} (phone_handle, user_id, org_id)
    SELECT ${args.phoneHandle}, ${consumed.userId}, ${consumed.orgId} FROM ${consumed}
    WHERE true ON CONFLICT DO NOTHING RETURNING *
  `);
    // Code consumption and link publication commit together. A concurrent loser
    // cannot create another link from the same code.
    const [published] = await db
      .with(consumed, inserted)
      .select({
        link: {
          id: inserted.id,
          phoneHandle: inserted.phoneHandle,
          userId: inserted.userId,
          orgId: inserted.orgId,
          createdAt: inserted.createdAt,
          updatedAt: inserted.updatedAt,
        },
      })
      .from(consumed)
      .leftJoin(inserted, sql`true`);
    signal.throwIfAborted();
    if (!published) {
      return { kind: "invalid" };
    }
    if (published.link) {
      return { kind: "linked", userLink: published.link };
    }
    return await set(
      resolveWhatsappLinkConflict$,
      { ...candidate, phoneHandle: args.phoneHandle },
      signal,
    );
  },
);

/** Publish or recognize a WhatsApp link after the route verifies its inbound ownership proof. */
export const connectWhatsappIdentity$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly phoneHandle: string;
    },
    signal: AbortSignal,
  ) => {
    const [inserted] = await set(writeDb$)
      .insert(whatsappUserLinks)
      .values(args)
      .onConflictDoNothing()
      .returning();
    signal.throwIfAborted();
    if (inserted) {
      return { kind: "linked" as const, userLink: inserted };
    }
    return await set(resolveWhatsappLinkConflict$, args, signal);
  },
);
