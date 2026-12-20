-- Account deletion with a server-side Storage purge (option A1, finding SEC-01).
--
-- Replaces the client sweep of 20261215120000 (begin_account_deletion, then the app empties the
-- folders, then delete_my_account). That order lost objects for good when it stopped half way.
-- Now one transaction does everything the database can do, and the bytes follow from a queue:
--
--   * private.delete_account, under the account's exclusive lock, copies the names of the account's
--     objects into private.storage_purge, deletes its rows and the auth user. A write of the
--     account's objects waits for that lock and then finds the account gone, so the queue holds
--     every object there will ever be.
--   * The purge-storage Edge Function removes the queued objects through the Storage API (never by
--     SQL, which would leave the bytes behind), checks that each is gone, and only then forgets it.
--     A claimed batch carries a lease, so a worker that dies leaves nothing stuck.
--   * A guard refuses to delete an object a live row still names. Released apps empty the folders
--     before they ask for the deletion; with the guard, their sweep fails before it reaches a photo
--     still in use instead of losing it. The app deletes an object only after no row names it, so
--     its normal deletes pass, and after an account's deletion no row names its objects.
--   * Reading the own folders needs the account too, so a token that outlives its account reads
--     nothing.
--
-- Rollout is staged by private.account_purge_settings (see docs/operations/storage-purge.md):
-- enqueue_enabled starts off, and delete_account keeps refusing while objects are left, until the
-- worker is deployed and its health is checked. Turning it off again is the rollback. The guard
-- starts on; delete_guard_enabled = false turns it off.
--
-- Nothing here enqueues objects of accounts deleted before (orphans): that needs its own approval.

-- ---------------------------------------------------------------------------------------------
-- The client sweep's deletion mark goes: nothing depends on it, and it was never applied hosted
-- ---------------------------------------------------------------------------------------------

drop function public.begin_account_deletion();
drop function private.begin_account_deletion(uuid);
drop table private.account_deletions;

-- Whether an account's objects may be written now: only while the account exists. Volatile and
-- plpgsql, so the query runs after the lock is held and sees a deletion that committed meanwhile.
create or replace function private.storage_write_allowed(p_user_id uuid)
returns boolean
language plpgsql
volatile
security definer
set search_path = ''
as $$
begin
    perform pg_catalog.pg_advisory_xact_lock_shared(pg_catalog.hashtextextended(p_user_id::text, 0));
    return exists (select 1 from auth.users u where u.id = p_user_id);
end;
$$;

-- ---------------------------------------------------------------------------------------------
-- Rollout switches
-- ---------------------------------------------------------------------------------------------

create table private.account_purge_settings (
    id boolean primary key default true check (id),
    enqueue_enabled boolean not null default false,
    delete_guard_enabled boolean not null default true
);

insert into private.account_purge_settings default values;

revoke all on table private.account_purge_settings from public, anon, authenticated, service_role;

-- ---------------------------------------------------------------------------------------------
-- The queue
-- ---------------------------------------------------------------------------------------------

-- No user id: an object's first folder is its account, and the row goes once the object has.
create table private.storage_purge (
    bucket_id text not null check (bucket_id in ('gift-photos', 'profile-avatars')),
    name text not null,
    queued_at timestamptz not null default pg_catalog.now(),
    attempts integer not null default 0 check (attempts >= 0),
    next_attempt_at timestamptz not null default pg_catalog.now(),
    lease_id uuid,
    lease_until timestamptz,
    -- A short class, never a response body or a name.
    last_error_class text check (last_error_class ~ '^[a-z_]{1,32}$'),
    -- Set when the purge cannot tell whether the object's bytes went (see settle): the row stays,
    -- out of the worker's way, until the owner retries it or records it as verified gone (the
    -- runbook's reconciliation). Nothing removes it otherwise.
    unresolved_at timestamptz,
    primary key (bucket_id, name),
    check ((lease_id is null) = (lease_until is null))
);

create index storage_purge_due_idx on private.storage_purge (next_attempt_at);
create index storage_purge_lease_idx on private.storage_purge (lease_id) where lease_id is not null;
create index storage_purge_unresolved_idx on private.storage_purge (unresolved_at) where unresolved_at is not null;

revoke all on table private.storage_purge from public, anon, authenticated, service_role;

