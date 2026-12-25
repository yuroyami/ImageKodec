// Runs a Kotlin test program in headless Chrome, for the modules that draw with Skiko, whose WebAssembly
// build loads in a browser only (#240). It prints what the page logs and exits with 1 when a test fails, or
// when fewer tests than <least> ran: a page that is slow between two suites ends early.
//
//   node tools/browser_tests.mjs <program folder> <program.mjs> <least> <folder with skiko.mjs> [mocha.js]
//
// Kotlin/JS tests need mocha's browser build, the last argument. Kotlin/Wasm tests bring their own runner,
// which logs TeamCity messages. The Kotlin Toolchain runs no JS tests, and only the wasmJs ones in Chrome.
import { spawn } from "node:child_process";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { extname, join } from "node:path";

const [folder, program, least, skiko, mocha] = process.argv.slice(2);
if (!skiko || !(Number(least) >= 1)) {
  console.error("usage: browser_tests.mjs <program folder> <program.mjs> <least> <folder with skiko.mjs> [mocha.js]");
  process.exit(2);
}
const LIMIT_MILLIS = 180_000;

// The Wasm runner gives no result to wait for, so its suites are counted: a second in which none is
// open means that all of them have ended.
const page = `<!doctype html><script>
  const send = (path, text) => fetch(path, { method: "POST", body: text, keepalive: true });
  let last = Promise.resolve(), open = 0, tests = 0, failures = 0;
  const log = text => { last = last.then(() => send("/log", text)); };
  const finish = () => last.then(() => send("/done", JSON.stringify({ tests, failures })));
  const fail = error => { failures++; log("error: " + (error?.stack ?? error)); finish(); };
  addEventListener("error", e => fail(e.error ?? e.message));
  addEventListener("unhandledrejection", e => fail(e.reason));
  for (const name of ["log", "info", "warn", "error"]) console[name] = (...parts) => {
    const text = parts.join(" ");
    log(text);
    for (const line of text.split("\\n")) {
      if (line.startsWith("##teamcity[testSuiteStarted")) open++;
      if (line.startsWith("##teamcity[testFinished")) tests++;
      if (line.startsWith("##teamcity[testFailed")) failures++;
      if (line.startsWith("##teamcity[testSuiteFinished") && --open === 0) setTimeout(() => open === 0 && finish(), 1000);
    }
  };
</script>
${mocha ? '<div id="mocha"></div><script src="/mocha.js"></script><script>mocha.setup({ ui: "bdd", reporter: function () {}, timeout: 60000 });</script>' : ""}
<script type="module">
  try {
    await (await import("/skiko.mjs")).awaitSkiko;
    ${mocha ? 'await import("/js-skiko-reexport-symbols.mjs"); // Kotlin/JS calls Skiko through globals.' : ""}
    const program = await import("/${program}");
    ${mocha
      ? 'mocha.run().on("pass", t => { tests++; log("passed: " + t.fullTitle()); }).on("fail", (t, e) => { tests++; failures++; log("failed: " + t.fullTitle() + "\\n" + e.stack); }).on("end", finish);'
      : "program.startUnitTests();"}
  } catch (e) { fail(e); }
</script>`;

const types = { ".mjs": "text/javascript", ".js": "text/javascript", ".wasm": "application/wasm", ".html": "text/html" };
const profile = await mkdtemp(join(tmpdir(), "browser-tests-"));
let chrome;
const result = await new Promise(resolve => {
  const timer = setTimeout(() => resolve({ problem: `no result after ${LIMIT_MILLIS} ms` }), LIMIT_MILLIS);
  const server = createServer(async (request, response) => {
    const path = decodeURIComponent(new URL(request.url, "http://localhost").pathname);
    if (request.method === "POST") {
      let body = "";
      for await (const part of request) body += part;
      response.end();
      if (path === "/log") console.log(body);
      if (path === "/done") { clearTimeout(timer); resolve(JSON.parse(body)); }
      return;
    }
    try {
      const file = path === "/tests.html" ? page
        : path === "/mocha.js" ? await readFile(mocha)
        : path.startsWith("/skiko.") || path.startsWith("/js-skiko-") ? await readFile(join(skiko, path))
        // Kotlin/JS puts each library in folders of its own and imports Skiko beside its bindings.
        // One module at one address keeps the page to one instance of Skiko.
        : path.endsWith("/skiko.mjs") ? 'export * from "/skiko.mjs";'
        : await readFile(join(folder, path));
      response.writeHead(200, { "Content-Type": types[extname(path)] ?? "application/octet-stream" }).end(file);
    } catch {
      response.writeHead(404).end();
    }
  });
  server.listen(0, "127.0.0.1", () => {
    const url = `http://127.0.0.1:${server.address().port}/tests.html`;
    // The page is this repository's own, and a runner in a container has no user namespace for Chrome's sandbox.
    chrome = spawn(process.env.CHROME ?? "google-chrome", ["--headless=new", "--no-sandbox", "--no-first-run", `--user-data-dir=${profile}`, url], { stdio: "ignore" });
    chrome.on("error", e => resolve({ problem: `cannot start Chrome: ${e.message}` }));
    chrome.on("exit", code => resolve({ problem: `Chrome exited with ${code}` }));
  });
});
chrome?.kill();
await rm(profile, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 }).catch(() => {});
const problem = result.problem ?? (result.failures > 0 ? `${result.failures} failed` : result.tests < Number(least) ? `${result.tests} tests ran, not ${least} or more` : null);
console.log(problem ? `::error::${program}: ${problem}` : `${program}: ${result.tests} tests passed`);
process.exit(problem ? 1 : 0);
