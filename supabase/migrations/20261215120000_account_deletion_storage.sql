-- Account deletion and the account's Storage objects (finding SEC-01).
--
-- Before: the own-folder policies on gift-photos checked only the first path segment, so a client
-- other than the app could create objects in sub-folders, which the app's deletion never listed.
-- Nothing stopped an object being written while the account's folders were being emptied, or
-- after the account was gone (a token stays valid until it expires). Either way objects could
-- outlive the account.
--
-- After:
--   * Writes take the flat shape the app has always written, "<owner>/<photo id>.jpg", in both
--     buckets. Reading and deleting keep the first-segment check, so objects already in sub-folders
--     can still be removed.
--   * Every write of an account's objects takes the account's lock in shared mode, the lock
--     private.delete_account already takes exclusively. So a deletion waits for writes under way to
--     commit, and a write arriving later waits for the deletion and then finds the account gone.
--     A trigger does this for every row written, whoever writes it: the Storage API checks the
--     caller's policies in a savepoint it rolls back (which releases a lock taken there) and then
--     writes the row as its own superuser role, which no policy sees. The trigger runs in that
--     write, so the lock is held until the row commits. The policies check too, so an upload is
--     refused before its bytes are sent.
--   * begin_account_deletion() marks the account as being deleted, under that lock. From then on,
--     for 15 minutes, its writes are refused, so its folders can be emptied and stay empty.
--     The mark lapses by itself, so a deletion that is never finished does not block uploads for
--     ever; the app retries refused uploads.
--   * private.delete_account refuses, under the same lock, while the account still has objects.
--     That covers both the app's path and the by-email runbook's. Older app versions, which do not
--     begin a deletion, are still served: the check needs no mark.

-- ---------------------------------------------------------------------------------------------
-- Accounts being deleted
-- ---------------------------------------------------------------------------------------------

create table private.account_deletions (
    user_id    uuid primary key references auth.users (id) on delete cascade,
    started_at timestamptz not null default pg_catalog.now()
);

revoke all on table private.account_deletions from public, anon, authenticated, service_role;

-- Marks [p_user_id] as being deleted, after every write of its objects already under way has
-- committed. An account already gone needs nothing: it can write no more.
create function private.begin_account_deletion(p_user_id uuid)
returns void
language plpgsql
volatile
security definer
set search_path = ''
as $$
begin
    perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(p_user_id::text, 0));

    if not exists (select 1 from auth.users u where u.id = p_user_id) then
        return;
    end if;

    insert into private.account_deletions (user_id) values (p_user_id)
    on conflict (user_id) do update set started_at = pg_catalog.now();
end;
$$;

create function public.begin_account_deletion()
returns void
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    v_uid uuid := auth.uid();
begin
    if v_uid is null then
        raise exception 'not authenticated' using errcode = '42501';
    end if;
    perform private.begin_account_deletion(v_uid);
end;
$$;

revoke all on function private.begin_account_deletion(uuid) from public, anon, authenticated, service_role;
revoke all on function public.begin_account_deletion() from public, anon, authenticated, service_role;
grant execute on function public.begin_account_deletion() to authenticated;

-- ---------------------------------------------------------------------------------------------
-- Whether an account's objects may be written now
-- ---------------------------------------------------------------------------------------------

-- Volatile, and plpgsql: each query below runs after the lock is held, so it sees a deletion that
-- committed while this write was waiting for it. The shared lock is held until the transaction
-- (or the savepoint) it was taken in ends.
create function private.storage_write_allowed(p_user_id uuid)
returns boolean
language plpgsql
volatile
security definer
set search_path = ''
as $$
begin
    perform pg_catalog.pg_advisory_xact_lock_shared(pg_catalog.hashtextextended(p_user_id::text, 0));
    return exists (select 1 from auth.users u where u.id = p_user_id)
        and not exists (
            select 1 from private.account_deletions d
            where d.user_id = p_user_id and d.started_at > pg_catalog.now() - interval '15 minutes'
        );
end;
$$;

revoke all on function private.storage_write_allowed(uuid) from public, anon, authenticated, service_role;