-- The worker's last run, for the health check. One row.
create table private.storage_purge_runs (
    id boolean primary key default true check (id),
    last_claim_at timestamptz,
    last_settle_at timestamptz,
    last_purged integer not null default 0,
    last_failed integer not null default 0,
    -- Objects ever set aside as unresolved, and those the owner later accepted as gone without
    -- proof. Never counted as purged.
    unresolved_total bigint not null default 0,
    -- Unresolved objects the owner recorded as verified gone (storage_purge_reconciled).
    reconciled_total bigint not null default 0,
    -- Objects a live row started to name after they were deleted (a stale device's push).
    dead_references_total bigint not null default 0
);

insert into private.storage_purge_runs default values;

-- The watchdog's own heartbeat and the delivery of its last alert. One row.
create table private.storage_purge_alerts (
    id boolean primary key default true check (id),
    last_run_at timestamptz,
    last_attempt_at timestamptz,
    -- pg_net's id of the alert request still waiting for its response, if any.
    pending_request_id bigint,
    -- The HTTP status of the last settled attempt; 0 = timed out or failed, -1 = no response.
    last_status integer,
    -- When Resend last accepted an alert (2xx): its API took the email, which is not proof the
    -- email reached the inbox.
    last_accepted_at timestamptz
);

insert into private.storage_purge_alerts default values;

revoke all on table private.storage_purge_alerts from public, anon, authenticated, service_role;

revoke all on table private.storage_purge_runs from public, anon, authenticated, service_role;

-- Ten attempts back off to an hour between tries; an object still there after that is "stuck" and
-- needs a person (docs/operations/storage-purge.md).
create function private.storage_purge_backoff(p_attempts integer)
returns interval
language sql
immutable
set search_path = ''
as $$
    select pg_catalog.make_interval(mins => least(60, (2 ^ least(greatest(p_attempts - 1, 0), 6))::integer))
$$;

revoke all on function private.storage_purge_backoff(integer) from public, anon, authenticated, service_role;

-- Objects a live row named after they were deleted, by the same hash as the tombstones. Resolved
-- when the bytes come back under that name (a stale device's own pending upload). Kept 90 days.
create table private.storage_dead_references (
    name_hash text primary key check (name_hash ~ '^[0-9a-f]{64}$'),
    detected_at timestamptz not null default pg_catalog.now(),
    resolved_at timestamptz
);

create index storage_dead_references_open_idx on private.storage_dead_references (detected_at) where resolved_at is null;

revoke all on table private.storage_dead_references from public, anon, authenticated, service_role;

-- Counts and ages only: never a name.
create view private.storage_purge_health as
select
    (select pg_catalog.count(*) from private.storage_purge where unresolved_at is null)::integer as queued,
    (select pg_catalog.count(*) from private.storage_purge where unresolved_at is null and attempts >= 10)::integer as stuck,
    coalesce((select pg_catalog.max(attempts) from private.storage_purge where unresolved_at is null), 0) as max_attempts,
    coalesce(extract(epoch from pg_catalog.now()
        - (select pg_catalog.min(queued_at) from private.storage_purge where unresolved_at is null)), 0)::bigint
        as oldest_age_seconds,
    extract(epoch from pg_catalog.now() - r.last_claim_at)::bigint as since_last_run_seconds,
    extract(epoch from pg_catalog.now() - r.last_settle_at)::bigint as since_last_settle_seconds,
    r.last_purged,
    r.last_failed,
    -- The alert conditions: a queue that should have drained long ago, or a worker that stopped.
    coalesce((select pg_catalog.min(queued_at) from private.storage_purge where unresolved_at is null)
        < pg_catalog.now() - interval '24 hours', false) as queue_stale,
    (s.enqueue_enabled and (r.last_claim_at is null or r.last_claim_at < pg_catalog.now() - interval '1 hour'))
        as worker_stale,
    extract(epoch from pg_catalog.now() - a.last_run_at)::bigint as since_last_watchdog_seconds,
    (a.last_run_at is null or a.last_run_at < pg_catalog.now() - interval '2 hours') as watchdog_stale,
    a.last_status as alert_last_status,
    extract(epoch from pg_catalog.now() - a.last_accepted_at)::bigint as since_alert_accepted_seconds,
    -- Set aside, waiting for the owner; "new" = since the last alert Resend accepted.
    (select pg_catalog.count(*) from private.storage_purge where unresolved_at is not null)::integer as unresolved,
    (select pg_catalog.count(*) from private.storage_purge
     where unresolved_at > coalesce(a.last_accepted_at, '-infinity'))::integer as unresolved_new,
    r.unresolved_total,
    r.reconciled_total,
    -- Stale references still open: an hour gives a stale device's own pending upload time to
    -- bring the bytes back (which resolves it).
    (select pg_catalog.count(*) from private.storage_dead_references where resolved_at is null)::integer
        as dead_references_open,
    (select pg_catalog.count(*) from private.storage_dead_references
     where resolved_at is null and detected_at < pg_catalog.now() - interval '1 hour'
       and detected_at > coalesce(a.last_accepted_at, '-infinity'))::integer as dead_references_new,
    r.dead_references_total
from private.storage_purge_runs r
cross join private.account_purge_settings s
cross join private.storage_purge_alerts a;

revoke all on table private.storage_purge_health from public, anon, authenticated, service_role;

-- ---------------------------------------------------------------------------------------------
-- The worker's entry points: the service role only (the Edge Function's key)
-- ---------------------------------------------------------------------------------------------

-- Leases up to [p_limit] due objects for [p_lease_seconds]. Each call commits on its own (one
-- PostgREST request), so the lease, not a row lock, is what keeps two workers off the same object
-- across the Storage call. An expired lease is due again: a worker that died loses its batch.
-- Counting the attempt here means a worker that keeps dying still backs off.
create function public.storage_purge_claim(p_limit integer, p_lease_seconds integer)
returns table (lease_id uuid, bucket_id text, name text)
language plpgsql
volatile
security definer
set search_path = ''
as $$
#variable_conflict use_column
declare
    v_lease uuid := pg_catalog.gen_random_uuid();
begin
    if p_limit is null or p_limit < 1 or p_limit > 100 then
        raise exception 'limit out of range' using errcode = '22023';
    end if;
    if p_lease_seconds is null or p_lease_seconds < 30 or p_lease_seconds > 900 then
        raise exception 'lease out of range' using errcode = '22023';
    end if;

    -- Every update names its row: Supabase loads pg-safeupdate for API sessions, which refuses an
    -- UPDATE or DELETE without a WHERE clause, inside functions too.
    update private.storage_purge_runs set last_claim_at = pg_catalog.now() where id;

    return query
    with due as (
        select q.bucket_id, q.name
        from private.storage_purge q
        where q.next_attempt_at <= pg_catalog.now()
          and q.unresolved_at is null
          and (q.lease_until is null or q.lease_until < pg_catalog.now())
        order by q.next_attempt_at
        limit p_limit
        for update skip locked
    ),
    claimed as (
        update private.storage_purge q
        set lease_id = v_lease,
            lease_until = pg_catalog.now() + pg_catalog.make_interval(secs => p_lease_seconds),
            attempts = q.attempts + 1
        from due
        where q.bucket_id = due.bucket_id and q.name = due.name
        returning q.bucket_id, q.name
    )
    select v_lease, c.bucket_id, c.name from claimed c;
end;
$$;

-- Settles a leased batch. [p_results] holds one entry per object the worker tried:
--   {"bucket_id": ..., "name": ..., "removed": true|false, "error_class": "..."}
-- "removed" is true only if the Storage API named the object among those it deleted. An object is
-- forgotten only then, and only if it is really gone from storage.objects: a missing row after a
-- failed call proves nothing about the bytes, and a row still there means the call did not reach it.
-- An object the API never named as removed and whose metadata is gone cannot be told apart from
-- one whose bytes remain (bytes no metadata names are invisible to the API). From its third claim
-- on it is set aside as unresolved: kept, counted and alerted on, never counted as purged.
-- Everything else is released for a later try with a backoff. Entries for another lease (this one
-- expired and was claimed again) are ignored: the newer holder settles them.
create function public.storage_purge_settle(p_lease_id uuid, p_results jsonb)
returns table (purged integer, failed integer, unresolved integer)
language plpgsql
volatile
security definer
set search_path = ''
as $$
#variable_conflict use_column
declare
    v_purged integer := 0;
    v_failed integer := 0;
    v_unresolved integer := 0;
begin
    if p_results is null or pg_catalog.jsonb_typeof(p_results) <> 'array' then
        raise exception 'results must be an array' using errcode = '22023';
    end if;

    if p_lease_id is not null then
        with results as (
            select r.bucket_id, r.name, coalesce(r.removed, false) as removed
            from pg_catalog.jsonb_to_recordset(p_results) as r(bucket_id text, name text, removed boolean)
        ),
        gone as (
            delete from private.storage_purge q
            using results r
            where q.lease_id = p_lease_id
              and q.bucket_id = r.bucket_id and q.name = r.name
              and r.removed
              and not exists (select 1 from storage.objects o where o.bucket_id = q.bucket_id and o.name = q.name)
            returning 1
        )
        select pg_catalog.count(*) into v_purged from gone;

        with results as (
            select r.bucket_id, r.name, coalesce(r.removed, false) as removed, r.error_class
            from pg_catalog.jsonb_to_recordset(p_results) as r(bucket_id text, name text, removed boolean, error_class text)
        ),
        set_aside as (
            update private.storage_purge q
            set lease_id = null, lease_until = null, unresolved_at = pg_catalog.now(), last_error_class = 'unresolved'
            from results r
            where q.lease_id = p_lease_id
              and q.bucket_id = r.bucket_id and q.name = r.name
              and not r.removed and r.error_class is null and q.attempts >= 3
              and not exists (select 1 from storage.objects o where o.bucket_id = q.bucket_id and o.name = q.name)
            returning 1
        )
        select pg_catalog.count(*) into v_unresolved from set_aside;

        -- What is left of the lease, reported or not, goes back with a backoff.
        with released as (
            update private.storage_purge q
            set lease_id = null,
                lease_until = null,
                next_attempt_at = pg_catalog.now() + private.storage_purge_backoff(q.attempts),
                last_error_class = coalesce(
                    (select case
                                when r.error_class ~ '^[a-z_]{1,32}$' then r.error_class
                                when coalesce(r.removed, false) then 'still_present'
                                when not exists (select 1 from storage.objects o where o.bucket_id = q.bucket_id and o.name = q.name)
                                    then 'metadata_gone'
                                else 'not_removed'
                            end
                     from pg_catalog.jsonb_to_recordset(p_results) as r(bucket_id text, name text, removed boolean, error_class text)
                     where r.bucket_id = q.bucket_id and r.name = q.name
                     limit 1),
                    'not_reported')
            where q.lease_id = p_lease_id
            returning 1
        )
        select pg_catalog.count(*) into v_failed from released;
    end if;

    update private.storage_purge_runs
    set last_settle_at = pg_catalog.now(), last_purged = v_purged, last_failed = v_failed,
        unresolved_total = unresolved_total + v_unresolved
    where id;

    return query select v_purged, v_failed, v_unresolved;
end;
$$;

-- The owner's reconciliation of unresolved objects (SQL editor; docs/operations/storage-purge.md).
-- There is deliberately no way to drop them in bulk: an unresolved object leaves the queue only
-- back into it (retry), or one by one, named, as verified gone, with a reference to the evidence.
create function private.storage_purge_retry_unresolved()
returns integer
language sql
volatile
security definer
set search_path = ''
as $$
    with retried as (
        update private.storage_purge
        set unresolved_at = null, attempts = 0, next_attempt_at = pg_catalog.now(), last_error_class = null
        where unresolved_at is not null
        returning 1
    )
    select pg_catalog.count(*)::integer from retried
$$;

-- What is kept of an unresolved object recorded as verified gone: its hash, never its name, and the
-- owner's short reference to the evidence (e.g. "support ticket 1234"). The reference may name no
-- path or account (no "/", no UUID), so a record holds nothing that identifies a person. Kept 90
-- days from reconciled_at (owner decision 2026-12-16), long enough to review an incident and a
-- quarterly owner read, then deleted by private.expire_storage_purge_reconciled; the count stays in
-- storage_purge_runs.reconciled_total. Unresolved objects are never in this table.
create table private.storage_purge_reconciled (
    name_hash text primary key check (name_hash ~ '^[0-9a-f]{64}$'),
    unresolved_at timestamptz not null,
    reconciled_at timestamptz not null default pg_catalog.now(),
    evidence text not null check (evidence ~ '^[A-Za-z0-9 #:._-]{8,80}$' and evidence !~ '[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-')
);

create index storage_purge_reconciled_reconciled_at_idx on private.storage_purge_reconciled (reconciled_at);

revoke all on table private.storage_purge_reconciled from public, anon, authenticated, service_role;

-- All or nothing: every name must be an unresolved row of the bucket whose metadata is gone, or
-- nothing changes. The function cannot see the bytes; the evidence is the owner's to obtain.
create function private.storage_purge_reconcile_verified(p_bucket_id text, p_names text[], p_evidence text)
returns integer
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    v_count integer;
begin
    if p_evidence is null or p_evidence !~ '^[A-Za-z0-9 #:._-]{8,80}$' or p_evidence ~ '[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-' then
        raise exception 'a reference to the evidence is required' using errcode = '22023';
    end if;
    if p_names is null or pg_catalog.cardinality(p_names) = 0 or pg_catalog.cardinality(p_names) > 1000
       or array_position(p_names, null) is not null
       or (select pg_catalog.count(distinct n) from unnest(p_names) n) <> pg_catalog.cardinality(p_names) then
        raise exception 'between 1 and 1000 distinct object names are required' using errcode = '22023';
    end if;

    perform 1 from private.storage_purge q
    where q.bucket_id = p_bucket_id and q.name = any (p_names)
    for update;
    if (select pg_catalog.count(*) from private.storage_purge q
        where q.bucket_id = p_bucket_id and q.name = any (p_names) and q.unresolved_at is not null)
       <> pg_catalog.cardinality(p_names) then
        raise exception 'every name must be an unresolved object of the bucket' using errcode = '22023';
    end if;
    if exists (select 1 from storage.objects o where o.bucket_id = p_bucket_id and o.name = any (p_names)) then
        raise exception 'an object still has metadata: retry it instead' using errcode = '22023';
    end if;

    insert into private.storage_purge_reconciled (name_hash, unresolved_at, evidence)
    select private.storage_object_hash(q.bucket_id, q.name), q.unresolved_at, p_evidence
    from private.storage_purge q
    where q.bucket_id = p_bucket_id and q.name = any (p_names);
    delete from private.storage_purge q where q.bucket_id = p_bucket_id and q.name = any (p_names);
    get diagnostics v_count = row_count;
    update private.storage_purge_runs set reconciled_total = reconciled_total + v_count where id;
    return v_count;
end;
$$;

revoke all on function private.storage_purge_retry_unresolved() from public, anon, authenticated, service_role;
revoke all on function private.storage_purge_reconcile_verified(text, text[], text) from public, anon, authenticated, service_role;

-- Deletes reconciled records older than 90 days, at most [p_limit] per call, oldest first; a
-- backlog drains over the following days. Touches nothing else: not the unresolved rows, not the
-- counters. Returns how many went.
create function private.expire_storage_purge_reconciled(p_limit integer default 10000)
returns integer
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    v_count integer;
begin
    if p_limit is null or p_limit < 1 or p_limit > 100000 then
        raise exception 'limit out of range' using errcode = '22023';
    end if;
    delete from private.storage_purge_reconciled r
    where r.name_hash in (
        select o.name_hash from private.storage_purge_reconciled o
        where o.reconciled_at < pg_catalog.now() - interval '90 days'
        order by o.reconciled_at
        limit p_limit
    );
    get diagnostics v_count = row_count;
    return v_count;
end;
$$;

revoke all on function private.expire_storage_purge_reconciled(integer) from public, anon, authenticated, service_role;

create function public.storage_purge_health()
returns setof private.storage_purge_health
language sql
stable
security definer
set search_path = ''
as $$
    select * from private.storage_purge_health
$$;

revoke all on function public.storage_purge_claim(integer, integer) from public, anon, authenticated, service_role;
revoke all on function public.storage_purge_settle(uuid, jsonb) from public, anon, authenticated, service_role;
revoke all on function public.storage_purge_health() from public, anon, authenticated, service_role;
grant execute on function public.storage_purge_claim(integer, integer) to service_role;
grant execute on function public.storage_purge_settle(uuid, jsonb) to service_role;
grant execute on function public.storage_purge_health() to service_role;

-- ---------------------------------------------------------------------------------------------
-- The guard: no object a live row still names is deleted, by anyone
-- ---------------------------------------------------------------------------------------------

-- The lock an object's name is checked or taken under. A deletion takes it exclusively; a row that
-- starts to name the object takes it shared until it commits. So the guard either sees the new row
-- or runs before it, never between its check and its delete.
create function private.storage_object_lock_key(p_bucket_id text, p_name text)
returns bigint
language sql
immutable
set search_path = ''
as $$
    select pg_catalog.hashtextextended('storage-object:' || p_bucket_id || '/' || p_name, 0)
$$;

revoke all on function private.storage_object_lock_key(text, text) from public, anon, authenticated, service_role;

create function private.storage_object_named(p_bucket_id text, p_name text)
returns boolean
language plpgsql
volatile
security definer
set search_path = ''
as $$
begin
    if p_bucket_id = 'profile-avatars' then
        return exists (select 1 from public.profiles p where p.avatar_path = p_name);
    end if;
    -- Gift, idea, wish and person photos share the gift-photos bucket. A soft-deleted row names
    -- nothing: the app removes its photo once the deletion is pushed.
    return exists (select 1 from public.gifts g where g.photo_path = p_name and g.deleted_at is null)
        or exists (select 1 from public.gift_ideas i where i.photo_path = p_name and i.deleted_at is null)
        or exists (select 1 from public.wishes w where w.photo_path = p_name and w.deleted_at is null)
        or exists (select 1 from public.people p where p.photo_path = p_name and p.deleted_at is null);
end;
$$;

revoke all on function private.storage_object_named(text, text) from public, anon, authenticated, service_role;

-- Objects deleted while their account still exists, by the SHA-256 of bucket and name only: a name
-- holds the account's id, the hash does not give it back. Object names are fresh UUIDs, so a row
-- naming a tombstoned object is a stale reference, never an upload still to come (a row may name
-- its photo before the upload, the app's offline order). Kept 90 days.
create table private.storage_object_tombstones (
    name_hash text primary key check (name_hash ~ '^[0-9a-f]{64}$'),
    deleted_at timestamptz not null default pg_catalog.now()
);

create index storage_object_tombstones_deleted_at_idx on private.storage_object_tombstones (deleted_at);

revoke all on table private.storage_object_tombstones from public, anon, authenticated, service_role;

create function private.storage_object_hash(p_bucket_id text, p_name text)
returns text
language sql
immutable
set search_path = ''
as $$
    select pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p_bucket_id || '/' || p_name, 'UTF8')), 'hex')
