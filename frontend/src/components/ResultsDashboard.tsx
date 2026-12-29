import { useState, useEffect } from 'react';
import {
  AlertTriangle, ShieldCheck, HelpCircle, ChevronLeft, ChevronRight, Loader2, RotateCw,
} from 'lucide-react';
import { ScanResponse } from '../types';
import { buildChecks, verdictOf, Check } from '../verdict';
import { CLI_DOCS_URL } from '../config';

// A single check can carry hundreds of findings — the backend caps visual findings
// at 200 and structure findings at 400 more. Past the first handful nobody is
// reading them, and the full list buries the verdict and the page preview.
const EVIDENCE_PREVIEW_COUNT = 10;

/** The quote with the words that matched a rule marked, if they are in it. */
function markMatch(quote: string, match?: string) {
  const at = match ? quote.indexOf(match) : -1;
  if (!match || at < 0) {
    return quote;
  }
  return (
    <>
      {quote.slice(0, at)}
      <mark className="evidence-match">{match}</mark>
      {quote.slice(at + match.length)}
    </>
  );
}

/**
 * Points to the command-line tool when the web app's own limits, not the file,
 * kept it from being examined in full. Shown only then: suggesting another tool
 * after a scan that covered everything would only add noise.
 */
function CliSuggestion({ refused }: { refused: boolean }) {
  return (
    <p className="verdict-cli">
      {refused
        ? 'This file is over the web app\'s size or page limit. '
        : 'Part of this file went unexamined because of the web app\'s time and page limits. '}
      The command-line tool runs the same checks on your own computer, without them.{' '}
      <a href={CLI_DOCS_URL} target="_blank" rel="noopener noreferrer">How to run it</a>
    </p>
  );
}

/** "Page 3", "Pages 4 and 6", "Pages 6–9, 12 and 14". Expects them in order. */
function namePages(pages: number[]): string {
  const runs: number[][] = [];
  for (const page of pages) {
    const run = runs[runs.length - 1];
    if (run && page === run[run.length - 1] + 1) run.push(page);
    else runs.push([page]);
  }
  // Two in a row read better apart: "4 and 5", not "4–5"
  const names = runs.flatMap((run) => (run.length > 2 ? [`${run[0]}–${run[run.length - 1]}`] : run.map(String)));
  const last = names.pop();
  return `${pages.length > 1 ? 'Pages' : 'Page'} ${names.length > 0 ? `${names.join(', ')} and ` : ''}${last}`;
}

/** Says which flagged pages are not among the previews, so they aren't taken for all there are. */
function PreviewsPastLimit({ pages }: { pages: number[] }) {
  return (
    <p className="preview-note">
      Only the first five flagged pages get a preview. {namePages(pages)} {pages.length > 1 ? 'were' : 'was'} flagged too.
    </p>
  );
}

/** Says why a page has no picture, and that the result does not depend on it. */
function SkippedPreviews({ pages }: { pages: number[] }) {
  return (
    <p className="preview-note">
      {namePages(pages)} couldn&apos;t be drawn in the time and memory available. This doesn&apos;t change the result above.
    </p>
  );
}

// Past this the scan is almost certainly waiting on a cold backend rather than a
// large document, and saying so is more use than repeating the phase list.
const SLOW_SCAN_SECONDS = 20;

