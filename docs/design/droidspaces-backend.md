# Droidspaces local engine backend

Status: experimental source integration. It is not enabled by default and does not migrate an existing proot installation.

## Boundary

The Droidspaces backend is an Android host concern. DSH, its patches, the dsh-go bridge, terminal sessions and phone MCP continue to run unchanged inside the Linux guest. Do not forward individual bash or terminal calls through the broker.

`RuntimeController` selects an `EngineProcess`. `DshProcess` retains proot/direct/tawcroot; `DroidspacesProcess` uses the same composed guest command in an App-owned container. Container running and DSH ready are different states: readiness still requires the DSH token and a loopback connection.

The Droidspaces runtime is installed under `filesDir/runtime-droidspaces`. The existing `filesDir/runtime` home, sessions and packages are not shared with it. Enabling one backend never rewrites the other's files.

## Control channel

The production transport is `127.0.0.1:18788` (`runtime/droidspaces/broker`). The broker:

- authenticates the calling UID through `allow_uids` **or** its current package UID through `allow_packages`, plus an App-private token;
- accepts only an argv array whose executable is `/data/local/Droidspaces/bin/droidspaces`;
- executes it directly with a clean environment and `/` as cwd, never through a shell;
- limits argv, time and output, and marks timeouts/truncation explicitly;
- never receives DSH credentials in argv. The short-lived guest launch script carries environment values and is deleted after launch.

The older generic root command protocol remains supported only as a development transport. It is not the production boundary and must not be exposed to the guest.

Package authorization is the durable path. The broker resolves `allow_packages` from `/data/system/packages.list` on every request, so uninstalling/reinstalling an app (which changes its UID) does not require a config edit. The two DSH package names are also compiled in as fallbacks so an older installer that rewrites the config with only `allow_uids` cannot lock the app out. The host root channel uses the same `allow_packages` list; rootd resolves it at startup, while the broker refreshes per request. Keep both package names in the root config and keep only a fallback UID for the production app.


## Container policy

The first implementation uses host networking because the verified device lacks bridge/veth support and the phone relay targets Android loopback/abstract sockets. Do not enable NetworkManager, `--disable-ipv6`, `--selinux-permissive`, hardware access or privileged mode.

The bundled Ubuntu base has **no `/sbin/init`**. Each start writes an App-owned `/var/lib/dsh-app/droidspaces-init` (bash PID 1, reaps children, handles TERM) and passes it with `--init`; do not rely on systemd or another distro init. Stopping DSH also stops this App-owned container, but never other containers or the Droidspaces daemon.

The container mounts tmpfs over `/tmp`. Launch logs, the startup token, supervisor PID and exit code therefore live under `/var/lib/dsh-app/`, which is the same persistent rootfs path on the host and in the container. Do not move them back to `/tmp`: the host app can never see those files.

Inside the container DSH runs as real root (UID 0). On host networking, the phone relay's abstract-socket peer is therefore UID 0 rather than the App UID. `PhoneBridge` admits UID 0 **only** when the Droidspaces backend is selected, and still requires the per-launch hello token. proot, direct and tawcroot keep the same-UID rule. Do not make UID 0 unconditional.

The host root channel listens on `127.0.0.1:18787` and also admits UID 0. Because the container shares host loopback, container root can use it directly. Every Droidspaces start copies the `dsh-root` guest client to `/usr/local/bin/dsh-root` so the agent has the same command as in proot. This is deliberate full host-root access, not a privilege boundary: treat every process in the Droidspaces container as trusted host root. `/sdcard` is mounted through `--enable-android-storage`; `/data` is not mounted directly and is reached through `dsh-root`.

Start/stop replies are reconciled. An incomplete transport, timeout or missing response is unknown, not success. A successful container start is not DSH readiness; a container stop requires a later PID check. The engine stop path validates the guest PID's executable identity before signalling it. Reset refuses to delete a rootfs when container cleanup is unconfirmed.

## Update and compatibility contract

Record the DSH Go commit, DSH/Node/Ubuntu versions, Droidspaces version and binary SHA-256 in the compatibility matrix. Treat JSON as 0/1 flags, ignore unknown keys, and never require optional fields. `check` returning zero is not sufficient: both `root` and `requirements_met` must be 1.