$$;

revoke all on function private.storage_object_hash(text, text) from public, anon, authenticated, service_role;

-- Raises, rather than skipping the row: a released app's sweep lists pages of 100 and deletes each
-- until a page comes back short, so a silently kept page of 100 would loop for ever. The error ends
-- the whole delete statement, so nothing of that page goes.
create function private.guard_storage_object_delete()
returns trigger
language plpgsql
volatile
security definer
set search_path = ''
as $$
begin
    if old.bucket_id not in ('gift-photos', 'profile-avatars') then
        return old;
    end if;
    if not (select s.delete_guard_enabled from private.account_purge_settings s) then
        return old;
    end if;
    perform pg_catalog.pg_advisory_xact_lock(private.storage_object_lock_key(old.bucket_id, old.name));
    if private.storage_object_named(old.bucket_id, old.name) then
        raise exception 'storage object in use' using errcode = '42501';
    end if;
    -- Under the same lock: a row starting to name it after this commits sees the tombstone. The
    -- purge of a deleted account leaves none (no row of it can come back).
    if exists (select 1 from auth.users u where u.id::text = (storage.foldername(old.name))[1]) then
        insert into private.storage_object_tombstones (name_hash)
        values (private.storage_object_hash(old.bucket_id, old.name))
        on conflict (name_hash) do update set deleted_at = excluded.deleted_at;
    end if;
    return old;
