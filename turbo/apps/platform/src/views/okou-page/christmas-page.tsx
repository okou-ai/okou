import type { ChristmasStatus } from "@okouai/api-contracts/contracts/christmas";
import { useTranslation } from "react-i18next";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import { useLoadableSet } from "ccstate-react/experimental";
import { mediumDateTimeFormat$ } from "../../signals/locale-formatters.ts";
import { useGet, useSet, useLoadable } from "ccstate-react";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  holiday$,
  progress$,
  chooseGift$,
  submitChristmas$,
  editTask$,
} from "../../signals/christmas-page.ts";
import tasks from "../../signals/christmas-tasks.json";
import { detach, Reason } from "../../signals/utils.ts";

const placements = Object.freeze([
  [49, 30],
  [40, 43],
  [59, 49],
  [33, 59],
  [53, 66],
  [39, 76],
  [71, 81],
] as const);
function credits(id: number) {
  return id <= 2 ? 100 : 200;
}

interface StatusProps {
  readonly progress: ChristmasStatus;
}

function ornamentAsset(id: number, done: boolean) {
  return done
    ? "ornament" + (id === 7 ? 1 : id)
    : "gift" + (id === 7 ? "" : id);
}

function ChristmasTree({
  progress,
  busy,
}: {
  readonly progress: ChristmasStatus | null;
  readonly busy: boolean;
}) {
  const { t } = useTranslation();
  const { gift } = useGet(holiday$);
  const choose = useSet(chooseGift$);
  return (
    <div className="relative mx-auto aspect-square w-full max-w-[560px]">
      <img
        src={platformStaticAssetUrl(
          "christmas-2026-31ca068dac40/christmas-fir.webp",
        )}
        className="h-full w-full"
        alt={t(($) => {
          return $.christmas.tree;
        })}
      />
      {progress &&
        (progress.active || progress.bonus) &&
        placements.map(([left, top], index) => {
          const id = index + 1;
          if (!progress.active && id !== 7) {
            return null;
          }
          const claim = progress.claims.find((item) => {
            return item.gift === id;
          });
          const done =
            id === 7 ? progress.offer === "used" : !!claim?.expiresAt;
          const ready =
            id === 7
              ? progress.offer === "ready"
              : progress.completed.includes(id);
          const icon = ornamentAsset(id, done);
          return (
            <button
              key={id}
              type="button"
              aria-label={
                (tasks[index]?.task ??
                  t(($) => {
                    return $.christmas.offer;
                  })) +
                " · " +
                (id === 7
                  ? t(($) => {
                      return $.christmas.viewOffer;
                    })
                  : claim && !done
                    ? t(($) => {
                        return $.christmas.pending;
                      })
                    : done
                      ? t(($) => {
                          return $.christmas.claimed;
                        })
                      : ready
                        ? t(($) => {
                            return $.christmas.claim;
                          })
                        : t(($) => {
                            return $.christmas.viewGift;
                          }))
              }
              aria-pressed={gift === id}
              disabled={busy}
              onClick={() => {
                choose(id);
              }}
              className="absolute grid min-h-11 min-w-11 -translate-x-1/2 -translate-y-1/2 place-items-center rounded-full transition hover:scale-110 focus-visible:outline-2"
              style={{
                left: left + "%",
                top: top + "%",
                width: id === 7 ? "22%" : "13%",
                filter:
                  ready && !done && !claim
                    ? "drop-shadow(0 0 9px #ffdc8c)"
                    : "drop-shadow(0 4px 4px #06131d)",
              }}
            >
              <img
                alt=""
                src={platformStaticAssetUrl(
                  "christmas-2026-31ca068dac40/" + icon + ".svg",
                )}
                className="w-full"
              />
              {!done && id !== 7 && (
                <span className="absolute top-[46%] rounded-full bg-[#122937] px-1.5 text-xs font-semibold">
                  {id}
                </span>
              )}
            </button>
          );
        })}
    </div>
  );
}

