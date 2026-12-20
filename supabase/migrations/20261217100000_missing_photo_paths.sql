-- Stale photo references: paths the caller's own live rows name whose objects are gone from the
-- gift-photos bucket (an object deleted before a row named it again, or by an app version before the
-- reference check). A device that still has the file uploads it again; the others can only show the
-- photo as unavailable.
--
-- Only the caller's rows (auth.uid(), and RLS besides: security invoker), only rows not soft-deleted,
-- only gift-photos: avatars and guests' reads of shared wish photos are out of scope. The answer is
-- the caller's own paths, nothing else. Pages of at most 100, keyset on the path.

create index gifts_owner_live_photo_idx on public.gifts (owner_user_id, photo_path)
    where photo_path is not null and deleted_at is null;
create index gift_ideas_owner_live_photo_idx on public.gift_ideas (owner_user_id, photo_path)
    where photo_path is not null and deleted_at is null;
create index people_owner_live_photo_idx on public.people (owner_user_id, photo_path)
    where photo_path is not null and deleted_at is null;
create index wishes_owner_live_photo_idx on public.wishes (owner_user_id, photo_path)
    where photo_path is not null and deleted_at is null;

create function public.missing_photo_paths(p_after text default null, p_limit integer default 100)
returns setof text
language sql
stable
security invoker
set search_path = ''
as $$
    select p.path
    from (
        select g.photo_path as path from public.gifts g
        where g.owner_user_id = (select auth.uid()) and g.photo_path is not null and g.deleted_at is null
        union
        select i.photo_path from public.gift_ideas i
        where i.owner_user_id = (select auth.uid()) and i.photo_path is not null and i.deleted_at is null
        union
        select p.photo_path from public.people p
        where p.owner_user_id = (select auth.uid()) and p.photo_path is not null and p.deleted_at is null
        union
        select w.photo_path from public.wishes w
        where w.owner_user_id = (select auth.uid()) and w.photo_path is not null and w.deleted_at is null
    ) p
    -- Byte order ("C"), the order the app checks the answer in, whatever the database's collation.
    where (p_after is null or p.path collate "C" > p_after collate "C")
      and not exists (select 1 from storage.objects o where o.bucket_id = 'gift-photos' and o.name = p.path)
    order by p.path collate "C"
    limit least(greatest(coalesce(p_limit, 100), 1), 100)
$$;

revoke all on function public.missing_photo_paths(text, integer) from public, anon, service_role;
grant execute on function public.missing_photo_paths(text, integer) to authenticated;
