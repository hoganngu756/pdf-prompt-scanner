import { useState, useEffect, useRef, useMemo } from 'react'
import Header from './components/Header'
import UploadSection from './components/UploadSection'
import ResultsDashboard from './components/ResultsDashboard'
import HistoryTable from './components/HistoryTable'
import RulesManager from './components/RulesManager'
import WelcomeGuide from './components/WelcomeGuide'
import ExamplePdfs from './components/ExamplePdfs'
import { Toaster, toast } from 'react-hot-toast'
import { ArrowLeft } from 'lucide-react'
import { ScanResponse } from './types'
import './index.css'

import { api, ApiError } from './api'
import { tabFromUrl } from './tabs'
import { verdictOf } from './verdict'
import {
  loadHistory, recordScan, clearHistory, restoreHistory, loadReport, loadReports, loadReportIds, HistoryEntry,
} from './scanHistory'

function App() {
  const [file, setFile] = useState<File | null>(null)
  // Off until asked for: it sends the document's text to Google, and a first-time
  // visitor may not read the note before dropping in a sensitive file
  const [useLLM, setUseLLM] = useState(false)
  const [useHeuristics, setUseHeuristics] = useState(true)
  const [results, setResults] = useState<ScanResponse | null>(null)
  const [cancelled, setCancelled] = useState(false)
  const abortRef = useRef<AbortController | null>(null)
  const workRef = useRef<HTMLDivElement>(null)
  const dropZoneRef = useRef<HTMLDivElement>(null)
  const [loading, setLoading] = useState(false)
  const [activeTab, setActiveTab] = useState(tabFromUrl)

  // Follows the URL: a tab link, the back and forward buttons, or an edited address
  useEffect(() => {
    const follow = () => setActiveTab(tabFromUrl())
    window.addEventListener('hashchange', follow)
    return () => window.removeEventListener('hashchange', follow)
  }, [])
  const [history, setHistory] = useState<HistoryEntry[]>(() => loadHistory())
  // Read from the browser's storage, where reports change only when the list does
  // eslint-disable-next-line react-hooks/exhaustive-deps -- history is the signal to read again
  const reportIds = useMemo(() => loadReportIds(), [history])
  /** The history entry on screen, when a saved report was reopened rather than scanned. */
  const [reopened, setReopened] = useState<HistoryEntry | null>(null)

  // Mirrors spring.servlet.multipart.max-file-size on the backend. Checking here
  // saves the user a full upload that the server would only reject at the end.
  const MAX_FILE_BYTES = 10 * 1024 * 1024

  // A scan still running belongs to the previous file. Drop it, so its result
  // can't appear under the new file's name.
  const discardScan = () => {
    abortRef.current?.abort()
    abortRef.current = null
    setLoading(false)
    setCancelled(false)
    setResults(null)
    setReopened(null)
  }

  const backToStart = () => {
    discardScan()
    setFile(null)
    // The button removes itself, which would drop focus to the top of the page
    dropZoneRef.current?.focus()
  }

  const acceptFile = (candidate: File): boolean => {
    const isPdf =
      candidate.type === 'application/pdf' || candidate.name.toLowerCase().endsWith('.pdf')
    if (!isPdf) {
      toast.error(`"${candidate.name}" is not a PDF. Only PDF files can be scanned.`)
      return false
    }
    if (candidate.size > MAX_FILE_BYTES) {
      // Shown where a result would be, not as a toast that fades: the file is
      // fine, it is only too big for the web app, and the command-line tool
      // scans it. The same note the server's own size refusal gets.
      discardScan()
      setFile(null)
      setResults({
        error: `"${candidate.name}" is ${(candidate.size / 1024 / 1024).toFixed(1)} MB. The maximum size is 10 MB.`,
        limitsReached: true,
      })
      return false
    }
    discardScan()
    setFile(candidate)
    return true
  }

  const handleFileChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    if (e.target.files && e.target.files.length > 0) {
      acceptFile(e.target.files[0])
    }
    // Allow re-selecting the same file after a rejection
    e.target.value = ''
  }

  // Takes the file explicitly so callers can scan immediately after selecting one,
  // without waiting for the `file` state update to land.
  const runScan = async (targetFile: File) => {
    abortRef.current?.abort()
    const controller = new AbortController()
    abortRef.current = controller
    setLoading(true)
    setResults(null)
    setCancelled(false)
    setReopened(null)

    try {
      const scanResults = await api.scan(targetFile, useLLM, useHeuristics, controller.signal)
      // Replaced while in flight: whatever is on screen now is not this scan's.
      if (abortRef.current !== controller) return
      setResults(scanResults)
      // Recorded in this browser only; the server keeps nothing.
      setHistory(recordScan(targetFile.name, scanResults))
    } catch (error) {
      if (abortRef.current !== controller) return
      // The user asked for this one; it is not a failure to report as one.
      if ((error as Error)?.name === 'AbortError') {
        setCancelled(true)
        return
      }
      console.error('Error during scan:', error)
      const errorMsg = error instanceof Error ? error.message : 'Failed to connect to the server'
      setResults({ error: errorMsg, limitsReached: error instanceof ApiError && error.limitsReached })
    } finally {
      if (abortRef.current === controller) {
        abortRef.current = null
        setLoading(false)
      }
    }
  }

  const cancelScan = () => abortRef.current?.abort()

  // Clearing is unrecoverable — this is the only copy of these scans. An undo is
  // less interruptive than a confirm dialog and covers the same mistake.
  const handleClearHistory = () => {
    const cleared = history
    const clearedReports = loadReports()
    setHistory(clearHistory())
    toast((t) => (
      <span className="toast-undo">
        Scan history cleared
        <button
          className="btn-secondary"
          onClick={() => { setHistory(restoreHistory(cleared, clearedReports)); toast.dismiss(t.id) }}
        >
          Undo
        </button>
      </span>
    ), { duration: 8000 })
  }

  const openReport = (entry: HistoryEntry) => {
    const report = loadReport(entry.id)
    if (!report) {
      toast.error(`The report for "${entry.fileName}" is no longer saved.`)
      return
    }
    discardScan()
    setFile(null)
    setResults(report)
    setReopened(entry)
    // Switched here too: the URL's change event arrives only after this click
    setActiveTab('scan')
    window.location.hash = '#scan'
  }

  const handleScan = () => {
    if (!file) {
      toast.error('Please select a file first')
      return
    }
    void runScan(file)
  }

  const handleSelectSample = (sampleFile: File) => {
    setFile(sampleFile)
    void runScan(sampleFile)
  }

  // Starting a scan from a sample row leaves the user scrolled past the results
  // area, watching the guide it just unmounted. Bring the progress state to them.
  useEffect(() => {
    if (!loading || !workRef.current) return
    // Already looking at it (the usual desktop case) — don't yank the page.
    const { top } = workRef.current.getBoundingClientRect()
    if (top >= 0 && top <= window.innerHeight) return
    const reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches
    workRef.current.scrollIntoView({ behavior: reduced ? 'auto' : 'smooth', block: 'start' })
  }, [loading])

  // The dashboard can't carry aria-live itself: React mounts the region and its
  // content in the same commit, which assistive tech doesn't reliably detect.
  // This region is always present, and it announces the headline only — routing
  // the whole report through it would read every finding aloud.
  const announcement = (() => {
    if (loading) return 'Scanning document.'
    if (cancelled) return 'Scan cancelled.'
    if (!results) return ''
    if (results.error) return `${results.limitsReached ? 'File not scanned' : 'Scan failed'}. ${results.error}`
    const verdict = verdictOf(results)
    return `${verdict.headline}. ${verdict.summary}`
  })()

  return (
    <div className="app-container">
      <Toaster
        position="top-right"
        toastOptions={{
          style: {
            background: 'var(--surface)',
            color: 'var(--ink)',
            border: '1px solid var(--rule)',
            fontSize: 'var(--t-small)',
            borderRadius: 'var(--r-md)'
          },
          // The library's default icons ship their own saturated green/red, which
          // is chroma we don't control. Only errors get a toast now, and its mark
          // uses verdict red from the palette.
          error: {
            iconTheme: { primary: 'var(--danger)', secondary: 'var(--n-0)' }
          }
        }}
      />
      <Header activeTab={activeTab} />

      <main>
      {activeTab === 'scan' && (
        <>
        <div className="page-header">
          <h2>Audit a PDF before your AI reads it</h2>
          <p>
            Finds hidden instructions, invisible text and jailbreak payloads that a human
            reviewer would never see.
          </p>
        </div>
        <div className="main-content">
          <div className="rail">
            <UploadSection
              file={file}
              onFileSelected={acceptFile}
              handleFileChange={handleFileChange}
              useHeuristics={useHeuristics}
              setUseHeuristics={setUseHeuristics}
              useLLM={useLLM}
              setUseLLM={setUseLLM}
              loading={loading}
              handleScan={handleScan}
              dropZoneRef={dropZoneRef}
            />
          </div>
          <div className="work" ref={workRef}>
            <p className="sr-only" role="status" aria-live="polite">{announcement}</p>
            {results && !loading && (
              <button type="button" className="btn-secondary work-back" onClick={backToStart}>
                <ArrowLeft size={14} />
                Back to start
              </button>
            )}
            {reopened && results && !loading && (
              <p className="reopened-note">
                Reopened from your history: scanned{' '}
                {new Date(reopened.scannedAt).toLocaleString(undefined, {
                  month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit',
                })}. Page previews are not kept.
              </p>
            )}
            <ResultsDashboard
              results={results}
              loading={loading}
              fileName={file?.name ?? reopened?.fileName}
              onRetry={file ? () => void runScan(file) : undefined}
              onCancel={cancelScan}
            />
            {/* Keep the guide visible until a *successful* scan replaces it, so an
                error doesn't strand the user with no examples to retry from. */}
            {!loading && (!results || !!results.error) && (
              <>
                <ExamplePdfs onSelectSample={handleSelectSample} />
                <WelcomeGuide />
              </>
            )}
          </div>
        </div>
        </>
      )}

      {activeTab === 'history' && (
        <HistoryTable history={history} onClear={handleClearHistory} reportIds={reportIds} onOpen={openReport} />
      )}

      {activeTab === 'rules' && (
        <RulesManager />
      )}
      </main>
    </div>
  )
}

export default App
