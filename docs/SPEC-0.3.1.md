# Commit Helper 0.3.1 specification

Decisions confirmed through /grill-me on 2026-12-31.

## Scope

0.3.1 is a four-platform parity release: IntelliJ, VS Code, Orca, OpenIDEA.

### 1. Commit message quality gate (commitlint-compatible, static only)

- Read common static config: .commitlintrc (JSON), .commitlintrc.json, .commitlintrc.yaml/.yml, package.json "commitlint".
- Support built-in @commitlint/config-conventional preset in extends; ignore unknown external extends and report.
- Do not execute JS/TS config, do not dynamically load npm packages, do not add a Node runtime requirement.
- Map common rules: type-enum, scope-enum, type-empty, scope-empty, subject-empty, subject-full-stop, subject-max-length, header-max-length, header-trim, body-leading-blank, body-max-line-length, footer-leading-blank, footer-max-line-length, body-empty, footer-empty (and support +/-/0? level semantics where possible).
- Built-in fallback rules from existing committypes when no commitlint config exists: type-enum, subject non-empty, subject <= 72, subject full stop, body line length.
- Default = warning only. A settings toggle "Block write when errors" defaults OFF. Validation happens after LLM response, in Compose dialog, and live in commit message box for manual edits.
- One-click fixes only for mechanical issues (trim trailing period, whitespace).
- Invalid config falls back to plugin settings with a warning.

### 2. Compose Commit Message

- New independent action/command in IntelliJ and VS Code.
- IntelliJ DialogWrapper; VS Code QuickPick/InputBox equivalent.
- Fields: type -> scope (suggested) -> subject; optional body; breaking change checkbox + description; issue prefill/edit.
- scope candidates: commitlint scope-enum when present; otherwise changed files top-level directories + scopes in last 100 commit subjects. With enum restrict to enum, otherwise free text.
- issue: reuse IssueKeyExtractor (branch, recent subjects); accept PROJ-123 and #123; optional.
- breaking: checking it inserts ! in header and "BREAKING CHANGE: <desc>" footer; empty description is a warning.
- The final message can be written to the commit message box. It never commits/pushes.
- Existing Generate Commit Message stays unchanged as the main flow; validation covers generated, manually edited and Composer messages.

### 3. Local model presets

- Add Ollama (http://127.0.0.1:11434/v1) and LM Studio (http://127.0.0.1:1234/v1) providers.
- Reuse the OpenAI-compatible client. No API key required.
- Connection test / model discovery via GET /models when available; model remains editable.
- HTTPS or loopback HTTP only. No local CLI execution, no subscription login.

### 4. Orca Source Control AI core gaps

- custom commit prompt suffix (applies to the commit message prompt);
- diff character budget with fair per-file allocation;
- cancel generation for the message generation path.
- Do this in IntelliJ, VS Code (parity), and expose equivalent options in Orca/OpenIDEA plugin UI.

### 5. Versions and publish

- All four platforms: 0.3.1.
- Update README (4 languages), CHANGELOG, change notes, 0.3.1 release docs.
- After verification passes: git commit + push + tag v0.3.1 and publish all four market artifacts.

## Verification

- Automated tests for both IntelliJ and VS Code logic; all existing tests stay green.
- Real click verification: IntelliJ IDEA 2026.3.2 and current VS Code: install plugin/extension, new feature flows plus staged-only / Smart Split / Settings regression; local mock LLM server (no real external key).
- Compatibility: IntelliJ Plugin Verifier 2024.1 / 2024.3 / 2026.2; VS Code engines ^1.90.0 declared check plus current stable smoke.
- Security: review secrets/logging, URL https/localhost policy, HTML/JS injection, git argument-array use, static commitlint config parsing, repo secret scan, npm audit and available dependency vulnerability scan; fix High/Medium findings and write report.

## Explicit non-goals

- Claude/Codex subscription login providers; Git hook, CLI, PR description generation.
- Executing commitlint JS/TS configs or loading arbitrary npm configs.
- .commit-helper.json team config (defer).
- External pentesting; automatic Kotlin/Gradle major upgrades.
- No auto-run destructive git operations; no tag rewriting.
