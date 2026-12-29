import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import {
  loadHistory, recordScan, clearHistory, restoreHistory, loadReport, loadReports, loadReportIds,
} from './scanHistory';
import { ScanResponse } from './types';

const flagged: ScanResponse = {
  verdict: { state: 'injection', headline: 'Injection detected', summary: '1 of 3 checks flagged this document.' },
  visualObfuscationResult: { safe: false, findings: [{ description: 'Page 1: hidden text' }] },
  documentStructureResult: { safe: true, findings: [] },
  heuristicResult: { safe: true, flags: [], activeRuleCount: 10 },
};

const clean: ScanResponse = {
  verdict: { state: 'clean', headline: 'No injection found', summary: 'All 3 checks passed.' },
  visualObfuscationResult: { safe: true, findings: [] },
  documentStructureResult: { safe: true, findings: [] },
  heuristicResult: { safe: true, flags: [], activeRuleCount: 10 },
};

describe('local scan history', () => {
  beforeEach(() => localStorage.clear());

  it('starts empty', () => {
    expect(loadHistory()).toEqual([]);
  });

  it('records a scan with its verdict, newest first', () => {
    recordScan('first.pdf', clean);
    const history = recordScan('second.pdf', flagged);

    expect(history).toHaveLength(2);
    expect(history[0].fileName).toBe('second.pdf');
    expect(history[0].state).toBe('danger');
    expect(history[0].headline).toBe('Injection detected');
    expect(history[1].state).toBe('safe');
  });

  it('summarises only the checks that reported something', () => {
    const [entry] = recordScan('doc.pdf', flagged);
    expect(entry.findings).toEqual(['Visual obfuscation: 1 finding']);
  });

  it('persists across reloads', () => {
    recordScan('kept.pdf', clean);
    expect(loadHistory()[0].fileName).toBe('kept.pdf');
  });

  it('caps the list so storage cannot grow without bound', () => {
    for (let i = 0; i < 60; i++) recordScan(`doc-${i}.pdf`, clean);
    const history = loadHistory();
    expect(history).toHaveLength(50);
    expect(history[0].fileName).toBe('doc-59.pdf');
  });

  it('clears on request', () => {
    recordScan('doc.pdf', clean);
    expect(clearHistory()).toEqual([]);
    expect(loadHistory()).toEqual([]);
  });

  it('survives corrupt storage rather than breaking the page', () => {
    localStorage.setItem('pdf_promptscanner_history', 'not json at all');
    expect(loadHistory()).toEqual([]);
  });
});

describe('saved reports', () => {
  beforeEach(() => localStorage.clear());
  afterEach(() => vi.restoreAllMocks());

  it('keeps the full report, without the page previews', () => {
    const [entry] = recordScan('doc.pdf', { ...flagged, previewImagesBase64: ['aGVsbG8='], previewPageNumbers: [1],
      previewsSkipped: [2], previewsPastLimit: [3] });

    const report = loadReport(entry.id)!;
    expect(report.visualObfuscationResult).toEqual(flagged.visualObfuscationResult);
    expect(report.verdict).toEqual(flagged.verdict);
    expect(report.previewImagesBase64).toBeUndefined();
    expect(report.previewPageNumbers).toBeUndefined();
    expect(report.previewsSkipped).toBeUndefined();
    expect(report.previewsPastLimit).toBeUndefined();
  });

  it('keeps reports for the 10 newest scans only', () => {
    for (let i = 0; i < 12; i++) recordScan(`doc-${i}.pdf`, flagged);
    const history = loadHistory();

    expect(loadReportIds()).toEqual(new Set(history.slice(0, 10).map((e) => e.id)));
    expect(loadReport(history[10].id)).toBeNull();
    expect(history).toHaveLength(12);
  });

  it('drops the oldest reports, not the newest scan, when storage is full', () => {
    for (let i = 0; i < 3; i++) recordScan(`doc-${i}.pdf`, flagged);
    const setItem = Storage.prototype.setItem;
    // Room for the list and two reports, as a nearly full browser would allow
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (this: Storage, key: string, value: string) {
      if (key === 'pdf_promptscanner_reports' && Object.keys(JSON.parse(value)).length > 2) {
        throw new DOMException('full', 'QuotaExceededError');
      }
      setItem.call(this, key, value);
    });

    const history = recordScan('newest.pdf', flagged);

    expect(loadReportIds()).toEqual(new Set([history[0].id, history[1].id]));
    expect(loadHistory()[0].fileName).toBe('newest.pdf');
  });

  it('clears reports with the history, and undo brings them back', () => {
    const [entry] = recordScan('doc.pdf', flagged);
    const entries = loadHistory();
    const reports = loadReports();

    clearHistory();
    expect(loadReport(entry.id)).toBeNull();

    restoreHistory(entries, reports);
    expect(loadReport(entry.id)?.verdict).toEqual(flagged.verdict);
  });

  it('survives corrupt report storage', () => {
    localStorage.setItem('pdf_promptscanner_reports', '{oops');
    expect(loadReport('anything')).toBeNull();
    expect(loadReportIds()).toEqual(new Set());
  });
});
