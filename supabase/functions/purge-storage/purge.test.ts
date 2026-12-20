// Runs under Node (node --test, type stripping) and Deno (deno test): node:test and node:assert only.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { BATCH, configFrom, errorClass, handle, runPurge, triggerAccepted, RUN_DEADLINE_MS, type Config } from './purge.ts';

const SECRET = 's'.repeat(40);
const config: Config = { supabaseUrl: 'https://project.example.test', storageKey: 'sb_secret_test', triggerSecret: SECRET };

// A stand-in for PostgREST and Storage over an in-memory queue and object set, enough to follow
// what the function sends. storage.objects is `objects`; the queue mirrors private.storage_purge.
class FakeBackend {
  objects = new Set<string>();
  queue = new Map<string, { lease: string | null }>();
  calls: { url: string; method: string; headers: Record<string, string>; body: any }[] = [];
  removeStatus: (bucket: string) => number | 'throw' = () => 200;
  healthStale = false;
  watchdogStale = false;
  healthExtra: Record<string, unknown> = {};
  unresolvedOnSettle = 0;
  // Names the Storage API answers as removed; by default every name that existed.
  removedFilter: (key: string) => boolean = () => true;
  failRpc: string | null = null;
  leases = 0;

  fetch = async (url: string, init?: RequestInit): Promise<Response> => {
    const body = init?.body ? JSON.parse(String(init.body)) : null;
    this.calls.push({ url, method: init?.method ?? 'GET', headers: init?.headers as Record<string, string>, body });
    const rpc = url.match(/\/rest\/v1\/rpc\/(\w+)$/)?.[1];
    if (rpc && rpc === this.failRpc) return new Response('{"message":"x"}', { status: 503 });
    if (rpc === 'storage_purge_claim') {
      const lease = `00000000-0000-4000-8000-${String(++this.leases).padStart(12, '0')}`;
      const due = [...this.queue.entries()].filter(([, v]) => v.lease === null).slice(0, body.p_limit);
      for (const [, v] of due) v.lease = lease;
      return json(due.map(([key]) => ({ lease_id: lease, bucket_id: key.split(':')[0], name: key.split(':')[1] })));
    }
    if (rpc === 'storage_purge_settle') {
      let purged = 0;
      let failed = 0;
      for (const r of body.p_results) {
        const key = `${r.bucket_id}:${r.name}`;
        const entry = this.queue.get(key);
        if (!entry || entry.lease !== body.p_lease_id) continue;
        if (r.removed && !this.objects.has(key)) {
          this.queue.delete(key);
          purged++;
        }
      }
      for (const v of this.queue.values()) {
        if (v.lease === body.p_lease_id) {
          v.lease = 'backoff';
          failed++;
        }
      }
      return json([{ purged, failed, unresolved: this.unresolvedOnSettle }]);
    }
    if (rpc === 'storage_purge_health') {
      return json([{ queued: this.queue.size, stuck: 0, max_attempts: 1, oldest_age_seconds: 1, since_last_run_seconds: 0,
        queue_stale: this.healthStale, worker_stale: false, watchdog_stale: this.watchdogStale,
        unresolved: 0, unresolved_new: 0, dead_references_open: 0, dead_references_new: 0, ...this.healthExtra }]);
    }
    const bucket = url.match(/\/storage\/v1\/object\/([\w-]+)$/)?.[1];
    if (bucket && init?.method === 'DELETE') {
      const status = this.removeStatus(bucket);
      if (status === 'throw') throw new TypeError('connection reset');
      const removed: { name: string }[] = [];
      if (status === 200) {
        for (const name of body.prefixes) {
          const key = `${bucket}:${name}`;
          if (this.objects.has(key) && this.removedFilter(key)) {
            this.objects.delete(key);
            removed.push({ name });
          }
        }
      }
      return json(status === 200 ? removed : { error: 'x' }, status);
    }
    return new Response(null, { status: 404 });
  };

  enqueue(bucket: string, n: number) {
    for (let i = 0; i < n; i++) {
      const key = `${bucket}:u/${bucket}-${i}.jpg`;
      this.objects.add(key);
      this.queue.set(key, { lease: null });
    }
  }
}

function json(value: unknown, status = 200) {
  return new Response(JSON.stringify(value), { status, headers: { 'Content-Type': 'application/json' } });
}

const logs: string[] = [];
console.log = (line: string) => logs.push(line);
console.error = (line: string) => logs.push(line);

