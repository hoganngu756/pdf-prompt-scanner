import { Trash2 } from 'lucide-react';
import { HistoryEntry, MAX_REPORTS } from '../scanHistory';

interface HistoryTableProps {
  history: HistoryEntry[];
  onClear: () => void;
  /** Entries whose full report was kept, so they can be reopened. */
  reportIds: Set<string>;
  onOpen: (entry: HistoryEntry) => void;
}

export default function HistoryTable({ history, onClear, reportIds, onOpen }: HistoryTableProps) {
  return (
    <>
      <div className="page-header">
        <h2>Scan history</h2>
        <p>
          Documents you have scanned in this browser. This history is not shared, and
          the server keeps no record of any scan.
        </p>
        <p>
          The last {MAX_REPORTS} reports can be reopened. They include text quoted from
          the documents, and stay in this browser until you clear the history.
        </p>
      </div>

      {history.length === 0 ? (
        <div className="empty-state">
          <strong>No scans yet</strong>
          <span>Results appear here once you have scanned a document.</span>
        </div>
      ) : (
        <>
          <div className="section-head is-flush">
            <h3 className="eyebrow">This browser</h3>
            <button className="btn-secondary" onClick={onClear}>
              <Trash2 size={13} /> Clear history
            </button>
          </div>
          <div className="table-wrap" tabIndex={0} role="region" aria-label="Scan history">
            <table>
              <thead>
                <tr>
                  <th>Scanned</th>
                  <th>Document</th>
                  <th>Verdict</th>
                  <th>Findings</th>
                </tr>
              </thead>
              <tbody>
                {history.map((entry) => (
                  <tr key={entry.id}>
                    <td className="cell-nowrap">
                      {new Date(entry.scannedAt).toLocaleString(undefined, {
                        month: 'short', day: '2-digit', hour: '2-digit', minute: '2-digit',
                      })}
                    </td>
                    <td className="cell-filename">
                      {reportIds.has(entry.id) ? (
                        <button
                          type="button"
                          className="link-btn"
                          aria-label={`Open the report for ${entry.fileName}`}
                          onClick={() => onOpen(entry)}
                        >
                          {entry.fileName}
                        </button>
                      ) : entry.fileName}
                    </td>
                    <td>
                      <span className={`status is-sentence is-${entry.state}`}>{entry.headline}</span>
                    </td>
                    <td className="cell-details">
                      {entry.findings.length > 0 ? entry.findings.join('\n') : '—'}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      )}
    </>
  );
}
