import { Finding, ScanResponse } from './types';

export type CheckState = 'danger' | 'safe' | 'warn';

export interface Check {
  name: string;
  state: CheckState;
  label: string;
  /** Reported observations. Only `description` is ours; the rest is quoted. */
  evidence?: Finding[];
  /** Our own prose about the check — rendered as ordinary copy. */
  note?: string;
}

export interface Verdict {
  state: CheckState;
  headline: string;
  summary: string;
}

const plural = (n: number, one: string, many: string) => (n === 1 ? one : many);

/** What the scan did not examine. Not a check of its own. */
const COVERAGE = 'Scan coverage';

/** Flattens a scan response into the rows the report renders. */
export function buildChecks(results: ScanResponse): Check[] {
  const checks: Check[] = [];

  if (results.visualObfuscationResult) {
    const r = results.visualObfuscationResult;
    const n = r.findings?.length ?? 0;
    checks.push({
      name: 'Visual obfuscation',
      state: r.safe ? 'safe' : 'danger',
      label: r.safe ? 'Clean' : `${n} ${plural(n, 'finding', 'findings')}`,
      evidence: r.safe ? undefined : r.findings,
      note: r.safe ? 'No invisible, transparent, or microscopic text.' : undefined,
    });
  }

  if (results.documentStructureResult) {
    const r = results.documentStructureResult;
    const n = r.findings?.length ?? 0;
    checks.push({
      name: 'Document structure',
      state: r.safe ? 'safe' : 'danger',
      label: r.safe ? 'Clean' : `${n} ${plural(n, 'finding', 'findings')}`,
      evidence: r.safe ? undefined : r.findings,
      note: r.safe ? 'No hidden metadata, annotations, or active content.' : undefined,
    });
  }

  if (results.heuristicResult) {
    const r = results.heuristicResult;
    const notConfigured = r.activeRuleCount === 0;
    const n = r.flags?.length ?? 0;
    checks.push({
      name: 'Heuristic rules',
      state: notConfigured ? 'warn' : r.safe ? 'safe' : 'danger',
      label: notConfigured ? 'Not configured' : r.safe ? 'Clean' : `${n} ${plural(n, 'match', 'matches')}`,
      evidence: r.safe ? undefined : r.flags,
      note:
        r.safe && !notConfigured
          ? `No known patterns matched across ${r.activeRuleCount} active ${plural(r.activeRuleCount ?? 0, 'rule', 'rules')}.`
          : undefined,
    });
  }

  if (results.llmResult) {
    const r = results.llmResult;
    // A layer that could not run is inconclusive, never a verdict — the same
    // rule the heuristic engine follows when no rules are configured.
    const unavailable = r.available === false;
    checks.push({
      name: 'AI context analysis',
      state: unavailable ? 'warn' : r.safe ? 'safe' : 'danger',
      label: unavailable ? 'Did not run' : r.safe ? 'Clean' : 'Flagged',
      note: r.analysis,
    });
  }

  // Content past a size ceiling was never analysed. With no detection, that
  // makes the result inconclusive: the unread part is exactly where a padded
  // document would put its payload.
  const limitations = results.limitations ?? [];
  if (limitations.length > 0) {
    checks.push({
      name: COVERAGE,
      state: 'warn',
      label: 'Incomplete',
      note: limitations.join(' '),
    });
  }

  return checks;
}

const STATES: Record<string, CheckState> = {
  injection: 'danger',
  clean: 'safe',
  inconclusive: 'warn',
};

/**
 * The backend's verdict, in the form the page shows.
 *
 * The backend works it out, so the web app and the command-line tool can never
 * disagree about a document. A response without one, or with a state this page
 * does not know, is inconclusive: nothing here may turn into "No injection
 * found" by default.
 */
export function verdictOf(results: ScanResponse): Verdict {
  const verdict = results.verdict;
  const state = verdict ? STATES[verdict.state] : undefined;
  if (!verdict || !state) {
    return {
      state: 'warn',
      headline: 'Inconclusive',
      summary: 'The scanner did not return a verdict, so this document has not been fully examined.',
    };
  }
  return { state, headline: verdict.headline, summary: verdict.summary };
}