test('the trigger secret is required, compared in full', () => {
  assert.equal(triggerAccepted(SECRET, SECRET), true);
  assert.equal(triggerAccepted(null, SECRET), false);
  assert.equal(triggerAccepted('', SECRET), false);
  assert.equal(triggerAccepted(SECRET.slice(0, -1), SECRET), false);
  assert.equal(triggerAccepted(SECRET + 's', SECRET), false);
  assert.equal(triggerAccepted(SECRET.slice(0, -1) + 't', SECRET), false);
});

test('without a dedicated key or a long enough trigger secret the function is not configured', () => {
  const env = (values: Record<string, string>) => (name: string) => values[name];
  const full = { SUPABASE_URL: 'https://x.example.test/', PURGE_STORAGE_KEY: 'k', PURGE_TRIGGER_SECRET: SECRET };
  assert.deepEqual(configFrom(env(full)), { supabaseUrl: 'https://x.example.test', storageKey: 'k', triggerSecret: SECRET });
  assert.equal(configFrom(env({ ...full, PURGE_STORAGE_KEY: '' })), null);
  // The platform's own service key is never picked up in its place.
  assert.equal(configFrom(env({ SUPABASE_URL: full.SUPABASE_URL, SUPABASE_SERVICE_ROLE_KEY: 'eyJ', PURGE_TRIGGER_SECRET: SECRET })), null);
  assert.equal(configFrom(env({ ...full, PURGE_TRIGGER_SECRET: 'short' })), null);
});

test('a request without the secret starts nothing', async () => {
  const backend = new FakeBackend();
  backend.enqueue('gift-photos', 3);
  for (const request of [
    new Request('https://f.example.test', { method: 'POST' }),
    new Request('https://f.example.test', { method: 'POST', headers: { 'x-purge-trigger': 'wrong' } }),
    new Request('https://f.example.test', { method: 'GET', headers: { 'x-purge-trigger': SECRET } }),
  ]) {
    const response = await handle(request, config, backend.fetch);
    assert.equal(response.status, 401);
    assert.equal(await response.text(), '');
  }
  assert.equal(backend.calls.length, 0);
  const unconfigured = await handle(new Request('https://f.example.test', { method: 'POST', headers: { 'x-purge-trigger': SECRET } }), null, backend.fetch);
  assert.equal(unconfigured.status, 500);
  assert.equal(backend.calls.length, 0);
});

test('a run purges every due object through the Storage API, per bucket, in batches', async () => {
  const backend = new FakeBackend();
  backend.enqueue('gift-photos', BATCH + 30);
  backend.enqueue('profile-avatars', 2);
  const response = await handle(new Request('https://f.example.test', { method: 'POST', headers: { 'x-purge-trigger': SECRET } }), config, backend.fetch);
  assert.equal(response.status, 200);
  const body = await response.json();
  assert.equal(body.purged, BATCH + 32);
  assert.equal(body.failed, 0);
  assert.equal(backend.queue.size, 0);
  assert.equal(backend.objects.size, 0);
  const deletes = backend.calls.filter((c) => c.method === 'DELETE');
  assert.ok(deletes.every((c) => c.body.prefixes.length <= BATCH));
  assert.deepEqual(new Set(deletes.map((c) => c.url.split('/').pop())), new Set(['gift-photos', 'profile-avatars']));
  // A new secret key goes in apikey only; it is not a JWT.
  assert.ok(backend.calls.every((c) => c.headers.apikey === 'sb_secret_test' && !('Authorization' in c.headers)));
});

test('a legacy JWT key also goes in Authorization', async () => {
  const backend = new FakeBackend();
  await runPurge(backend.fetch, { ...config, storageKey: 'eyJhbGciOi.test' });
  assert.ok(backend.calls.every((c) => c.headers.Authorization === 'Bearer eyJhbGciOi.test'));
});

test('a failed Storage call is never reported as removed', async () => {
  for (const [status, cls] of [[500, 'server_error'], [403, 'unauthorized'], ['throw', 'network'], [400, 'client_error']] as const) {
    const backend = new FakeBackend();
    backend.enqueue('gift-photos', 3);
    backend.removeStatus = () => status;
    const result = await runPurge(backend.fetch, config);
    const settle = backend.calls.find((c) => c.url.endsWith('storage_purge_settle') && c.body.p_lease_id);
    assert.ok(settle.body.p_results.every((r: any) => r.removed === false && r.error_class === cls), String(status));
    assert.equal(result.body.purged, 0);
    assert.equal(backend.queue.size, 3, 'everything stays queued');
    // It stops after a batch that purged nothing; the backoff decides when to try again.
    assert.equal(backend.calls.filter((c) => c.url.endsWith('storage_purge_claim')).length, 1);
  }
});

