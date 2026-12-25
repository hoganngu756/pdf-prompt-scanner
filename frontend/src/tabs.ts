export const TABS = [
  { id: 'scan', label: 'Scanner' },
  { id: 'history', label: 'History' },
  { id: 'rules', label: 'Rules' },
] as const;

export type TabId = (typeof TABS)[number]['id'];

/**
 * The tab named in the URL's #fragment, or the scanner. The fragment rather
 * than a path, so the host needs no routing rules and a refresh, the back
 * button and a shared link all land on the same tab.
 */
export function tabFromUrl(): TabId {
  const named = window.location.hash.slice(1);
  return TABS.find((tab) => tab.id === named)?.id ?? 'scan';
}
