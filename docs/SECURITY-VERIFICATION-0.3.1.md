# Security verification — Commit Helper 0.3.1

Date: 2026-12-31. Scope: the 0.3.1 changes across IntelliJ, VS Code, Orca and OpenIDEA.

## Checks performed

- Reviewed the new commitlint config reader: it reads only fixed file names in the repository root; Kotlin YAML uses SnakeYAML `SafeConstructor`; JS/TS configs are reported and never executed; no npm config packages are loaded or downloaded.
- Reviewed the new Compose/commitlint UI text sinks: the IntelliJ validation label escapes HTML before constructing Swing HTML; the Orca panel and VS Code flow use text fields/QuickPick rather than raw HTML injection.
- Reviewed process invocation: IntelliJ uses GitLineHandler / GitCommand, Orca uses `execFile('git', args, ...)` argument arrays, and OpenIDEA uses `process::run` argument arrays. No new shell interpolation was introduced.
- Reviewed API key paths: the new providers do not log request headers or key material; OpenIDEA secrets use the declared `api-key` id; existing key storage stays in IDE credential stores / Orca secrets.
- Scanned all tracked and untracked text files under the repository (170 files, files <= 2 MB) for common credential patterns (GitHub tokens, OpenAI-style keys, Google API keys, private key headers, AWS access keys): 0 hits.
- VS Code package has no runtime or dev dependencies (so there is no third-party npm tree to audit; `npm audit` cannot create a report without a lockfile).
- Checked IntelliJ's bundled SnakeYAML dependency rather than adding a new YAML package.

## Finding fixed

- **Medium — loopback URL validation could accept a non-loopback hostname.** Kotlin and OpenIDEA accepted any hostname starting with `127.` for plain HTTP. A hostname such as `127.evil.example` could therefore be treated as loopback. Fixed in `UrlPolicy.kt` and OpenIDEA `is_allowed_base_url` to accept only a proper four-octet 127.0.0.0/8 IPv4 literal (plus localhost / ::1). Added regression tests for `127.evil.example` and invalid octets. VS Code and Orca already required a numeric IPv4 pattern.

## Residual risk / limitations

- commitlint config is read from the repository root; a very large config file is limited by normal IDE file reading, not an explicit size cap.
- unsupported commitlint rules are ignored (reported only for unsupported extends); type-case/subject-case are supported.
- no external penetration test, no live third-party API keys used in QA.