end;
$$;

revoke all on function private.guard_storage_object_delete() from public, anon, authenticated, service_role;

create trigger guard_storage_object_delete
    before delete on storage.objects
    for each row execute function private.guard_storage_object_delete();

-- A row that starts naming an object already deleted is accepted, never refused: refusing a sync
-- push would strand the row's other changes (and a restored soft-deleted row) behind a photo that
-- is gone either way. So stale references are detected, not prevented, and the photo can be lost:
-- it is recorded (by hash) and counted, and the watchdog alerts on new ones still open after an
-- hour. The one recovery is the stale device's own pending upload of that photo, which brings the
-- bytes back under the same name and resolves the record (resolve_storage_tombstone).
create function private.count_dead_reference(p_bucket_id text, p_name text)
returns void
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    v_hash text;
begin
    v_hash := private.storage_object_hash(p_bucket_id, p_name);
    if exists (select 1 from private.storage_object_tombstones t where t.name_hash = v_hash) then
        insert into private.storage_dead_references (name_hash) values (v_hash)
        on conflict (name_hash) do update set detected_at = excluded.detected_at, resolved_at = null
        where private.storage_dead_references.resolved_at is not null;
        if found then
            update private.storage_purge_runs set dead_references_total = dead_references_total + 1 where id;
        end if;
    end if;
