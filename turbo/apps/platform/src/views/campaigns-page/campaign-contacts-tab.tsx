import type {
  CampaignContact,
  CampaignContactProfileField,
  CampaignContactStatus,
  CampaignDetail,
} from "@okouai/api-contracts/contracts/campaign";
import {
  Badge,
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Input,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Plus, Search, Trash2, UserPlus, X } from "lucide-react";
import { useTranslation } from "react-i18next";

import {
  addCampaignContact$,
  deleteCampaignContact$,
  updateCampaignContact$,
} from "../../signals/campaigns/campaigns-page.ts";
import {
  addContactDialog$,
  addContactProfileRow$,
  contactsSearch$,
  removeContactProfileRow$,
  setAddContactDialogOpen$,
  setContactsSearch$,
  updateAddContactDialog$,
  updateContactProfileRow$,
  type KeyValueDraftRow,
} from "../../signals/campaigns/campaigns-page-ui.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  CAMPAIGN_CONTACT_STATUSES,
  formatContactProfileValue,
  useContactStatusLabel,
} from "./campaign-badges.tsx";

function slugifyKey(label: string, fallbackIndex: number): string {
  const normalized = label
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/gu, "_")
    .replace(/^_+|_+$/gu, "");
  return normalized.length > 0
    ? normalized.slice(0, 80)
    : `field_${fallbackIndex + 1}`;
}

function matchesContactQuery(contact: CampaignContact, query: string): boolean {
  const q = query.trim().toLowerCase();
  if (!q) {
    return true;
  }
  if (contact.name.toLowerCase().includes(q)) {
    return true;
  }
  if (contact.email?.toLowerCase().includes(q)) {
    return true;
  }
  return contact.profile.some((field) => {
    return (
      field.label.toLowerCase().includes(q) ||
      formatContactProfileValue(field.value).toLowerCase().includes(q)
    );
  });
}

function ProfileRowsEditor({
  rows,
  onAdd,
  onUpdate,
  onRemove,
}: {
  readonly rows: readonly KeyValueDraftRow[];
  readonly onAdd: () => void;
  readonly onUpdate: (
    id: number,
    patch: Partial<Omit<KeyValueDraftRow, "id">>,
  ) => void;
  readonly onRemove: (id: number) => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col gap-2">
      <div className="flex items-center justify-between">
        <span className="text-xs font-medium text-foreground">
          {t(($) => {
            return $.campaigns.contacts.profileFieldsLabel;
          })}
        </span>
        <Button type="button" variant="outline" size="sm" onClick={onAdd}>
          <Plus className="size-3.5" />
          {t(($) => {
            return $.campaigns.contacts.addProfileField;
          })}
        </Button>
      </div>
      <div className="flex flex-col gap-2">
        {rows.map((row) => {
          return (
            <div key={row.id} className="flex items-center gap-2">
              <Input
                value={row.label}
                placeholder={t(($) => {
                  return $.campaigns.contacts.profileKeyPlaceholder;
                })}
                onChange={(event) => {
                  onUpdate(row.id, { label: event.target.value });
                }}
              />
              <Input
                value={row.value}
                placeholder={t(($) => {
                  return $.campaigns.contacts.profileValuePlaceholder;
                })}
                onChange={(event) => {
                  onUpdate(row.id, { value: event.target.value });
                }}
              />
              <Button
                type="button"
                variant="quiet"
                size="icon-sm"
                aria-label={t(($) => {
                  return $.campaigns.contacts.removeProfileField;
                })}
                onClick={() => {
                  onRemove(row.id);
                }}
              >
                <X className="size-4" />
              </Button>
            </div>
          );
        })}
      </div>
    </div>
  );
}

