/**
 * One reported observation. `description` is the scanner's own prose; `location`
 * and `quote` are recovered from the uploaded document and are therefore
 * attacker-controlled — they must never be rendered as if they were our words.
 */
export interface Finding {
  description: string;
  location?: string;
  quote?: string;
  /** The part of quote that set the finding off. */
  match?: string;
}

export interface HeuristicRule {
  phrase: string;
  isRegex: boolean;
}

export interface HeuristicResult {
  safe: boolean;
  flags: Finding[];
  /** Rules the document was actually checked against. Zero means the engine is not configured. */
  activeRuleCount?: number;
}

export interface LlmResult {
  safe: boolean;
  analysis: string;
  /** False when the model could not be consulted; the layer did not run. */
  available?: boolean;
}

export interface VisualObfuscationResult {
  safe: boolean;
  findings: Finding[];
}

export interface DocumentStructureResult {
  safe: boolean;
  findings: Finding[];
}

/** The scan's overall answer, worked out by the backend. */
export interface ScanVerdict {
  state: 'injection' | 'clean' | 'inconclusive';
  headline: string;
  summary: string;
}

export interface ScanResponse {
  /** Absent when the scan failed (see `error`). */
  verdict?: ScanVerdict;
  heuristicResult?: HeuristicResult;
  llmResult?: LlmResult;
  visualObfuscationResult?: VisualObfuscationResult;
  documentStructureResult?: DocumentStructureResult;
  error?: string;
  previewImagesBase64?: string[];
  /** 1-based source page numbers aligned with previewImagesBase64 by index.
   *  Only flagged pages are rendered, so these are not contiguous. */
  previewPageNumbers?: number[];
  /** Pages with no preview because they take too long or too much memory to draw. */
  previewsSkipped?: number[];
  /** Flagged pages with no preview because only the first few get one. */
  previewsPastLimit?: number[];
  /** Parts of the document that were not examined in full. Non-empty means the
   *  scan cannot vouch for the whole file. */
  limitations?: string[];
  /** Part of the file went unexamined because of the web app's own time, page
   *  or size limits, which the command-line tool lifts. Also set on a refusal
   *  for being over the page or size limit. */
  limitsReached?: boolean;
}