test('one bucket failing does not stop the other', async () => {
  const backend = new FakeBackend();
  backend.enqueue('gift-photos', 2);
  backend.enqueue('profile-avatars', 1);
  backend.removeStatus = (bucket) => (bucket === 'profile-avatars' ? 502 : 200);
  const result = await runPurge(backend.fetch, config);
  assert.equal(result.body.purged, 2);
  assert.equal(backend.queue.size, 1);
  assert.deepEqual(result.body.errors, { server_error: 1 });
});

test('an empty queue still records a run', async () => {
  const backend = new FakeBackend();
  const result = await runPurge(backend.fetch, config);
  assert.equal(result.status, 200);
  const settles = backend.calls.filter((c) => c.url.endsWith('storage_purge_settle'));
  assert.deepEqual(settles.map((c) => c.body), [{ p_lease_id: null, p_results: [] }]);
});

test('a database failure ends the run with 500 and names only the call', async () => {
  const backend = new FakeBackend();
  backend.enqueue('gift-photos', 2);
  backend.failRpc = 'storage_purge_settle';
  logs.length = 0;
  const result = await runPurge(backend.fetch, config);
  assert.equal(result.status, 500);
  assert.equal(result.body.call, 'storage_purge_settle');
  assert.equal(result.body.error_class, 'server_error');
});

test('an unhealthy queue answers 503 and logs for attention', async () => {
  const backend = new FakeBackend();
  backend.healthStale = true;
  logs.length = 0;
  const result = await runPurge(backend.fetch, config);
  assert.equal(result.status, 503);
  assert.ok(logs.some((l) => JSON.parse(l).event === 'storage_purge_attention'));
});

test('no log line or answer names an object', async () => {
  const backend = new FakeBackend();
  backend.enqueue('gift-photos', 5);
  backend.removeStatus = () => 500;
  logs.length = 0;
  const result = await runPurge(backend.fetch, config);
  const text = logs.join('\n') + JSON.stringify(result.body);
  assert.ok(!text.includes('.jpg'));
  assert.ok(!text.includes('u/'));
});

test('the batch limit and the time budget bound a run', async () => {
  const backend = new FakeBackend();
  backend.enqueue('gift-photos', BATCH * 12);
  const result = await runPurge(backend.fetch, config);
  assert.equal(result.body.batches, 10);
  assert.equal(backend.queue.size, BATCH * 2);

  const slow = new FakeBackend();
  slow.enqueue('gift-photos', BATCH * 3);
  let clock = 0;
  const timed = await runPurge(slow.fetch, config, () => (clock += 40_000));
  assert.equal(timed.body.batches, 1);
});

test('error classes', () => {
  assert.equal(errorClass(null), 'network');
  assert.equal(errorClass(401), 'unauthorized');
  assert.equal(errorClass(429), 'rate_limited');
  assert.equal(errorClass(404), 'client_error');
  assert.equal(errorClass(503), 'server_error');
});

test('a stalled answer is cut off: no request outlives its timeout, the batch is left to its lease', async () => {
  const backend = new FakeBackend();
  backend.enqueue('gift-photos', 2);
  const inner = backend.fetch;
  // The Storage API sends its headers, then never finishes the body.
  backend.fetch = async (url: string, init?: RequestInit) => {
    if (url.includes('/storage/v1/object/')) {
      inner(url, init);
      const body = new ReadableStream({
        start(controller) {
          init?.signal?.addEventListener('abort', () => controller.error(new DOMException('aborted', 'AbortError')));
        },
      });
      return new Response(body, { status: 200 });
    }
    return inner(url, init);
  };
  const t0 = Date.now();
  const result = await runPurge(backend.fetch, config, Date.now, 50);
  assert.ok(Date.now() - t0 < 2_000);
  assert.equal(result.status, 200);
  assert.deepEqual(result.body.errors, { timeout: 2 });
  // Reported as not removed with the timeout class: the database keeps both objects queued.
  const settle = backend.calls.find((c) => c.url.endsWith('storage_purge_settle') && c.body.p_lease_id);
  assert.deepEqual(settle?.body.p_results.map((r: any) => [r.removed, r.error_class]), [[false, 'timeout'], [false, 'timeout']]);
  assert.equal(backend.queue.size, 2);
});

