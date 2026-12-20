-- Stale photo references: an account learns which of its own live rows name a missing object, and
-- nothing about anyone else's, deleted rows, or objects that exist.
begin;
create extension if not exists pgtap with schema extensions;
select plan(13);

create function pg_temp.as_user(id uuid) returns void language sql as $$
    select set_config('request.jwt.claims', json_build_object('sub', id, 'role', 'authenticated')::text, true)
$$;
grant execute on function pg_temp.as_user(uuid) to authenticated, anon;

insert into auth.users (id, email) values
    ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'alice@example.test'),
    ('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', 'bob@example.test');
insert into public.people (last_mutation_id, id, owner_user_id, name, photo_path, deleted_at) values
    (gen_random_uuid(), 'a0000000-0000-4000-8000-000000000001', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'Has its photo',
     'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000001.jpg', null),
    (gen_random_uuid(), 'a0000000-0000-4000-8000-000000000002', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'Photo gone',
     'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000002.jpg', null),
    (gen_random_uuid(), 'a0000000-0000-4000-8000-000000000003', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'Deleted',
     'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000003.jpg', now()),
    (gen_random_uuid(), 'b0000000-0000-4000-8000-000000000001', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', 'Bob''s',
     'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000001.jpg', null);
insert into public.gift_ideas (last_mutation_id, id, owner_user_id, recipient_person_id, name, status, photo_path) values
    (gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'a0000000-0000-4000-8000-000000000001',
     'Scarf', 'IDEA', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000004.jpg');
insert into public.gifts (last_mutation_id, id, owner_user_id, direction, recipient_person_id, name, given_at, photo_path) values
    (gen_random_uuid(), 'd0000000-0000-4000-8000-000000000001', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'GIVEN',
     'a0000000-0000-4000-8000-000000000001', 'Book', '2026-03-12', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000005.jpg');
insert into public.wishlists (id, owner_user_id, name, last_mutation_id)
values ('e0000000-0000-4000-8000-000000000001', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'Alice''s list', gen_random_uuid());
insert into public.wishes (id, owner_user_id, wishlist_id, name, photo_path, last_mutation_id) values
    ('e1000000-0000-4000-8000-000000000001', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'e0000000-0000-4000-8000-000000000001', 'Lamp',
     'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000006.jpg', gen_random_uuid());
insert into storage.objects (bucket_id, name)
values ('gift-photos', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000001.jpg');

select pg_temp.as_user('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa');
set local role authenticated;
select results_eq($$select * from public.missing_photo_paths()$$,
    $$values ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000002.jpg'::text),
             ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000004.jpg'::text),
             ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000005.jpg'::text),
             ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000006.jpg'::text)$$,
    'the owner gets the paths her live rows name whose objects are gone, from every photo table');
select is((select count(*)::int from public.missing_photo_paths() m where m like '%-000000000001.jpg'), 0,
    'not a photo whose object exists');
select is((select count(*)::int from public.missing_photo_paths() m where m like '%-000000000003.jpg'), 0,
    'nor one only a deleted row names: a removed photo is never asked back');
select is((select count(*)::int from public.missing_photo_paths() m where m like 'bbbbbbbb%'), 0,
    'nor another account''s');
select results_eq($$select * from public.missing_photo_paths(null, 1)$$,
    $$values ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000002.jpg'::text)$$, 'a page holds at most its limit');
select results_eq($$select * from public.missing_photo_paths('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000002.jpg', 1)$$,
    $$values ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/10000000-0000-4000-8000-000000000004.jpg'::text)$$, 'the next page starts after the cursor');
select is((select count(*)::int from public.missing_photo_paths(null, 0)), 1, 'a limit below one reads as one');
reset role;

select pg_temp.as_user('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb');
set local role authenticated;
select results_eq($$select * from public.missing_photo_paths()$$,
    $$values ('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/20000000-0000-4000-8000-000000000001.jpg'::text)$$, 'another account gets only its own');
reset role;

select pg_temp.as_user('cccccccc-cccc-4ccc-8ccc-cccccccccccc');
set local role authenticated;
select is((select count(*)::int from public.missing_photo_paths()), 0, 'a token of an account that no longer exists gets nothing');
reset role;

select set_config('request.jwt.claims', '', true);
set local role authenticated;
select is((select count(*)::int from public.missing_photo_paths()), 0, 'nor a request without a subject');
reset role;

select ok(not has_function_privilege('anon', 'public.missing_photo_paths(text, integer)', 'execute'), 'a caller without an account cannot ask');
select ok(not has_function_privilege('service_role', 'public.missing_photo_paths(text, integer)', 'execute'), 'nor the service key');
select is((select prosecdef from pg_proc where proname = 'missing_photo_paths'), false,
    'it runs with the caller''s rights, so RLS applies besides its own owner check');

select * from finish();
rollback;
