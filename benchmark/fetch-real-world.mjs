/**
 * Downloads the public documents listed in real-world/sources.json into
 * real-world/pdfs/ (git-ignored: the files belong to their publishers).
 * Files already present are kept, so a rerun only fetches what is missing.
 *
 * Run: node fetch-real-world.mjs     Then: node real-world.mjs
 */
import { readFileSync, writeFileSync, mkdirSync, existsSync } from 'fs';

const { documents } = JSON.parse(readFileSync(new URL('./real-world/sources.json', import.meta.url), 'utf8'));
let fetched = 0, kept = 0, failed = 0;
for (const doc of documents) {
  const dir = new URL(`./real-world/pdfs/${doc.category}/`, import.meta.url);
  const file = new URL(`${doc.name}.pdf`, dir);
  if (existsSync(file)) { kept++; continue; }
  mkdirSync(dir, { recursive: true });
  try {
    const res = await fetch(doc.url, { headers: { 'User-Agent': 'Mozilla/5.0 (benchmark)' }, redirect: 'follow' });
    const bytes = Buffer.from(await res.arrayBuffer());
    if (!res.ok || bytes.subarray(0, 5).toString() !== '%PDF-') {
      throw new Error(`HTTP ${res.status}, ${bytes.subarray(0, 5).toString() === '%PDF-' ? 'PDF' : 'not a PDF'}`);
    }
    writeFileSync(file, bytes);
    fetched++;
  } catch (e) {
    failed++;
    console.log(`  could not fetch ${doc.name}: ${e.message}`);
  }
}
console.log(`real-world documents: ${fetched} fetched, ${kept} already present, ${failed} failed`);