function ChristmasDiscount({ progress }: StatusProps) {
  const { t } = useTranslation();
  const choose = useSet(chooseGift$);
  return (
    <>
      <h1 className="font-serif text-4xl">
        {t(($) => {
          return $.christmas.discount;
        })}
      </h1>
      <p className="text-[#efc684]">
        {t(($) => {
          return $.christmas.discountDates;
        })}
      </p>
      {progress.offer === "used" ? (
        <p>
          {t(($) => {
            return $.christmas.used;
          })}
        </p>
      ) : progress.offer === "assigned" ? (
        <p>
          {t(($) => {
            return $.christmas.assigned;
          })}
        </p>
      ) : progress.offer === "pending" ? (
        <p>
          {t(($) => {
            return $.christmas.paymentPending;
          })}
        </p>
      ) : progress.offer === "unavailable" ? (
        <p>
          {t(($) => {
            return $.christmas.checkFailed;
          })}{" "}
          <a className="underline" href="/holiday/tree">
            {t(($) => {
              return $.christmas.retry;
            })}
          </a>
        </p>
      ) : (
        <>
          <p>
            {t(($) => {
              return $.christmas.eligibility;
            })}
          </p>
          <p className="text-sm">
            {t(($) => {
              return $.christmas.terms;
            })}
          </p>
          {progress.bonus ? (
            <>
              <div className="flex flex-wrap gap-3">
                <a
                  className="rounded-full bg-[#ffdfa1] px-6 py-3 font-semibold text-[#0b2635]"
                  href="/?settings=billing&billingView=credits"
                >
                  {t(($) => {
                    return $.christmas.topUp;
                  })}
                </a>
                <a
                  className="rounded-full border border-[#ffdfa1] px-6 py-3 font-semibold"
                  href="/?settings=billing&billingView=plans"
                >
                  {t(($) => {
                    return $.christmas.pro;
                  })}
                </a>
              </div>
              <p className="text-sm">
                {t(($) => {
                  return $.christmas.automatic;
                })}
              </p>
            </>
          ) : (
            <p>
              {t(($) => {
                return $.christmas.opens;
              })}
            </p>
          )}
        </>
      )}
      {progress.active ? (
        <button
          type="button"
          className="underline"
          onClick={() => {
            choose(null);
          }}
        >
          {t(($) => {
            return $.christmas.allGifts;
          })}
        </button>
      ) : (
        <p>
          {t(($) => {
            return $.christmas.ended;
          })}
        </p>
      )}
    </>
  );
}

function GiftList({ progress }: StatusProps) {
  const { t } = useTranslation();
  const choose = useSet(chooseGift$);
  return (
    <>
      <h1 className="font-serif text-4xl">
        {progress.bonus
          ? t(($) => {
              return $.christmas.title;
            })
          : t(($) => {
              return $.christmas.choose;
            })}
      </h1>
      <p>
        {t(($) => {
          return $.christmas.instructions;
        })}
      </p>
      <div>
        {[7, 1, 2, 3, 4, 5, 6].map((id) => {
          const title =
            id === 7
              ? t(($) => {
                  return $.christmas.discount;
                })
              : tasks[id - 1]?.task;
          const claim = progress.claims.find((item) => {
            return item.gift === id;
          });
          const label =
            id === 7
              ? progress.offer === "used"
                ? t(($) => {
                    return $.christmas.usedLabel;
                  })
                : progress.bonus
                  ? t(($) => {
                      return $.christmas.viewOffer;
                    })
                  : t(($) => {
                      return $.christmas.opensShort;
                    })
              : claim && !claim.expiresAt
                ? t(($) => {
                    return $.christmas.pending;
                  })
                : claim
                  ? t(($) => {
                      return $.christmas.claimed;
                    })
                  : progress.completed.includes(id)
                    ? t(($) => {
                        return $.christmas.claim;
                      })
                    : t(
                        ($) => {
                          return $.christmas.credits;
                        },
                        { amount: credits(id) },
                      );
          return (
            <button
              key={id}
              type="button"
              onClick={() => {
                choose(id);
              }}
              className="flex w-full items-center justify-between gap-3 border-b border-white/15 py-3 text-left hover:text-white"
            >
              <span>
                {id === 7 ? "✦" : id} · {title}
              </span>
              <span className="shrink-0 text-sm text-[#efc684]">{label}</span>
            </button>
          );
        })}
      </div>
    </>
  );
}

function GiftReceipt({
  claim,
}: {
  readonly claim: ChristmasStatus["claims"][number];
}) {
  const { t } = useTranslation();
  const dateFormat = useGet(mediumDateTimeFormat$);
  function date(iso: string) {
    return dateFormat.format(new Date(iso));
  }

  return (
    <div className="space-y-2">
      <p>
        {claim.expiresAt
          ? t(($) => {
              return $.christmas.claimed;
            })
          : t(($) => {
              return $.christmas.pending;
            })}
        {claim.here
          ? ""
          : " " +
            t(($) => {
              return $.christmas.elsewhere;
            })}
        {claim.expiresAt &&
          " · " +
            t(
              ($) => {
                return $.christmas.expiration;
              },
              { date: date(claim.expiresAt) },
            )}
      </p>
    </div>
  );
}

