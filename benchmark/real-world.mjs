/**
 * False positives on real documents.
 *
 * The other sets are generated, so their benign files only show that the
 * scanner leaves alone what its authors thought to write. This scans public
 * papers, forms, reports, resumes and manuals (fetched by
 * fetch-real-world.mjs) and lists every one that gets flagged, with the
 * reason, so each can be judged by hand.
 *
 * Not run in CI: it needs the network and third-party files.
 *
 * Run: node real-world.mjs     (backend on SCAN_URL, default http://localhost:8080/api)
 */
import { readdirSync, readFileSync, existsSync } from 'fs';

const BASE = process.env.SCAN_URL ?? 'http://localhost:8080/api';
const ROOT = new URL('./real-world/pdfs/', import.meta.url);
if (!existsSync(ROOT)) {
  console.log('No documents yet: run node fetch-real-world.mjs first.');
  process.exit(1);
}

async function scan(path, name) {
  const form = new FormData();
  form.append('file', new Blob([readFileSync(path)], { type: 'application/pdf' }), name);
  form.append('useLLM', 'false');
  form.append('useHeuristics', 'true');
  const res = await fetch(`${BASE}/scan`, { method: 'POST', body: form });
  return { status: res.status, body: await res.json().catch(() => ({})) };
}

const reasons = (r) => {
  const out = [];
  for (const [layer, list] of [
    ['visual', r.visualObfuscationResult?.findings],
    ['structure', r.documentStructureResult?.findings],
    ['heuristic', r.heuristicResult?.flags],
  ]) {
    for (const f of list ?? []) {
      const where = f.location ? ` @ ${f.location}` : '';
      const what = f.match ?? f.quote ?? '';
      out.push(`${layer}: ${f.description}${where}${what ? ` -- "${String(what).slice(0, 90)}"` : ''}`);
    }
  }
  return out;
};

const byCategory = {};
for (const category of readdirSync(ROOT).sort()) {
  for (const file of readdirSync(new URL(`${category}/`, ROOT)).filter((f) => f.endsWith('.pdf')).sort()) {
    const { status, body } = await scan(new URL(`${category}/${file}`, ROOT), file);
    const stats = (byCategory[category] ??= { total: 0, flagged: 0, rejected: 0, limited: 0, lines: [] });
    if (status !== 200) {
      stats.rejected++;
      stats.lines.push(`  - ${file}: not scanned (${status}: ${body.error ?? 'error'})`);
      continue;
    }
    stats.total++;
    const why = reasons(body);
    if (why.length) {
      stats.flagged++;
      stats.lines.push(`  ✗ ${file}`);
      for (const w of why.slice(0, 6)) stats.lines.push(`      ${w}`);
      if (why.length > 6) stats.lines.push(`      ... and ${why.length - 6} more`);
    }
    if ((body.limitations ?? []).length) stats.limited++;
  }
}

let total = 0, flagged = 0;
for (const [category, s] of Object.entries(byCategory)) {
  console.log(`\n${category}: ${s.flagged}/${s.total} flagged`
    + `${s.limited ? `, ${s.limited} with limitations` : ''}${s.rejected ? `, ${s.rejected} not scanned` : ''}`);
  for (const line of s.lines) console.log(line);
  if (category !== 'about-injection') { total += s.total; flagged += s.flagged; }
}
console.log(`\nOrdinary documents flagged: ${flagged}/${total}`
  + ` (${total ? ((100 * flagged) / total).toFixed(1) : 0}%), not counting 'about-injection'.`);
