import { defineConfig } from '@playwright/test';

// Runs against the live dev stack: backend :8095 and web :5173 (see crm-deployment/scripts).
// Chromium is installed in ./browsers  ->  set PLAYWRIGHT_BROWSERS_PATH=<this folder>\browsers
export default defineConfig({
  testDir: '.', testMatch: '*.spec.ts', timeout: 90_000, retries: 0, workers: 1,
  use: { baseURL: process.env.CRM_WEB ?? 'http://localhost:5173', headless: true, screenshot: 'only-on-failure', trace: 'off' },
  outputDir: './results',
});
