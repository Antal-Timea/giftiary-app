# Store screenshots

Development tooling for the Google Play phone screenshots (HU and EN). Nothing here ships in the app, and no screenshot or photo is committed.

The plan these follow is in `docs/audit/2026-12-11-u3.3-screenshot-plan.md`; this tooling was prepared in U3.3b (`docs/audit/2026-12-11-u3.3b-screenshot-tooling.md`).

## Safety model

Every guard fails closed: anything that cannot be proven stops the step before its side effect.

- **Isolated stack:** `stack-init` copies `supabase/config.toml` and the migrations into `tools/screenshots/stack/` (git-ignored).
  - The copy has its own project id, `giftiary-store-shots`, and its own ports (API 55621, database 55622), so `supabase start --workdir` makes separate containers and volumes.
  - The owner's own local stack (`Giftiary`, ports 543xx) and the hosted project are never touched.
  - Studio, analytics, edge functions, realtime and the seed file are off in the copy; the app uses none of them.
- **Before every Supabase CLI command**, including `stop` when nothing runs, the workdir must:
  - be this folder's own real path, with no symlink or junction;
  - hold a config byte-identical to a fresh isolated copy, so any edit is refused;
  - have exactly the isolated project id and ports;
  - carry no `.env` files, no remote linkage (`.temp/project-ref`) and no `[remotes]`.

  The CLI then runs as an argument vector, without a shell, and without `SUPABASE_*` environment overrides.
- **This machine's Docker and adb only:**
  - Before any docker or Supabase CLI command, the Docker endpoint is read offline: `DOCKER_HOST`, otherwise `DOCKER_CONTEXT`, otherwise the current context in the Docker client config and that context's `meta.json`. It must be this machine's named pipe, exactly `npipe:////./pipe/<name>` (Docker Desktop on Windows: `docker_engine` or `dockerDesktopLinuxEngine`), or an absolute Unix socket path, `unix:///<path>` (Linux and macOS), with no host, query, fragment, `.` or `..`. Setting both `DOCKER_HOST` and `DOCKER_CONTEXT`, or a context name defined twice, is refused as ambiguous.
  - This checks the endpoint's form, not where the daemon physically runs: a local pipe or socket can itself forward to another machine. The capture therefore also requires the owner's own trusted local Docker Desktop context, confirmed at the first real run.
  - A `tcp://` or `ssh://` endpoint, a pipe on another server, a socket URL with a host, a relative or malformed endpoint, an unresolvable context or an unreadable config is refused. A remote daemon's labels would say nothing about this machine's ports, and no remote daemon is asked anything.
  - Before any adb command, `ADB_SERVER_SOCKET`, `ANDROID_ADB_SERVER_ADDRESS` and `ANDROID_ADB_SERVER_PORT` must be unset, so the capture cannot reach another machine's adb server and devices.
- **Identity proven by Docker:**
  - `start` first checks that no other project's container publishes 55621 or 55622.
  - `status`, and so `seed`, `reset`, `build` and `capture`, need a successful `supabase status` plus the Supabase CLI project label `giftiary-store-shots` on the containers publishing those ports.
  - `stop` names the project explicitly.
- **Local only:**
  - Every HTTP request goes through one function that accepts only `http://127.0.0.1:55621` and an `/auth/v1/`, `/rest/v1/` or `/storage/v1/` path. It refuses user info, other spellings of the host, `..` and fragments.
  - Environment proxies are ignored, and redirects are refused, never followed.
  - Errors show only the status, a short error code and a request label with ids removed, never a response body.
  - There are no product-link, email or photo fetches.
- **Explicit opt-in:** `stack-reset`, `stack-stop`, `build` and `capture` delete, overwrite or install, so they run only with `--disposable`. `seed` refuses if the accounts already exist; it never resets anything by itself.
- **No email:** the dataset uses link invites only. An email invite would queue a real email through Resend if a key were configured.
- **Disposable worktree build:**
  - `build` writes a debug-only cleartext rule for `10.0.2.2` only into the root of a separate, clean, linked worktree of this repository, on a real path, without `local.properties` or `app/src/debug`.
  - It creates `app/src/debug` itself and removes it only if it created it.
  - Supabase settings in the user or project `gradle.properties`, or in `ORG_GRADLE_PROJECT_supabase*`, `GRADLE_OPTS` or `JAVA_TOOL_OPTIONS`, are refused. The isolated URL and the stack's local demo key go to Gradle as `-P`, the highest-precedence source.
  - The built APK is then inspected offline with the Android SDK's own tools (`ANDROID_HOME`): `apkanalyzer dex code --class app.giftiary.BuildConfig`, `aapt2 dump xmltree` and `aapt2 dump resources`.
    - The **compiled** `BuildConfig.SUPABASE_URL` must be exactly `http://10.0.2.2:55621`, and `SUPABASE_PUBLISHABLE_KEY` exactly the running isolated stack's key. Keys are compared, never printed.
    - The packaged manifest's `networkSecurityConfig` must resolve to `xml/store_shots_local_backend`, with one file whose compiled content is exactly cleartext to `10.0.2.2` (no subdomains, nothing else), and no `usesCleartextTraffic`.
    - No hosted Supabase URL or 543xx address may appear anywhere in the code.

    A missing tool or unreadable output refuses. The APK is copied to `out/build/` with its commit, SHA-256 and the key's hash.
