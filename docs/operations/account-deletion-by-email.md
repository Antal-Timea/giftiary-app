# Runbook: account deletion requested by email

> **Internal.** How a deletion request sent to support@giftiary.app is verified, carried out and
> checked. It promises nothing beyond what the hosted backend actually does. Nothing here has been
> run against the hosted project yet: do the dry run in "Before the first real request" first.
>
> **This version needs the server-side purge** (migration `20261216120000_account_deletion_purge.sql`,
> the `purge-storage` function and `enqueue_enabled = true`, see
> [storage-purge.md](storage-purge.md)). Until that rollout is finished on hosted, do not follow
> it: deleting an account with photos would be refused (`storage not empty`).

The public promise this runbook backs (privacy policy section 12, https://giftiary.app/account-deletion/):

- deletion can be requested by email, without the app;
- the requester proves control of the account's email address by replying to our confirmation
  email; by default no password, sign-in code or identity document is asked for;
- on the server the same is deleted as by Settings → Delete account, gift, person and profile
  photos included;
- done without undue delay after the confirmation; the requester is told what was done within one
  month of **receiving the request** (the confirmation does not start a new period).

What it cannot do: delete the local copies on the requester's devices (their database and photo
files) from the server. A device running a Giftiary version with device proofs (F5, develop
`763adc5`) that registered one for the account removes them itself: deleting the account also
deletes its proof rows (cascade), and the device asks about them once it has lost the account's
session (at a token refresh or its next start, while online). A device without a registered proof
(an older version, never online while signed in, or past the 20-install limit) keeps them. The
reply says so and tells them to clear the app's data or uninstall where needed.

## Why `auth.users` alone is not enough

- **Photos** are Storage objects in two private buckets, each under the folder `<user id>/`, in
  the flat shape `<user id>/<uuid>.jpg` (no subfolders):
  - `gift-photos`: gift photos **and gift idea, person and wish photos** (migrations
    `20261101120000_gift_photos.sql`, `20261109100000_person_profile_photos.sql`,
    `20261117100000_wish_photos.sql` and `20261117120000_gift_idea_photos.sql`). Members of a shared
    list can read its wish photos, so emptying this folder also ends their access;
  - `profile-avatars`: profile photos, kept apart from every other photo
    (`20261109100000_person_profile_photos.sql`).

  They have no foreign key to the user: deleting the user alone leaves every photo behind.
  Storage objects must be removed through the Storage API (dashboard or HTTP): a `delete from
  storage.objects` in SQL would leave the files themselves behind. Never do that.
- **Rows:** the owner foreign keys to `auth.users` have no `ON DELETE`. Dashboard → Authentication →
  Delete user fails while the account owns data, and must not be used to "force" a deletion.
- **Sharing:** the account's memberships and reservations on *other* users' lists, and those on its
  own lists, have to go too.

`private.delete_account(uuid)` (migration `20261024120000_account_deletion.sql`, current body in
`20261216120000_account_deletion_purge.sql`) does everything in one transaction, under the
account's lock:

- copies the names of every object in the account's two folders, sub-folders included, into the
  purge queue `private.storage_purge`;
- deletes all rows, the account's own email invites (`wishlist_recipient_invites`), its
  memberships and reservations, and unlinks other accounts' people that pointed to it
  (`people.linked_user_id`);
- finally deletes the `auth.users` row (profile, identities, sessions, refresh tokens and device
  proofs cascade).

From that commit on, no upload into the account's folders is accepted (a trigger on
`storage.objects` checks the account still exists), its own token reads nothing there, and list
guests lose access with the wish rows. The `purge-storage` Edge Function then deletes the queued
objects through the Storage API within minutes and forgets each only once it is really gone.
Running it again for an account already deleted does nothing and succeeds.

It is not callable by `anon`, `authenticated` or `service_role`; it is owned by `postgres`, the role
the dashboard SQL editor runs as. The app's Settings → Delete account calls the same function
through `public.delete_my_account()`, for the signed-in account only.