end;
$$;

revoke all on function private.count_dead_reference(text, text) from public, anon, authenticated, service_role;

-- An upload under a tombstoned name (a stale device uploading the photo its row names): the object
-- is back, so it is no longer deleted, and a stale reference to it is resolved.
create function private.resolve_storage_tombstone()
returns trigger
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    v_hash text;
begin
    if new.bucket_id not in ('gift-photos', 'profile-avatars') then
        return null;
    end if;
    v_hash := private.storage_object_hash(new.bucket_id, new.name);
    delete from private.storage_object_tombstones where name_hash = v_hash;
    update private.storage_dead_references set resolved_at = pg_catalog.now()
    where name_hash = v_hash and resolved_at is null;
    return null;
end;
$$;

revoke all on function private.resolve_storage_tombstone() from public, anon, authenticated, service_role;

create trigger resolve_storage_tombstone
    after insert on storage.objects
    for each row execute function private.resolve_storage_tombstone();

-- A row that starts naming an object: a new path, or a soft-deleted row coming back.
create function private.lock_named_photo()
returns trigger
language plpgsql
volatile
security definer
set search_path = ''
as $$
begin
    if new.photo_path is not null and new.deleted_at is null
       and (tg_op = 'INSERT'
            or new.photo_path is distinct from old.photo_path
            or old.deleted_at is not null) then
        perform pg_catalog.pg_advisory_xact_lock_shared(private.storage_object_lock_key('gift-photos', new.photo_path));
        perform private.count_dead_reference('gift-photos', new.photo_path);
    end if;
    return new;
end;
$$;

create function private.lock_named_avatar()
returns trigger
language plpgsql
volatile
security definer
set search_path = ''
as $$
begin
    if new.avatar_path is not null and (tg_op = 'INSERT' or new.avatar_path is distinct from old.avatar_path) then
        perform pg_catalog.pg_advisory_xact_lock_shared(private.storage_object_lock_key('profile-avatars', new.avatar_path));
        perform private.count_dead_reference('profile-avatars', new.avatar_path);
    end if;
    return new;
end;
$$;

revoke all on function private.lock_named_photo() from public, anon, authenticated, service_role;
revoke all on function private.lock_named_avatar() from public, anon, authenticated, service_role;

create trigger lock_named_photo before insert or update of photo_path, deleted_at on public.gifts
    for each row execute function private.lock_named_photo();
create trigger lock_named_photo before insert or update of photo_path, deleted_at on public.gift_ideas
    for each row execute function private.lock_named_photo();
create trigger lock_named_photo before insert or update of photo_path, deleted_at on public.wishes
    for each row execute function private.lock_named_photo();
create trigger lock_named_photo before insert or update of photo_path, deleted_at on public.people
    for each row execute function private.lock_named_photo();
create trigger lock_named_avatar before insert or update of avatar_path on public.profiles
    for each row execute function private.lock_named_avatar();

-- The guard looks a name up in every table on each delete. wishes has its index (20261117100000).
create index gifts_photo_path_idx on public.gifts (photo_path) where photo_path is not null;
create index gift_ideas_photo_path_idx on public.gift_ideas (photo_path) where photo_path is not null;
create index people_photo_path_idx on public.people (photo_path) where photo_path is not null;
create index profiles_avatar_path_idx on public.profiles (avatar_path) where avatar_path is not null;

-- ---------------------------------------------------------------------------------------------
-- Reading the own folders needs the account, like writing does
-- ---------------------------------------------------------------------------------------------

-- Stable: within one statement the answer does not change, and the policies evaluate it once.
create function public.own_storage_account_exists()
returns boolean
language sql
stable
security definer
set search_path = ''
as $$
    select exists (select 1 from auth.users u where u.id = (select auth.uid()))
$$;

revoke all on function public.own_storage_account_exists() from public, anon, authenticated, service_role;
grant execute on function public.own_storage_account_exists() to authenticated;

drop policy gift_photos_select_own on storage.objects;
drop policy profile_avatars_select_own on storage.objects;

create policy gift_photos_select_own on storage.objects
    for select to authenticated
    using (
        bucket_id = 'gift-photos'
        and (storage.foldername(name))[1] = (select auth.uid())::text
        and (select public.own_storage_account_exists())
    );