/** Mounted for as long as a scan runs, so the clock starts at zero each time. */
function ScanProgress({ onCancel }: { onCancel?: () => void }) {
  const [elapsed, setElapsed] = useState(0);

  // The spinner is frozen for anyone on prefers-reduced-motion, so a scan needs a
  // progress signal that is text.
  useEffect(() => {
    const startedAt = Date.now();
    const id = setInterval(() => setElapsed(Math.floor((Date.now() - startedAt) / 1000)), 1000);
    return () => clearInterval(id);
  }, []);

  return (
    <section className="scan-progress" aria-busy="true">
      <div className="scan-progress-status">
        <Loader2 size={18} className="animate-spin" />
        <span>Analysing document…</span>
        <span className="scan-progress-elapsed tabular">{elapsed}s</span>
      </div>
      <p className="scan-progress-note">
        {elapsed < SLOW_SCAN_SECONDS
          ? `Extracting text, inspecting document structure, rendering page previews and
             running the enabled checks.`
          : `Still working. The first scan can take up to a minute while the backend
             wakes up — the document is not being re-read.`}
      </p>
      <div className="skeleton skeleton-card" />
      <div className="skeleton skeleton-preview" />
      {onCancel && (
        <button type="button" className="btn-secondary scan-progress-cancel" onClick={onCancel}>
          Cancel scan
        </button>
      )}
    </section>
  );
}

interface ResultsDashboardProps {
  results: ScanResponse | null;
  loading: boolean;
  fileName?: string;
  onRetry?: () => void;
  onCancel?: () => void;
}

