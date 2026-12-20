// The Storage purge of deleted accounts (option A1, docs/audit/2026-12-16-account-deletion-recovery-design.md).
//
// private.delete_account queues a deleted account's objects in private.storage_purge. Each run
// leases a batch, deletes it through the Storage API (the only way the bytes go too), and settles
// it: the database forgets an object only if the API answered without an error and the object's
// row is really gone. Plain fetch, no SDK: two REST calls are all it needs.
//
// Nothing here logs or returns an object's name or an account id: counts and error classes only.

export interface Config {
  supabaseUrl: string;
  // A dedicated secret key for this function alone, revocable without touching anything else.
  storageKey: string;
  // What the scheduler sends in x-purge-trigger. It can only start a run, nothing more.
  triggerSecret: string;
}

export interface Claimed {
  lease_id: string;
  bucket_id: string;
  name: string;
}

export interface Health {
  queued: number;
  stuck: number;
  max_attempts: number;
  oldest_age_seconds: number;
  since_last_run_seconds: number | null;
  queue_stale: boolean;
  worker_stale: boolean;
  watchdog_stale: boolean;
  unresolved: number;
  unresolved_new: number;
  dead_references_open: number;
  dead_references_new: number;
}

export interface RunResult {
  status: number;
  body: Record<string, unknown>;
}

type Fetch = (input: string, init?: RequestInit) => Promise<Response>;

interface Clock {
  now: () => number;
  deadline: number;
  requestTimeoutMs: number;
}

export const BATCH = 100;
export const LEASE_SECONDS = 300;
export const MAX_BATCHES = 10;
// New batches start only within this budget. With RUN_DEADLINE_MS it stays below the scheduler's
// 120 s wait for the answer (request_storage_purge), so the run's status is always recorded.
export const TIME_BUDGET_MS = 60_000;
// Each request, its answer read in full included, ends by this or by the run's deadline.
export const REQUEST_TIMEOUT_MS = 15_000;
// The run's hard end: the budget, plus one batch's three requests. Well inside the lease (300 s),
// so a batch is always settled, or left to expire, before another worker may take it, and inside
// the Edge runtime's wall-clock limit (150 s on the smallest plan).
export const RUN_DEADLINE_MS = TIME_BUDGET_MS + 3 * REQUEST_TIMEOUT_MS;
const MIN_TRIGGER_SECRET = 32;
const BUCKETS = new Set(['gift-photos', 'profile-avatars']);
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

export function configFrom(env: (name: string) => string | undefined): Config | null {
  const supabaseUrl = env('SUPABASE_URL');
  const storageKey = env('PURGE_STORAGE_KEY');
  const triggerSecret = env('PURGE_TRIGGER_SECRET');
  if (!supabaseUrl || !storageKey || !triggerSecret || triggerSecret.length < MIN_TRIGGER_SECRET) return null;
  return { supabaseUrl: supabaseUrl.replace(/\/+$/, ''), storageKey, triggerSecret };
}

// Compares every byte whatever the input, so the time taken says nothing about the secret.
export function triggerAccepted(header: string | null, secret: string): boolean {
  const a = new TextEncoder().encode(header ?? '');
  const b = new TextEncoder().encode(secret);
  let diff = a.length ^ b.length;
  for (let i = 0; i < b.length; i++) diff |= (a[i] ?? 0) ^ b[i];
  return header !== null && diff === 0;
}

export function errorClass(status: number | null): string {
  if (status === null) return 'network';
  if (status === 401 || status === 403) return 'unauthorized';
  if (status === 429) return 'rate_limited';
  if (status >= 500) return 'server_error';
  return 'client_error';
}

function headers(key: string): Record<string, string> {
  const h: Record<string, string> = { apikey: key, 'Content-Type': 'application/json' };
  // A legacy service_role key is a JWT and goes in Authorization too; a new sb_secret_ key does not.
  if (key.startsWith('eyJ')) h.Authorization = `Bearer ${key}`;
  return h;
}

class RpcError extends Error {
  readonly fn: string;
  readonly status: number | null;
  readonly kind: string;

  constructor(fn: string, status: number | null, kind?: string) {
    super(`${fn}: ${kind ?? errorClass(status)}`);
    this.fn = fn;
    this.status = status;
    this.kind = kind ?? errorClass(status);
  }
}

/**
 * One request and its whole answer, aborted at [deadline] (epoch ms) or after REQUEST_TIMEOUT_MS,
 * whichever is first: a server that answers its headers and then stalls the body cannot hold the
 * run past its deadline. Returns the status and the parsed JSON (undefined for an empty body), or
 * throws 'timeout' / 'network' / 'bad_response'.
 */