Before release, test daemon and direct CLI modes, run exit codes 0/7/126/127/137, stdin/stdout/stderr separation, incomplete daemon responses, stop reconciliation, phone MCP, node-pty resize/signals, DNS changes, storage mounts, engine upgrades and safe mode. Desktop unit tests do not replace these device checks.

## Versioning and release

Keep the integration on a branch/tag series such as `droidspaces-v0.1.x`, based on a named upstream DSH Go commit. Do not rebase published tags. Each release records:

- the dsh-go commit and App version;
- DSH, Node, pnpm and Ubuntu runtime versions;
- the Droidspaces release tag, binary SHA-256 and CLI probe result;
- the broker protocol version and compatibility JSON hash.

Build the broker from the same commit in CI and publish its source with the APK. A release must include `SHA256SUMS` and the compatibility file; a version bump without a new device verification record is not release-ready. `.github/workflows/droidspaces-apk.yml` builds the full arm64 runtime and a test APK on an x86_64 runner; it is manual-dispatch/fork-branch only and uploads the APK with its checksum.

Maintained test fork: <https://github.com/wood-sheep/dsh-Go>, branch `feature/droidspaces-backend`. The branch head includes the original integration at `9f7baa1` plus the device-verification fixes (authorized pushes). Use the Actions tab or `gh workflow run droidspaces-apk.yml --ref feature/droidspaces-backend` to build the test APK.

The test workflow reuses the checksum-pinned runtime from the official v1.6.1 APK and injects the locally built broker; it does not rebuild the runtime. This avoids depending on package mirrors that currently return 404, while keeping the engine version identical. Broker injection is recorded in the runtime manifest and checked by `tooling/check_runtime_bundle.py`. The upstream project does not accept external pull requests, so use a maintained fork and keep `upstream` as a remote rather than opening unsolicited PRs.

## Current verification scope

Pure JVM tests cover the CLI, root transport and process lifecycle. The side-by-side APK and phone MCP were verified separately on the device.

Verified on the device workspace on 2026-12-03:

- 25 Kotlin/JVM tests passed: CLI parsing/reconciliation, direct-argv and owner-only shell transports, minimum version, custom init, readiness/exit, lost launch reply, validated stop, container cleanup, unresponsive-engine settlement and broker install-script generation.
- `gofmt`, `go test ./...` and the broker arm64 build passed. The broker binary was checked as an ELF and built with `CGO_ENABLED=0`.
- The real broker was started temporarily on port 18788. From the App UID it returned status, accepted only the fixed CLI argv, rejected a wrong token and `/bin/sh`, propagated exit 7 and reported timeout 124. The Kotlin transport reached the same broker successfully.
- The generated broker installer was executed as root against temporary data/module paths (not `/data/adb`): permissions were 0700/0600/0644 as intended, the broker started, a second install stopped the old PID before replacing the binary and started a new one, and the App UID then received `v7.2.0` from the fixed CLI.
- An isolated Alpine container passed start/show/info/run/stdin/exit 127/7/stop/PID checks through the broker.
- An isolated Ubuntu 24.04.5 rootfs copied from the installed runtime (excluding `/root`, sessions, phone bridge and auth overlays) ran as a container with host networking. Node 24.22.1, DSH 0.2.2-rc.1, Python 3.12.15, DNS, `/dev/null`, `/dev/ptmx`, PTY and signals all worked.
- The same container ran the real `dsh web` with the production patch chain on port 3091: token login appeared, root returned 401 without it and 303 with it. This used the App-owned lightweight init because the bundled rootfs has no `/sbin/init`.
- An App-UID-owned rootfs booted correctly. With the generated init, root-created ordinary files were group App-UID and writable by the App; an explicit `0600` file remained root-only, confirming the documented limitation.
- All temporary test containers, test rootfs and the temporary broker were removed after the earlier isolated tests. No user container or proot data was changed.
- A CI-built side-by-side APK (`io.github.ccch1mneyyy.dsh_app.test`, version 1.6.1) installed alongside the release App. Onboarding, the Droidspaces switch under 设置 → 诊断 → 开发者选项, and the separate 1.4 GB runtime were exercised.
- The final APK comes from Actions run `47312602192` in the temporary public repository `wood-sheep/dsh-go-ci-temp` (the fork's own Actions were disabled); its SHA-256 is `1294001283d6979b856bb3f78e76e2054741d3ce55c7ce405fa76857b3e7ed17` (artifact `droidspaces-test-apk-arm64`).
- The first-run 本机 choice now offers `无容器 · proot` and `Droidspaces 容器` side by side; choosing Droidspaces installs the broker before the isolated runtime.
- 设置 → 本机引擎 now has a 运行位置 row. It opens a sheet for proot and every App-managed Droidspaces container, with new/rename/delete/stop actions; switching confirms before stopping a running engine, then switches and restarts it. The default container is migrated as profile `default`; additional containers get their own `runtime-ds-<id>` rootfs. The sheet, default-list and proot→Droidspaces activation were checked on device; the old developer-options Droidspaces switch is gone.
- Create, activate, rename, stop and delete were exercised on device with the engine stopped: a second profile was created with its own `runtime-ds-<id>` rootfs, started as `dsh-go-<uid>-<id>`, renamed, stopped, switched back to `default`, and deleted from the profile list. Deleting exposed a real issue: the container writes as root, so app-side deletion left the rootfs behind; deletion now finishes through the root channel and keeps the profile if cleanup fails.

Package authorization was exercised by uninstalling and reinstalling the test app (UID `10296` -> `10297`) with the broker configured as `allow_uids: []` and `allow_packages: [test, production]`; the container still started. The broker code resolves package UIDs per request and has a unit test that changes the UID behind a stable package name.

Existing-container discovery and adoption were also exercised on the final APK. `adopt-test` was discovered from `/data/local/Droidspaces/Containers/*/container.config`, adopted as an external profile backed by a symlink to the original `runtime-droidspaces/rootfs`, activated and started (`adopt-test`), switched back to `default`, then deleted. Deleting the external profile removed only `runtime-ext-<id>` and left the original rootfs intact. Discovery reads the configs directly as the app UID, so it does not depend on the root channel. The home `本机` chip opens the host sheet with a `运行位置` section; discovery/creation actions are refused while the engine is running.
- The test App started DSH inside container `dsh-go-<test uid>` on host networking. The startup token was read automatically after the tmpfs path fix (31 s first start, 23 s restart); stop returned the UI to 已停止 and left no running test container.
- Turning the Droidspaces switch off and on again persisted `droidspacesEngine=true`, restarted the broker and started cleanly without an install-failure notice after the root-response parser fix.
- Phone MCP from container UID 0 completed `initialize` and `tools/list` against the live bridge with no UID-0 refusals after the bridge fix. proot/tawcroot still use the same-UID rule.
- The container-side `dsh-root` client reached the host root channel: `dsh-root status` returned v1.0.0, `id` was Android UID 0, `getprop ro.product.model` returned `SCMR-W09`, and `/sdcard` was readable. The client is now installed by every Droidspaces start from an app asset.
- Switching the backend off and starting again exercised the tawcroot → proot fallback chain. The test package's proot rootfs was itself incomplete from an earlier interrupted reinstall, so proot exited with a missing `/usr/bin/env`; this is test-data damage, not a backend regression. The release App's proot runtime was not touched.
- The release App and its running engine stayed on port 3080 throughout; the test engine used 3081. Test-only files were kept outside the release App's data directory, and the temporary root-channel UID allowlist was restored afterwards.

Not yet verified: Flutter generation/analyzer/tests (the arm64 host cannot run the repository's x86_64 Flutter SDK directly), the persistent broker boot module across a real reboot, and update/safe-mode/reset flows through the UI.

Known integration risk: App-local features still read and write the guest rootfs directly. The container init gives `/root` and `/root/workspace` a setgid App-UID group and the launch uses `umask 002`, so ordinary root-created files and directories remain writable by the App. A program that explicitly creates `0600` root-owned files can still make those particular files unreadable to the App's direct file path. A rebuilt App must test workspace browsing, UI config, skills, diagnostics, LKG, plugin settings and reset-keep against this case; if they fail, route those operations through a narrow guest-file service instead of broadening root access.

The `TawcrootLaunch` device view intentionally represents guest `/dev/null` as a link to the host-namespace `/dev/null` in `filesDir/runtime/dev-view`. Do not hand-replace those nodes with character devices; restarting the local engine recreates the links.
