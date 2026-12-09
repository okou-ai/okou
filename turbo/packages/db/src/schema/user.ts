import { pgTable } from "drizzle-orm/pg-core";
import { userColumns } from "../columns/user";

export const users = pgTable("users", userColumns());