-- For the policies: the caller's own account.
create function public.may_write_own_storage()
returns boolean
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    v_uid uuid := auth.uid();
begin
    if v_uid is null then
        return false;
    end if;
    return private.storage_write_allowed(v_uid);
end;
$$;

revoke all on function public.may_write_own_storage() from public, anon, authenticated, service_role;
grant execute on function public.may_write_own_storage() to authenticated;

-- For every row written in the two buckets, by any role: the account whose folder it is in.
-- A name outside any account's folder is left to the policies, which allow none to users.
create function private.guard_account_storage_write()
returns trigger
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    v_owner uuid;
begin
    if new.bucket_id not in ('gift-photos', 'profile-avatars') then
        return new;
    end if;
    begin
        v_owner := ((storage.foldername(new.name))[1])::uuid;
    exception when invalid_text_representation then
        return new;
    end;
    if v_owner is not null and not private.storage_write_allowed(v_owner) then
        raise exception 'account storage closed' using errcode = '42501';
    end if;
    return new;
end;
$$;

revoke all on function private.guard_account_storage_write() from public, anon, authenticated, service_role;

create trigger guard_account_storage_write
    before insert or update on storage.objects
    for each row execute function private.guard_account_storage_write();

-- ---------------------------------------------------------------------------------------------
-- Write policies: the flat shape, and only while the account may write
-- ---------------------------------------------------------------------------------------------

drop policy gift_photos_insert_own on storage.objects;
drop policy gift_photos_update_own on storage.objects;
drop policy profile_avatars_insert_own on storage.objects;
drop policy profile_avatars_update_own on storage.objects;

create policy gift_photos_insert_own on storage.objects
    for insert to authenticated
    with check (
        bucket_id = 'gift-photos'
        and name ~ ('^' || (select auth.uid())::text || '/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.jpg$')
        and public.may_write_own_storage()
    );

-- Upsert of the same path (a retried upload) updates the existing object.
create policy gift_photos_update_own on storage.objects
    for update to authenticated
    using (bucket_id = 'gift-photos' and (storage.foldername(name))[1] = (select auth.uid())::text)
    with check (
        bucket_id = 'gift-photos'
        and name ~ ('^' || (select auth.uid())::text || '/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.jpg$')
        and public.may_write_own_storage()
    );

create policy profile_avatars_insert_own on storage.objects
    for insert to authenticated
    with check (
        bucket_id = 'profile-avatars'
        and name ~ ('^' || (select auth.uid())::text || '/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.jpg$')
        and public.may_write_own_storage()
    );

create policy profile_avatars_update_own on storage.objects
    for update to authenticated
    using (bucket_id = 'profile-avatars' and name ~ ('^' || (select auth.uid())::text || '/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.jpg$'))
    with check (
        bucket_id = 'profile-avatars'
        and name ~ ('^' || (select auth.uid())::text || '/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.jpg$')
        and public.may_write_own_storage()
    );

-- ---------------------------------------------------------------------------------------------
-- The deletion refuses while objects are left
-- ---------------------------------------------------------------------------------------------

-- The body is 20261107100000's with the check after the lock. Under that lock no write of the
-- account's objects can be under way, and none can commit before this transaction ends.
create or replace function private.delete_account(p_user_id uuid)
returns void
language plpgsql
volatile
security definer
set search_path = ''
as $$
begin
    -- Two deletions of the same account run one after the other; the second finds nothing left.
    perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(p_user_id::text, 0));

    if exists (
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

    -- Other accounts' people linked to this one, as versioned changes their devices pull. The
    -- check above keeps new links out; this stays so the deletion never depends on that check.
    update public.people
    set linked_user_id = null, last_mutation_id = pg_catalog.gen_random_uuid()
    where linked_user_id = p_user_id;

    -- Last: the account itself. Its profile, identities, sessions, refresh tokens and deletion
    -- mark cascade.
    delete from auth.users where id = p_user_id;
end;
$$;

revoke all on function private.delete_account(uuid) from public, anon, authenticated, service_role;