function AddContactFormFields() {
  const { t } = useTranslation();
  const dialog = useGet(addContactDialog$);
  const updateDialog = useSet(updateAddContactDialog$);
  const addProfileRow = useSet(addContactProfileRow$);
  const updateProfileRow = useSet(updateContactProfileRow$);
  const removeProfileRow = useSet(removeContactProfileRow$);
  const contactStatusLabel = useContactStatusLabel();

  return (
    <div className="flex flex-col gap-3">
      <div className="flex flex-col gap-1">
        <label
          htmlFor="campaign-contact-name"
          className="text-xs font-medium text-foreground"
        >
          {t(($) => {
            return $.campaigns.contacts.nameLabel;
          })}
        </label>
        <Input
          id="campaign-contact-name"
          value={dialog.name}
          placeholder={t(($) => {
            return $.campaigns.contacts.namePlaceholder;
          })}
          onChange={(event) => {
            updateDialog({ name: event.target.value });
          }}
        />
      </div>
      <div className="flex flex-col gap-1">
        <label
          htmlFor="campaign-contact-email"
          className="text-xs font-medium text-foreground"
        >
          {t(($) => {
            return $.campaigns.contacts.emailLabel;
          })}
        </label>
        <Input
          id="campaign-contact-email"
          type="email"
          value={dialog.email}
          placeholder={t(($) => {
            return $.campaigns.contacts.emailPlaceholder;
          })}
          onChange={(event) => {
            updateDialog({ email: event.target.value });
          }}
        />
      </div>
      <div className="flex flex-col gap-1">
        <span className="text-xs font-medium text-foreground">
          {t(($) => {
            return $.campaigns.contacts.statusLabel;
          })}
        </span>
        <Select
          value={dialog.status}
          onValueChange={(value) => {
            if (value) {
              updateDialog({ status: value as CampaignContactStatus });
            }
          }}
        >
          <SelectTrigger
            aria-label={t(($) => {
              return $.campaigns.contacts.statusLabel;
            })}
          >
            <SelectValue>{contactStatusLabel(dialog.status)}</SelectValue>
          </SelectTrigger>
          <SelectContent>
            {CAMPAIGN_CONTACT_STATUSES.map((item) => {
              return (
                <SelectItem key={item} value={item}>
                  {contactStatusLabel(item)}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
      </div>
      <ProfileRowsEditor
        rows={dialog.profileRows}
        onAdd={addProfileRow}
        onUpdate={updateProfileRow}
        onRemove={removeProfileRow}
      />
    </div>
  );
}

function AddContactDialog({ campaignId }: { readonly campaignId: string }) {
  const { t } = useTranslation();
  const dialog = useGet(addContactDialog$);
  const setOpen = useSet(setAddContactDialogOpen$);
  const [addLoadable, addContact] = useLoadableSet(addCampaignContact$);
  const pageSignal = useGet(pageSignal$);

  const handleSubmit = () => {
    const trimmedName = dialog.name.trim();
    if (!trimmedName) {
      return;
    }
    const trimmedEmail = dialog.email.trim();
    const profile: CampaignContactProfileField[] = [];
    for (const [index, row] of dialog.profileRows.entries()) {
      const label = row.label.trim();
      const value = row.value.trim();
      if (label && value) {
        profile.push({ key: slugifyKey(label, index), label, value });
      }
    }
    detach(
      (async () => {
        await addContact(
          campaignId,
          {
            name: trimmedName,
            email: trimmedEmail.length > 0 ? trimmedEmail : null,
            status: dialog.status,
            profile,
          },
          pageSignal,
        );
        setOpen(false);
      })(),
      Reason.DomCallback,
      "add campaign contact",
    );
  };

  return (
    <Dialog open={dialog.open} onOpenChange={setOpen}>
      <DialogContent maxWidth="lg">
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.campaigns.contacts.addDialogTitle;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.campaigns.contacts.addDialogDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <AddContactFormFields />
        <DialogFooter>
          <Button
            type="button"
            variant="outline"
            onClick={() => {
              setOpen(false);
            }}
          >
            {t(($) => {
              return $.campaigns.actions.cancel;
            })}
          </Button>
          <Button
            type="button"
            disabled={
              addLoadable?.state === "loading" ||
              dialog.name.trim().length === 0
            }
            onClick={handleSubmit}
          >
            {t(($) => {
              return $.campaigns.contacts.addConfirm;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function ContactTableRow({
  contact,
  busy,
  onStatusChange,
  onDelete,
}: {
  readonly contact: CampaignContact;
  readonly busy: boolean;
  readonly onStatusChange: (status: CampaignContactStatus) => void;
  readonly onDelete: () => void;
}) {
  const { t } = useTranslation();
  const contactStatusLabel = useContactStatusLabel();

  return (
    <TableRow>
      <TableCell>
        <div className="flex flex-col">
          <span className="font-medium text-foreground">{contact.name}</span>
          {contact.email ? (
            <span className="text-xs text-muted-foreground">
              {contact.email}
            </span>
          ) : (
            <span className="text-xs text-muted-foreground">
              {t(($) => {
                return $.campaigns.contacts.noEmail;
              })}
            </span>
          )}
        </div>
      </TableCell>
      <TableCell>
        {contact.profile.length > 0 ? (
          <div className="flex flex-wrap gap-1.5">
            {contact.profile.map((field) => {
              return (
                <Badge
                  key={field.key}
                  className="text-xs text-muted-foreground"
                >
                  <span className="font-medium text-foreground">
                    {field.label}:
                  </span>
                  <span>{formatContactProfileValue(field.value)}</span>
                </Badge>
              );
            })}
          </div>
        ) : (
          <span className="text-xs text-muted-foreground">—</span>
        )}
      </TableCell>
      <TableCell>
        <Select
          value={contact.status}
          disabled={busy}
          onValueChange={(value) => {
            if (value) {
              onStatusChange(value as CampaignContactStatus);
            }
          }}
        >
          <SelectTrigger
            aria-label={t(
              ($) => {
                return $.campaigns.contacts.changeStatusFor;
              },
              { name: contact.name },
            )}
            className="h-8 w-32 text-xs"
          >
            <SelectValue>{contactStatusLabel(contact.status)}</SelectValue>
          </SelectTrigger>
          <SelectContent>
            {CAMPAIGN_CONTACT_STATUSES.map((item) => {
              return (
                <SelectItem key={item} value={item}>
                  {contactStatusLabel(item)}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
      </TableCell>
      <TableCell className="text-right">
        <Button
          type="button"
          variant="quiet"
          size="icon-sm"
          disabled={busy}
          aria-label={t(
            ($) => {
              return $.campaigns.contacts.deleteContactFor;
            },
            { name: contact.name },
          )}
          onClick={onDelete}
        >
          <Trash2 className="size-4 text-muted-foreground" />
        </Button>
      </TableCell>
    </TableRow>
  );
}

function ContactsTable({
  campaignId,
  contacts,
}: {
  readonly campaignId: string;
  readonly contacts: readonly CampaignContact[];
}) {
  const { t } = useTranslation();
  const [updateLoadable, updateContact] = useLoadableSet(
    updateCampaignContact$,
  );
  const [deleteLoadable, deleteContact] = useLoadableSet(
    deleteCampaignContact$,
  );
  const pageSignal = useGet(pageSignal$);
  const busy =
    updateLoadable?.state === "loading" || deleteLoadable?.state === "loading";

  return (
    <div className="overflow-x-auto rounded-xl border border-border">
      <Table>
        <TableHeader>
          <TableRow>
            <TableHead>
              {t(($) => {
                return $.campaigns.contacts.columns.contact;
              })}
            </TableHead>
            <TableHead>
              {t(($) => {
                return $.campaigns.contacts.columns.profile;
              })}
            </TableHead>
            <TableHead>
              {t(($) => {
                return $.campaigns.contacts.columns.status;
              })}
            </TableHead>
            <TableHead className="w-12 text-right">
              {t(($) => {
                return $.campaigns.contacts.columns.actions;
              })}
            </TableHead>
          </TableRow>
        </TableHeader>
        <TableBody>
          {contacts.map((contact) => {
            return (
              <ContactTableRow
                key={contact.id}
                contact={contact}
                busy={busy}
                onStatusChange={(status) => {
                  detach(
                    updateContact(
                      campaignId,
                      contact.id,
                      { status },
                      pageSignal,
                    ),
                    Reason.DomCallback,
                    "update campaign contact status",
                  );
                }}
                onDelete={() => {
                  detach(
                    deleteContact(campaignId, contact.id, pageSignal),
                    Reason.DomCallback,
                    "delete campaign contact",
                  );
                }}
              />
            );
          })}
        </TableBody>
      </Table>
    </div>
  );
}

export function CampaignContactsTab({
  campaign,
}: {
  readonly campaign: CampaignDetail;
}) {
  const { t } = useTranslation();
  const search = useGet(contactsSearch$);
  const setSearch = useSet(setContactsSearch$);
  const setAddOpen = useSet(setAddContactDialogOpen$);

  const filteredContacts = campaign.contacts.filter((contact) => {
    return matchesContactQuery(contact, search);
  });

  return (
    <div className="flex flex-col gap-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="relative min-w-56 flex-1 max-w-sm">
          <Search className="pointer-events-none absolute top-1/2 left-3 size-4 -translate-y-1/2 text-muted-foreground" />
          <Input
            value={search}
            onChange={(event) => {
              setSearch(event.target.value);
            }}
            placeholder={t(($) => {
              return $.campaigns.contacts.searchPlaceholder;
            })}
            aria-label={t(($) => {
              return $.campaigns.contacts.searchPlaceholder;
            })}
            className="pl-9"
          />
        </div>
        <Button
          type="button"
          size="sm"
          onClick={() => {
            setAddOpen(true);
          }}
        >
          <UserPlus className="size-4" />
          {t(($) => {
            return $.campaigns.contacts.addButton;
          })}
        </Button>
      </div>

      {filteredContacts.length === 0 ? (
        <div className="flex flex-col items-center justify-center gap-2 rounded-xl border border-border bg-muted/20 px-6 py-10 text-center">
          <p className="text-sm font-medium text-foreground">
            {search.trim().length > 0
              ? t(($) => {
                  return $.campaigns.contacts.noMatchingContacts;
                })
              : t(($) => {
                  return $.campaigns.contacts.emptyTitle;
                })}
          </p>
          <p className="text-xs text-muted-foreground">
            {t(($) => {
              return $.campaigns.contacts.emptyDescription;
            })}
          </p>
        </div>
      ) : (
        <ContactsTable campaignId={campaign.id} contacts={filteredContacts} />
      )}

      <AddContactDialog campaignId={campaign.id} />
    </div>
  );
}