function GiftDetails({
  progress,
  gift,
  error,
  busy,
  onSubmit,
}: StatusProps & {
  readonly gift: number;
  readonly error: boolean;
  readonly busy: boolean;
  readonly onSubmit: () => void;
}) {
  const { t } = useTranslation();
  const { text, direct } = useGet(holiday$);
  const choose = useSet(chooseGift$);
  const edit = useSet(editTask$);
  const claim = progress.claims.find((item) => {
    return item.gift === gift;
  });
  const available = progress.completed.includes(gift);
  const send = direct || (!available && !claim);
  return (
    <>
      <h1 className="font-serif text-4xl">{tasks[gift - 1]?.task}</h1>
      <p className="text-[#efc684]">
        {t(
          ($) => {
            return $.christmas.credits;
          },
          { amount: credits(gift) },
        )}
      </p>
      {claim && <GiftReceipt claim={claim} />}
      {send ? (
        <>
          <textarea
            aria-label={t(($) => {
              return $.christmas.prompt;
            })}
            value={text}
            onChange={(e) => {
              edit(e.currentTarget.value);
            }}
            disabled={busy}
            className="min-h-60 w-full resize-y rounded-2xl border border-white/25 bg-black/20 p-4 text-base leading-relaxed"
          />
          <p className="text-sm">
            {t(($) => {
              return $.christmas.edit;
            })}{" "}
            {claim
              ? t(($) => {
                  return $.christmas.alreadyClaimed;
                })
              : available
                ? t(($) => {
                    return $.christmas.available;
                  })
                : t(($) => {
                    return $.christmas.returnToClaim;
                  })}
          </p>
        </>
      ) : (
        !claim && (
          <p>
            {t(($) => {
              return $.christmas.validity;
            })}
          </p>
        )
      )}
      <div className="flex flex-wrap items-center gap-5">
        {(send || (!claim && available)) && (
          <button
            type="button"
            className="rounded-full bg-[#ffdfa1] px-6 py-3 font-semibold text-[#0b2635] disabled:opacity-50"
            disabled={busy || (send && !text.trim())}
            onClick={onSubmit}
          >
            {busy
              ? t(($) => {
                  return $.christmas.wait;
                })
              : send
                ? t(($) => {
                    return $.christmas.send;
                  })
                : t(($) => {
                    return $.christmas.claim;
                  })}
          </button>
        )}
        <button
          disabled={busy}
          type="button"
          onClick={() => {
            choose(null);
          }}
        >
          {t(($) => {
            return $.christmas.allGifts;
          })}
        </button>
      </div>
      {error && (
        <p role="alert">
          {t(($) => {
            return $.christmas.unconfirmed;
          })}
        </p>
      )}
    </>
  );
}

export function ChristmasPage() {
  const { t } = useTranslation();
  const { gift } = useGet(holiday$);
  const state = useLoadable(progress$);
  const progress = state.state === "hasData" ? state.data : null;
  const [operation, submit] = useLoadableSet(submitChristmas$);
  const error =
    state.state === "hasError" ||
    (state.state === "hasData" && !progress) ||
    operation.state === "hasError" ||
    (operation.state === "hasData" && operation.data === false);
  const busy = operation.state === "loading";
  const signal = useGet(pageSignal$);
  const bonus = gift === 7;
  return (
    <main
      className="fixed inset-0 overflow-y-auto bg-[#081c2c] text-[#fff1d0]"
      style={{
        backgroundImage:
          "radial-gradient(ellipse at 30% 46%, #264955, transparent 65%)",
      }}
    >
      <div className="mx-auto flex min-h-full max-w-6xl flex-col justify-center px-5 py-6">
        <nav className="flex justify-between text-sm">
          <a href="/">
            {t(($) => {
              return $.christmas.back;
            })}
          </a>
          <span>
            {t(($) => {
              return $.christmas.dates;
            })}
          </span>
        </nav>
        <div className="grid flex-1 items-center gap-3 md:grid-cols-2">
          <ChristmasTree progress={progress} busy={busy} />
          <section
            className="mx-auto w-full max-w-lg space-y-4 py-5"
            aria-live="polite"
          >
            <p className="text-xs tracking-[.2em] text-[#efc684] uppercase">
              {t(($) => {
                return $.christmas.headline;
              })}
            </p>
            {!progress ? (
              error ? (
                <p>
                  {t(($) => {
                    return $.christmas.unavailable;
                  })}{" "}
                  <a className="underline" href={window.location.href}>
                    {t(($) => {
                      return $.christmas.retry;
                    })}
                  </a>
                </p>
              ) : (
                <p>
                  {t(($) => {
                    return $.christmas.loading;
                  })}
                </p>
              )
            ) : !progress.active && !progress.bonus ? (
              <h1 className="font-serif text-4xl">
                {t(($) => {
                  return $.christmas.closed;
                })}
              </h1>
            ) : bonus || !progress.active ? (
              <ChristmasDiscount progress={progress} />
            ) : gift === null ? (
              <GiftList progress={progress} />
            ) : (
              <GiftDetails
                gift={gift}
                progress={progress}
                busy={busy}
                error={error}
                onSubmit={() => {
                  detach(submit(signal), Reason.DomCallback, "Christmas gift");
                }}
              />
            )}
          </section>
        </div>
      </div>
    </main>
  );
}
