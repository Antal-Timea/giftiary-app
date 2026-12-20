-- The authoritative answer to "did my deletion happen?" (deletion requests), the tombstones that
-- tell a stale reference from a pending upload, the purge's handling of objects whose metadata is
-- already gone, and the watchdog's delivery tracking. The race of a late commit against the outcome
-- question needs two sessions: tools/storage-deletion/concurrency_check.py proves it.
-- psql prints a failing statement's SQLSTATE, the only part of an error CI reports.
\set VERBOSITY verbose
begin;
create extension if not exists pgtap with schema extensions;
select plan(92);
-- The deletes below stand for the Storage API's: its own guard against direct deletes
-- (storage.protect_delete, Storage migration 0055) lets one through only with this setting, as
-- the API sets it. PGlite's stub has no such guard.
set local storage.allow_delete_query = 'true';

create function pg_temp.as_user(id uuid) returns void language sql as $$
    select set_config('request.jwt.claims', json_build_object('sub', id, 'role', 'authenticated')::text, true)
$$;
grant execute on function pg_temp.as_user(uuid) to authenticated, anon;
create function pg_temp.h(secret text) returns text language sql immutable as $$
    select encode(sha256(decode(secret, 'hex')), 'hex')
$$;
grant execute on function pg_temp.h(text) to authenticated, anon;

insert into auth.users (id, email) values
    ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'alice@example.test'),
    ('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', 'bob@example.test'),
    ('cccccccc-cccc-4ccc-8ccc-cccccccccccc', 'carol@example.test'),
    ('dddddddd-dddd-4ddd-8ddd-dddddddddddd', 'dan@example.test');

-- ---- who may call what ----

select ok(has_function_privilege('authenticated', 'public.prepare_account_deletion(text)', 'execute')
      and not has_function_privilege('anon', 'public.prepare_account_deletion(text)', 'execute'),
    'only a signed-in account registers a deletion request');
select ok(has_function_privilege('anon', 'public.account_deletion_outcome(text)', 'execute')
      and has_function_privilege('authenticated', 'public.account_deletion_outcome(text)', 'execute'),
    'the outcome can be asked with no session');
select ok(
    (select bool_and(not has_table_privilege(r, t, 'select'))
     from unnest(array['anon', 'authenticated', 'service_role']) r,
          unnest(array['private.account_deletion_requests', 'private.storage_object_tombstones']) t),
    'no API role reads the requests or the tombstones');
select set_eq($$select jobname from cron.job where jobname = 'account-deletion-requests-expiry'$$,
    array['account-deletion-requests-expiry'], 'old requests and tombstones expire on a schedule');

-- ---- registering a request ----

set local role authenticated;
select pg_temp.as_user('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa');
select throws_ok($$select public.prepare_account_deletion('xyz')$$, '22023', null, 'a request hash must be 64 hex digits');
select lives_ok($$select public.prepare_account_deletion(pg_temp.h(repeat('a1', 32)))$$, 'Alice registers a request');
select lives_ok($$select public.prepare_account_deletion(pg_temp.h(repeat('a1', 32)))$$, 'again after a lost answer');
select pg_temp.as_user('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb');
select throws_ok($$select public.prepare_account_deletion(pg_temp.h(repeat('a1', 32)))$$, '22023', null,
    'Bob cannot take over Alice''s request');
select lives_ok($$select public.prepare_account_deletion(pg_temp.h(repeat('b' || n::text, 32))) from generate_series(1, 5) n$$,
    'Bob registers five');
select throws_ok($$select public.prepare_account_deletion(pg_temp.h(repeat('b6', 32)))$$, '54000', null, 'but no sixth');
reset role;
select is((select count(*)::int from private.account_deletion_requests where state = 'pending'), 6,
    'nothing is deleted by registering');

-- ---- deleting with a request ----

set local role authenticated;
select pg_temp.as_user('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa');
select throws_ok($$select public.delete_my_account(repeat('a2', 32))$$, '55000', null,
    'a request never registered deletes nothing');
