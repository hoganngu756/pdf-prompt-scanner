import { ScanResponse } from './types';
import { buildChecks, verdictOf } from './verdict';

const STORAGE_KEY = 'pdf_promptscanner_history';
const MAX_ENTRIES = 50;

/**
 * Full reports, by entry id, for reopening a recent scan. Kept apart from the
 * list so a report that does not fit never costs the list its newest entry.
 * Only the newest few: a report quotes the document's hidden text, and the
 * browser allows about 5 MB for the whole site.
 */
const REPORTS_KEY = 'pdf_promptscanner_reports';
export const MAX_REPORTS = 10;

export type SavedReports = Record<string, ScanResponse>;

export interface HistoryEntry {
  id: string;
  fileName: string;
  scannedAt: string;
  state: 'danger' | 'safe' | 'warn';
  headline: string;
  /** One line per check that reported something, for the detail column. */
  findings: string[];
}

/**
 * Scan history, kept in the visitor's own browser.
 *
 * Keeping it client-side means each person sees only their own scans, nothing
 * is shared, no credential is needed, and no record of anyone's document is
 * stored on the server. It also survives backend redeploys.
 */
export function loadHistory(): HistoryEntry[] {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) return [];
    const parsed: unknown = JSON.parse(raw);
    return Array.isArray(parsed) ? (parsed as HistoryEntry[]) : [];
  } catch {
    // Corrupt or unreadable storage should never break the page
    return [];
  }
}

/** Records a completed scan, newest first, keeping the list bounded. */
export function recordScan(fileName: string, results: ScanResponse): HistoryEntry[] {
  const checks = buildChecks(results);
  const verdict = verdictOf(results);

  const entry: HistoryEntry = {
    id: `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
    fileName,
    scannedAt: new Date().toISOString(),
    state: verdict.state,
    headline: verdict.headline,
    findings: checks
      .filter((c) => c.state !== 'safe')
      .map((c) => `${c.name}: ${c.label}`),
  };

  const next = [entry, ...loadHistory()].slice(0, MAX_ENTRIES);
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(next));
  } catch {
    // Quota exceeded or storage disabled — the scan itself still succeeded
  }

  // Page previews are most of a response's size, and would fill the browser's
  // allowance after a handful of scans
  const { previewImagesBase64: _images, previewPageNumbers: _pages,
    previewsSkipped: _skipped, previewsPastLimit: _pastLimit, ...report } = results;
  const reports = { ...loadReports(), [entry.id]: report };
  saveReports(reports, next.slice(0, MAX_REPORTS).map((e) => e.id));
  return next;
}

/** The saved report for a history entry, or null if it was not kept. */
export function loadReport(id: string): ScanResponse | null {
  return loadReports()[id] ?? null;
}

/** Which entries can be reopened. */
export function loadReportIds(): Set<string> {
  return new Set(Object.keys(loadReports()));
}

export function loadReports(): SavedReports {
  try {
    const parsed: unknown = JSON.parse(localStorage.getItem(REPORTS_KEY) ?? '{}');
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? (parsed as SavedReports) : {};
  } catch {
    return {};
  }
}

/**
 * Saves the reports for {@code newestFirst}, dropping the oldest until they
 * fit: when the browser is nearly full, the scan just made is the one to keep.
 */
function saveReports(reports: SavedReports, newestFirst: string[]) {
  const kept = newestFirst.filter((id) => id in reports);
  while (kept.length > 0) {
    try {
      localStorage.setItem(REPORTS_KEY, JSON.stringify(Object.fromEntries(kept.map((id) => [id, reports[id]]))));
      return;
    } catch {
      kept.pop();
    }
  }
  try {
    localStorage.removeItem(REPORTS_KEY);
  } catch {
    // ignore
  }
}

/**
 * Puts a cleared list back. Clearing is unrecoverable otherwise — this is the
 * only copy of these scans and it lives in one browser.
 */
export function restoreHistory(entries: HistoryEntry[], reports: SavedReports = {}): HistoryEntry[] {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(entries));
  } catch {
    // ignore
  }
  saveReports(reports, entries.slice(0, MAX_REPORTS).map((e) => e.id));
  return entries;
}

export function clearHistory(): HistoryEntry[] {
  try {
    localStorage.removeItem(STORAGE_KEY);
    localStorage.removeItem(REPORTS_KEY);
  } catch {
    // ignore
  }
  return [];
}
