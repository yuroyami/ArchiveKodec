// Opens browser.html in headless Chromium for one linked test module and reports its tests.
// Usage: node browser.mjs <server root URL> js|wasm <module path under the root>
// Exits nonzero when a test fails, none ran, or the page did not finish within the time limit.
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || "playwright");
const [base, kind, path] = process.argv.slice(2);
const timeout = Number(process.env.BROWSER_TEST_TIMEOUT_MS || 30 * 60 * 1000);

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
  await page.waitForFunction(() => window.result !== undefined, null, { timeout, polling: 1000 });
  const result = await page.evaluate(() => window.result);
  const counts = result.error ? { passed: 0, failed: 1, ignored: 0 } : result;
  console.log(`${counts.passed} passed, ${counts.failed} failed, ${counts.ignored} ignored`);
  process.exitCode = counts.failed > 0 || counts.passed === 0 ? 1 : 0;
  if (process.exitCode) console.log(output.slice(-4000));
} finally {
  await browser.close();
}
