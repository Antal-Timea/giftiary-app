-- Account deletion with the server-side Storage purge: the queue filled in the deleting
-- transaction, the worker's lease and settle, the delete guard, reads after the deletion, health
-- and alerting. Concurrency (a write or a new reference during a deletion) needs two sessions and
-- the real Storage API: tools/storage-deletion proves it against a local stack, not here.
-- psql prints a failing statement's SQLSTATE, the only part of an error CI reports.
\set VERBOSITY verbose
begin;
create extension if not exists pgtap with schema extensions;
select plan(65);
-- The deletes below stand for the Storage API's: its own guard against direct deletes
-- (storage.protect_delete, Storage migration 0055) lets one through only with this setting, as
-- the API sets it. PGlite's stub has no such guard.
set local storage.allow_delete_query = 'true';

create function pg_temp.as_user(id uuid) returns void language sql as $$
    select set_config('request.jwt.claims', json_build_object('sub', id, 'role', 'authenticated')::text, true)
$$;
grant execute on function pg_temp.as_user(uuid) to authenticated, anon;

insert into auth.users (id, email) values
    ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'alice@example.test'),
    ('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', 'bob@example.test'),
    ('cccccccc-cccc-4ccc-8ccc-cccccccccccc', 'carol@example.test');

-- ---- who may call what ----

select ok(
    (select bool_and(has_function_privilege('service_role', f, 'execute'))
     from unnest(array['public.storage_purge_claim(integer, integer)', 'public.storage_purge_settle(uuid, jsonb)',
                       'public.storage_purge_health()']) f),
    'the worker''s key may claim, settle and read the health');
select ok(
    (select bool_and(not has_function_privilege(r, f, 'execute'))
     from unnest(array['anon', 'authenticated']) r,
          unnest(array['public.storage_purge_claim(integer, integer)', 'public.storage_purge_settle(uuid, jsonb)',
                       'public.storage_purge_health()']) f),
    'no user may');
select ok(
    (select bool_and(not has_table_privilege(r, t, 'select'))
     from unnest(array['anon', 'authenticated', 'service_role']) r,
          unnest(array['private.storage_purge', 'private.account_purge_settings', 'private.storage_purge_runs',
                       'private.storage_purge_health', 'private.storage_purge_alerts']) t),
    'no API role reads the queue, the switches or the health directly');
select ok(
    (select bool_and(not has_function_privilege(r, f, 'execute'))
     from unnest(array['anon', 'authenticated', 'service_role']) r,
          unnest(array['private.request_storage_purge()', 'private.storage_purge_watchdog()',
                       'private.guard_storage_object_delete()', 'private.storage_purge_backoff(integer)']) f),
    'nor runs the schedule, the watchdog or the guard');
select set_eq($$select jobname from cron.job where jobname like 'storage-purge%'$$,
    array['storage-purge', 'storage-purge-watchdog'], 'the worker and the watchdog are scheduled');
select is((select delete_guard_enabled from private.account_purge_settings), true, 'the guard starts on');

-- ---- fixture: Alice and Bob have photos, rows naming some of them, and Carol is a guest of Alice ----

insert into public.people (id, owner_user_id, name, photo_path, last_mutation_id) values
    ('a1000000-0000-4000-8000-000000000001', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'Ann',
     'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000001.jpg', gen_random_uuid()),
    ('b1000000-0000-4000-8000-000000000001', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', 'Ben',
     'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000001.jpg', gen_random_uuid()),
    ('b1000000-0000-4000-8000-000000000002', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', 'Bea',
     'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000003.jpg', gen_random_uuid());
update public.people set deleted_at = now(), last_mutation_id = gen_random_uuid()
where id = 'b1000000-0000-4000-8000-000000000002';
update public.profiles set avatar_path = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/30000000-0000-4000-8000-000000000001.jpg'
where id = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
insert into public.wishlists (id, owner_user_id, name, last_mutation_id) values
    ('a2000000-0000-4000-8000-000000000001', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'Alice''s list', gen_random_uuid());