test('nothing is sent past the run deadline', async () => {
  const backend = new FakeBackend();
  backend.enqueue('gift-photos', 1);
  let clock = 0;
  const inner = backend.fetch;
  backend.fetch = async (url: string, init?: RequestInit) => {
    // The claim's answer arrives just after the deadline.
    if (url.endsWith('storage_purge_claim')) clock = RUN_DEADLINE_MS + 1;
    return inner(url, init);
  };
  const result = await runPurge(backend.fetch, config, () => clock);
  assert.equal(result.status, 500);
  assert.equal(result.body.error_class, 'timeout');
  assert.ok(!backend.calls.some((c) => c.method === 'DELETE'));
  assert.equal(backend.queue.size, 1);
});

test('a claim of an unexpected shape stops the run before anything is deleted', async () => {
  for (const rows of [
    { not: 'an array' },
    [{ lease_id: 'not-a-uuid', bucket_id: 'gift-photos', name: 'u/a.jpg' }],
    [{ lease_id: '00000000-0000-4000-8000-000000000001', bucket_id: 'other', name: 'u/a.jpg' }],
    [{ lease_id: '00000000-0000-4000-8000-000000000001', bucket_id: 'gift-photos', name: 'u/a.jpg' },
     { lease_id: '00000000-0000-4000-8000-000000000002', bucket_id: 'gift-photos', name: 'u/b.jpg' }],
    [{ lease_id: '00000000-0000-4000-8000-000000000001', bucket_id: 'gift-photos', name: 7 }],
  ]) {
    const calls: string[] = [];
    const fetch = async (url: string, init?: RequestInit) => {
      calls.push(init?.method ?? 'GET');
      return json(rows);
    };
    const result = await runPurge(fetch, config);
    assert.equal(result.status, 500);
    assert.deepEqual([result.body.call, result.body.error_class], ['storage_purge_claim', 'bad_response']);
    assert.deepEqual(calls, ['POST']);
  }
});

test('only the names the Storage API lists as removed are reported removed', async () => {
  const backend = new FakeBackend();
  backend.enqueue('gift-photos', 3);
  // One object's row was already gone: the API does not list it.
  backend.objects.delete('gift-photos:u/gift-photos-1.jpg');
  await runPurge(backend.fetch, config);
  const settle = backend.calls.find((c) => c.url.endsWith('storage_purge_settle') && c.body.p_lease_id);
  assert.deepEqual(settle?.body.p_results.map((r: any) => [r.name, r.removed]),
    [['u/gift-photos-0.jpg', true], ['u/gift-photos-1.jpg', false], ['u/gift-photos-2.jpg', true]]);
});

test('a Storage answer of an unexpected shape is not taken as removal', async () => {
  const backend = new FakeBackend();
  backend.enqueue('gift-photos', 1);
  const inner = backend.fetch;
  backend.fetch = async (url: string, init?: RequestInit) =>
    url.includes('/storage/v1/object/') ? (inner(url, init), json({ message: 'ok' })) : inner(url, init);
  await runPurge(backend.fetch, config);
  const settle = backend.calls.find((c) => c.url.endsWith('storage_purge_settle') && c.body.p_lease_id);
  assert.deepEqual(settle?.body.p_results.map((r: any) => [r.removed, r.error_class]), [[false, 'bad_response']]);
});

test('objects set aside as unresolved are not purged and call for attention', async () => {
  const backend = new FakeBackend();
  backend.queue.set('gift-photos:a/1.jpg', { lease: null });
  backend.unresolvedOnSettle = 1;
  backend.removedFilter = () => false;
  const result = await runPurge(backend.fetch, config);
  assert.equal(result.status, 503);
  assert.equal(result.body.purged, 0);
  assert.equal(result.body.unresolved, 1);
});

test('a settle answer without the unresolved count is refused', async () => {
  const backend = new FakeBackend();
  backend.queue.set('gift-photos:a/1.jpg', { lease: null });
  backend.unresolvedOnSettle = undefined as unknown as number;
  const result = await runPurge(backend.fetch, config);
  assert.equal(result.status, 500);
  assert.equal(result.body.error_class, 'bad_response');
});

test('a stopped watchdog or a malformed health answer calls for attention', async () => {
  for (const setup of [
    (b: FakeBackend) => { b.healthExtra = { unresolved: 2 }; },
    (b: FakeBackend) => { b.healthExtra = { dead_references_new: 1 }; },
    (b: FakeBackend) => { b.watchdogStale = true; },
    (b: FakeBackend) => { b.healthExtra = { queued: 'many' }; },
    (b: FakeBackend) => { b.healthExtra = { watchdog_stale: null }; },
  ]) {
    const backend = new FakeBackend();
    setup(backend);
    const result = await runPurge(backend.fetch, config);
    assert.equal(result.status, 503);
  }
});