create policy profile_avatars_select_own on storage.objects
    for select to authenticated
    using (
        bucket_id = 'profile-avatars'
        and name ~ ('^' || (select auth.uid())::text || '/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.jpg$')
        and (select public.own_storage_account_exists())
    );

-- ---------------------------------------------------------------------------------------------
-- The deletion: everything in one transaction, objects queued
-- ---------------------------------------------------------------------------------------------

-- The body is 20261215120000's. With enqueue_enabled off (before the worker is live) it still
-- refuses while objects are left; with it on, it queues them instead.
create or replace function private.delete_account(p_user_id uuid)
returns void
language plpgsql
volatile
security definer
set search_path = ''
as $$
begin
    -- Two deletions of the same account run one after the other; the second finds nothing left.
    -- Every write of the account's objects holds this lock shared, so none is under way now, and
    -- none can commit before this transaction ends; after it, they find the account gone.
    perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(p_user_id::text, 0));

    if not exists (select 1 from auth.users u where u.id = p_user_id) then
        -- Already deleted: a retry after a lost answer succeeds and changes nothing.
        return;
    end if;

    if (select s.enqueue_enabled from private.account_purge_settings s) then
        insert into private.storage_purge (bucket_id, name)
        select o.bucket_id, o.name
        from storage.objects o
        where o.bucket_id in ('gift-photos', 'profile-avatars')
          and (storage.foldername(o.name))[1] = p_user_id::text
        on conflict (bucket_id, name) do nothing;
    elsif exists (
        select 1 from storage.objects o
        where o.bucket_id in ('gift-photos', 'profile-avatars')
          and (storage.foldername(o.name))[1] = p_user_id::text
    ) then
        raise exception 'storage not empty' using errcode = 'P0001';
    end if;

    -- Sharing first: reservations and memberships by the account, and on its lists.
    delete from public.wish_reservations
    where reserver_user_id = p_user_id
       or wishlist_id in (select l.id from public.wishlists l where l.owner_user_id = p_user_id);
    delete from public.wishlist_members where member_user_id = p_user_id or owner_user_id = p_user_id;
    delete from public.wishlist_invites where owner_user_id = p_user_id;
    delete from public.wishlist_recipient_invites where owner_user_id = p_user_id;

    -- Owned rows, children before the rows their same-owner foreign keys point to.
    delete from public.wishes where owner_user_id = p_user_id;
    delete from public.wishlists where owner_user_id = p_user_id;
    delete from public.gifts where owner_user_id = p_user_id;
    delete from public.gift_ideas where owner_user_id = p_user_id;
    delete from public.occasions where owner_user_id = p_user_id;
    delete from public.people where owner_user_id = p_user_id;
    delete from public.sync_mutations where owner_user_id = p_user_id;

    -- Other accounts' people linked to this one, as versioned changes their devices pull.
    update public.people
    set linked_user_id = null, last_mutation_id = pg_catalog.gen_random_uuid()
    where linked_user_id = p_user_id;

    -- Whatever route deleted it, its pending deletion requests are answered: the account is gone.
    update private.account_deletion_requests
    set state = 'deleted', user_id = null, decided_at = pg_catalog.now()
    where user_id = p_user_id and state = 'pending';
    -- Its devices' proofs are remembered as deleted, so another device can tell a deletion from a
    -- proof that is merely missing (a database restored to before it was registered).
    insert into private.deleted_account_proofs (proof_hash)
    select p.proof_hash from private.account_device_proofs p where p.user_id = p_user_id
    on conflict (proof_hash) do nothing;

    -- Last: the account itself. Its profile, identities, sessions, refresh tokens and device
    -- proofs cascade. storage.objects has no foreign key to auth.users (Storage migration
    -- 0017-drop-owner-foreign-key); the queued objects keep a stale owner until they are purged.
    delete from auth.users where id = p_user_id;
end;
$$;

revoke all on function private.delete_account(uuid) from public, anon, authenticated, service_role;

-- ---------------------------------------------------------------------------------------------
-- Deletion requests: an authoritative answer to "did my deletion happen?"
-- ---------------------------------------------------------------------------------------------

-- A lost answer, a gateway 5xx or a dropped session says nothing about whether the deletion
-- committed, and a device proof that stopped being live says the account is gone, not that this
-- request did it (a restore or another route can do the same). So the app names each deletion with
-- a random 32-byte secret, registers its SHA-256 while signed in, deletes with the secret, and asks
-- about the secret when it does not know. The question settles the request: a pending one is
-- abandoned there and then, so a deletion still on its way can no longer commit with it, and the
-- answer cannot change afterwards. Asking needs no session (the account may be gone) and only ever
-- touches a row its own secret names; rows are created only by a signed-in account, at most five
-- pending each. The account id goes with the account (cascade, or cleared at the deletion); what
-- stays is a hash and an outcome, deleted after 90 days (pending ones after 7).
create table private.account_deletion_requests (
    request_hash text primary key check (request_hash ~ '^[0-9a-f]{64}$'),
    user_id uuid references auth.users (id) on delete cascade,
    state text not null check (state in ('pending', 'deleted', 'abandoned')),
    created_at timestamptz not null default pg_catalog.now(),
    decided_at timestamptz,
    check ((state = 'pending') = (user_id is not null)),
    check ((state = 'pending') = (decided_at is null))
);

create index account_deletion_requests_user_id_idx on private.account_deletion_requests (user_id);
create index account_deletion_requests_created_at_idx on private.account_deletion_requests (created_at);

revoke all on table private.account_deletion_requests from public, anon, authenticated, service_role;

create function private.deletion_request_hash(p_request text)
returns text
language plpgsql
immutable
set search_path = ''
as $$
begin
    if p_request is null or p_request !~ '^[0-9a-f]{64}$' then
        raise exception 'invalid request' using errcode = '22023';
    end if;
    return pg_catalog.encode(pg_catalog.sha256(pg_catalog.decode(p_request, 'hex')), 'hex');
end;
$$;

revoke all on function private.deletion_request_hash(text) from public, anon, authenticated, service_role;

