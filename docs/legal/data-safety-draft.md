# Google Play Data safety: working draft

> **Status: declaration submitted for review.** The owner completed the Data safety form in Play
> Console (App content) on 13 November 2026, added Device or other IDs on 14 November 2026 and
> submitted the corrected declaration for review that day; it is listed under "Declared in Play
> Console" below. Google's review of it is not recorded here. This covers the App content
> declaration only; no release was submitted for production review. The facts table is the answer sheet behind it, from
> `release-data-inventory.md` (develop `763adc5`, F5 merged). Play's categories and wording change;
> re-check the declaration whenever the inventory changes.

## Facts from the app

| Question area | Observed in the app | Draft answer | Verify |
|---|---|---|---|
| Does the app collect or share user data? | Yes: an account (email) and user-entered content are sent to the backend | Collects: yes | `[VERIFY]` category mapping on the current form |
| Data encrypted in transit? | All backend traffic is HTTPS (Supabase client) | Yes | |
| Can users request deletion? | **In the app:** Settings → Delete account. The app first deletes the account's gift, gift idea, person and wish photos, then its profile photos, from Storage. The backend then hard-deletes the account and all data associated with it in one transaction: records, change log, profile, own email invites, sharing memberships and reservations, device proofs and the sign-in account. The deleting device removes that account's local data and signs out. Other devices that registered a device proof remove their local copy once their session is refused and they get the server's confirmation (see Device or other IDs). **On the web:** https://giftiary.app/account-deletion/ (live; deletion by email, `docs/operations/account-deletion-by-email.md`) | Yes, in-app and by web request | `[VERIFY]` deletion URL entered in Play Console; hosted backup retention |
| Email address (the user's) | Required for an email account; received from Google or Facebook when the user signs in with them and the provider shares it | Collected; required; account management | `[VERIFY]` optional vs required wording when a provider account has no email |
| Email address (someone the user invites) | Optional email invite to one of the user's own wishlists. The address is stored only while the invite is pending (at most 14 days), then erased; Resend sends that address one invitation email | Collected; optional; app functionality. Sent to an email processor, not shared | `[VERIFY]` whether data about non-users typed in by the user is declared under Email address, and whether the email processor counts as sharing |
| Name | Optional display name, shown to people the user shares wishlists with or invites. With Google or Facebook sign-in, the provider's name (and picture URL) is also stored by the auth service in the account record; the app does not use it | Collected, optional; app functionality | `[VERIFY]` whether user-initiated sharing with other users counts as "shared" on the current form, and whether the provider profile counts as collected "Name" / "Photos" |
| Sign-in with Google or Facebook | From 0.1.0-beta.8 Google: Credential Manager with Google Play services (`play-services-auth`, `googleid`) returns an ID token, verified by Supabase. Facebook: browser-based OAuth through Supabase, no Facebook SDK | Google and Meta act as identity providers at the user's choice | `[VERIFY]` how the current form treats identity providers |
| User IDs | The account's id (UUID), used for sign-in and sync, stored on the server and on the device | Collected; required; app functionality / account management | `[VERIFY]` category mapping |
| Device or other IDs | F5 device proof: each signed-in install makes a random secret, keeps it on the device (excluded from backup) and registers its SHA-256 with the account (at most 20 per account). It is used only to confirm that a deleted account's data may be removed from that device. Deleted with the account. Not an Android/advertising/hardware id | Collected; required (automatic while signed in); account management / app functionality; not shared | `[VERIFY]` whether an app-generated per-install identifier belongs here on the current form (recommended: declare it). Resolved: declared on 14 November 2026 |
| Other user-generated content | People, occasions (incl. birthdays of others), gift ideas, gifts, prices, notes, product links, wishlists, wishes; stored on the device and synced. Deleted records are kept on the server as tombstones until the account is deleted | Collected; optional (typed in by the user); app functionality | `[VERIFY]` category ("other user-generated content" or similar) |
| Sharing data | Invite links (secret stored only as a hash), email invites (above), memberships, reservations; server only. Members see a wish only as available, reserved by them or reserved by someone else; the list owner never sees who reserved a wish: nothing about reservations on their own list, only a neutral "Reserved" per wish on a list kept for a person | Collected; optional; app functionality. Shown only to people the user invites | `[VERIFY]` category mapping; whether user-initiated sharing counts as "shared" |
| Reminder settings | Per account, on the device only (included in Android backup); removed when the account's local data is purged | Not sent to the backend | |
| Contacts | Not read from the device; people are typed in by the user | Not collected (as device contacts) | `[VERIFY]` that typed-in people are not a "Contacts" category answer |
| Calendar | Occasions (e.g. birthdays) are typed in, not read from the device calendar | Not collected (as calendar events) | `[VERIFY]` same question as Contacts |
| Photos | Five optional kinds, all chosen with the system photo picker or taken with the device's camera app (no storage or camera permission), re-encoded as JPEG with metadata removed: gift, gift idea and wish photos (≤1600 px), person photos (640 px square; usually depict a third party) and the user's own profile photo (640 px square). Gift, gift idea, person and wish photos are on the device and in the private `gift-photos` bucket (owner folder, no public link), deleted from Storage when replaced, removed or their item (or a wish's list) is deleted (after sync); marking an idea as given moves its photo to the gift. **Wish photos are not owner-only:** a member of a wishlist the user shared can read (never write) the photo of a wish currently on that list while still a member; the member's app keeps it in memory only. Gift, gift idea, person and profile photos are never shown to other users or returned by sharing/invite RPCs. The profile photo is online only, in the separate private `profile-avatars` bucket; the old one is deleted right after a change, best effort. All are deleted before account deletion | Collected; optional; app functionality. Wish photos reach other users only through the user's own sharing of a list: user-initiated, so not "shared" (see "Photos and the sharing question") | `[VERIFY]` Photos answer in Play Console against this row (see below) |
| Location, files, audio, health, messages | Not accessed | Not collected | |
| Financial info | No payments. Gift prices are user notes about gifts, not the user's finances | Not collected | `[VERIFY]` that user-typed prices are not "purchase history" |
| App activity, analytics, crash logs, diagnostics | No analytics or crash SDK. Logs stay in the device's logcat. Play Console vitals only | Not collected by the app | `[VERIFY]` at each release that no SDK was added |
| Shared with third parties | Processors only: Supabase (auth, database, storage), Resend (confirmation, recovery and invitation emails). No advertising or analytics partners | Processing by service providers; not "sharing" | `[VERIFY]` how the current form treats processors |
| Data processed ephemerally | Shared lists of other users, including their wish photos, are read online and kept in memory only, not stored on the device. The device-proof check sends the secret and stores nothing | n/a | `[VERIFY]` whether the check counts as ephemeral processing. Photos as a whole are not ephemeral: the owner's copies are stored |

## Photos and the sharing question (checked 18 November 2026)

- **What changed:** since the declaration work above, the app added gift idea photos (owner-only)
  and wish photos. A wish photo on a list the user shares is readable by that list's members
  (read only, while members, and only for wishes currently on the list).
- **Google's guidance** (Play Console Help, "Provide information for Google Play's Data safety
  section", https://support.google.com/googleplay/android-developer/answer/10787469, read on
  18 November 2026): "sharing" means transferring user data to a third party, and a third party is
  any organisation other than the developer or its service providers. Transfers that need not be
  disclosed as sharing include those based on "a specific user-initiated action, where the user
  reasonably expects the data to be shared".
- **Assessment (not a legal opinion):** the user chooses to share a list and whom to invite, and the
  privacy policy says what members see. Members are other users invited by the user, not organisations, and
  each transfer follows the user's own sharing action. So wish photos are **not** "shared" in
  Play's sense, and Photos stays "collected, not shared". The owner should confirm this on the
  current form; this assessment does not change anything in Play Console.
- **Manual Console checks (owner):**
  - [ ] Photos is still declared as collected (optional, app functionality) and not shared.
  - [ ] No other answer claims that photos are visible only to the user.
  - [x] The privacy policy URL served the 18 November 2026 version after website PR #16 was
        merged (since replaced by the 30 November version).

## Native Google sign-in (checked 30 November 2026, for 0.1.0-beta.8)

**What changed.** Google sign-in no longer opens Google's page in a browser. The release build
resolves these authentication libraries (`./gradlew :app:dependencies --configuration
releaseRuntimeClasspath` on develop `ae2d7b5`):

- declared: `androidx.credentials:credentials` 1.6.0, `androidx.credentials:credentials-play-services-auth`
  1.6.0, `com.google.android.libraries.identity.googleid:googleid` 1.2.1;
- transitive: `com.google.android.gms:play-services-auth` 21.1.1, `-auth-base` 18.0.10,
  `-auth-api-phone` 18.0.2, `-auth-blockstore` 16.4.0, `-fido` 21.0.0,
  `-identity-credentials` 16.0.0-alpha08, `-base` / `-basement` 18.5.0, `-tasks` 18.2.0.
  No Firebase or analytics library.

The libraries in the app pass the request (Web client ID, hashed nonce) to Google Play services on
the device, which shows Google's account selection in its own process. The app receives the chosen
account's ID token, reads only that token from the answer, and sends it with the raw nonce to
Supabase Auth (`grant_type=id_token`), which verifies it. The app stores and logs neither. Facebook
stays browser-based OAuth through Supabase, with no Facebook SDK.

**Rules applied** (Play Console Help, read 30 November 2026):

- Data safety covers data "collected and handled through any third-party libraries or SDKs", and
  "irrespective of whether data is transmitted to you or a third-party server"
  (https://support.google.com/googleplay/android-developer/answer/10787469). "Using SDKs safely
  and securely" (https://support.google.com/googleplay/android-developer/answer/13326895) says
  the same: collection by an SDK in the app is treated as the developer's own. So what these
  libraries send off the device counts **even though Giftiary never receives it**.
- "Collect" means transmitting data off the user's device. Data processed only on the device need
  not be declared.
- "Sharing" means transferring user data to a third party. It excludes transfers to service
  providers, and transfers "based on a specific user-initiated action, where the user reasonably
  expects the data to be shared". Collection still has to be declared where that exception applies.

**Evidence on the libraries:**

- Google Play SDK Index (read in a browser, 30 November 2026): `play-services-auth` is listed as
  "Google Identity Services (GIS)", Google LLC, category User authentication, no Android
  permissions detected, no issues and no provider notes for 21.1.1. Searches for
  `androidx.credentials`, `googleid`, `Credential Manager`, `play-services-fido`,
  `play-services-auth-blockstore` and `play-services-identity-credentials` found nothing; the
  search for `play-services-auth` works, so these are not in the Index.
- Google's Play services data disclosure page
  (https://developers.google.com/android/guides/play-data-disclosure, read 30 November 2026) states
  that `play-services-base`, `-basement` and `-tasks` "don't collect any end-user data". It has no
  entry for the auth, fido, blockstore or identity-credentials libraries.
- The Credential Manager and Sign in with Google guides
  (https://developer.android.com/identity/sign-in/credential-manager-siwg,
  https://developer.android.com/identity/credential-manager) say nothing on Data safety.
- The ID token's claims (https://developers.google.com/identity/openid-connect/openid-connect, read
  30 November 2026): `sub`, `email`, `email_verified`, and, not guaranteed, `name` and `picture`.
  These are the claims the browser flow gave Supabase.

The absence of a disclosure is **not** taken as proof that these libraries collect nothing.

**Assessment (not a legal opinion):**

- **Collected by the developer (through Supabase, a service provider):** email address, name,
  User IDs (Supabase user id and Google `sub`). Unchanged from the browser flow and already declared
  (Email address, Name and User IDs; app functionality and account management). The provider's
  picture URL is the existing Name/Photos `[VERIFY]` above, also unchanged.
- **Sent to Google by the sign-in itself:** the request for an ID token for the account the user
  picks, carrying the Web client ID and the hashed nonce. The nonce is a random value, not user
  data. The user's Google account is Google's own data, and Google issues the token about it. This
  happens only after the user taps "Continue with Google" and chooses an account in Google's own UI,
  so any transfer to Google is user-initiated and expected (not "sharing"). No evidence shows that
  the app sends Google data that would be a new collected type.
- **Result:** no change to the current answers. Nothing is added speculatively.

**Remaining uncertainty:**

- Google publishes no data-collection statement for `play-services-auth`, `googleid`,
  `androidx.credentials` or the transitive fido, blockstore and identity-credentials libraries. If
  Google Play services sends its own diagnostics or usage data for these features, no source read
  here documents it, and Giftiary cannot observe it.
- The Play SDK Index shows no provider Data safety guidance for `play-services-auth`; Google may
  add some later.
- No source says whether Play counts the Google sign-in request (handled by the system's Google
  Play services, outside the app process) as collection by the app's SDK.
- To do: re-check the Index entry and Google's disclosure page whenever these libraries are
  updated, and at each release. If Google publishes collection data for them, update the
  declaration.

**Manual Console checks (owner):**

- [ ] Email address, Name and User IDs are still declared as collected (account management /
      app functionality), not shared.
- [ ] No answer says sign-in happens only in a browser or that the app has no third-party SDK.
- [ ] App info and performance, Device or other IDs and App activity answers are unchanged.
- [ ] The privacy policy URL serves the 30 November 2026 version.

## Photos and the sharing question (checked 18 November 2026)

- **What changed:** since the declaration work above, the app added gift idea photos (owner-only)
  and wish photos. A wish photo on a list the user shares is readable by that list's members
  (read only, while members, and only for wishes currently on the list).
- **Google's guidance** (Play Console Help, "Provide information for Google Play's Data safety
  section", https://support.google.com/googleplay/android-developer/answer/10787469, read on
  18 November 2026): "sharing" means transferring user data to a third party, and a third party is
  any organisation other than the developer or its service providers. Transfers that need not be
  disclosed as sharing include those based on "a specific user-initiated action, where the user
  reasonably expects the data to be shared".
- **Assessment (not a legal opinion):** the user chooses to share a list and whom to invite, and the
  privacy policy says what members see. Members are other users invited by the user, not organisations, and
  each transfer follows the user's own sharing action. So wish photos are **not** "shared" in
  Play's sense, and Photos stays "collected, not shared". The owner should confirm this on the
  current form; this assessment does not change anything in Play Console.
- **Manual Console checks (owner):**
  - [ ] Photos is still declared as collected (optional, app functionality) and not shared.
  - [ ] No other answer claims that photos are visible only to the user.
  - [ ] The privacy policy URL serves the 18 November 2026 version after the website PR is
        merged.

## Declared in Play Console

- **Collected:**
  - Name: optional; app functionality and account management.
  - Email address: required; app functionality and account management.
  - User IDs: required; app functionality and account management.
  - Photos: optional; app functionality.
  - Other user-generated content: optional; app functionality.
  - Device or other IDs (the F5 device proof): required, the user cannot opt out; not processed
    ephemerally, because the proof stays until the account is deleted; app functionality and
    account management.
  - No analytics, developer communications, advertising or marketing, fraud prevention, security
    and compliance, or personalisation purpose.
- **Shared:** Device or other IDs is not shared.
- **Not selected:** Contacts, and every type not listed above.
- **Security:** data is encrypted in transit.
- **Accounts:** created with a username and password, or with OAuth. Account deletion resource:
  https://giftiary.app/account-deletion/. There is no separate way to request deletion of data
  without deleting the account.

Where a draft answer in the table differs, this declaration is what was entered. It was made
before gift idea and wish photos existed and has not been changed since; re-check it against the
Photos row and the section above.

## Before submitting

- [ ] Every `[VERIFY]` above resolved by the owner.
- [ ] Answers consistent with the published privacy policy (`docs/legal/privacy-policy-en.md`,
      `-hu.md`, effective 30 November 2026, covering device proofs, the F5 other-device
      removal, members' access to wish photos and native Google sign-in) and with the account-deletion page. Their 12 November versions were published and
      verified live (website PR #9, `a675918`; `docs/release-checklist.md`, Gate B); the 18 November
      versions went live with website PR #16; the 30 November versions are published
      by website PR #17. The
      corrected Play Data safety declaration above was submitted for review on 14 November 2026.
- [x] Deletion URL https://giftiary.app/account-deletion/ entered in Play Console.
- [ ] Account-deletion answer consistent with the current Play policy check in
      `docs/release-checklist.md`, Gate B.
