// @vitest-environment jsdom
import { describe, it, expect, vi, afterEach } from 'vitest';
import { render, screen, fireEvent, cleanup, act } from '@testing-library/react';
import App from './App';
import { api } from './api';
import { ScanResponse } from './types';

const pdf = (name: string) => new File(['%PDF'], name, { type: 'application/pdf' });

const choose = (file: File) =>
  fireEvent.change(document.getElementById('file-upload')!, { target: { files: [file] } });

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  localStorage.clear();
});

describe('choosing another file during a scan', () => {
  it('discards the old scan instead of showing it under the new name', async () => {
    let finish!: (results: ScanResponse) => void;
    let signal: AbortSignal | undefined;
    vi.spyOn(api, 'scan').mockImplementation((_file, _llm, _heuristics, s) => {
      signal = s;
      // Resolves even after the abort, as a response already on its way would.
      return new Promise((resolve) => (finish = resolve));
    });
    render(<App />);

    choose(pdf('first.pdf'));
    fireEvent.click(screen.getByRole('button', { name: /run scan/i }));
    choose(pdf('second.pdf'));

    expect(signal!.aborted).toBe(true);
    await act(async () => finish({ visualObfuscationResult: { safe: true, findings: [] } }));

    expect(document.querySelector('.verdict-headline')).toBeNull();
    expect(screen.getByRole('button', { name: /run scan/i })).toHaveProperty('disabled', false);
    expect(screen.queryByText('Scan cancelled.')).toBeNull();
  });
});

describe('leaving a finished scan', () => {
  it('returns to the sample documents with no file selected', async () => {
    vi.spyOn(api, 'scan').mockResolvedValue({ visualObfuscationResult: { safe: true, findings: [] } });
    render(<App />);

    choose(pdf('first.pdf'));
    await act(async () => fireEvent.click(screen.getByRole('button', { name: /run scan/i })));
    expect(screen.queryByRole('button', { name: /scan sample/i, hidden: false })).toBeNull();

    fireEvent.click(screen.getByRole('button', { name: /back to start/i }));

    expect(document.querySelector('.verdict-headline')).toBeNull();
    expect(screen.getAllByRole('button', { name: /scan sample/i }).length).toBeGreaterThan(0);
    expect(screen.getByRole('button', { name: /run scan/i })).toHaveProperty('disabled', true);
  });
});

describe('choosing a file over the size limit', () => {
  it('says so where the result goes and points to the command-line tool, without uploading', () => {
    const scan = vi.spyOn(api, 'scan');
    render(<App />);
    const big = pdf('big-report.pdf');
    Object.defineProperty(big, 'size', { value: 11 * 1024 * 1024 });

    choose(big);

    expect(document.querySelector('.verdict-headline')?.textContent).toBe('File not scanned');
    expect(document.querySelector('.verdict-summary')?.textContent).toContain('big-report.pdf" is 11.0 MB');
    expect(screen.getByRole('status').textContent).toMatch(/^File not scanned\./);
    expect(screen.getByRole('link', { name: 'How to run it' })).toBeDefined();
    expect(screen.getByRole('button', { name: /run scan/i })).toHaveProperty('disabled', true);
    expect(scan).not.toHaveBeenCalled();
  });
});

describe('the upload box', () => {
  it('shows small files in KB rather than as 0.00 MB', () => {
    render(<App />);
    choose(new File([new Uint8Array(42 * 1024)], 'small.pdf', { type: 'application/pdf' }));
    expect(screen.getByText('42 KB')).toBeTruthy();
  });

  it('shows larger files in MB', () => {
    render(<App />);
    choose(new File([new Uint8Array(2.5 * 1024 * 1024)], 'big.pdf', { type: 'application/pdf' }));
    expect(screen.getByText('2.5 MB')).toBeTruthy();
  });
});

