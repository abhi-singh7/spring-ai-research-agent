#!/usr/bin/env node
/**
 * Karma test runner (openspec/changes/post-review-hardening C8, shipping the
 * add-ui-tests residue).
 *
 * Wraps `ng test` headless: no watch, single run, Chrome headless from
 * CHROME_BIN or the usual system locations. Exits non-zero on any failure so
 * CI can gate on it.
 *
 * Usage: npm run test [-- <extra ng args>]
 */
import { spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';

const chromeCandidates = [
  process.env.CHROME_BIN,
  '/usr/bin/google-chrome',
  '/usr/bin/google-chrome-stable',
  '/usr/bin/chromium-browser',
  '/usr/bin/chromium',
  '/snap/bin/chromium'
].filter(Boolean);

const chrome = chromeCandidates.find(p => existsSync(p));
if (!chrome) {
  console.error('angular-run-tests: no Chrome/Chromium found — set CHROME_BIN or install chromium');
  process.exit(2);
}

const args = [
  'test',
  '--watch=false',
  '--browsers=ChromeHeadless',
  '--code-coverage=false',
  ...process.argv.slice(2)
];

const result = spawnSync('npx', ['ng', ...args], {
  stdio: 'inherit',
  env: { ...process.env, CHROME_BIN: chrome }
});

process.exit(result.status ?? 1);