select throws_ok($$select public.delete_my_account(repeat('b1', 32))$$, '55000', null, 'nor does another account''s');
select throws_ok($$select public.delete_my_account('not hex')$$, '22023', null, 'nor anything that is no request');
reset role;
select is((select count(*)::int from auth.users where id = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'), 1, 'Alice is still there');

-- A deletion that fails rolls its request back to pending: here Storage still holds an object and
-- the purge is not enabled yet.
insert into storage.objects (bucket_id, name) values ('gift-photos', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/a0000000-0000-4000-8000-000000000001.jpg');
set local role authenticated;
select pg_temp.as_user('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa');
select throws_ok($$select public.delete_my_account(repeat('a1', 32))$$, 'P0001', 'storage not empty',
    'a refused deletion');
reset role;
select is((select state from private.account_deletion_requests where request_hash = pg_temp.h(repeat('a1', 32))), 'pending',
    'leaves its request pending');

update private.account_purge_settings set enqueue_enabled = true;
set local role authenticated;
select pg_temp.as_user('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa');
select lives_ok($$select public.delete_my_account(repeat('a1', 32))$$, 'with the purge on, the request deletes Alice');
select lives_ok($$select public.delete_my_account(repeat('a1', 32))$$, 'asked again with her still-valid token, it succeeds');
reset role;
select is((select count(*)::int from auth.users where id = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'), 0, 'Alice is gone');
select results_eq(
    $$select state, user_id is null, decided_at is not null from private.account_deletion_requests where request_hash = pg_temp.h(repeat('a1', 32))$$,
    $$values ('deleted', true, true)$$,
    'her request records the deletion, without her id');

set local role anon;
select is(public.account_deletion_outcome(repeat('a1', 32)), 'deleted', 'the outcome, asked with no session: deleted');
select is(public.account_deletion_outcome(repeat('a1', 32)), 'deleted', 'and it stays so');
select is(public.account_deletion_outcome(repeat('ee', 32)), 'unknown', 'a request nobody registered is unknown');
select throws_ok($$select public.account_deletion_outcome('a1')$$, '22023', null, 'anything else is refused');
reset role;

-- ---- asking first settles the request: a deletion arriving later cannot use it ----

set local role anon;
select is(public.account_deletion_outcome(repeat('b1', 32)), 'not_deleted', 'Bob''s pending request, asked about: not deleted');
reset role;
set local role authenticated;
select pg_temp.as_user('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb');
select throws_ok($$select public.delete_my_account(repeat('b1', 32))$$, '55000', null, 'a deletion arriving after that is refused');
reset role;
select is((select count(*)::int from auth.users where id = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'), 1, 'and Bob stays');
set local role anon;
select is(public.account_deletion_outcome(repeat('b1', 32)), 'not_deleted', 'the answer does not change');
reset role;

-- Deleted another way (the released apps' call, or by email): his other requests are answered.
select private.delete_account('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb');
select is((select count(*)::int from private.account_deletion_requests where state = 'pending'), 0,
    'an account deleted another way leaves no pending request');
set local role anon;
select is(public.account_deletion_outcome(repeat('b2', 32)), 'deleted', 'its requests answer deleted: the account is gone');
select is(public.account_deletion_outcome(repeat('b1', 32)), 'not_deleted', 'an abandoned one keeps its answer');
reset role;
select is((select count(*)::int from private.account_deletion_requests
           where user_id in ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb')), 0,
    'no request row keeps a deleted account''s id');

update private.account_deletion_requests set decided_at = now() - interval '91 days' where request_hash = pg_temp.h(repeat('a1', 32));
select private.expire_account_deletion_requests();
select is((select count(*)::int from private.account_deletion_requests where request_hash = pg_temp.h(repeat('a1', 32))), 0,
    'a decided request is kept 90 days');

-- ---- tombstones: a stale reference is told from an upload still to come ----

insert into storage.objects (bucket_id, name) values
    ('gift-photos', 'cccccccc-cccc-4ccc-8ccc-cccccccccccc/c0000000-0000-4000-8000-000000000001.jpg'),
    ('gift-photos', 'cccccccc-cccc-4ccc-8ccc-cccccccccccc/c0000000-0000-4000-8000-000000000002.jpg');
insert into public.people (id, owner_user_id, name, photo_path, last_mutation_id) values
    ('c1000000-0000-4000-8000-000000000001', 'cccccccc-cccc-4ccc-8ccc-cccccccccccc', 'Cleo',
     'cccccccc-cccc-4ccc-8ccc-cccccccccccc/c0000000-0000-4000-8000-000000000001.jpg', gen_random_uuid());
-- Cleo's photo is replaced on one device, and the old one deleted.
update public.people set photo_path = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc/c0000000-0000-4000-8000-000000000002.jpg',
    last_mutation_id = gen_random_uuid() where id = 'c1000000-0000-4000-8000-000000000001';
delete from storage.objects where name = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc/c0000000-0000-4000-8000-000000000001.jpg';
select is((select count(*)::int from private.storage_object_tombstones
           where name_hash = encode(sha256(convert_to('gift-photos/cccccccc-cccc-4ccc-8ccc-cccccccccccc/c0000000-0000-4000-8000-000000000001.jpg', 'UTF8')), 'hex')),
    1, 'a deleted object of a live account leaves a tombstone');
select is((select count(*)::int from private.storage_object_tombstones t where t.name_hash ~ 'cccccccc'), 0,
    'which is a hash: it holds no name or account id');

select is((select dead_references_total from private.storage_purge_runs), 0::bigint, 'no stale reference yet');
-- A row that names a photo before it is uploaded (the app's offline order): accepted, not counted.
insert into public.people (id, owner_user_id, name, photo_path, last_mutation_id) values
    ('c1000000-0000-4000-8000-000000000002', 'cccccccc-cccc-4ccc-8ccc-cccccccccccc', 'Cody',
     'cccccccc-cccc-4ccc-8ccc-cccccccccccc/c0000000-0000-4000-8000-000000000003.jpg', gen_random_uuid());
select is((select dead_references_total from private.storage_purge_runs), 0::bigint,
    'a row naming a photo not uploaded yet is no stale reference');
-- A stale device pushes the old photo back.
select lives_ok($$update public.people set photo_path = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc/c0000000-0000-4000-8000-000000000001.jpg',
    last_mutation_id = gen_random_uuid() where id = 'c1000000-0000-4000-8000-000000000001'$$,
    'a stale push naming a deleted photo is accepted (its other changes are not stranded)');
select is((select dead_references_total from private.storage_purge_runs), 1::bigint, 'and counted');
select is((select dead_references_total from private.storage_purge_health), 1::bigint, 'in the health check');
select is((select dead_references_open from private.storage_purge_health), 1, 'and kept open, by hash');
select lives_ok($$update public.people set photo_path = photo_path, last_mutation_id = gen_random_uuid()
    where id = 'c1000000-0000-4000-8000-000000000001'$$, 'a later push of the same row');
select is((select dead_references_total from private.storage_purge_runs), 1::bigint, 'is not counted again');
update private.storage_purge_alerts set last_accepted_at = null;
update private.storage_dead_references set detected_at = now() - interval '2 hours';
select is((select dead_references_new from private.storage_purge_health), 1, 'an hour on, it is new for the watchdog');
-- The stale device's own pending upload brings the photo back under that name.
insert into storage.objects (bucket_id, name) values ('gift-photos', 'cccccccc-cccc-4ccc-8ccc-cccccccccccc/c0000000-0000-4000-8000-000000000001.jpg');
select results_eq($$select dead_references_open, dead_references_new, dead_references_total from private.storage_purge_health$$,
    $$values (0, 0, 1::bigint)$$, 'the upload resolves it; the total keeps the count');
select is((select count(*)::int from private.storage_object_tombstones
           where name_hash = encode(sha256(convert_to('gift-photos/cccccccc-cccc-4ccc-8ccc-cccccccccccc/c0000000-0000-4000-8000-000000000001.jpg', 'UTF8')), 'hex')),
    0, 'and the photo is no longer tombstoned');

-- The purge of a deleted account leaves no tombstone.
insert into storage.objects (bucket_id, name) values ('gift-photos', 'dddddddd-dddd-4ddd-8ddd-dddddddddddd/d0000000-0000-4000-8000-000000000001.jpg');
select private.delete_account('dddddddd-dddd-4ddd-8ddd-dddddddddddd');
delete from storage.objects where name = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd/d0000000-0000-4000-8000-000000000001.jpg';
select is((select count(*)::int from private.storage_object_tombstones
           where name_hash = encode(sha256(convert_to('gift-photos/dddddddd-dddd-4ddd-8ddd-dddddddddddd/d0000000-0000-4000-8000-000000000001.jpg', 'UTF8')), 'hex')),
    0, 'the purge of a deleted account leaves no tombstone');

-- ---- an object whose metadata is already gone: set aside, never counted as purged ----

delete from private.storage_purge;
insert into private.storage_purge (bucket_id, name) values ('gift-photos', 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee/e0000000-0000-4000-8000-000000000001.jpg');
create temp table m1 on commit drop as select * from public.storage_purge_claim(10, 300);
select results_eq(
    $$select purged, failed, unresolved from public.storage_purge_settle((select lease_id from m1 limit 1),
        jsonb_build_array(jsonb_build_object('bucket_id', 'gift-photos', 'name', 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee/e0000000-0000-4000-8000-000000000001.jpg', 'removed', false)))$$,
    $$values (0, 1, 0)$$,
    'nothing removed and no metadata: not purged, retried');
select is((select last_error_class from private.storage_purge), 'metadata_gone', 'classed as such');
update private.storage_purge set next_attempt_at = now(), attempts = 2;
create temp table m3 on commit drop as select * from public.storage_purge_claim(10, 300);
select results_eq(
    $$select purged, failed, unresolved from public.storage_purge_settle((select lease_id from m3 limit 1),
        jsonb_build_array(jsonb_build_object('bucket_id', 'gift-photos', 'name', 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee/e0000000-0000-4000-8000-000000000001.jpg', 'removed', false)))$$,
    $$values (0, 0, 1)$$,
    'on the third claim it is set aside as unresolved, not purged');
select results_eq(
    $$select (select count(*)::int from private.storage_purge where unresolved_at is not null), queued, unresolved, unresolved_total, last_purged
      from private.storage_purge_health$$,
    $$values (1, 0, 1, 1::bigint, 0)$$,
    'it stays in the table, out of the queue, counted on its own');
select is((select count(*)::int from public.storage_purge_claim(10, 300)), 0, 'the worker no longer claims it');
update private.storage_purge set unresolved_at = now() - interval '2 minutes';
update private.storage_purge_alerts set last_accepted_at = now() - interval '1 minute';
select is((select unresolved_new from private.storage_purge_health), 0, 'set aside before the last accepted alert: not new');
update private.storage_purge_alerts set last_accepted_at = null;
select is((select unresolved_new from private.storage_purge_health), 1, 'otherwise new for the watchdog');
select is(private.storage_purge_retry_unresolved(), 1, 'the owner can put it back in the queue');
select results_eq($$select unresolved_at is null, attempts, next_attempt_at <= now() from private.storage_purge$$,
    $$values (true, 0, true)$$, 'as new and due');
update private.storage_purge set unresolved_at = now(), last_error_class = 'unresolved';
insert into private.storage_purge (bucket_id, name) values ('gift-photos', 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee/e0000000-0000-4000-8000-000000000002.jpg');
select throws_ok(
    $$select private.storage_purge_reconcile_verified('gift-photos', array['eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee/e0000000-0000-4000-8000-000000000001.jpg'], '')$$,
    '22023', null, 'reconciling needs a reference to the evidence');
select throws_ok(
    $$select private.storage_purge_reconcile_verified('gift-photos', array[]::text[], 'support ticket 1234')$$,
    '22023', null, 'and names: there is no bulk forgetting');
select throws_ok(
    $$select private.storage_purge_reconcile_verified('gift-photos', array['eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee/e0000000-0000-4000-8000-000000000001.jpg', 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee/e0000000-0000-4000-8000-000000000002.jpg'], 'support ticket 1234')$$,
    '22023', null, 'every name must be unresolved, or nothing happens');
-- Outside any account folder, so no account guard is involved in giving it metadata.
insert into private.storage_purge (bucket_id, name, unresolved_at) values ('gift-photos', 'loose/g.jpg', now());
insert into storage.objects (bucket_id, name) values ('gift-photos', 'loose/g.jpg');
select throws_ok(
    $$select private.storage_purge_reconcile_verified('gift-photos', array['loose/g.jpg'], 'support ticket 1234')$$,
    '22023', null, 'an object whose metadata exists is retried, never recorded as gone');
select results_eq($$select count(*)::int as total, count(unresolved_at)::int as set_aside from private.storage_purge$$,
    $$values (3, 2)$$, 'the refusals changed nothing');
select is(private.storage_purge_reconcile_verified('gift-photos', array['eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee/e0000000-0000-4000-8000-000000000001.jpg'], 'support ticket 1234'), 1,
    'a named unresolved object is recorded as verified gone');
select results_eq($$select (select count(*)::int from private.storage_purge where unresolved_at is not null), queued,
        reconciled_total, unresolved_total, last_purged from private.storage_purge_health$$,
    $$values (1, 1, 1::bigint, 1::bigint, 0)$$, 'counted apart, never as purged; the other objects are untouched');
select results_eq(
    $$select name_hash = private.storage_object_hash('gift-photos', 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee/e0000000-0000-4000-8000-000000000001.jpg'), evidence, unresolved_at is not null
      from private.storage_purge_reconciled$$,
    $$values (true, 'support ticket 1234', true)$$, 'its record keeps the hash and the evidence, never the name');
select is((select count(*)::int from pg_proc where proname = 'storage_purge_accept_unresolved'), 0,
    'there is no operation that drops unresolved objects wholesale');
select ok(
    (select bool_and(not has_function_privilege(r, f, 'execute'))
     from unnest(array['anon', 'authenticated', 'service_role']) r,
          unnest(array['private.storage_purge_retry_unresolved()', 'private.storage_purge_reconcile_verified(text, text[], text)']) f),
    'only the owner, in the SQL editor, reconciles');

-- ---- the evidence reference names nobody; the records expire after 90 days ----

select throws_ok(
    $$select private.storage_purge_reconcile_verified('gift-photos', array['x'], 'see eeeeeeee/e1.jpg')$$,
    '22023', null, 'a reference with a path is refused');
select throws_ok(
    $$select private.storage_purge_reconcile_verified('gift-photos', array['x'], 'account eeeeeeee-eeee-4eee')$$,
    '22023', null, 'and one with an account id');
insert into private.storage_purge_reconciled (name_hash, unresolved_at, reconciled_at, evidence) values
    (repeat('1', 64), now() - interval '100 days', now() - interval '90 days 1 minute', 'support ticket 1'),
    (repeat('2', 64), now() - interval '100 days', now() - interval '89 days 23 hours 59 minutes', 'support ticket 2'),
    (repeat('3', 64), now() - interval '300 days', now() - interval '200 days', 'support ticket 3');
select throws_ok($$select private.expire_storage_purge_reconciled(0)$$, '22023', 'limit out of range', 'a cleanup removes at least one');
select is(private.expire_storage_purge_reconciled(1), 1, 'a cleanup removes at most its limit');
select is((select count(*)::int from private.storage_purge_reconciled where name_hash = repeat('3', 64)), 0, 'oldest first');
select is(private.expire_storage_purge_reconciled(), 1, 'the next run removes the rest past 90 days');
select is(private.expire_storage_purge_reconciled(), 0, 'and a run after that removes nothing');
select results_eq(
    $$select (select count(*)::int from private.storage_purge_reconciled), (select count(*)::int from private.storage_purge where unresolved_at is not null), reconciled_total
      from private.storage_purge_health$$,
    $$values (2, 1, 1::bigint)$$, 'records younger than 90 days, every unresolved object and the count stay');
select set_eq($$select jobname from cron.job where jobname = 'reconciled-audit-expiry'$$,
    array['reconciled-audit-expiry'], 'the cleanup runs daily');
select ok(
    (select bool_and(not has_function_privilege(r, 'private.expire_storage_purge_reconciled(integer)', 'execute'))
     from unnest(array['anon', 'authenticated', 'service_role']) r),
    'no API role runs it');
delete from private.storage_purge;
delete from storage.objects where name = 'loose/g.jpg';

-- ---- another device's proof: live, deleted, or no answer ----

insert into auth.users (id, email) values ('99999999-9999-4999-8999-999999999999', 'ivy@example.test');
insert into private.account_device_proofs (proof_hash, user_id) values
    (pg_temp.h(repeat('9a', 32)), '99999999-9999-4999-8999-999999999999');
set local role anon;
select is(public.device_proof_is_live(repeat('9a', 32)), true, 'a registered proof of a live account: true');
select is(public.device_proof_is_live(repeat('9b', 32)), null::boolean,
    'a proof in neither record (a restore to before its registration): no answer, so no device purges');
reset role;
select private.delete_account('99999999-9999-4999-8999-999999999999');
set local role anon;
select is(public.device_proof_is_live(repeat('9a', 32)), false, 'after the deletion: false, the only answer that purges');
reset role;
select ok((select count(*) = 1 from private.deleted_account_proofs) and not exists (
    select 1 from information_schema.columns where table_schema = 'private' and table_name = 'deleted_account_proofs' and column_name like '%user%'),
    'the record holds the hash only, no account id');
delete from private.account_device_proofs;
insert into private.deleted_account_proofs (proof_hash, deleted_at) values (pg_temp.h(repeat('9c', 32)), now() - interval '401 days');
select private.expire_account_deletion_requests();
select is((select count(*)::int from private.deleted_account_proofs where proof_hash = pg_temp.h(repeat('9c', 32))), 0,
    'a record is kept 400 days');

-- ---- the watchdog: heartbeat, and an alert counts only once Resend accepted it ----

update private.storage_purge_alerts set last_run_at = null;
select is((select watchdog_stale from private.storage_purge_health), true, 'a watchdog that never ran is flagged');
select private.storage_purge_watchdog();
select is((select watchdog_stale from private.storage_purge_health), false, 'each run is its heartbeat');
-- Something needs attention, and the alert secrets exist.
insert into private.storage_purge (bucket_id, name, attempts) values ('gift-photos', 'ffffffff-ffff-4fff-8fff-ffffffffffff/f0000000-0000-4000-8000-000000000001.jpg', 10);
-- Through vault.create_secret, as the runbook does: a direct insert into vault.secrets needs
-- vault._crypto_aead_det_noncegen, revoked from PUBLIC (vault 0.3.0), so it fails for postgres.
select vault.create_secret('re_test_only', 'resend_api_key');
select vault.create_secret('owner@example.test', 'storage_purge_alert_email');
select is(private.storage_purge_watchdog(), true, 'an alert goes out');
select is(private.storage_purge_watchdog(), false, 'not again while its answer is pending');
insert into net._http_response (id, status_code, timed_out) values ((select pending_request_id from private.storage_purge_alerts), 500, false);
select private.storage_purge_watchdog();
select results_eq($$select last_status, last_accepted_at is null, pending_request_id is null from private.storage_purge_alerts$$,
    $$values (500, true, true)$$, 'a 500 from the mail service is recorded as not accepted');
update private.storage_purge_alerts set last_attempt_at = now() - interval '1 hour';
select is(private.storage_purge_watchdog(), true, 'so it is sent again an hour later');
insert into net._http_response (id, status_code, timed_out) values ((select pending_request_id from private.storage_purge_alerts), 200, false);
update private.storage_purge_alerts set last_attempt_at = now() - interval '2 hours';
select is(private.storage_purge_watchdog(), false, 'once accepted');
select results_eq($$select last_status, last_accepted_at is not null from private.storage_purge_alerts$$,
    $$values (200, true)$$, 'it is recorded as accepted by Resend (not as read), and not repeated within the day');
-- Something new: an object set aside after that alert.
insert into private.storage_purge (bucket_id, name, attempts, unresolved_at) values
    ('gift-photos', 'ffffffff-ffff-4fff-8fff-ffffffffffff/f0000000-0000-4000-8000-000000000002.jpg', 3, now());
update private.storage_purge_alerts set last_attempt_at = now() - interval '2 hours';
select is(private.storage_purge_watchdog(), true, 'a newly unresolved object is alerted on within the day');
select ok((select convert_from(body, 'UTF8') ~ 'unresolved: 1 \(new: 1\)' and convert_from(body, 'UTF8') !~ 'ffffffff'
           from net.http_request_queue where url = 'https://api.resend.com/emails' order by id desc limit 1),
    'the email counts it, naming nothing');

select * from finish();
rollback;