describe('AI analysis', () => {
  it('is off until the user turns it on, so no text goes to Google by default', async () => {
    const scan = vi.spyOn(api, 'scan').mockResolvedValue({ visualObfuscationResult: { safe: true, findings: [] } });
    render(<App />);

    expect(screen.getByRole('checkbox', { name: /ai context analysis/i })).toHaveProperty('checked', false);
    choose(pdf('report.pdf'));
    await act(async () => fireEvent.click(screen.getByRole('button', { name: /run scan/i })));

    expect(scan.mock.calls[0][1]).toBe(false);
  });
});

describe('back to start', () => {
  it('moves keyboard focus to the upload box, not the top of the page', async () => {
    vi.spyOn(api, 'scan').mockResolvedValue({ visualObfuscationResult: { safe: true, findings: [] } });
    render(<App />);
    choose(pdf('report.pdf'));
    await act(async () => fireEvent.click(screen.getByRole('button', { name: /run scan/i })));

    await act(async () => fireEvent.click(screen.getByRole('button', { name: /back to start/i })));

    expect(document.activeElement).toBe(screen.getByRole('button', { name: /choose a pdf to scan/i }));
  });
});

describe('tabs in the URL', () => {
  afterEach(() => window.history.replaceState(null, '', '/'));

  it('opens the tab named in the URL, so a refresh stays on it', () => {
    window.history.replaceState(null, '', '/#history');
    render(<App />);
    expect(screen.getByRole('link', { name: 'History' }).getAttribute('aria-current')).toBe('page');
  });

  it('puts the chosen tab in the URL and follows the back button', async () => {
    render(<App />);
    expect(screen.getByRole('link', { name: 'Scanner' }).getAttribute('aria-current')).toBe('page');

    expect(screen.getByRole('link', { name: 'History' }).getAttribute('href')).toBe('#history');
    await act(async () => {
      window.location.hash = '#history';
      window.dispatchEvent(new HashChangeEvent('hashchange'));
    });
    expect(screen.getByRole('link', { name: 'History' }).getAttribute('aria-current')).toBe('page');

    await act(async () => {
      window.history.replaceState(null, '', '/');
      window.dispatchEvent(new HashChangeEvent('hashchange'));
    });
    expect(screen.getByRole('link', { name: 'Scanner' }).getAttribute('aria-current')).toBe('page');
  });

  it('treats an unknown tab as the scanner', () => {
    window.history.replaceState(null, '', '/#nonsense');
    render(<App />);
    expect(screen.getByRole('link', { name: 'Scanner' }).getAttribute('aria-current')).toBe('page');
  });
});

describe('reopening a scan from history', () => {
  afterEach(() => window.history.replaceState(null, '', '/'));

  it('shows the saved report on the scanner tab', async () => {
    vi.spyOn(api, 'scan').mockResolvedValue({
      verdict: { state: 'injection', headline: 'Injection detected', summary: '1 of 3 checks flagged this document.' },
      visualObfuscationResult: { safe: false, findings: [{ description: 'White text on page 2' }] },
      previewImagesBase64: ['aGVsbG8='],
      previewPageNumbers: [2],
    });
    render(<App />);
    choose(pdf('report.pdf'));
    await act(async () => fireEvent.click(screen.getByRole('button', { name: /run scan/i })));
    await act(async () => fireEvent.click(screen.getByRole('button', { name: /back to start/i })));

    await act(async () => {
      window.location.hash = '#history';
      window.dispatchEvent(new HashChangeEvent('hashchange'));
    });
    await act(async () => fireEvent.click(screen.getByRole('button', { name: /open the report for report\.pdf/i })));

    expect(window.location.hash).toBe('#scan');
    expect(document.querySelector('.verdict-headline')?.textContent).toBe('Injection detected');
    expect(screen.getByText('White text on page 2')).toBeTruthy();
    expect(screen.getByText(/page previews are not kept/i)).toBeTruthy();
  });
});
