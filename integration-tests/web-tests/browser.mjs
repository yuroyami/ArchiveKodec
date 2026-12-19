// Opens browser.html in headless Chromium for one linked test module and reports its tests.
// Usage: node browser.mjs <server root URL> js|wasm <module path under the root>
// Exits nonzero when a test fails, none ran, or the page did not finish within the time limit.
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || "playwright");
const [base, kind, path] = process.argv.slice(2);
// Kotlin/JS's 1,406 tests take about 25 minutes in CI's Chromium.
const timeout = Number(process.env.BROWSER_TEST_TIMEOUT_MS || 50 * 60 * 1000);

const browser = await chromium.launch();
let output = "";
try {
  const page = await browser.newPage();
  page.on("console", (message) => {
    const text = message.text();
    output += text + "\n";
    if (text.startsWith("Failed")) console.log(text);
  });
  page.on("pageerror", (error) => { output += `Page error: ${error}\n`; console.log(`Page error: ${error}`); });
  await page.goto(`${base}/browser.html?${kind}=${encodeURIComponent(`${base}/${path}`)}`);
  const report = (progress) => (progress?.slowest ?? []).map(({ name, ms }) => `  ${ms} ms ${name}`).join("\n");
  try {
    await page.waitForFunction(() => window.result !== undefined, null, { timeout, polling: 1000 });
  } catch (error) {
    const progress = await page.evaluate(() => window.progress).catch(() => undefined);
    console.log(`Timed out after ${timeout / 60000} minutes with ${progress?.done ?? 0} tests done, ` +
      `running ${progress?.running ?? "none"}; slowest so far:\n${report(progress)}`);
    throw error;
  }
  const result = await page.evaluate(() => window.result);
  console.log(`Slowest tests:\n${report(await page.evaluate(() => window.progress))}`);
  const counts = result.error ? { passed: 0, failed: 1, ignored: 0 } : result;
  console.log(`${counts.passed} passed, ${counts.failed} failed, ${counts.ignored} ignored`);
  process.exitCode = counts.failed > 0 || counts.passed === 0 ? 1 : 0;
  if (process.exitCode) console.log(output.slice(-4000));
} finally {
  await browser.close();
}
