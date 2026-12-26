# Development guide

## Project layout

| Folder | |
|---|---|
| `backend/core` | The scanning engine: Java 21, PDFBox, Tesseract |
| `backend/server` | The web API: Spring Boot 4, on Render (Docker) |
| `backend/cli` | The command-line tool |
| `frontend` | The web app: React, TypeScript and Vite, on Vercel |
| `benchmark` | Test PDFs and [accuracy measurements](../benchmark/README.md) |

## Run it locally

Start the backend on `http://localhost:8080`. It needs a Java 21 JDK, and Tesseract to read text in images:

```bash
cd backend
export TRUSTED_PROXY_COUNT=0
./mvnw -pl server -am spring-boot:run
```

On Apple Silicon, add `-Dspring-boot.run.jvmArguments="-Djna.library.path=/opt/homebrew/lib"` so that it finds Tesseract.

In another terminal, start the frontend on `http://localhost:5173`, then click any sample PDF to try it:

```bash
cd frontend
npm install
npm run dev
```

AI analysis needs a Gemini API key. Set `GEMINI_API_KEY`, or put `gemini.api.key=...` in `backend/application-secrets.properties`, which is gitignored and never packaged.

## Test it

```bash
(cd backend && ./mvnw test)
(cd frontend && npm test && npm run lint)
```

On every pull request and push to `main`, CI runs both test suites, a lint and type check, a production build, checks of the built command-line tool and Docker image, and the benchmark. The benchmark fails if fewer injections are caught or more clean files are flagged.

## Configuration

| Variable | Default | Purpose |
|---|---|---|
| `GEMINI_API_KEY` | none | Turns on AI analysis |
| `GEMINI_MODEL` | `gemini-3.5-flash-lite` | Model for AI analysis |
| `AI_DAILY_LIMIT` | `500` | AI analyses per day for the whole server; keep it below the key's daily quota |
| `AI_PER_CLIENT_DAILY_LIMIT` | `20` | AI analyses per day for each IP |
| `AI_MAX_CONCURRENT` | `4` | AI analyses running at once; a scan past that goes without one |
| `APP_SCAN_MAXCONCURRENT` | `2` | Scans processed at once |
| `APP_SCAN_MAXWAIT` | `30s` | How long a queued scan waits before a "busy" reply |
| `APP_SCAN_PRACTICE` | `false` | Scan a small built-in PDF at startup, so the first real scan isn't slow. Startup takes longer, so leave it off if the server sleeps when idle |
| `TRUSTED_PROXY_COUNT` | `1` | Proxies in front of the server; `0` locally |
| `ALLOWED_ORIGINS` | localhost and the Vercel URL | Sites allowed to call the API |
| `VITE_API_BASE_URL` | `http://localhost:8080/api` | Frontend's pointer to the backend. On Vercel, also put its address in `connect-src` in `frontend/vercel.json`, or browsers will block it |

Set a daily AI limit to `0` to turn it off. Once a limit is reached, scans still run without AI analysis and come back Inconclusive. The limits renew at midnight Pacific time, with Google's quota.

## Server limits

- Each IP can run 10 scans per minute.
- Files can be up to 10 MB and 50 pages. Password-protected PDFs are rejected.
- A file still being read after 60 seconds comes back with what was found by then, marked as not fully examined.