- **Dedicated emulator:**
  - Only an emulator whose AVD is named `GiftiaryStoreShots*` and that reports `ro.kernel.qemu`/`ro.boot.qemu = 1` is driven, given explicitly with `--serial`.
  - Its identity is checked again before the install and before each `pm clear`.
  - The tool never changes a device's or this machine's clock. Capture stops unless the emulator's date is the day the fixture was seeded for.
- **Verified APK:** capture installs only `out/build/app-debug.apk`, and only if its SHA-256, its commit (the `--commit` you intend) and its backend still match the build record. The same compiled inspection is then repeated against the **currently running** stack's key, and the install output must say `Success`.
- **adb commands are checked** by exit code, and install, `pm clear` and `am start -W` also by their success output.
  - The one retried failure is a UI dump while waiting for an element, because the screen may still be changing. The wait never scrolls after a failed dump, only after it has seen the screen without the element, and it ends in an error at its deadline.
- **Each screen is saved only when:**
  - a fresh UI dump, in a new temporary file on the device that is removed again, is a `<hierarchy>` whose nodes all belong to Giftiary, with no overlay or other app;
  - the dump shows every piece of that screen's route evidence (`EVIDENCE` in `device.py`, for example the Home title and *Coming up* with Alex, or the gift's own options button). A label shared by several screens is always paired with one that only that screen shows;
  - `dumpsys activity activities` names Giftiary's `MainActivity` as the resumed activity; if it cannot be told, nothing is saved;
  - the dump's visible text has no address outside `example.com`, no join-link fragment and no token-like string;
  - the screenshot is a valid 1080 × 2400 PNG;
  - a second fresh dump after the screenshot shows the same.

  The sensitive-text scan reads the accessibility tree, not pixels: every image still needs a human review. The sharing screen is captured without tapping "Share link".
- **Runs never mix:** each capture writes to a new `out/runs/<time>/` and never overwrites a file. It is marked complete only when all 14 raw images are saved, with their hashes, build, fixture day, AVD serial and locales in `capture.json`. `compose` takes only a run that meets all of these:
  - its name is the `YYYYMMDD-HHMMSS` folder;
  - its files are real paths (no symlink or junction);
  - its manifest records a full commit, an APK hash, the isolated backend, a valid fixture day, an emulator serial and the two locales;
  - its 14 files still match their hashes and nothing else is there.

  Hashes protect against accidental mixing and corruption, not against a forged run. The human review of every image stays mandatory.

## Dataset

The dataset is fictional and lives in `fixture.py`.

- **Accounts:** Lena (one HU, one EN account), Alex and Sam, all at `example.com`.
- **Lena's data:** her friend Alex has a birthday 21 days after the seed day, a planned and an unplanned idea, and last year's gift. Her sister Nora has a name day 9 days ahead, a gift received from her and one given to her.
- **Shared list:** Alex's birthday list is shared with Lena and Sam through real invites. Lena reserves one wish and Sam another, so Lena's guest view shows available, *you're getting this* and *reserved*.
- **Lena's own list:** Sam joined it by link, and one link is open. It has no reservation state, as for any owner.
- **No Christmas:** the screenshots stay evergreen.
- **Money:** HUF on the HU account, EUR on the EN account.

**Photos are optional and supplied from outside:**
- Pass `--photos=DIR`. `DIR/photos.json` must set `"approved_for_play": true` and say who approved the photos and when. Keys are `fixture.PHOTO_KEYS`.
- Files are decoded, size-checked and re-encoded as plain JPEG, which removes metadata.
- Without photos the app shows its own fallbacks.

## Steps

You need:
- Docker Desktop, local;
- Node, for `npx supabase@2.121.0`;
- Python 3.11+ with Pillow;
- the Android SDK, with `ANDROID_HOME` set, `cmdline-tools/latest` (for `apkanalyzer`), build-tools (for `aapt2`), and an emulator image for a fresh Pixel 7 AVD.

1. `python tools/screenshots/shots.py stack-init`, then `stack-start`.
2. Create a separate worktree for the build, for example `git worktree add ../giftiary-store-shots-build <commit>`, and run `shots.py build --disposable --worktree=../giftiary-store-shots-build`.
3. Create a **new** AVD named `GiftiaryStoreShots_Pixel7`: Pixel 7, 1080 × 2400, 420 dpi, Android 36.x, `-partition-size 2047`. Boot it, and check its date is today.
4. `shots.py seed [--photos=DIR]` on the capture day.
5. `shots.py capture --disposable --serial=emulator-NNNN --commit=<the full commit built in step 2>`.
   - The first real build and capture are also the **mandatory runtime preflight**: every guard above must pass on the real stack, APK and emulator.
   - If any guard refuses, stop and report. Never bypass or weaken a guard to get past it.