create function public.prepare_account_deletion(p_request_hash text)
returns void
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    v_uid uuid := auth.uid();
    v_owner uuid;
    v_state text;
begin
    if v_uid is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;
    if p_request_hash is null or p_request_hash !~ '^[0-9a-f]{64}$' then
        raise exception 'invalid request' using errcode = '22023';
    end if;
    perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('account_deletion_requests:' || v_uid::text, 0));

    select r.user_id, r.state into v_owner, v_state from private.account_deletion_requests r where r.request_hash = p_request_hash;
    if found then
        if v_state = 'pending' and v_owner = v_uid then
            return;  -- a retry after a lost answer
        end if;
        raise exception 'invalid request' using errcode = '22023';
    end if;
    if (select pg_catalog.count(*) from private.account_deletion_requests r where r.user_id = v_uid) >= 5 then
        raise exception 'too many deletion requests' using errcode = '54000';
    end if;
    -- A token outliving its deleted account fails here on the foreign key (23503).
    insert into private.account_deletion_requests (request_hash, user_id, state) values (p_request_hash, v_uid, 'pending');
end;
$$;

-- The released apps' call, unchanged: no request, so no receipt.
-- The new one: deletes only with a pending request of this account, and marks it deleted in the
-- same transaction. Asked again once it committed, it succeeds and changes nothing.
create function public.delete_my_account(p_request text)
returns void
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    v_uid uuid := auth.uid();
    v_hash text := private.deletion_request_hash(p_request);
    v_state text;
begin
    if v_uid is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;
    -- The account's lock first, as delete_account takes it: two requests of one account then
    -- run one after the other. Taking the request's row first would deadlock: the first deletion
    -- removing the account updates the second's request row while the second, holding that row,
    -- waits for the account's lock.
    perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(v_uid::text, 0));
    -- The row lock is what an outcome question waits on while this deletion runs.
    select r.state into v_state from private.account_deletion_requests r
    where r.request_hash = v_hash and (r.user_id = v_uid or r.state = 'deleted')
    for update;
    if v_state = 'deleted' then
        return;
    elsif v_state is distinct from 'pending' then
        raise exception 'deletion request not pending' using errcode = '55000';
    end if;
    update private.account_deletion_requests
    set state = 'deleted', user_id = null, decided_at = pg_catalog.now()
    where request_hash = v_hash;
    perform private.delete_account(v_uid);
end;
$$;

-- 'deleted' or 'not_deleted', both final; 'unknown' when no such request exists (never registered,
-- expired, or a database restored to before it was registered). An account deleted another way
-- answers its pending requests 'deleted' (delete_account).
create function public.account_deletion_outcome(p_request text)
returns text
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    v_hash text := private.deletion_request_hash(p_request);
    v_state text;
begin
    -- Waits for a deletion holding the row, then sees its outcome.
    update private.account_deletion_requests
    set state = 'abandoned', user_id = null, decided_at = pg_catalog.now()
    where request_hash = v_hash and state = 'pending';
    select r.state into v_state from private.account_deletion_requests r where r.request_hash = v_hash;
    return case v_state when 'deleted' then 'deleted' when 'abandoned' then 'not_deleted' else 'unknown' end;
end;
$$;

revoke all on function public.prepare_account_deletion(text) from public, anon, authenticated, service_role;
revoke all on function public.delete_my_account(text) from public, anon, authenticated, service_role;
revoke all on function public.account_deletion_outcome(text) from public, anon, authenticated, service_role;
grant execute on function public.prepare_account_deletion(text) to authenticated;
grant execute on function public.delete_my_account(text) to authenticated;
grant execute on function public.account_deletion_outcome(text) to anon, authenticated;

-- The proofs of deleted accounts, by hash only (no account id), so that another device of the
-- account can tell "deleted" from "unknown": a proof missing from both tables (a database restored
-- to before its registration, or a record past its keep) proves nothing, and the device keeps its
-- data. Kept 400 days: a device offline longer than that keeps its data signed out.
create table private.deleted_account_proofs (
    proof_hash text primary key check (proof_hash ~ '^[0-9a-f]{64}$'),
    deleted_at timestamptz not null default pg_catalog.now()
);

create index deleted_account_proofs_deleted_at_idx on private.deleted_account_proofs (deleted_at);

revoke all on table private.deleted_account_proofs from public, anon, authenticated, service_role;

-- The question every released app asks: true for a live account's proof, false only for a proof
-- recorded as deleted, null when neither (the device keeps its data: released apps purge only on
-- false and treat anything else as no answer, and ask again later). Before this, a proof that was
-- merely missing answered false, so a database restored to before a proof's registration would
-- have made that device delete live data. Accounts deleted before this migration have no record:
-- their devices keep their data, the safe side.
create or replace function public.device_proof_is_live(p_proof text)
returns boolean
language plpgsql
stable
security definer
set search_path = ''
as $$
declare
    v_hash text;
begin
    -- Malformed input is an error, never false: false is what lets a device delete its data.
    if p_proof is null or p_proof !~ '^[0-9a-f]{64}$' then
        raise exception 'invalid proof' using errcode = '22023';
    end if;
    v_hash := pg_catalog.encode(pg_catalog.sha256(pg_catalog.decode(p_proof, 'hex')), 'hex');
    if exists (select 1 from private.account_device_proofs p where p.proof_hash = v_hash) then
        return true;
    elsif exists (select 1 from private.deleted_account_proofs d where d.proof_hash = v_hash) then
        return false;
    end if;
    return null;
end;
$$;

create function private.expire_account_deletion_requests()
returns void
language sql
volatile
security definer
set search_path = ''
as $$
    delete from private.account_deletion_requests
    where (state = 'pending' and created_at < pg_catalog.now() - interval '7 days')
       or (state <> 'pending' and decided_at < pg_catalog.now() - interval '90 days');
    delete from private.storage_object_tombstones where deleted_at < pg_catalog.now() - interval '90 days';
    delete from private.storage_dead_references where detected_at < pg_catalog.now() - interval '90 days';
    delete from private.deleted_account_proofs where deleted_at < pg_catalog.now() - interval '400 days';
$$;

revoke all on function private.expire_account_deletion_requests() from public, anon, authenticated, service_role;