async function call(
  fetch: Fetch, url: string, init: RequestInit, clock: Clock,
): Promise<{ status: number; json: unknown }> {
  const left = Math.min(clock.requestTimeoutMs, clock.deadline - clock.now());
  if (left <= 0) throw new CallError('timeout');
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), left);
  try {
    const response = await fetch(url, { ...init, signal: controller.signal });
    const text = await response.text();
    let json: unknown = undefined;
    if (response.ok && text !== '') {
      try {
        json = JSON.parse(text);
      } catch {
        throw new CallError('bad_response', response.status);
      }
    }
    return { status: response.status, json };
  } catch (e) {
    if (e instanceof CallError) throw e;
    throw new CallError(controller.signal.aborted ? 'timeout' : 'network');
  } finally {
    clearTimeout(timer);
  }
}

class CallError extends Error {
  readonly kind: string;
  readonly status: number | null;

  constructor(kind: string, status: number | null = null) {
    super(kind);
    this.kind = kind;
    this.status = status;
  }
}

async function rpc(
  fetch: Fetch, config: Config, fn: string, args: Record<string, unknown>, clock: Clock,
): Promise<unknown> {
  let answer: { status: number; json: unknown };
  try {
    answer = await call(fetch, `${config.supabaseUrl}/rest/v1/rpc/${fn}`, {
      method: 'POST',
      headers: headers(config.storageKey),
      body: JSON.stringify(args),
    }, clock);
  } catch (e) {
    throw new RpcError(fn, (e as CallError).status, (e as CallError).kind);
  }
  if (answer.status < 200 || answer.status > 299) throw new RpcError(fn, answer.status);
  return answer.json;
}

// The shapes the RPCs promise; anything else stops the run rather than being guessed at.
function asClaimed(json: unknown): Claimed[] {
  if (!Array.isArray(json)) throw new RpcError('storage_purge_claim', null, 'bad_response');
  const lease = json.length > 0 ? (json[0] as Claimed)?.lease_id : null;
  for (const c of json) {
    if (typeof c !== 'object' || c === null || typeof c.lease_id !== 'string' || !UUID.test(c.lease_id)
        || c.lease_id !== lease || !BUCKETS.has(c.bucket_id) || typeof c.name !== 'string' || c.name === '') {
      throw new RpcError('storage_purge_claim', null, 'bad_response');
    }
  }
  return json as Claimed[];
}

function asSettled(json: unknown): { purged: number; failed: number; unresolved: number } {
  const row = Array.isArray(json) && json.length === 1 ? json[0] : null;
  if (!row || ['purged', 'failed', 'unresolved'].some((k) => !Number.isInteger(row[k]) || row[k] < 0)) {
    throw new RpcError('storage_purge_settle', null, 'bad_response');
  }
  return row;
}

function asHealth(json: unknown): Health {
  const row = Array.isArray(json) && json.length === 1 ? json[0] : null;
  const ints = ['queued', 'stuck', 'max_attempts', 'oldest_age_seconds', 'unresolved', 'unresolved_new',
    'dead_references_open', 'dead_references_new'];
  const flags = ['queue_stale', 'worker_stale', 'watchdog_stale'];
  if (!row || ints.some((k) => !Number.isInteger(row[k])) || flags.some((k) => typeof row[k] !== 'boolean')
      || !(row.since_last_run_seconds === null || Number.isInteger(row.since_last_run_seconds))) {
    throw new RpcError('storage_purge_health', null, 'bad_response');
  }
  const health: Record<string, unknown> = { since_last_run_seconds: row.since_last_run_seconds };
  for (const k of [...ints, ...flags]) health[k] = row[k];
  return health as unknown as Health;
}

/**
 * Deletes [names] in [bucket]. The API deletes what exists and answers with the objects it removed;
 * a name it does not list was not removed by this call (its row was already gone). A repeat after a
 * lost answer is harmless. Returns the removed names, or the error class.
 */
async function remove(
  fetch: Fetch, config: Config, bucket: string, names: string[], clock: Clock,
): Promise<Set<string> | string> {
  let answer: { status: number; json: unknown };
  try {
    answer = await call(fetch, `${config.supabaseUrl}/storage/v1/object/${encodeURIComponent(bucket)}`, {
      method: 'DELETE',
      headers: headers(config.storageKey),
      body: JSON.stringify({ prefixes: names }),
    }, clock);
  } catch (e) {
    return (e as CallError).kind;
  }
  if (answer.status < 200 || answer.status > 299) return errorClass(answer.status);
  if (!Array.isArray(answer.json)) return 'bad_response';
  const asked = new Set(names);
  const removed = new Set<string>();
  for (const o of answer.json) {
    if (typeof o !== 'object' || o === null || typeof o.name !== 'string') return 'bad_response';
    if (asked.has(o.name)) removed.add(o.name);
  }
  return removed;
}

