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