6. `shots.py compose --run=<YYYYMMDD-HHMMSS> --compare`. It writes 1080 × 1920 RGB PNGs to `out/runs/<time>/composed/baseline/<lang>/`, and comparison sheets at about 270 px wide.
   - `--layout=large` writes to `composed/experimental-large/`. It is **experimental**: its bottom crop can remove real content, so it is not for export unless a human has checked every image.
7. Review every image at full size and at about 270 px wide, in both languages, for anything sensitive and for legibility. Then record the provenance (`capture.json`) in the audit note.
8. When done: `shots.py stack-stop --disposable`. Delete the AVD and the build worktree.

## Low-memory staged run (Windows)

For a host near its memory limit. The reviewed plan is in `docs/audit/2026-12-11-u3.3c-capture-readiness.md` (G, H). Estimates and the WSL cap are not guarantees: the measured gates decide, and they are never lowered during a run.

### Monitor

- **`monitor --log=out/monitor-<time>.csv`** runs from before Docker starts until after shutdown.
  - It creates the log's folder, never overwrites a log, samples available memory and `Pages Input/sec` every 2 s, and writes numbers only.
  - It prints `pause` below 1 000 MB.
  - **It exits:**
    - **3** at once below 700 MB, or when memory cannot be read;
    - **4** after 30 s above 500 pages/s;
    - **5** when the paging counter has no valid sample after its 10 s warm-up.
- **`monitor --check=LOG`** must pass immediately before **every** step. It passes only if the log was written within 10 s and its last verdict is `ok`.
  - A monitor that exited, stalled or reads `pause` means no new step starts.
  - An unexpected monitor exit stops the run.
- **`monitor --gate=MB`** checks memory once: 0 = pass, 1 = fail.

### `build --low-memory`

**Options:** it adds one fixed set, and nothing else can be added:
- `--max-workers=1 --no-parallel`;
- `-Dorg.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8`;
- `-Pkotlin.compiler.execution.strategy=in-process`.

**Refused before any side effect** (with or without the flag): unknown, repeated or empty arguments. With the flag, also:
- `JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS` or `JDK_JAVA_OPTIONS` in the environment;
- less than 3 700 MB available.

**While Gradle runs:**
- **Own job:** Gradle runs in a Windows Job Object created for it. It is started suspended, put into the job, then resumed.
  - The kernel keeps every descendant in that job (no breakaway).
  - Only the job is ever terminated, and closing it ends anything left in it.
  - It never uses `gradle --stop` and never ends processes by name or PID guess.
- **Memory:** sampled every second into `out/build/memory.csv`. Below 700 MB, on sustained paging, on a missing counter after warm-up, on an error or on an interrupt, the job is terminated. The kernel's active count must then reach 0. If it does not, the error says "NOT confirmed ended" with what remains.
- **Proof of exit:** the job's own active count reaches 0 within 120 s of Gradle's exit. A count or process list that cannot be read is a failure, never a proof.
- **Identification:** every job member is identified from its image name and its parsed Windows argv (never stored or printed). If the job's total process count is higher than the number identified, a process exited unseen, and the build stops.
- **Proof of the bounded build:**
  - exactly one `GradleDaemon` JVM, whose JVM options (before the main class) hold only `-Xmx1536m` heap caps and `-XX:MaxMetaspaceSize=512m`, with no `MaxHeapSize` or `MaxRAM*` options;
  - the wrapper (`GradleWrapperMain`), which carries the `jvmargs` text as a program argument, never counts;
  - any Kotlin daemon, other JVM, `@argfile`/`-jar` JVM or unidentified process stops the build;
  - this proves where compilation could run, inside the bounded build JVM. It does not read the Kotlin plugin's own setting.

The default `build` is unchanged.

### Stages and gates (`Available MBytes`)

Before every step, `monitor --check` must pass.
- **S0, before Docker:** ≥ 6 800.
- **S1:** Docker Desktop, `stack-init`, `stack-start`; let it settle 2 min.
- **S2:** `build --low-memory`; the tool enforces its 3 700 gate.
- **S3:**
  - `seed` on the fresh stack, with no reset;
  - **if `seed` refuses, stop the run:** no reset, no retry;
  - then, **after the seed and immediately before the emulator**, `monitor --gate=3300`;
  - then the emulator with `-memory 1536 -no-window -no-audio -no-boot-anim`, and `capture`.
- **S4:** shut down.
- **S5:** `compose`.

### Cancellation

- Stop the current step's own process by its recorded PID and creation time; the build ends its own job itself.
- Then shut down in reverse order of creation:
  1. the emulator (`adb -s emulator-NNNN emu kill`);
  2. the stack (`stack-stop --disposable`);
  3. Docker Desktop, only if this run started it **and** `docker ps -a` shows no container outside `giftiary-store-shots`.
- After a partial start, remove only what exists and was created by this run.
- No retry and no larger heap without a new review.

**Tests**: `python -I -m unittest discover -s tools/screenshots -p "test_*.py"`. They start no stack, emulator, Docker or Gradle, and reach no network. They use mocks, temporary git repositories, and a loopback test server standing in for the stack.
