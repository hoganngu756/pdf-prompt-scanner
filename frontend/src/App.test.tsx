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
