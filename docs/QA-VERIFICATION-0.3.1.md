# QA / verification report — Commit Helper 0.3.1

Date: 2026-12-31.

## Automated tests

| Platform | Result |
|---|---|
| IntelliJ | 269 tests passed, 0 failures |
| VS Code | 39 tests passed, 0 failures |
| Orca | 35 tests passed, 0 failures |
| OpenIDEA | 28 tests passed, 0 failures |

- IntelliJ: `./gradlew test` → BUILD SUCCESSFUL.
- VS Code: `npm test` → 39 pass; `npm run check` / node syntax check passed.
- Orca: `orca plugin test orca-plugin --json` → ok, 35; `orca plugin validate orca-plugin` → ok.
- OpenIDEA: `cargo test` → 28 pass; `openidea-plugin check .` → ok; signed .oiplugin check → ok.

## Compatibility

IntelliJ Plugin Verifier against **0.3.1** produced these results after the compatibility fixes:

- IC-241.14494.240 (2024.1) — **Compatible**. 1 usage of scheduled-for-removal API.
- IC-243.21565.193 (2024.3) — **Compatible**. 1 usage of scheduled-for-removal API and 2 usages of deprecated API.
- IU-262.8665.258 (2026.2) — **Compatible**. 1 usage of scheduled-for-removal API and 3 usages of deprecated API.

The verifier passed with EXIT=0 after fixes.

### Compatibility problems found and fixed

1. **2026.2 compatibility problem**: `ChangeListManager.scheduleUpdate()` is no longer available (NoSuchMethodError risk).
   Replaced with the stable `FileStatusManager.getInstance(project).fileStatusesChanged()`
   after a successful split commit in `SplitActions.kt`.
2. **Internal / override-only API usage**: the split Push flow implemented `DataContext` itself and
   directly called `AnAction.actionPerformed`. Reworked to use `SimpleDataContext` and
   `ActionUtil.invokeAction`; the verifier now reports only deprecation/scheduled-for-removal
   notices (no compatibility problem).

VS Code `engines.vscode` remains **^1.90.0**; parsed successfully from `vscode/package.json`.
No second older VS Code copy was installed (per agreed A plan).

## Security verification

See [SECURITY-VERIFICATION-0.3.1.md](SECURITY-VERIFICATION-0.3.1.md). One Medium finding
(loopback hostname prefix validation accepting `127.evil.example` for HTTP) was found in
IntelliJ/OpenIDEA and fixed, with regression tests. Secret pattern scan: 0 hits.

## Functional click verification — PARTIAL (VS Code passed)

### VS Code — PASSED (2026-12-31)

- After the user approved Computer Use access, the VS Code extension from the Marketplace
  (me-tool.commit-helper-me-tool 0.3.1) was installed and loaded in the private Git test
  repository `/tmp/gch-click-031` (folder trust accepted, window reloaded).
- Command Palette → "Commit Helper: Compose Commit Message".
- Entered type `feat`, custom scope `ui`, subject `click flow works`, empty body,
  breaking change = yes with description `api change`, issue `PROJ-123`.
- Preview was: `feat(ui)!: click flow works\n\nBREAKING CHANGE: api change\nRefs: PROJ-123`.
  Clicked "写入" and then Source Control "提交".
- `git log -1` in the test repository confirms commit `119a7aa4434f69b668ccfa080c30cf46e76cf269`
  with exactly that subject and body; worktree was clean afterwards.

### IntelliJ — NOT DONE

- Computer Use access to IntelliJ IDEA was granted after user approval; the activation
  attempt was explored but the 0.3.1 plugin was not installed/reloaded and the end-to-end
  IntelliJ click walkthrough was not completed.
- The automated IntelliJ suite (269 tests) still passes.

**Status: VS Code actual click flow passed; IntelliJ click verification remains incomplete.**
Overall click verification is therefore not fully complete.
