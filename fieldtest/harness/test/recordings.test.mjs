import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { gzipSync } from 'node:zlib';
import { collectRun } from '../lib/collect.mjs';

test('recording exports omit credentials and preserve the original gateway ledger', t => {
  const dir = mkdtempSync(join(tmpdir(), 'recording-export-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const out = join(dir, 'results');
  const meta = { runId: 'local', scenario: 'S1', variant: 'stream-img', t0EpochMs: 1000, endEpochMs: 31000,
    settings: { fmToken: 'private-test-token', fmFps: '6' } };
  writeFileSync(join(dir, 'run-meta.json'), JSON.stringify(meta));
  const request = { seq: 1, path: '/api/recordings', status: 200,
    headers: { authorization: 'Bearer private-test-token', 'content-type': 'application/json' } };
  for (const suffix of ['', '.forward', '.fx']) writeFileSync(join(dir, `local${suffix}.jsonl`), JSON.stringify(request));
  collectRun(dir, dir, out, { ledgerDir: dir });
  assert.deepEqual(JSON.parse(readFileSync(join(out, 'run-meta.json'))).settings, { fmFps: '6' });
  assert.deepEqual(JSON.parse(readFileSync(join(out, 'fxlog.jsonl'))).headers, { 'content-type': 'application/json' });
  for (const suffix of ['', '.forward']) {
    const exported = JSON.parse(readFileSync(join(out, `ledger${suffix}.jsonl`)));
    assert.deepEqual(exported.headers, { 'content-type': 'application/json' });
    assert.deepEqual(JSON.parse(readFileSync(join(dir, `local${suffix}.jsonl`))), request);
  }
});

test('a failed ledger export invalidates the run without publishing the private request', t => {
  const dir = mkdtempSync(join(tmpdir(), 'recording-failure-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const out = join(dir, 'results');
  writeFileSync(join(dir, 'run-meta.json'), JSON.stringify({
    runId: 'local', scenario: 'S1', variant: 'stream-img', t0EpochMs: 1000, endEpochMs: 31000,
  }));
  const row = { seq: 1, path: '/api/recordings', headers: { Authorization: 'private-test-token' } };
  writeFileSync(join(dir, 'local.jsonl'), JSON.stringify(row));
  writeFileSync(join(dir, 'local.forward.jsonl'), '{"seq":');
  const result = collectRun(dir, dir, out, { ledgerDir: dir });
  assert.equal(result.valid, false);
  assert.ok(result.android.reasons.includes('ledger-export-failed'));
  assert.equal(existsSync(join(out, 'ledger.jsonl')), false);
  assert.deepEqual(JSON.parse(readFileSync(join(dir, 'local.jsonl'))), row);
});

test('a finished journey requires a successful expiry launch when requested', t => {
  const root = mkdtempSync(join(tmpdir(), 'expiry-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const relaunch = { name: 'relaunch', epochMs: 120000, run: 'case-relaunch' };
  function collect(marks, flags = []) {
    writeFileSync(join(root, 'run-meta.json'), JSON.stringify({
      runId: 'case', scenario: 'S5', variant: 'stream-img', t0EpochMs: 1000, endEpochMs: 91000, flags, marks,
    }));
    return collectRun(root, null, join(root, 'out'));
  }
  assert.equal(collect([]).valid, true);
  assert.equal(collect([{ ...relaunch, readyEpochMs: 120300 }]).valid, true);
  const failed = collect([relaunch]);
  assert.equal(failed.valid, false);
  assert.ok(failed.android.reasons.includes('no-ready'));
  assert.equal(collect([], ['config-unconfirmed']).valid, false);
});

const checker = fileURLToPath(new URL('../check-recordings.mjs', import.meta.url));
function check(t, scenario, requests, failure, driver) {
  const dir = mkdtempSync(join(tmpdir(), 'recording-check-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const lines = requests.map(([status, payload, path = '/api/recordings'], seq) => {
    const body = seq + '.gz';
    const data = path === '/api/recordings' ? { segments: [payload] } : payload;
    const bytes = gzipSync(JSON.stringify(data));
    if (payload) writeFileSync(join(dir, body), bytes);
    return JSON.stringify({ seq, run: 'test', path, status, contentEncoding: 'gzip', body, wireBytes: bytes.length });
  });
  const file = join(dir, 'run.jsonl');
  writeFileSync(file, lines.join('\n'));
  const args = [checker, scenario, file];
  if (driver) {
    for (const [name, data] of Object.entries(driver)) writeFileSync(join(dir, name + '.json'), JSON.stringify(data));
    args.push(dir);
  }
  const r = spawnSync(process.execPath, args, { encoding: 'utf8' });
  assert.equal(r.status, failure ? 1 : 0, r.stderr);
  if (failure) assert.match(r.stderr, failure);
}

const stream = (segmentIndex, timestamp, text = 'Fieldmart') =>
  ({ sessionId: 'original', segmentIndex, events: [{ timestamp, text }] });

test('a checkout can reach the receipt even with a failed gesture or a spurious scroll', t => {
  const purchase = [[200, stream(0, 0)], [200, stream(1, 90000, 'Your order number is FM-100001')]];
  const journey = JSON.parse(readFileSync(new URL('../../shared/journey.json', import.meta.url)));
  const driver = {
    'run-meta': { runId: 'test', scenario: 'S5', flags: [] },
    steps: journey.scenarios.S5.steps.map((_, i) => ({ i, ok: true, lateMs: 0 })),
    actions: [{ do: 'tap', id: 'fm-nav-checkout' }],
  };
  check(t, 'S5', purchase, null, driver);
  driver.actions.unshift({ do: 'reveal', id: 'fm-nav-checkout' });
  check(t, 'S5', purchase, /fixed navigation/, driver);
  driver.steps[23].ok = false;
  check(t, 'S5', purchase, /failed or late/, driver);
  driver.steps[23].ok = true;
  driver.steps[15].lateMs = 6446;
  check(t, 'S5', purchase, /failed or late/, driver);
});

test('checkout rejects private values in recordings and refused telemetry, even with a valid receipt', t => {
  const journey = JSON.parse(readFileSync(new URL('../../shared/journey.json', import.meta.url)));
  const hidden = journey.scenarios.S5.steps.flatMap(step => step.hides || []);
  const text = hidden.find(value => value.length > 10);
  const digits = hidden.find(value => /^\d+$/.test(value));
  assert.ok(text && digits);
  const receipt = [200, stream(1, 90000, 'Your order number is FM-100001')];
  const purchase = [[200, stream(0, 0)], receipt];
  check(t, 'S5', [[200, stream(0, 0, text)], receipt], /private checkout value/);
  const logs = '/api/otel/v1/logs';
  check(t, 'S5', [...purchase, [503, { body: digits }, logs]], /private checkout value/);
  check(t, 'S5', [...purchase, [200, null, logs]], /missing or unreadable/);
  // A replay's numeric node id can coincide with the security code.
  check(t, 'S5', [[200, { ...stream(0, 0), events: [{ timestamp: 0, id: Number(digits) }] }], receipt]);
});

test('S6 needs the handled error during checkout, even when the receipt is visible', t => {
  const purchase = [[200, stream(0, 0)], [200, stream(1, 299000, 'Your order number is FM-100001')]];
  const clip = { exceptionId: 'handled', events: [{ timestamp: 235200, text: 'Diagnostics' }] };
  check(t, 'S6', [...purchase, [200, clip]]);
  check(t, 'S6', purchase, /one accepted Diagnostics clip/);
  check(t, 'S6', [...purchase, [503, clip]], /one accepted Diagnostics clip/);
  check(t, 'S6', [...purchase, [200, { ...clip, events: [{ timestamp: 235200, text: 'Home' }] }]], /missing Diagnostics/);
  check(t, 'S6', [...purchase, [200, { ...clip, events: [{ timestamp: 320000, text: 'Diagnostics' }] }]], /outside checkout/);
});

test('a core checkout sends the exception without attempting a recording upload', t => {
  const { steps } = JSON.parse(readFileSync(new URL('../../shared/journey.json', import.meta.url))).scenarios.S6;
  const driver = {
    'run-meta': { runId: 'test', scenario: 'S6', variant: 'core', flags: [] },
    steps: steps.map((_, i) => ({ i, ok: true, lateMs: 0 })),
    actions: [],
  };
  const log = { eventName: 'exception', attributes: [
    { key: 'traceway.exception.id', value: { stringValue: 'handled' } },
    { key: 'fm.variant', value: { stringValue: 'core' } },
  ] };
  const request = status => [status, { resourceLogs: [{ scopeLogs: [{ logRecords: [log] }] }] }, '/api/otel/v1/logs'];
  check(t, 'S6', [request(200)], null, driver);
  check(t, 'S6', [request(503)], /accepted core exception/, driver);
  check(t, 'S6', [request(200), [503, { exceptionId: 'handled', events: [] }]], /core attempted/, driver);
});

test('native Diagnostics identifies the SDK that sent the logs independently of the app version', t => {
  const { steps } = JSON.parse(readFileSync(new URL('../../shared/journey.json', import.meta.url))).scenarios.S6;
  const driver = {
    'run-meta': { runId: 'test', scenario: 'S6', flags: [] },
    steps: steps.map((_, i) => ({ i, ok: true, lateMs: 0 })),
    actions: [],
  };
  const logs = { resourceLogs: [{
    resource: { attributes: [{ key: 'traceway.sdk.version', value: { stringValue: '2.2.0' } }] },
    scopeLogs: [{ scope: { name: 'traceway-android', version: '2.2.0' }, logRecords: [{ eventName: 'session.start' }] }],
  }] };
  const attempt = version => [
    [200, logs, '/api/otel/v1/logs'],
    [200, stream(0, 0)],
    [200, { exceptionId: 'handled', events: [
      { timestamp: 235000, text: 'Diagnostics' },
      { timestamp: 235200, text: `com.tracewayapp.fieldmart fieldtest-2.1.0 · traceway ${version}` },
    ] }],
    [200, stream(1, 299000, 'Your order number is FM-100001')],
  ];
  check(t, 'S6', attempt('2.2.0'), null, driver);
  check(t, 'S6', attempt('2.1.0'), /Diagnostics SDK version/, driver);
});

test('S7b requires one accepted clip across the restart, including its body', t => {
  const clip = { exceptionId: 'crash', events: [{ timestamp: 24000, text: 'Diagnostics' }] };
  const before = [200, stream(0, 0)];
  const home = stream(1, 32000);
  check(t, 'S7b', [before, [0, clip], [200, clip], [200, home]]);
  check(t, 'S7b', [before, [200, clip], [200, clip], [200, home]], /exactly one accepted/);
  check(t, 'S7b', [before, [200, clip], [200, null], [200, home]], /missing recording bodies/);
  check(t, 'S7b', [before, [200, clip]], /missing home screen/);
  // The expiry probe starts another session with its own home screen.
  check(t, 'S7b', [before, [200, clip], [200, { ...home, sessionId: 'probe' }]], /missing home screen/);
});

test('S7c rejects incomplete recovery and changed retry contents', t => {
  const lost = stream(1, 20000);
  const start = [[200, stream(0, 0)], [0, lost]];
  const end = [200, stream(2, 125000)];
  check(t, 'S7c', [...start, [200, lost], end]);
  check(t, 'S7c', start, /final checkpoint/);
  check(t, 'S7c', [...start, [200, stream(1, 20000, 'changed')], end], /changed events/);
  check(t, 'S7c', [...start, end], /consecutive segments/);
});

test('S8 needs four different receipts in the same session', t => {
  const run = ids => [[200, stream(0, 0)], ...ids.map((n, i) =>
    [200, stream(i + 1, i * 300000 + 260000, 'Your order number is FM-10000' + n)]),
  [200, stream(5, 1200000)]];
  check(t, 'S8', run([1, 2, 3, 4]));
  check(t, 'S8', run([1, 1, 1, 1]), /new completed order/);
});