**Do not delete photos by hand first.** A delete guard refuses to remove any photo a live row still
shows (`storage object in use`); the purge removes them after the rows are gone.

## Tools and access needed

- Owner access to the Supabase dashboard of the hosted project (SQL editor, Storage, Auth settings).
- The support@giftiary.app mailbox (Porkbun).
- A private request log **outside the repository and outside Supabase** (for example a note in the
  owner's password manager or a private spreadsheet). One line per request, using the minimum
  fields under "Completion log retention" below. No email addresses, email bodies, photos,
  attachments or user-created content.

Never put the service-role key, the user's email address or their user id into the repository,
a chat or a ticket.

## Time limits

Legal basis (GDPR, Regulation (EU) 2016/679, as adopted):

- Art. 12(3): information on action taken on a request under Articles 15–22 is given "without
  undue delay and in any event within one month of receipt of the request". The period may be
  extended by two further months where necessary, "taking into account the complexity and number
  of the requests"; the data subject must be told of the extension, with reasons, within one month
  of receipt.
- Art. 12(4): if no action is taken, the data subject is told without delay and at the latest
  within one month of receipt, with the reasons and the possibility of a complaint to a
  supervisory authority and a judicial remedy.
- Art. 12(6): where there are reasonable doubts about the requester's identity, the controller may
  ask for additional information necessary to confirm it.
- EDPB Guidelines 01/2022 on the right of access (v2.0), para. 57: the date of receipt of the
  request by the controller triggers, as a rule, the one-month period.

How Giftiary applies this:

| Date | What |
|---|---|
| **R** = the day the request reaches support@giftiary.app | Log it. **Deadline D = R + 1 month** (same day number of the next month; if that day does not exist, the last day of that month). |
| R, at the latest the next working day | Send the confirmation email (step 2). Asking for it promptly is what keeps the deadline reachable. |
| Confirmation received | Delete without undue delay (steps 3–6); do not wait for D. The confirmation **does not** start a new month. |
| Before D | Tell the requester the outcome: deleted (step 7), or not deleted with the reason (e.g. no confirmation from the account's address) and the complaint/remedy information of Art. 12(4). |
| Extension (exceptional) | Only for the Art. 12(3) reasons, decided by the owner, and announced with reasons **before D**. A missing confirmation is not a reason to extend. |

Confirmation arriving after an Art. 12(4) answer: treat it as the request continued and delete
without undue delay; log both dates.

**Open legal point (owner):** whether the time spent waiting for an identity confirmation can be
excluded from the month. The EDPB guidelines address this in para. 157 (referred to from their
footnotes 40 and 44); that paragraph has not been read for this runbook. Until it is read and a
decision recorded, plan as if the month always runs from R.

## 1. Intake (day R)

1. Record the request in the log with its receipt date R and the deadline D (see "Time limits").
2. Do **not** act on the `From:` header alone: it can be forged.
3. Look the address up (read-only), in the SQL editor:

   ```sql
   select id, email, created_at, last_sign_in_at,
          (select array_agg(provider) from auth.identities i where i.user_id = u.id) as providers
   from auth.users u
   where lower(email) = lower('<address from the request>');
   ```

   - **One row:** go on with step 2.
   - **No row:** the address may differ from the account's (e.g. Google sign-in with another
     address). Ask which address or sign-in method they used. Do not confirm or deny other addresses.
   - **The requester says the account has no email address** (e.g. Facebook sign-in): see
     "Accounts without an email address" below. Do not invent another verification method.

## 2. Verification: confirmation email to the account's address

1. Make up a **reference** for this request: two random words and a 4-digit number (e.g. from a
   password manager's passphrase generator), such as `maple-orbit-4821`. It is used once, only in
   this thread, and is not a password: it proves the reply comes from someone who **received** our
   email at the account's address, which a forged `From:` header cannot. Note it in the log.
2. From support@giftiary.app, send a **new** email (not just a reply to the request) to the
   address stored in `auth.users.email`, typed from the lookup result, never copied from the
   request:

   > Subject: Giftiary – fióktörlés megerősítése / Confirm your Giftiary account deletion
   >
   > Kérést kaptunk a Giftiary-fiókod törlésére. Ha valóban törölni szeretnéd, válaszolj erre a
   > levélre ezzel: „Igen, töröljétek a fiókomat”, és írd bele ezt a hivatkozást: <reference>.
   > A törlés végleges, és nem vonható vissza. Ha nem te kérted, hagyd figyelmen kívül ezt a
   > levelet. Jelszót vagy kódot soha ne küldj.
   >
   > We received a request to delete your Giftiary account. If you want it deleted, reply to this
   > email with "Yes, delete my account" and this reference: <reference>. Deletion is permanent and
   > cannot be undone. If you did not ask for this, ignore this email. Never send us a password or
   > code.

3. Proceed only when **all** of these hold:
   - the confirmation arrives as a reply in that thread;
   - from the account's address;
   - it contains the reference exactly;
   - it was sent after our email.

   Keep the reply in the mailbox until the deletion is completed and logged. A reply without the
   reference, or a new message instead of a reply, does not confirm: ask once more in the same
   thread.
4. Never ask for a password, sign-in code, screenshot of the app, or identity document by default.
   If something looks wrong (several conflicting requests, an address you do not recognise as a
   real mailbox), stop and decide case by case.
5. No confirmation by a few days before D: send the Art. 12(4) answer before D (to the address the
   request came from: no deletion, because control of the account's address was not confirmed;
   a later confirmation from that address still works; complaint to the supervisory authority
   (NAIH) and judicial remedy are available). Log it.

## 3. Snapshot before deleting (read-only)

Note only the numbers in the log, to compare afterwards. Replace `<uid>` everywhere.

```sql
select 'people' t, count(*) from public.people where owner_user_id = '<uid>'
union all select 'occasions', count(*) from public.occasions where owner_user_id = '<uid>'
union all select 'gift_ideas', count(*) from public.gift_ideas where owner_user_id = '<uid>'
union all select 'gifts', count(*) from public.gifts where owner_user_id = '<uid>'
union all select 'gifts_with_photo', count(*) from public.gifts where owner_user_id = '<uid>' and photo_path is not null
union all select 'people_with_photo', count(*) from public.people where owner_user_id = '<uid>' and photo_path is not null
union all select 'gift_ideas_with_photo', count(*) from public.gift_ideas where owner_user_id = '<uid>' and photo_path is not null
union all select 'wishes_with_photo', count(*) from public.wishes where owner_user_id = '<uid>' and photo_path is not null
union all select 'wishlists', count(*) from public.wishlists where owner_user_id = '<uid>'
union all select 'wishes', count(*) from public.wishes where owner_user_id = '<uid>'
union all select 'wishlist_invites', count(*) from public.wishlist_invites where owner_user_id = '<uid>'
union all select 'wishlist_recipient_invites', count(*) from public.wishlist_recipient_invites where owner_user_id = '<uid>'
union all select 'wishlist_members', count(*) from public.wishlist_members where member_user_id = '<uid>' or owner_user_id = '<uid>'
union all select 'wish_reservations', count(*) from public.wish_reservations
          where reserver_user_id = '<uid>' or wishlist_id in (select id from public.wishlists where owner_user_id = '<uid>')
union all select 'sync_mutations', count(*) from public.sync_mutations where owner_user_id = '<uid>'
union all select 'profiles', count(*) from public.profiles where id = '<uid>'
union all select 'profiles_with_avatar', count(*) from public.profiles where id = '<uid>' and avatar_path is not null
union all select 'linked_from_other_people', count(*) from public.people where linked_user_id = '<uid>'
union all select 'gift_photos_objects', count(*) from storage.objects where bucket_id = 'gift-photos' and name like '<uid>/%'
union all select 'profile_avatars_objects', count(*) from storage.objects where bucket_id = 'profile-avatars' and name like '<uid>/%';
```

`gift_photos_objects` holds gift, gift idea, person and wish photos together; it may be larger than
the sum of the four `*_with_photo` counts (an unsaved or replaced photo still waiting for cleanup).
`profile_avatars_objects` may likewise be more than one.

## 4. Delete the account (one transaction)

In the SQL editor (runs as `postgres`):

```sql
select private.delete_account('<uid>'::uuid);
```

- Do not call `public.delete_my_account()` here: it deletes whoever is signed in and the SQL editor
  has no signed-in user (it raises `not authenticated`).
- Do not delete the user from Authentication → Users instead, and do not delete photos by hand.
- If it raises an error, nothing was deleted (one transaction). Record the error and stop.
  `storage not empty` means the purge is not enabled on this project: see the note at the top.

## 5. The purge (a few minutes later)

```sql
select
  (select count(*) from private.storage_purge where name like '<uid>/%')        as queued,
  (select count(*) from storage.objects
     where bucket_id in ('gift-photos', 'profile-avatars') and name like '<uid>/%') as objects;
```

Both should reach 0 within about 10 minutes (the worker runs every 5). If they do not within an
hour, check `select * from private.storage_purge_health;` and follow
[storage-purge.md](storage-purge.md); the deletion itself is done, only its photos are waiting.

## 6. Final check

Run when step 5 shows 0:

```sql
select
  (select count(*) from auth.users where id = '<uid>')                          as users,
  (select count(*) from auth.identities where user_id = '<uid>')                as identities,
  (select count(*) from auth.sessions where user_id = '<uid>')                  as sessions,
  (select count(*) from auth.refresh_tokens where user_id = '<uid>')            as refresh_tokens,
  (select count(*) from public.profiles where id = '<uid>')                     as profiles,
  (select count(*) from public.people where owner_user_id = '<uid>')
   + (select count(*) from public.occasions where owner_user_id = '<uid>')
   + (select count(*) from public.gift_ideas where owner_user_id = '<uid>')
   + (select count(*) from public.gifts where owner_user_id = '<uid>')
   + (select count(*) from public.wishlists where owner_user_id = '<uid>')
   + (select count(*) from public.wishes where owner_user_id = '<uid>')
   + (select count(*) from public.wishlist_invites where owner_user_id = '<uid>')
   + (select count(*) from public.wishlist_recipient_invites where owner_user_id = '<uid>')
   + (select count(*) from public.sync_mutations where owner_user_id = '<uid>') as owned_rows,
  (select count(*) from public.wishlist_members where member_user_id = '<uid>' or owner_user_id = '<uid>') as memberships,
  (select count(*) from public.wish_reservations where reserver_user_id = '<uid>') as reservations,
  (select count(*) from public.people where linked_user_id = '<uid>')           as linked_from_other_people,
  (select count(*) from private.account_device_proofs where user_id = '<uid>')  as device_proofs,
  (select count(*) from private.storage_purge where name like '<uid>/%')        as queued_photos,
  (select count(*) from storage.objects where bucket_id = 'gift-photos'     and name like '<uid>/%') as gift_and_person_photos,
  (select count(*) from storage.objects where bucket_id = 'profile-avatars' and name like '<uid>/%') as profile_photos;
```

Every column must be 0. A token of the deleted account that is still valid cannot add a photo
afterwards (the upload trigger refuses it), so no waiting period is needed. Any non-zero value:
stop and investigate before telling the user it is done. Record in the log only that every counter
was 0 (no file names, no content).

## 7. Close the request

1. Reply to the requester (in their language): the account and its server data, gift, person
   and profile photos included, are deleted; backups made by the hosting provider may still contain them until the
   normal backup cycle overwrites them (do not promise more than the verified backup facts, and
   never a guaranteed physical erasure); an up-to-date app removes its local copy itself the next
   time it is opened online; on any device where Giftiary still shows the data, they can clear the
   app's data or uninstall the app.
2. Log the completed and final-check dates. Set the closure date after the final check and the
   outcome notification; record the correspondence deletion due date as closure date + 90 days.
3. Apply the correspondence retention procedure below. The separate request log is retained
   for one year after closure, as described below; the correspondence still has its 90-day limit.

## Correspondence retention (owner decision, 4 November 2026)

The owner approved manual permanent deletion of the complete correspondence for closed deletion
requests 90 days after closure. Do not apply this rule to an open request.

- Record the closure date and due date (closure + 90 days) when closing each request. Track the
  due date so deletion is not silently delayed until a later general mailbox cleanup.
- On the due date, permanently delete the original request, confirmation, replies, completion
  notice and attachments from the managed Porkbun mailbox, including Sent, Archive, custom
  folders and Trash. Check any forwarded or otherwise stored Gmail copies and permanently delete
  them there too. Moving messages to Trash or merely removing a label is not sufficient.
- Confirm the action in the private request log without copying email bodies or attachments.
  Retain that separate log only until closure + one calendar year, using the fields below.
  Do not reset its expiry when the correspondence is deleted.
- This is manual. No scheduled mailbox cleanup has been configured or tested. Porkbun's filters
  apply on message arrival and do not periodically recheck stored messages for age.

Provider evidence: in the support reply supplied by the owner on 4 November 2026, Porkbun stated
that permanently deleted messages are not kept in its internal backups, and that stored messages
are not automatically deleted based on age. Preserve that provider reply separately as provider
documentation; it is not a user's deletion-request correspondence. This statement does not cover
Google's handling of Gmail copies or change any other provider's backup policy.

## Completion log retention (owner decision, 4 November 2026)

Purpose: document how a deletion request was handled and the result of the final check, without
retaining the deleted account's content. The owner approved the following minimum fields and a
retention period of one calendar year after closure. This is Giftiary's chosen retention period,
not a claim that GDPR prescribes a one-year period.

| Field | Content |
|---|---|
| Case ID | A unique internal reference, with no email address embedded. |
| Account UUID | The affected account's UUID; treat this as personal data even after account deletion. |
| Received date | When the request reached the mailbox. |
| Confirmation dates | When confirmation was sent and received. |
| Completed date | When deletion was carried out. |
| Final check | Date and result, e.g. every examined counter was 0; no user data copied. |
| Closure date | After the final check and outcome notification. |
| Notification date | When the requester was told the outcome. |
| Correspondence deletion | Due date = closure + 90 days, and actual permanent deletion date. |
| Log deletion due date | Closure + one calendar year; if the anniversary does not exist, use that month's last day. |

Store the log privately outside Git and Supabase, with access limited to the owner. Do not include
email addresses, message text, photos, attachments, gift/list content or credentials. Track each
entry's due date and manually delete the entire entry, including the UUID, when it expires.
Delete additional copies under the owner's control too. Do not extend the expiry merely because
the correspondence was deleted later. No automated deletion job is configured or tested.

## Maintenance: leftover photo folders

Since `20261216120000`, an account's photos are queued in the same transaction as its deletion,
and no upload into its folders is accepted afterwards, so new leftovers do not arise. Folders
left by deletions **before** that migration (Q6 of the hosted checks) stay until the owner
approves their one-time cleanup separately; do not queue or delete them without that approval.
To see them:

```sql
select o.bucket_id, count(distinct split_part(o.name, '/', 1)) as folders, count(*) as objects
from storage.objects o
where o.bucket_id in ('gift-photos', 'profile-avatars')
  and not exists (select 1 from auth.users u where u.id::text = split_part(o.name, '/', 1))
group by 1;
```

## Accounts without an email address

What the code shows (develop, `fc9f28e`):

- Sign-in methods are email + password, Google and Facebook, the last two only when enabled in the
  build (`AuthModule`, `BuildConfig.AUTH_*_ENABLED`). There is no phone, SMS or anonymous sign-in
  in the app.
- Facebook sign-in is `auth.getOAuthUrl(Facebook, …)` in `SupabaseAuthRepository`: the app passes
  no scopes of its own, so the scopes are Supabase Auth's defaults for Facebook.
- `supabase/config.toml` (local development only) has no `[auth.external.facebook]` section. The
  CLI template documents `email_optional = false` per provider: "If enabled, it will allow the
  user to successfully authenticate when the provider does not return an email address." Local
  config says nothing about the hosted project.

What Supabase documents:

- Login with Facebook guide: email permission must be configured in the Facebook app ("required
  for Supabase Auth"); without it Facebook does not return the email, and Facebook returns one only
  if the user has a confirmed email on their Facebook account.
- Management API, auth config: a per-provider boolean `external_facebook_email_optional` exists.

So **whether a Giftiary account without an email can exist is decided by the hosted settings, not
proven either way here.** With email-optional **off**, a Facebook sign-in that returns no email
fails and creates no account (expected Supabase behaviour; confirm with test O5). With it **on**,
such accounts can be created and this runbook has no verification channel for them.

To check on the provider side (read-only, owner):

1. Supabase dashboard → Authentication → Sign In / Providers → **Facebook**: the "allow users
   without an email" / email optional setting (Management API field
   `external_facebook_email_optional`). Expected: **off**. Same check for **Google**
   (`external_google_email_optional`).
2. Same page: **Phone** provider and **Anonymous sign-ins** disabled.
3. Meta for Developers → the Facebook app → Use cases / Permissions: `email` and `public_profile`
   present (and approved if App Review applies).
4. SQL editor, read-only:
   ```sql
   select count(*) from auth.users where email is null or email = '';
   ```
   Expected: 0.

If 1–4 are as expected, every account has an email address and the email channel covers every
account. If any account without an email exists, or the setting is on: **stop**, answer the
requester within D that we cannot verify the request by email (Art. 12(4) wording), and have the
owner decide the method before acting. It must not default to passwords, codes or ID documents.

## Before the first real request (authorised, hosted)

With the owner's explicit go-ahead for that hosted action only, and after the purge rollout in
[storage-purge.md](storage-purge.md), run this whole runbook once on a throwaway account created
for it (with at least one gift photo, one person photo, a profile photo and a list shared with
another test account), and record that every step behaves as written, in particular:

- `select private.delete_account(...)` is allowed in the SQL editor and queues the account's
  objects;
- the purge empties both folders within minutes (step 5);
- the step 6 query works on the hosted schema (column names of `auth.*` can change between
  Supabase versions; adjust the query if needed, never the deletion).

## Gaps (owner decisions or provider checks)

- **Accounts without an email address:** run the provider checks in "Accounts without an email
  address". Only if such accounts can exist does a verification method need to be decided.
- **EDPB para. 157** (identity confirmation and the time limit) to be read and a decision recorded.
- **Manual steps:** steps 3–6 are run by hand in the SQL editor; the Storage purge itself is
  automatic (the `purge-storage` function on a 5-minute schedule).
- **Leftovers from before `20261216120000`:** their one-time cleanup needs its own approval.
- **Not yet run on the hosted project** (see the dry run above).
- **Backups:** the hosted backup schedule and retention for the current Supabase plan, and whether
  Storage objects are included, must be confirmed with Supabase.
- **Retention implementation:** correspondence retention is closure + 90 days; the completion log
  is closure + one year. Both are manual owner procedures, with no configured cleanup automation.
  Porkbun's support answer is recorded above.
- **Other devices** without a registered device proof keep local data; nothing on the server can
  remove it.
