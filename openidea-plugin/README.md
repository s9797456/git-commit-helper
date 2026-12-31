# Commit Helper for OpenIDEA

LLM-assisted commit message, branch, and annotated tag flow for OpenIDEA.

Version 0.3.1 adds a static commitlint quality gate, a Compose Commit Message
builder, Ollama / LM Studio presets, a custom commit prompt suffix, a fair
diff character budget, and cancellation for message generation.

## Usage

Run **Commit Helper: Commit / Push / Tag** from Find Action for the existing flow.

The command walks through:

1. Commit message (uses the Commit window draft by default; validated, see below)
2. LLM provider / model / API key (stored in OpenIDEA secrets/storage)
3. Branch examples and tag rules (stored for next time)
4. LLM branch suggestion — editable before continuing
5. LLM tag suggestion — editable annotated tag message
6. commit / push / tag step choices
7. optional merge target before tag
8. final confirmation, then the selected Git operations

0.3.1 adds these commands (the first two are also buttons above the Commit
window message):

- **Commit Helper: Compose Commit Message** — type → scope (suggested) →
  subject, optional body, breaking change + description, optional issue.
  Writing the result to the commit message box is a confirmation; it never commits.
- **Commit Helper: Generate Commit Message** — asks the provider for a
  Conventional Commit message from the included changes, validates it and
  writes it to the commit message box. Cancellable from the progress task.
- **Commit Helper: Validate Commit Message** — validates the current commit
  message box text on demand, offers the mechanical fixes and writes the fixed
  text back.
- **Commit Helper: Test LLM Connection** — for Ollama / LM Studio this calls
  **GET /models** and lists the discovered models. For cloud providers it sends
  a tiny completion.

The default source of changes is the commit window's included changes. The first
prompt can switch this invocation to **staged-only**.

## Commit message quality gate (static commitlint)

Validation runs after the LLM response, after Compose, when the Commit / Push /
Tag flow's message is confirmed, and as a before-commit check
(**Commit Options → Commit Helper: commitlint**). OpenIDEA has no commit
message change event, so manual edits are validated by the Validate command and
by that before-commit check.

Supported static config files (first match wins, the same order as IntelliJ):

- .commitlintrc (JSON), .commitlintrc.json
- .commitlintrc.yaml / .commitlintrc.yml
- `package.json` → "commitlint"

Built-in preset: `extends: ["@commitlint/config-conventional"]`. Unknown
extends entries are ignored and reported. JavaScript/TypeScript config files
(.commitlintrc.js/.cjs/.mjs/.ts/.cts) are never executed: they produce a
warning and the plugin's own fallback rules. An invalid config also falls back
with a warning.

Supported rules (0 = off, 1 = warning, 2 = error, named levels accepted):
`type-enum`, `scope-enum`, `type-empty`, `scope-empty`, `subject-empty`,
`subject-full-stop`, `subject-max-length`, `header-max-length`,
`header-trim`, `body-leading-blank`, `body-max-line-length`,
`footer-leading-blank`, `footer-max-line-length`, `body-empty`,
`footer-empty`, plus the preset's `type-case` and `subject-case`.

Without a commitlint config, built-in fallback rules come from the **Commit
types** setting: type-enum, subject non-empty, subject ≤ 72 characters,
subject must not end with a period, and body lines ≤ 100 characters. These are
level-2 rules but nothing blocks unless **Block write when errors** (default
OFF) is enabled; otherwise problems are warnings only. One-click mechanical
fixes trim header/trailing whitespace and remove the trailing subject period —
wording is never changed.

## Compose helpers

- Scope candidates: the commitlint `scope-enum` list when present (the scope
  is then restricted to it); otherwise top-level directories of the changed
  files plus the scopes used in the last 100 commit subjects (free text).
- Issue prefill: the same branch/recent-subject issue extraction as the rest of
  the plugin (`PROJ-123`), plus GitHub `#123` references. The field is optional.
- Breaking change: inserts `!` in the header and a
  `BREAKING CHANGE: <description>` footer; an empty description is a warning.

## Local model presets

- **Ollama** — `http://127.0.0.1:11434/v1`
- **LM Studio** — `http://127.0.0.1:1234/v1`

They reuse the OpenAI-compatible client, send no API key, and use **GET /models**
for model discovery (the model stays editable). Only HTTPS or loopback HTTP
base URLs are allowed. No local CLI is executed and no subscription login is used.
The base URLs are editable in the plugin settings (HTTPS or loopback HTTP only).

## Prompt controls

- **Custom commit prompt suffix** (Settings → Plugins → Commit Helper) is
  appended to the commit message prompt.
- **Diff character budget** (default 60000, minimum 1000) is shared fairly
  across files: small files keep their diff and the largest files split the
  remaining budget. It applies to message generation and to the branch/tag
  suggestion prompts.
- Generation runs in a cancellable task; cancelling aborts the provider request.

## Settings (Settings → Plugins → Commit Helper)

`commitPromptSuffix`, `maxDiffChars`, `blockWriteOnError`, `commitTypes`,
`ollamaBaseUrl`, `lmStudioBaseUrl`. Provider, model, branch examples and tag
rules are asked in the flow and stored in OpenIDEA storage; the API key is kept
in the OpenIDEA secrets store (`api-key`).

## Behavior

- Always creates and switches to a fresh branch from current HEAD.
- commit / push / tag are independent choices.
- Tag is annotated and pushed separately from the branch.
- Optional tag merge uses `git merge --no-ff`; a merge conflict runs
  `git merge --abort` and stops before tag creation.
- A failed step stops all following steps.

## Build

```sh
openidea-plugin build
openidea-plugin check
openidea-plugin pack . --key <publisher-key> --publisher s9797456
```