/**
 * One run: lease and purge batches until the queue has nothing due, the batch limit or the time
 * budget is reached; then report the health. 503 when the health calls for attention, so the
 * scheduler's own record of the response shows it too.
 */
export async function runPurge(
  fetch: Fetch, config: Config, now: () => number = Date.now, requestTimeoutMs: number = REQUEST_TIMEOUT_MS,
): Promise<RunResult> {
  const started = now();
  const clock: Clock = { now, deadline: started + RUN_DEADLINE_MS, requestTimeoutMs };
  let purged = 0;
  let failed = 0;
  let unresolved = 0;
  let batches = 0;
  const errors: Record<string, number> = {};

  try {
    while (batches < MAX_BATCHES && now() - started < TIME_BUDGET_MS) {
      const claimed = asClaimed(await rpc(fetch, config, 'storage_purge_claim', {
        p_limit: BATCH,
        p_lease_seconds: LEASE_SECONDS,
      }, clock));
      if (claimed.length === 0) {
        // Still settle, so the health shows a run that found nothing to do.
        asSettled(await rpc(fetch, config, 'storage_purge_settle', { p_lease_id: null, p_results: [] }, clock));
        break;
      }
      batches++;

      const byBucket = new Map<string, string[]>();
      for (const c of claimed) byBucket.set(c.bucket_id, [...(byBucket.get(c.bucket_id) ?? []), c.name]);

      const results: { bucket_id: string; name: string; removed: boolean; error_class?: string }[] = [];
      for (const [bucket, names] of byBucket) {
        const outcome = await remove(fetch, config, bucket, names, clock);
        if (typeof outcome === 'string') errors[outcome] = (errors[outcome] ?? 0) + names.length;
        for (const name of names) {
          results.push(typeof outcome === 'string'
            ? { bucket_id: bucket, name, removed: false, error_class: outcome }
            : { bucket_id: bucket, name, removed: outcome.has(name) });
        }
      }

      // A settle that cannot finish leaves the lease to expire: the batch comes back, unharmed.
      const settled = asSettled(await rpc(fetch, config, 'storage_purge_settle', {
        p_lease_id: claimed[0].lease_id,
        p_results: results,
      }, clock));
      purged += settled.purged;
      failed += settled.failed;
      unresolved += settled.unresolved;
      // A batch that purged nothing will not do better at once: the rest waits for its backoff.
      if (!settled.purged) break;
    }
  } catch (e) {
    const detail = e instanceof RpcError ? { call: e.fn, error_class: e.kind } : { error_class: 'internal' };
    console.error(JSON.stringify({ event: 'storage_purge_failed', batches, purged, failed, unresolved, ...detail }));
    return { status: 500, body: { ok: false, batches, purged, failed, unresolved, ...detail } };
  }

  let health: Health | null = null;
  try {
    health = asHealth(await rpc(fetch, config, 'storage_purge_health', {}, clock));
  } catch (e) {
    const kind = e instanceof RpcError ? e.kind : 'internal';
    console.error(JSON.stringify({ event: 'storage_purge_health_failed', error_class: kind }));
  }

  // Unresolved objects and open stale references are never success: they need the owner.
  const alert = health === null || health.queue_stale || health.stuck > 0 || health.watchdog_stale
    || unresolved > 0 || health.unresolved > 0 || health.dead_references_new > 0;
  const report = { batches, purged, failed, unresolved, errors, health };
  if (alert) {
    // The log line to search for; the database watchdog emails the owner on its own schedule.
    console.error(JSON.stringify({ event: 'storage_purge_attention', ...report }));
  } else {
    console.log(JSON.stringify({ event: 'storage_purge_run', ...report }));
  }
  return { status: alert ? 503 : 200, body: { ok: !alert, ...report } };
}

export async function handle(request: Request, config: Config | null, fetch: Fetch): Promise<Response> {
  if (config === null) {
    console.error(JSON.stringify({ event: 'storage_purge_not_configured' }));
    return new Response(null, { status: 500 });
  }
  // Checked before anything else: without the secret a caller learns nothing and starts nothing.
  if (request.method !== 'POST' || !triggerAccepted(request.headers.get('x-purge-trigger'), config.triggerSecret)) {
    await request.body?.cancel();
    return new Response(null, { status: 401 });
  }
  await request.body?.cancel();
  const result = await runPurge(fetch, config);
  return new Response(JSON.stringify(result.body), {
    status: result.status,
    headers: { 'Content-Type': 'application/json' },
  });
}
