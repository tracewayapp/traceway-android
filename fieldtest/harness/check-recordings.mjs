// A successful driver run alone can't tell whether the recorded journey arrived.
// Use the original live gateway ledger with its request bodies.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { isDeepStrictEqual } from 'node:util';
import { otlpRecords, readLedger, recordingSegments, searchLedger } from '../shared/gateway/ledger.mjs';

const [scenario, file, media] = process.argv.slice(2);
assert.ok(file && ['S5', 'S6', 'S7b', 'S7c', 'S8'].includes(scenario),
  'usage: node fieldtest/harness/check-recordings.mjs S5|S6|S7b|S7c|S8 <run.jsonl> [driver media directory]');
const { lines, base } = readLedger(file);
const segments = recordingSegments(lines, base);
const decoded = new Set(segments.map(s => s.seq));
assert.ok(lines.filter(l => l.path === '/api/recordings').every(l => decoded.has(l.seq)),
  'missing recording bodies, use the original ledger');
const accepted = s => s.status >= 200 && s.status < 300;
const streams = segments.filter(s => s.sessionId && !s.exceptionId);
const clips = segments.filter(s => s.exceptionId && accepted(s));
const journey = JSON.parse(readFileSync(new URL('../shared/journey.json', import.meta.url), 'utf8'));
const steps = journey.scenarios[scenario].steps;
const hidden = new Set(steps.flatMap(step => step.hides || []));
if (hidden.size) {
  // Even a refused request has already left the app. Check every signal and
  // avoid echoing the matched value or its surrounding text in CI logs.
  const { searched, missing, errors, hits } = searchLedger(lines, base, hidden);
  assert.ok(!missing && !errors.length, 'missing or unreadable telemetry bodies');
  assert.ok(!hits.length, `private checkout value in request ${hits[0]?.seq}`);
  console.log(searched, 'telemetry bodies checked for', hidden.size, 'private checkout values');
}

let coreCheckout = false;
if (media) {
  const load = name => JSON.parse(readFileSync(join(media, name), 'utf8'));
  const meta = load('run-meta.json');
  const actual = load('steps.json');
  assert.equal(meta.scenario, scenario);
  coreCheckout = scenario === 'S6' && meta.variant === 'core';
  assert.ok(meta.runId && lines.length && lines.every(line => line.run === meta.runId), 'ledger and driver run ids differ');
  assert.ok(!Object.hasOwn(meta.settings || {}, 'fmToken'), 'project token in driver metadata');
  const expected = steps.flatMap((step, i) => !step.platforms || step.platforms.includes('android') ? [i] : []);
  assert.deepEqual(actual.map(s => s.i), expected, 'missing, repeated or out-of-order step');
  assert.ok(actual.every(s => s.ok && s.lateMs <= 1500), 'failed or late driver step');
  assert.ok(meta.flags.every(flag => scenario === 'S7b' && flag === 'crashed'), 'unexpected driver flags');
  assert.ok(!load('actions.json').some(a => a.do === 'reveal' && a.id?.startsWith('fm-nav-')),
    'scrolled a list to reach a fixed navigation button');
  console.log(actual.length, 'driver steps matched');
}

function checkDiagnostics(clip) {
  const contents = JSON.stringify(clip.events);
  assert.ok(contents.includes('Diagnostics'), 'missing Diagnostics screen');
  if (!media) return;
  // The store app and the SDK have independent versions. Check what the user saw against the wire data.
  const { logs, errors } = otlpRecords(lines, base);
  assert.equal(errors.length, 0, 'could not decode the native telemetry');
  const version = logs[0]?.resource['traceway.sdk.version'];
  assert.ok(version && logs.every(row => row.resource['traceway.sdk.version'] === version),
    'missing or inconsistent SDK version in the logs');
  assert.ok(contents.includes(` · traceway ${version}"`), `Diagnostics SDK version differs from the logs (${version})`);
}

if (coreCheckout) {
  // Even an upload refused by the server would expose the recording.
  assert.equal(segments.length, 0, 'core attempted a recording upload');
  const { logs, errors } = otlpRecords(lines, base);
  assert.equal(errors.length, 0, 'could not decode the native telemetry');
  const received = new Set(lines.filter(accepted).map(line => line.seq));
  const exceptions = logs.filter(log => received.has(log.seq) && log.attributes['fm.variant'] === 'core' &&
    log.attributes['traceway.exception.id']);
  assert.equal(exceptions.length, 1, 'expected one accepted core exception');
  console.log(exceptions[0].attributes['traceway.exception.id'], 'core exception without replay');
} else if (scenario === 'S7b') {
  assert.equal(clips.length, 1, 'expected exactly one accepted clip across crash and restart');
  checkDiagnostics(clips[0]);
  const crashTime = clips[0].lastEventMs;
  const original = streams.find(s => accepted(s) && s.firstEventMs < crashTime);
  assert.ok(original, 'missing recording before the crash');
  // The expiry probe also opens Home, with a different session ID.
  assert.ok(streams.some(s => accepted(s) && s.sessionId === original.sessionId &&
    s.firstEventMs > crashTime && JSON.stringify(s.events).includes('Fieldmart')),
  'missing home screen in the original session after restart');
  console.log(clips[0].exceptionId, 'one accepted crash clip');
} else {
  // A cold relaunch can add a second session to the same ledger.
  const first = scenario === 'S7c' ? streams.find(s => s.status === 0) : streams[0];
  assert.ok(first, scenario === 'S7c' ? 'expected a refused recording request' : 'no recordings');
  const session = streams.filter(s => s.sessionId === first.sessionId);
  const stored = session.filter(accepted);
  assert.ok(stored.length, 'the gateway accepted no recording segments');
  assert.deepEqual(stored.map(s => s.segmentIndex), stored.map((_, i) => i),
    'expected consecutive segments, each accepted exactly once');
  assert.ok(stored.every(s => Number.isFinite(s.firstEventMs) && Number.isFinite(s.lastEventMs)),
    'expected timestamped events in every accepted segment');
  const duration = stored.at(-1).lastEventMs - stored[0].firstEventMs;
  console.log(first.sessionId, stored.length, 'segments covering', duration / 1000, 'seconds');
  const end = steps.findLast(step => step.do === 'checkpoint');
  assert.ok(duration >= end.t, 'the replay should reach the final checkpoint');
  if (scenario === 'S6') {
    assert.equal(clips.length, 1, 'expected one accepted Diagnostics clip');
    const [clip] = clips;
    checkDiagnostics(clip);
    assert.ok(clip.lastEventMs >= stored[0].firstEventMs && clip.lastEventMs <= stored.at(-1).lastEventMs,
      'handled exception outside checkout session');
    console.log(clip.exceptionId, 'one accepted Diagnostics clip');
  }
  if (scenario === 'S7c') {
    for (const segment of session.filter(s => s.status === 0)) {
      assert.ok(isDeepStrictEqual(stored[segment.segmentIndex]?.events, segment.events),
        `missing or changed events after retrying segment ${segment.segmentIndex}`);
    }
  } else {
    const orders = new Set();
    for (const { events } of stored) {
      for (const [, order] of JSON.stringify(events).matchAll(/Your order number is (FM-[0-9]{6})/g)) {
        orders.add(order);
      }
    }
    const purchases = steps.filter(s => s.id === 'fm-checkout-place' && s.do === 'tap');
    assert.equal(orders.size, purchases.length, 'expected a new completed order on each loop');
    console.log(orders.size, 'distinct completed orders');
  }
}