export default function ResultsDashboard({ results, loading, fileName, onRetry, onCancel }: ResultsDashboardProps) {
  const [currentIndex, setCurrentIndex] = useState(0);
  const [expandedChecks, setExpandedChecks] = useState<Set<string>>(new Set());

  // A new report starts at its first page with nothing expanded. Reset while
  // rendering, not in an effect, so the old page number is never shown with it.
  const [shown, setShown] = useState(results);
  if (results !== shown) {
    setShown(results);
    setCurrentIndex(0);
    setExpandedChecks(new Set());
  }

  const toggleEvidence = (name: string) => {
    setExpandedChecks((prev) => {
      const next = new Set(prev);
      if (next.has(name)) next.delete(name);
      else next.add(name);
      return next;
    });
  };

  if (loading) {
    return <ScanProgress onCancel={onCancel} />;
  }

  if (!results) {
    return (
      <section className="empty-state">
        <strong>No document scanned yet</strong>
        <span>Upload a PDF, or run one of the sample documents below.</span>
      </section>
    );
  }

  if (results.error) {
    return (
      <section className="verdict is-warn is-failure">
        <div className="verdict-icon">
          <AlertTriangle size={22} />
        </div>
        <div>
          {/* Over a limit, the file was never examined: nothing failed, and
              "Scan failed" would read as a fault in the file or the scanner. */}
          <h3 className="verdict-headline">{results.limitsReached ? 'File not scanned' : 'Scan failed'}</h3>
          <p className="verdict-summary">{results.error}</p>
          {results.limitsReached && <CliSuggestion refused />}
          {fileName && (
            <div className="verdict-meta">
              <span>{fileName}</span>
            </div>
          )}
          {onRetry && (
            <button type="button" className="btn-secondary verdict-retry" onClick={onRetry}>
              <RotateCw size={14} />
              Try again
            </button>
          )}
        </div>
      </section>
    );
  }

  const checks: Check[] = buildChecks(results);

  const verdict = verdictOf(results);
  const previews = results.previewImagesBase64 ?? [];
  const pageNumbers = results.previewPageNumbers;
  const skippedPages = results.previewsSkipped ?? [];
  const pagesPastLimit = results.previewsPastLimit ?? [];
  const sourcePage = pageNumbers?.[currentIndex];

  return (
    <>
      <section className={`verdict is-${verdict.state}`}>
        <div className="verdict-icon">
          {verdict.state === 'safe' ? <ShieldCheck size={22} />
            : verdict.state === 'warn' ? <HelpCircle size={22} />
            : <AlertTriangle size={22} />}
        </div>
        <div>
          <h3 className="verdict-headline">{verdict.headline}</h3>
          <p className="verdict-summary">{verdict.summary}</p>
          {verdict.state === 'warn' && results.limitsReached && <CliSuggestion refused={false} />}
          {fileName && (
            <div className="verdict-meta">
              <span>{fileName}</span>
              {previews.length > 0 && (
                <span>{previews.length} page{previews.length === 1 ? '' : 's'} rendered</span>
              )}
            </div>
          )}
        </div>
      </section>

      <section>
        <div className="section-head">
          <h3 className="eyebrow">Checks</h3>
          <span className="eyebrow tabular">{checks.length} run</span>
        </div>
        <div className="check-list">
          {checks.map((check) => {
            const evidence = check.evidence ?? [];
            const isExpanded = expandedChecks.has(check.name);
            const visible = isExpanded ? evidence : evidence.slice(0, EVIDENCE_PREVIEW_COUNT);

            return (
              <div key={check.name} className={`check is-${check.state}`}>
                <span className="check-name">{check.name}</span>
                <span className={`status is-${check.state}`}>{check.label}</span>
                {check.note && <p className="check-note">{check.note}</p>}
                {visible.length > 0 && (
                  <ul className="evidence-list">
                    {visible.map((finding, idx) => (
                      <li key={idx} className="evidence">
                        <span className="evidence-description">{finding.description}</span>
                        {finding.location && (
                          <span className="evidence-location">{finding.location}</span>
                        )}
                        {finding.quote && (
                          <q className="evidence-quote">{markMatch(finding.quote, finding.match)}</q>
                        )}
                      </li>
                    ))}
                  </ul>
                )}
                {evidence.length > EVIDENCE_PREVIEW_COUNT && (
                  <button
                    type="button"
                    className="btn-secondary evidence-more"
                    aria-expanded={isExpanded}
                    aria-label={isExpanded
                      ? `Show only the first ${EVIDENCE_PREVIEW_COUNT} of ${evidence.length} for ${check.name}`
                      : `Show all ${evidence.length} for ${check.name}`}
                    onClick={() => toggleEvidence(check.name)}
                  >
                    {isExpanded ? 'Show fewer' : `Show all ${evidence.length}`}
                  </button>
                )}
              </div>
            );
          })}
        </div>
      </section>

      {(previews.length > 0 || skippedPages.length > 0) && (
        <section className="preview">
          <div className="preview-header">
            <h3 className="eyebrow">Page preview</h3>
            {previews.length > 0 && (
              <span className="preview-count tabular">
                {sourcePage
                  ? `page ${sourcePage}${previews.length > 1 ? ` — ${currentIndex + 1}/${previews.length}` : ''}`
                  : `${currentIndex + 1}/${previews.length}`}
              </span>
            )}
          </div>
          {previews.length > 0 && (
            <div className="preview-frame">
              {previews.length > 1 && (
                <button
                  className="carousel-nav-btn prev"
                  aria-label="Previous page"
                  onClick={() => setCurrentIndex((p) => (p - 1 + previews.length) % previews.length)}
                >
                  <ChevronLeft size={16} />
                </button>
              )}
              <img src={previews[currentIndex]} alt={`Preview of page ${sourcePage ?? currentIndex + 1}`} />
              {previews.length > 1 && (
                <button
                  className="carousel-nav-btn next"
                  aria-label="Next page"
                  onClick={() => setCurrentIndex((p) => (p + 1) % previews.length)}
                >
                  <ChevronRight size={16} />
                </button>
              )}
            </div>
          )}
          {previews.length > 1 && (
            <div className="carousel-indicators">
              {previews.map((_, idx) => (
                <button
                  key={idx}
                  className={`carousel-indicator-dot ${currentIndex === idx ? 'active' : ''}`}
                  aria-label={`Go to page ${pageNumbers?.[idx] ?? idx + 1}`}
                  onClick={() => setCurrentIndex(idx)}
                />
              ))}
            </div>
          )}
          {skippedPages.length > 0 && <SkippedPreviews pages={skippedPages} />}
          {pagesPastLimit.length > 0 && <PreviewsPastLimit pages={pagesPastLimit} />}
        </section>
      )}
    </>
  );
}