-- ---------------------------------------------------------------------------------------------
-- The schedule, and an alert independent of the worker
-- ---------------------------------------------------------------------------------------------

-- Every 5 minutes pg_cron asks the purge-storage function to run, with a trigger secret the
-- function checks before doing anything. That secret only starts a run; the Storage key never
-- leaves the function's environment. Both Vault secrets are set by the owner when the function is
-- deployed (docs/operations/storage-purge.md); until then nothing is sent.
create function private.request_storage_purge()
returns void
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    v_url text;
    v_secret text;
begin
    select s.decrypted_secret into v_url from vault.decrypted_secrets s where s.name = 'storage_purge_function_url';
    select s.decrypted_secret into v_secret from vault.decrypted_secrets s where s.name = 'storage_purge_trigger_secret';
    if v_url is null or v_url !~ '^https://' or v_secret is null or pg_catalog.length(v_secret) < 32 then
        return;
    end if;
    perform net.http_post(
        url := v_url,
        body := '{}'::jsonb,
        headers := pg_catalog.jsonb_build_object('Content-Type', 'application/json', 'x-purge-trigger', v_secret),
        -- Longer than the function's own hard deadline (105 s), so its answer is recorded.
        timeout_milliseconds := 120000);
end;
$$;

revoke all on function private.request_storage_purge() from public, anon, authenticated, service_role;

-- Hourly, in the database itself, so it still speaks when the worker or its schedule is gone: a
-- queue older than 24 hours, a stuck object, or no run for an hour while deletions queue objects
-- sends an email through the Resend key the invites already use, to the address in the Vault
-- secret storage_purge_alert_email; so do objects newly set aside as unresolved and stale
-- references newly left open. Counts only. An alert counts as sent only once Resend's API accepted
-- it (2xx, pg_net's response, read on the next run; acceptance, not proof it reached the inbox); a
-- failed or unanswered one is sent again an hour later. An accepted one is not repeated for a day
-- unless something new appears. Without either secret it stays silent, and the weekly
-- check (docs/operations/storage-purge.md) is what remains; its own heartbeat (last_run_at) is in
-- the health view either way. pg_net keeps the request headers, the Resend key included, in
-- net.http_request_queue only until it sends them, as for the invites.
create function private.storage_purge_watchdog()
returns boolean
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    v_health private.storage_purge_health;
    v_alert private.storage_purge_alerts;
    v_status integer;
    v_timed_out boolean;
    v_key text;
    v_to text;
    v_request bigint;
begin
    update private.storage_purge_alerts set last_run_at = pg_catalog.now() where id returning * into v_alert;

    if v_alert.pending_request_id is not null then
        select r.status_code, coalesce(r.timed_out, false) into v_status, v_timed_out
        from net._http_response r where r.id = v_alert.pending_request_id;
        if found then
            update private.storage_purge_alerts
            set pending_request_id = null,
                last_status = case when v_timed_out then 0 else coalesce(v_status, 0) end,
                last_accepted_at = case when not v_timed_out and v_status between 200 and 299
                                        then v_alert.last_attempt_at else last_accepted_at end
            where id
            returning * into v_alert;
        elsif v_alert.last_attempt_at < pg_catalog.now() - interval '1 hour' then
            -- pg_net keeps responses for hours, not forever: none by now counts as failed.
            update private.storage_purge_alerts set pending_request_id = null, last_status = -1
            where id
            returning * into v_alert;
        else
            return false;
        end if;
    end if;

    select * into v_health from private.storage_purge_health;
    if v_alert.last_attempt_at > pg_catalog.now() - interval '55 minutes' then
        return false;
    end if;
    if not (v_health.unresolved_new > 0 or v_health.dead_references_new > 0
            or ((v_health.queue_stale or v_health.worker_stale or v_health.stuck > 0)
                and coalesce(v_alert.last_accepted_at < pg_catalog.now() - interval '24 hours', true))) then
        return false;
    end if;
    select s.decrypted_secret into v_key from vault.decrypted_secrets s where s.name = 'resend_api_key';
    select s.decrypted_secret into v_to from vault.decrypted_secrets s where s.name = 'storage_purge_alert_email';
    if v_key is null or v_key = '' or v_to is null or v_to !~ '^[^@[:space:]]+@[^@[:space:]]+\.[^@[:space:]]+$' then
        return false;
    end if;
    select net.http_post(
        url := 'https://api.resend.com/emails',
        body := pg_catalog.jsonb_build_object(
            'from', 'Giftiary <no-reply@giftiary.app>',
            'to', pg_catalog.jsonb_build_array(v_to),
            'subject', 'Giftiary: storage purge needs attention',
            'text', pg_catalog.format(
                E'The account deletion Storage purge needs attention.\n\nqueued: %s\nstuck: %s\noldest (hours): %s\nsince last worker run (minutes): %s\nunresolved: %s (new: %s)\nstale references open: %s (new: %s)\n\nSee docs/operations/storage-purge.md.',
                v_health.queued, v_health.stuck, v_health.oldest_age_seconds / 3600,
                coalesce((v_health.since_last_run_seconds / 60)::text, 'never'),
                v_health.unresolved, v_health.unresolved_new, v_health.dead_references_open, v_health.dead_references_new)),
        headers := pg_catalog.jsonb_build_object(
            'Authorization', 'Bearer ' || v_key,
            'Content-Type', 'application/json'),
        timeout_milliseconds := 10000)
    into v_request;
    update private.storage_purge_alerts set pending_request_id = v_request, last_attempt_at = pg_catalog.now() where id;
    return true;
end;
$$;

revoke all on function private.storage_purge_watchdog() from public, anon, authenticated, service_role;

select cron.schedule('storage-purge', '*/5 * * * *', 'select private.request_storage_purge()');
select cron.schedule('storage-purge-watchdog', '17 * * * *', 'select private.storage_purge_watchdog()');
select cron.schedule('account-deletion-requests-expiry', '43 3 * * *', 'select private.expire_account_deletion_requests()');
select cron.schedule('reconciled-audit-expiry', '47 3 * * *', 'select private.expire_storage_purge_reconciled()');
