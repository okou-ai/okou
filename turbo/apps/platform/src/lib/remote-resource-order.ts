export function sortByName<Item>(
  items: readonly Item[],
  collator: Intl.Collator,
  describe: (item: Item) => { readonly name: string; readonly id: string },
): Item[] {
  return items
    .map((item) => {
      return { item, ...describe(item) };
    })
    .sort((left, right) => {
      return (
        collator.compare(left.name, right.name) ||
        (left.id < right.id ? -1 : left.id > right.id ? 1 : 0)
      );
    })
    .map(({ item }) => {
      return item;
    });
}

type RemoteHost = { readonly displayName: string } & (
  { readonly id: string } | { readonly connectionId: string }
);

export function sortRemoteHosts<Host extends RemoteHost>(
  hosts: readonly Host[],
  collator: Intl.Collator,
): Host[] {
  return sortByName(hosts, collator, (host) => {
    return {
      name: host.displayName,
      id: "connectionId" in host ? host.connectionId : host.id,
    };
  });
}
