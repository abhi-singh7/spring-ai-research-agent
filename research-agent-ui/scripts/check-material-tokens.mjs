#!/usr/bin/env node
/**
 * Material token-name gate (openspec/changes/post-review-hardening C1).
 *
 * Collects every `--mdc-*` / `--mat-*` custom-property name used in `src/**\/*.ts`
 * (component styles) and `src/styles.scss`, and resolves each against the set of
 * token names that actually appear in `node_modules/@angular/material/fesm2022/**`
 * (component CSS reads its configuration through `var(--…)` — including fallbacks —
 * so a name Material knows always appears somewhere in its published files).
 *
 * A name used in app code that appears in no Material release is a silent no-op —
 * the audit that seeded this gate found three of them. This script fails the build
 * (it runs in CI — .github/workflows/ci.yml) so phantom tokens cannot come back.
 *
 * Usage: node scripts/check-material-tokens.mjs   (from research-agent-ui/)
 */
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, relative } from 'node:path';

const root = process.cwd();
const tokenRe = /--(?:mdc|mat)-[a-z0-9]+(?:-[a-z0-9]+)*/g;

// ---- 1. The vocabulary: every token name Material's published code mentions ----
const matDir = join(root, 'node_modules', '@angular', 'material');
let knownCount = 0;
const known = new Set();
try {
  // Vocabulary = every token name Material actually ships: component runtime CSS (fesm2022
  // *.mjs), theming sources (*.scss — some tokens are emitted via interpolation there, e.g.
  // elevation-shadow-level-#{$z}, which is why the prebuilt *.css below matter too) and the
  // fully-literal prebuilt-themes/*.css.
  (function scan(dir) {
    for (const entry of readdirSync(dir)) {
      const p = join(dir, entry);
      if (statSync(p).isDirectory()) {
        if (entry === 'esm2020' || entry === 'es2020') continue; // duplicate of fesm2022 sources
        scan(p);
      } else if (/\.(mjs|css|scss)$/.test(entry)) {
        const text = readFileSync(p, 'utf8');
        for (const m of text.matchAll(tokenRe)) known.add(m[0]);
      }
    }
  })(matDir);
  knownCount = known.size;
} catch {
  console.error(`check-material-tokens: ${relative(root, matDir)} not found — run npm install first`);
  process.exit(2);
}

// ---- 2. The claims: token names used in app sources ----
const files = [];
(function walk(dir) {
  for (const entry of readdirSync(dir)) {
    const p = join(dir, entry);
    if (statSync(p).isDirectory()) walk(p);
    else if (/\.(ts|scss)$/.test(entry)) files.push(p);
  }
})(join(root, 'src'));

let failures = 0;
for (const file of files) {
  const lines = readFileSync(file, 'utf8').split('\n');
  lines.forEach((line, i) => {
    for (const m of line.matchAll(tokenRe)) {
      if (!known.has(m[0])) {
        failures++;
        console.error(`${relative(root, file)}:${i + 1}: unknown Material token ${m[0]}`);
      }
    }
  });
}

if (failures > 0) {
  console.error(`\n${failures} unknown Material token(s). Token names must exist in @angular/material — a made-up name is a silent no-op.`);
  process.exit(1);
}
console.log(`check-material-tokens: all Material token names in ${files.length} source files resolve against @angular/material (${knownCount} known names)`);