insert into public.wishes (id, owner_user_id, wishlist_id, name, photo_path, last_mutation_id) values
    ('a3000000-0000-4000-8000-000000000001', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'a2000000-0000-4000-8000-000000000001',
     'Lamp', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000002.jpg', gen_random_uuid());
insert into public.wishlist_members (wishlist_id, owner_user_id, member_user_id)
values ('a2000000-0000-4000-8000-000000000001', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'cccccccc-cccc-4ccc-8ccc-cccccccccccc');

insert into storage.objects (bucket_id, name) values
    ('gift-photos', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000001.jpg'),
    ('gift-photos', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000002.jpg'),
    ('gift-photos', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000003.jpg'),
    ('gift-photos', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/old/10000000-0000-4000-8000-000000000004.jpg'),
    ('profile-avatars', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/30000000-0000-4000-8000-000000000009.jpg'),
    ('gift-photos', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000001.jpg'),
    ('gift-photos', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000002.jpg'),
    ('gift-photos', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000003.jpg'),
    ('profile-avatars', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/30000000-0000-4000-8000-000000000001.jpg'),
    ('profile-avatars', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/30000000-0000-4000-8000-000000000002.jpg');

-- ---- the guard ----

select pg_temp.as_user('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb');
set local role authenticated;
select throws_ok(
    $$delete from storage.objects where name = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000001.jpg'$$,
    '42501', 'storage object in use', 'Bob cannot delete the photo his person still shows');
select throws_ok(
    $$delete from storage.objects where name = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/30000000-0000-4000-8000-000000000001.jpg'$$,
    '42501', 'storage object in use', 'nor the avatar his profile shows');
-- A released app's sweep deletes a page of names in one request: one named object stops it all.
select throws_ok(
    $$delete from storage.objects where bucket_id = 'gift-photos' and name like 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/%'$$,
    '42501', 'storage object in use', 'a sweep of his folder fails as a whole');
select is((select count(*)::int from storage.objects where name like 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/%'), 5,
    'and removes nothing');
select lives_ok(
    $$delete from storage.objects where name = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000002.jpg'$$,
    'an object no row names is deleted as before');
select lives_ok(
    $$delete from storage.objects where name = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000003.jpg'$$,
    'and so is one only a deleted person named');
select lives_ok(
    $$delete from storage.objects where name = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/30000000-0000-4000-8000-000000000002.jpg'$$,
    'and an avatar the profile no longer shows');
reset role;

-- The app replaces a photo: the row names the new one first, then the old one goes.
update public.people set photo_path = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000002.jpg',
    last_mutation_id = gen_random_uuid()
where id = 'b1000000-0000-4000-8000-000000000001';
select pg_temp.as_user('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb');
set local role authenticated;
select lives_ok(
    $$delete from storage.objects where name = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000001.jpg'$$,
    'after a replacement the old photo is deleted');
reset role;

set local role service_role;
select throws_ok(
    $$delete from storage.objects where name = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/30000000-0000-4000-8000-000000000001.jpg'$$,
    '42501', 'storage object in use', 'no role is exempt: the service key cannot delete a named object either');
reset role;
select throws_ok(
    $$delete from storage.objects where name = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/30000000-0000-4000-8000-000000000001.jpg'$$,
    '42501', 'storage object in use', 'nor the database owner');

select is(
    (select count(*)::int from pg_trigger
     where tgname in ('lock_named_photo', 'lock_named_avatar') and not tgisinternal and tgenabled = 'O'
       and tgrelid in ('public.gifts'::regclass, 'public.gift_ideas'::regclass, 'public.wishes'::regclass,
                       'public.people'::regclass, 'public.profiles'::regclass)),
    5, 'a row starting to name an object takes the object''s lock, in every table that names one');
select is(
    (select count(*)::int from pg_indexes where schemaname = 'public'
       and indexname in ('gifts_photo_path_idx', 'gift_ideas_photo_path_idx', 'wishes_photo_path_idx',
                         'people_photo_path_idx', 'profiles_avatar_path_idx')),
    5, 'and the guard''s lookups are indexed');

-- ---- reading Alice's photos before her deletion ----

select pg_temp.as_user('cccccccc-cccc-4ccc-8ccc-cccccccccccc');
set local role authenticated;
select is((select count(*)::int from storage.objects where bucket_id = 'gift-photos'), 1, 'Carol, Alice''s guest, reads the wish photo');
reset role;

-- ---- a deletion that fails part way leaves nothing behind ----

update private.account_purge_settings set enqueue_enabled = true;
create function public.fail_user_delete() returns trigger language plpgsql as $$
begin
    raise exception 'forced failure' using errcode = 'XX000';
end $$;
create trigger fail_user_delete before delete on auth.users for each row execute function public.fail_user_delete();
select pg_temp.as_user('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa');
set local role authenticated;
select throws_ok($$select public.delete_my_account()$$, 'XX000', 'forced failure', 'a deletion failing at its last step');
reset role;
select is((select count(*)::int from private.storage_purge), 0, 'queues nothing');
select is((select count(*)::int from public.people where owner_user_id = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'), 1, 'and deletes no row');
drop trigger fail_user_delete on auth.users;
drop function public.fail_user_delete();

-- ---- the deletion queues the account's objects in the same transaction ----

select pg_temp.as_user('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa');
set local role authenticated;
select lives_ok($$select public.delete_my_account()$$, 'with the purge enabled, Alice deletes her account, photos and all');
reset role;
select is((select count(*)::int from auth.users where id = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'), 0, 'her account is gone');
select is((select count(*)::int from public.people where owner_user_id = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'), 0, 'and her rows');
select set_eq($$select bucket_id || ':' || name from private.storage_purge$$,
    array['gift-photos:aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000001.jpg',
          'gift-photos:aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000002.jpg',
          'gift-photos:aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000003.jpg',
          'gift-photos:aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/old/10000000-0000-4000-8000-000000000004.jpg',
          'profile-avatars:aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/30000000-0000-4000-8000-000000000009.jpg'],
    'every object of hers is queued, sub-folders and avatar included, and nobody else''s');

select pg_temp.as_user('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa');
set local role authenticated;
select lives_ok($$select public.delete_my_account()$$, 'asking again with her still-valid token succeeds');
select is((select count(*)::int from storage.objects), 0, 'that token reads none of her objects any more');
select throws_ok(
    $$insert into storage.objects (bucket_id, name) values ('gift-photos', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000005.jpg')$$,
    '42501', null, 'nor uploads one');
reset role;
select is((select count(*)::int from private.storage_purge), 5, 'the retry queues nothing twice');
select lives_ok($$select private.delete_account('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa')$$, 'the by-email path for a deleted account does nothing');

select pg_temp.as_user('cccccccc-cccc-4ccc-8ccc-cccccccccccc');
set local role authenticated;
select is((select count(*)::int from storage.objects where bucket_id = 'gift-photos'), 0, 'Carol, her guest, reads nothing of Alice''s any more');
reset role;

-- ---- the worker: lease, settle, backoff ----

set local role service_role;
create temp table claim1 on commit drop as select * from public.storage_purge_claim(3, 300);
reset role;
select is((select count(*)::int from claim1), 3, 'the worker leases at most the batch it asks for');
select is((select count(distinct lease_id)::int from claim1), 1, 'under one lease');
select is((select count(*)::int from private.storage_purge where lease_id is not null and attempts = 1), 3, 'each counted as an attempt');
set local role service_role;
create temp table claim2 on commit drop as select * from public.storage_purge_claim(100, 300);
reset role;
select is((select count(*)::int from claim2), 2, 'a second worker gets only what is not leased');
select is((select count(*)::int from claim1 c1 join claim2 c2 using (bucket_id, name)), 0, 'never the same object');

set local role service_role;
select throws_ok($$select * from public.storage_purge_claim(0, 300)$$, '22023', 'limit out of range', 'a batch is at least one');
select throws_ok($$select * from public.storage_purge_claim(101, 300)$$, '22023', 'limit out of range', 'and at most 100');
select throws_ok($$select * from public.storage_purge_claim(10, 5)$$, '22023', 'lease out of range', 'a lease is at least 30 seconds');
reset role;

-- The Storage API removes two objects of the first batch; the third call failed.
delete from storage.objects where name in (
    select name from claim1 order by name limit 2);
create temp table results1 on commit drop as
select jsonb_agg(jsonb_build_object('bucket_id', c.bucket_id, 'name', c.name, 'removed', true)) as r
from (select * from claim1 order by name limit 2) c;
grant select on results1 to service_role;
set local role service_role;
select results_eq(
    $$select purged, failed from public.storage_purge_settle(
        (select lease_id from claim1 limit 1),
        (select r from results1) || jsonb_build_array(jsonb_build_object(
            'bucket_id', (select bucket_id from claim1 order by name offset 2 limit 1),
            'name', (select name from claim1 order by name offset 2 limit 1),
            'removed', false, 'error_class', 'server')))$$,
    $$values (2, 1)$$,
    'settling forgets the two objects that are gone and releases the failed one');
reset role;
select is((select count(*)::int from private.storage_purge), 3, 'three are left');
select results_eq(
    $$select last_error_class, lease_id is null, next_attempt_at > now() from private.storage_purge
      where name = (select name from claim1 order by name offset 2 limit 1)$$,
    $$values ('server'::text, true, true)$$,
    'the failed one waits, with its error class and no lease');

-- The second batch: the API answered without an error, but one object is still there.
delete from storage.objects where name = (select name from claim2 order by name limit 1);
set local role service_role;
select results_eq(
    $$select purged, failed from public.storage_purge_settle(
        (select lease_id from claim2 limit 1),
        (select jsonb_agg(jsonb_build_object('bucket_id', bucket_id, 'name', name, 'removed', true)) from claim2))$$,
    $$values (1, 1)$$,
    'an object still in storage.objects after a successful call is not forgotten');
reset role;
select is((select last_error_class from private.storage_purge where name = (select name from claim2 order by name offset 1 limit 1)),
    'still_present', 'it is marked still present');

-- An object gone from storage.objects while the API call failed: not proof the bytes went.
update private.storage_purge set next_attempt_at = now() - interval '1 second';
set local role service_role;
create temp table claim3 on commit drop as select * from public.storage_purge_claim(100, 300);
reset role;
select is((select count(*)::int from claim3), 2, 'the two released objects are due again');
delete from storage.objects where name in (select name from claim3);
set local role service_role;
select results_eq(
    $$select purged, failed from public.storage_purge_settle(
        (select lease_id from claim3 limit 1),
        (select jsonb_agg(jsonb_build_object('bucket_id', bucket_id, 'name', name, 'removed', false, 'error_class', 'network')) from claim3))$$,
    $$values (0, 2)$$,
    'a failed call is never acknowledged, even when the metadata row is already gone');
reset role;

-- A worker that died: its lease expires and the objects are claimed again; its late settle is ignored.
update private.storage_purge set next_attempt_at = now() - interval '1 second';
set local role service_role;
create temp table claim4 on commit drop as select * from public.storage_purge_claim(100, 300);
reset role;
update private.storage_purge set lease_until = now() - interval '1 second';
set local role service_role;
create temp table claim5 on commit drop as select * from public.storage_purge_claim(100, 300);
select results_eq(
    $$select purged, failed from public.storage_purge_settle(
        (select lease_id from claim4 limit 1),
        (select jsonb_agg(jsonb_build_object('bucket_id', bucket_id, 'name', name, 'removed', true)) from claim4))$$,
    $$values (0, 0)$$,
    'a settle under an expired, reclaimed lease changes nothing');
select results_eq(
    $$select purged, failed from public.storage_purge_settle(
        (select lease_id from claim5 limit 1),
        (select jsonb_agg(jsonb_build_object('bucket_id', bucket_id, 'name', name, 'removed', true)) from claim5))$$,
    $$values (2, 0)$$,
    'the new holder''s settle purges them');
select throws_ok($$select * from public.storage_purge_settle(null, '{}'::jsonb)$$, '22023', 'results must be an array',
    'results are a list');
reset role;
select is((select count(*)::int from private.storage_purge), 0, 'the queue is empty');

select results_eq(
    $$select private.storage_purge_backoff(1) as a, private.storage_purge_backoff(2) as b, private.storage_purge_backoff(7) as c,
             private.storage_purge_backoff(40) as d$$,
    $$values ('1 minute'::interval, '2 minutes'::interval, '60 minutes'::interval, '60 minutes'::interval)$$,
    'the backoff doubles from a minute up to an hour');

-- ---- health and the watchdog ----

select results_eq(
    $$select queued, stuck, queue_stale, worker_stale from private.storage_purge_health$$,
    $$values (0, 0, false, false)$$,
    'an empty queue with a recent run is healthy');
insert into private.storage_purge (bucket_id, name, queued_at, attempts)
values ('gift-photos', 'dddddddd-dddd-4ddd-8ddd-dddddddddddd/50000000-0000-4000-8000-000000000001.jpg', now() - interval '25 hours', 10);
update private.storage_purge_runs set last_claim_at = now() - interval '2 hours';
select results_eq(
    $$select queued, stuck, queue_stale, worker_stale from private.storage_purge_health$$,
    $$values (1, 1, true, true)$$,
    'an old queue, a stuck object and a silent worker are all flagged');
set local role service_role;
select is((select queued from public.storage_purge_health()), 1, 'the worker''s key reads the same numbers');
reset role;

select is(private.storage_purge_watchdog(), false, 'without the alert address the watchdog stays silent');
-- Through vault.create_secret, as the runbook does: a direct insert into vault.secrets needs
-- vault._crypto_aead_det_noncegen, revoked from PUBLIC (vault 0.3.0), so it fails for postgres.
select vault.create_secret('re_test_only', 'resend_api_key');
select vault.create_secret('owner@example.test', 'storage_purge_alert_email');
select is(private.storage_purge_watchdog(), true, 'with it, an unhealthy purge sends an alert');
select is(private.storage_purge_watchdog(), false, 'once a day at most');
select is(
    (select count(*)::int from net.http_request_queue
     where url = 'https://api.resend.com/emails'
       and convert_from(body, 'UTF8')::jsonb -> 'to' ->> 0 = 'owner@example.test'),
    1, 'one email to the owner''s address');
select ok(
    (select convert_from(body, 'UTF8') !~ 'dddddddd' from net.http_request_queue where url = 'https://api.resend.com/emails'),
    'naming no object or account');

-- ---- the schedule's request ----

select lives_ok($$select private.request_storage_purge()$$, 'without the function''s address the schedule');
select is((select count(*)::int from net.http_request_queue where headers ? 'x-purge-trigger'), 0, 'sends nothing');
select vault.create_secret('https://project.example.test/functions/v1/purge-storage', 'storage_purge_function_url');
select vault.create_secret(repeat('s', 40), 'storage_purge_trigger_secret');
select lives_ok($$select private.request_storage_purge()$$, 'with it');
select is(
    (select count(*)::int from net.http_request_queue
     where url = 'https://project.example.test/functions/v1/purge-storage' and headers ->> 'x-purge-trigger' = repeat('s', 40)
       and not headers ? 'Authorization'),
    1, 'it asks the function to run with the trigger secret, and no key');

-- ---- the guard can be switched off for a rollback ----

update private.account_purge_settings set delete_guard_enabled = false;
select lives_ok(
    $$delete from storage.objects where name = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/30000000-0000-4000-8000-000000000001.jpg'$$,
    'with the guard off, a named object is deleted as before this migration');

select * from finish();
rollback;
