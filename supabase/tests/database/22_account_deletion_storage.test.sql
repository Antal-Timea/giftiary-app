-- Account deletion and the account's Storage objects: writes only in the flat shape and only while
-- the account exists; before the purge is enabled, no deletion while objects are left. The queue,
-- the purge and the delete guard are in 23_storage_purge.
-- Concurrency itself (a write under way while a deletion begins) needs two sessions; it is proved
-- by tools/storage-deletion/concurrency_check.py and api_races.py against a local stack, not here.
-- psql prints a failing statement's SQLSTATE, the only part of an error CI reports.
\set VERBOSITY verbose
begin;
create extension if not exists pgtap with schema extensions;
select plan(27);

create function pg_temp.as_user(id uuid) returns void language sql as $$
    select set_config('request.jwt.claims', json_build_object('sub', id, 'role', 'authenticated')::text, true)
$$;
grant execute on function pg_temp.as_user(uuid) to authenticated, anon;

insert into auth.users (id, email) values
    ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'alice@example.test'),
    ('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', 'bob@example.test'),
    ('cccccccc-cccc-4ccc-8ccc-cccccccccccc', 'carol@example.test');

-- ---- who may call what ----

select ok(not exists (select 1 from pg_proc where proname = 'begin_account_deletion'), 'the client sweep''s deletion mark is gone');
select ok(to_regclass('private.account_deletions') is null, 'and so is its table');
select ok(not has_function_privilege('anon', 'public.may_write_own_storage()', 'execute'), 'anon cannot ask whether it may write');
select is(
    (select count(*)::int from pg_policies where schemaname = 'storage' and policyname in
        ('gift_photos_insert_own', 'gift_photos_update_own', 'profile_avatars_insert_own', 'profile_avatars_update_own')
        and with_check like '%may_write_own_storage()%'),
    4, 'every own write policy asks whether the account may write');
select ok(
    (select qual from pg_policies where schemaname = 'storage' and policyname = 'gift_photos_delete_own')
        like '%(storage.foldername(name))[1] = (( SELECT auth.uid() AS uid))::text%',
    'deleting still reaches the whole own folder, sub-folders included');

-- ---- writes: the flat shape only ----

select pg_temp.as_user('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa');
set local role authenticated;
select lives_ok(
    $$insert into storage.objects (bucket_id, name) values ('gift-photos', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000001.jpg')$$,
    'Alice uploads a photo in the flat shape');
select throws_ok(
    $$insert into storage.objects (bucket_id, name) values ('gift-photos', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/a/10000000-0000-4000-8000-000000000002.jpg')$$,
    '42501', null, 'but not into a sub-folder');
select throws_ok(
    $$insert into storage.objects (bucket_id, name) values ('gift-photos', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/anything.jpg')$$,
    '42501', null, 'nor under any other name');
select throws_ok(
    $$update storage.objects set name = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/a/b.jpg'
      where name = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000001.jpg'$$,
    '42501', null, 'nor move a photo into a sub-folder');
select lives_ok(
    $$insert into storage.objects (bucket_id, name) values ('profile-avatars', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/30000000-0000-4000-8000-000000000001.jpg')$$,
    'Alice uploads an avatar');
reset role;

-- An object left in a sub-folder from before this migration: the owner still sees it, so the
-- app's cleanup can find it.
insert into storage.objects (bucket_id, name) values ('gift-photos', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/old/10000000-0000-4000-8000-000000000003.jpg');
select pg_temp.as_user('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa');
set local role authenticated;
select is(
    (select count(*)::int from storage.objects where name = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/old/10000000-0000-4000-8000-000000000003.jpg'),
    1, 'Alice sees her object in a sub-folder');
reset role;

-- ---- before the purge is enabled: no deletion while objects are left ----

select is((select enqueue_enabled from private.account_purge_settings), false, 'the purge starts disabled');
select pg_temp.as_user('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa');
set local role authenticated;
select throws_ok($$select public.delete_my_account()$$, 'P0001', 'storage not empty', 'Alice''s account is not deleted while she has objects');
reset role;
select is((select count(*)::int from auth.users where id = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'), 1, 'and it is still there');
select throws_ok($$select private.delete_account('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa')$$, 'P0001', 'storage not empty',
    'the by-email path refuses too');
select is((select count(*)::int from private.storage_purge), 0, 'and nothing is queued');

-- ---- an account with no objects is deleted, and its token can write and read nothing afterwards ----

select pg_temp.as_user('cccccccc-cccc-4ccc-8ccc-cccccccccccc');
set local role authenticated;
select lives_ok($$select public.delete_my_account()$$, 'Carol, with no objects, deletes her account');
select lives_ok($$select public.delete_my_account()$$, 'asking again, as after a lost answer, succeeds');
select throws_ok(
    $$insert into storage.objects (bucket_id, name) values ('gift-photos', 'cccccccc-cccc-4ccc-8ccc-cccccccccccc/40000000-0000-4000-8000-000000000001.jpg')$$,
    '42501', null, 'her token, still valid, cannot upload afterwards');
select is((select public.own_storage_account_exists()), false, 'and her own storage is closed to it');
reset role;
select is((select count(*)::int from auth.users where id = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc'), 0, 'her account is gone');

-- ---- the Storage API's own writes: refused by the trigger, whatever role writes ----

-- The Storage API checks the caller's policies in a savepoint it rolls back, then writes the row
-- as its own role, which no policy sees. These writes, as a role that bypasses the policies, stand
-- for that last write.
select is(
    (select count(*)::int from pg_trigger
     where tgrelid = 'storage.objects'::regclass and tgname = 'guard_account_storage_write' and tgenabled = 'O' and not tgisinternal),
    1, 'every write of a row in storage.objects passes the guard');
select ok(not has_function_privilege('authenticated', 'private.storage_write_allowed(uuid)', 'execute'), 'nobody signed in can ask about another account');
select throws_ok(
    $$insert into storage.objects (bucket_id, name) values ('gift-photos', 'cccccccc-cccc-4ccc-8ccc-cccccccccccc/40000000-0000-4000-8000-000000000002.jpg')$$,
    '42501', 'account storage closed', 'a row for Carol''s deleted account is refused, whoever writes it');
select lives_ok(
    $$insert into storage.objects (bucket_id, name) values ('gift-photos', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000002.jpg')$$,
    'Bob''s, whose account lives, is written');
select lives_ok(
    $$update storage.objects set metadata = '{"x": 1}' where name = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000002.jpg'$$,
    'and overwritten');
select lives_ok(
    $$insert into storage.objects (bucket_id, name) values ('gift-photos', 'shared/10000000-0000-4000-8000-000000000007.jpg')$$,
    'a name in no account''s folder is left to the policies, which allow it to no user');

select * from finish();
rollback;
