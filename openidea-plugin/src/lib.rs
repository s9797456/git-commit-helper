use openidea_plugin::commit::{CommitChecks, CommitProblem};
use openidea_plugin::{CommitDraft, Error, Invocation, NotificationLevel, Project, Plugin, Task, host, register_plugin};
use openidea_plugin::HttpRequest;
use serde_json::{json, Value};

mod budget;
mod commitlint;
mod compose;

#[derive(Default)]
pub struct Main;

impl Plugin for Main {
    fn run_command(&mut self, id: &str, ctx: &Invocation, _arg: Option<&str>) -> Result<Option<String>, Error> {
        match id {
            "flow" => flow(ctx),
            "generate" => generate_command(ctx),
            "compose" => compose_command(ctx),
            "validate" => validate_command(ctx),
            "test-connection" => test_connection_command(ctx),
            _ => Err(format!("unknown command {id}").into()),
        }
    }
}

impl CommitChecks for Main {
    fn check(&mut self, _check: &str, draft: &CommitDraft, ctx: &Invocation) -> Result<Vec<CommitProblem>, Error> {
        if !block_on_error() {
            return Ok(Vec::new());
        }
        let Some(project) = ctx.project() else { return Ok(Vec::new()); };
        let Some(root) = repo_root_for(&project, draft) else { return Ok(Vec::new()); };
        let config = lint_config(&project, &root);
        let result = commitlint::lint(&draft.message, &config);
        Ok(result.errors().iter().map(|p| CommitProblem::new(p.message.clone())).collect())
    }
}

register_plugin!(Main, commit_checks);

// ---------------------------------------------------------------------------
// Small host helpers
// ---------------------------------------------------------------------------

fn ask(prompt: &str, default: Option<&str>) -> Result<String, Error> {
    match host::input(prompt, default)? {
        Some(value) => Ok(value.trim().to_string()),
        None => Err("Cancelled".into()),
    }
}

fn ask_multi(prompt: &str, default: Option<&str>) -> Result<String, Error> {
    match host::input_multiline(prompt, default)? {
        Some(value) => Ok(value.trim().to_string()),
        None => Err("Cancelled".into()),
    }
}

fn git(project: &Project, root: &str, args: &[String]) -> Result<String, Error> {
    let mut all = vec!["-C".to_string(), root.to_string()];
    all.extend(args.iter().cloned());
    let out = project.run_process("git", &all, None)?;
    if out.status == Some(0) { Ok(out.stdout.trim().to_string()) }
    else {
        let detail = if out.stderr.trim().is_empty() { out.stdout.trim() } else { out.stderr.trim() };
        Err(format!("git {} failed: {}", args.join(" "), detail).into())
    }
}

fn git_lines(text: &str) -> Vec<String> {
    text.lines().map(|x| x.trim().to_string()).filter(|x| !x.is_empty()).collect()
}

fn valid_ref(name: &str, branch: bool) -> bool {
    let n = name.trim();
    if n.is_empty() || n.len() > 240 { return false; }
    if n.starts_with('-') || n.starts_with('/') || n.ends_with('/') || n.ends_with('.') { return false; }
    if n.contains("..") || n.contains("//") || n.contains("@{") || n.contains('\\') { return false; }
    if n.ends_with(".lock") { return false; }
    if n.chars().any(|c| c.is_whitespace() || "~^:?*[]".contains(c)) { return false; }
    if branch && n == "@" { return false; }
    true
}

fn parse_object(raw: &str) -> Value {
    let text = raw.trim().trim_start_matches('\x60').trim_end_matches('\x60').trim();
    let start = text.find('{');
    let end = text.rfind('}');
    if let (Some(a), Some(b)) = (start, end) {
        if b > a {
            if let Ok(v) = serde_json::from_str::<Value>(&text[a..=b]) { return v; }
        }
    }
    serde_json::from_str(text).unwrap_or(Value::Null)
}

fn str_field(v: &Value, keys: &[&str]) -> String {
    for k in keys {
        if let Some(s) = v.get(*k).and_then(Value::as_str) {
            return s.trim().to_string();
        }
    }
    String::new()
}

fn stored(key: &str, default: &str) -> String {
    host::storage::get(key).ok().flatten().unwrap_or_else(|| default.to_string())
}

fn relative_to(root: &str, path: &str) -> String {
    let prefix = format!("{}/", root.trim_end_matches('/'));
    path.strip_prefix(&prefix).unwrap_or(path).replace('\\', "/")
}

fn repo_root_for(project: &Project, draft: &CommitDraft) -> Option<String> {
    if let Some(change) = draft.changes.first() {
        return Some(change.repository.clone());
    }
    let root = project.root().ok()?;
    git(project, &root, &["rev-parse".to_string(), "--show-toplevel".to_string()]).ok()
}

// ---------------------------------------------------------------------------
// Settings (the settings schema lives in settings.schema.json)
// ---------------------------------------------------------------------------

const DEFAULT_COMMIT_TYPES: &str = "feat, fix, refactor, docs, test, perf, chore, ci, build";
const DEFAULT_OLLAMA_URL: &str = "http://127.0.0.1:11434/v1";
const DEFAULT_LMSTUDIO_URL: &str = "http://127.0.0.1:1234/v1";

fn setting_string_or(key: &str, default: &str) -> String {
    host::setting_string(key).unwrap_or_else(|| default.to_string())
}

fn setting_number_or(key: &str, default: f64) -> f64 {
    host::setting_number(key).filter(|n| n.is_finite()).unwrap_or(default)
}

fn setting_bool_or(key: &str, default: bool) -> bool {
    host::setting_bool(key).unwrap_or(default)
}

fn prompt_suffix() -> String {
    host::setting_string("commitPromptSuffix").unwrap_or_default().trim().to_string()
}

fn max_diff_chars() -> usize {
    (setting_number_or("maxDiffChars", 60000.0).max(1000.0) as usize).min(10_000_000)
}

fn block_on_error() -> bool {
    setting_bool_or("blockWriteOnError", false)
}

fn commit_types() -> Vec<String> {
    setting_string_or("commitTypes", DEFAULT_COMMIT_TYPES)
        .split(',')
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .collect()
}

// ---------------------------------------------------------------------------
// Provider presets: OpenAI-compatible cloud + Ollama / LM Studio loopback
// ---------------------------------------------------------------------------

fn canonical_provider(raw: &str) -> Option<String> {
    let key = raw.trim().to_ascii_lowercase();
    let value = match key.as_str() {
        "openai" | "openai-compatible" => "openai",
        "anthropic" => "anthropic",
        "gemini" => "gemini",
        "ollama" => "ollama",
        "lmstudio" | "lm-studio" | "lm studio" => "lmstudio",
        _ => return None,
    };
    Some(value.to_string())
}

fn provider_is_local(provider: &str) -> bool {
    provider == "ollama" || provider == "lmstudio"
}

fn provider_default_model(provider: &str) -> &'static str {
    match provider {
        "anthropic" => "claude-3-5-sonnet-latest",
        "gemini" => "gemini-2.0-flash",
        "ollama" | "lmstudio" => "",
        _ => "gpt-4o-mini",
    }
}

/// Ollama / LM Studio base URL setting. Empty for non-local providers.
fn provider_base_url(provider: &str) -> String {
    match provider {
        "ollama" => setting_string_or("ollamaBaseUrl", DEFAULT_OLLAMA_URL),
        "lmstudio" => setting_string_or("lmStudioBaseUrl", DEFAULT_LMSTUDIO_URL),
        _ => String::new(),
    }
}

/// Returns (scheme, host) for a URL; host is lower case, brackets removed for IPv6.
fn url_scheme_host(url: &str) -> Option<(String, String)> {
    let text = url.trim();
    let idx = text.find("://")?;
    let scheme = text[..idx].to_ascii_lowercase();
    let rest = &text[idx + 3..];
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    let hostport = authority.rsplit('@').next().unwrap_or(authority);
    let host = if let Some(after) = hostport.strip_prefix('[') {
        let end = after.find(']')?;
        after[..end].to_ascii_lowercase()
    } else {
        hostport.split(':').next().unwrap_or("").to_ascii_lowercase()
    };
    if host.is_empty() {
        return None;
    }
    Some((scheme, host))
}

/// HTTPS for remote hosts, plain HTTP only for loopback (localhost / 127.x / ::1).
fn is_ipv4_loopback(host: &str) -> bool {
    let parts: Vec<&str> = host.split('.').collect();
    parts.len() == 4 && parts[0] == "127" && parts.iter().all(|part| {
        !part.is_empty() && part.len() <= 3 && part.bytes().all(|b| b.is_ascii_digit()) && part.parse::<u16>().map(|n| n <= 255).unwrap_or(false)
    })
}

fn is_allowed_base_url(url: &str) -> bool {
    match url_scheme_host(url) {
        Some((scheme, host)) => match scheme.as_str() {
            "https" => true,
            "http" => host == "localhost" || host == "::1" || is_ipv4_loopback(&host),
            _ => false,
        },
        None => false,
    }
}

fn parse_model_ids(body: &str) -> Vec<String> {
    let Ok(value) = serde_json::from_str::<Value>(body) else { return Vec::new(); };
    let Some(object) = value.as_object() else { return Vec::new(); };
    let Some(items) = object.get("data").or_else(|| object.get("models")).and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut ids: Vec<String> = Vec::new();
    for item in items {
        let Some(obj) = item.as_object() else { continue; };
        let candidate = ["id", "name", "model"]
            .iter()
            .filter_map(|k| obj.get(*k).and_then(Value::as_str))
            .map(str::trim)
            .find(|s| !s.is_empty());
        if let Some(id) = candidate {
            if !ids.iter().any(|x| x == id) {
                ids.push(id.to_string());
            }
        }
    }
    ids
}

fn discover_models(provider: &str) -> Result<Vec<String>, Error> {
    let base = provider_base_url(provider);
    if !is_allowed_base_url(&base) {
        return Err(format!("LLM base URL is not allowed (HTTPS or loopback HTTP only): {base}").into());
    }
    let url = format!("{}/models", base.trim_end_matches('/'));
    let response = host::fetch(&HttpRequest::get(&url))?;
    if !(200..300).contains(&response.status) {
        return Err(format!("GET /models HTTP {}: {}", response.status, response.text().chars().take(200).collect::<String>()).into());
    }
    Ok(parse_model_ids(&response.text()))
}

fn call_provider(provider: &str, model: &str, prompt: &str, task: Option<&Task>) -> Result<String, Error> {
    let body = match provider {
        "anthropic" => json!({
            "model": model, "max_tokens": 4096,
            "messages": [{"role": "user", "content": prompt}]
        }),
        "gemini" => json!({
            "contents": [{"role": "user", "parts": [{"text": prompt}]}],
            "generationConfig": {"maxOutputTokens": 4096}
        }),
        _ => json!({
            "model": model, "max_tokens": 4096, "temperature": 0.2,
            "messages": [{"role": "user", "content": prompt}]
        }),
    };
    let body_bytes = serde_json::to_vec(&body).map_err(|e| e.to_string())?;
    let request = if provider == "anthropic" {
        HttpRequest::post("https://api.anthropic.com/v1/messages", body_bytes)
            .header("content-type", "application/json")
            .header("x-api-key", "{{secret:api-key}}")
            .header("anthropic-version", "2023-06-01")
    } else if provider == "gemini" {
        let url = format!("https://generativelanguage.googleapis.com/v1beta/models/{}:generateContent", model);
        HttpRequest::post(&url, body_bytes)
            .header("content-type", "application/json")
            .header("x-goog-api-key", "{{secret:api-key}}")
    } else {
        let url = if provider_is_local(provider) {
            let base = provider_base_url(provider);
            if !is_allowed_base_url(&base) {
                return Err(format!("LLM base URL is not allowed (HTTPS or loopback HTTP only): {base}").into());
            }
            format!("{}/chat/completions", base.trim_end_matches('/'))
        } else {
            "https://api.openai.com/v1/chat/completions".to_string()
        };
        let request = HttpRequest::post(&url, body_bytes).header("content-type", "application/json");
        // Ollama / LM Studio need no API key: only send the header when a key exists.
        if provider_is_local(provider) {
            request
        } else {
            request.header("authorization", "Bearer {{secret:api-key}}")
        }
    };

    if let Some(t) = task {
        if t.is_cancelled() { return Err(Error::Cancelled); }
    }
    let response = host::fetch(&request)?;
    if let Some(t) = task {
        if t.is_cancelled() { return Err(Error::Cancelled); }
    }
    if !(200..300).contains(&response.status) {
        return Err(format!("LLM HTTP {}: {}", response.status, response.text().chars().take(300).collect::<String>()).into());
    }
    let value: Value = serde_json::from_str(&response.text()).map_err(|e| e.to_string())?;
    let text = if provider == "anthropic" {
        value["content"].as_array().map(|items| items.iter().filter_map(|x| x["text"].as_str()).collect::<Vec<_>>().join("" )).unwrap_or_default()
    } else if provider == "gemini" {
        value["candidates"][0]["content"]["parts"].as_array().map(|items| items.iter().filter_map(|x| x["text"].as_str()).collect::<Vec<_>>().join("" )).unwrap_or_default()
    } else {
        value["choices"][0]["message"]["content"].as_str().unwrap_or("").to_string()
    };
    if text.trim().is_empty() { return Err("LLM returned an empty response".into()); }
    Ok(text)
}

/// Runs one provider call inside a cancellable task. Cancelling the task makes
/// the host interrupt the request (Error::Cancelled) or the next check returns it.
fn call_provider_ui(provider: &str, model: &str, prompt: &str) -> Result<String, Error> {
    let task = host::begin_task("Commit Helper: generating", true);
    let result = call_provider(provider, model, prompt, Some(&task));
    drop(task);
    result
}

fn choose_provider() -> Result<(String, String), Error> {
    let provider = loop {
        let current = stored("provider", "openai");
        let value = ask("LLM provider: openai, anthropic, gemini, ollama, or lmstudio", Some(&current))?;
        if let Some(p) = canonical_provider(&value) { break p; }
        host::notify(NotificationLevel::Warning, "Commit Helper", "Unsupported provider. Use openai, anthropic, gemini, ollama, or lmstudio.");
    };
    let stored_model = stored("model", "");
    let mut model_default = if stored_model.trim().is_empty() || provider_is_local(&provider) {
        provider_default_model(&provider).to_string()
    } else {
        stored_model.clone()
    };
    if provider_is_local(&provider) {
        match discover_models(&provider) {
            Ok(models) if !models.is_empty() => {
                let list = models.iter().take(20).cloned().collect::<Vec<_>>().join(", ");
                host::notify(NotificationLevel::Info, "Commit Helper", &format!("GET /models returned: {list}"));
                if model_default.is_empty() || !models.iter().any(|m| m == &stored_model) {
                    model_default = models[0].clone();
                }
            }
            Ok(_) => host::notify(NotificationLevel::Warning, "Commit Helper", "GET /models returned no models; type a model name."),
            Err(e) => host::notify(NotificationLevel::Warning, "Commit Helper", &format!("Model discovery failed: {e}")),
        }
    }
    let model = ask("Model", Some(&model_default))?;
    if model.trim().is_empty() { return Err("Model is required".into()); }
    host::storage::set("provider", &provider)?;
    host::storage::set("model", &model)?;
    if !provider_is_local(&provider) && !host::secret_is_set("api-key") {
        let key = host::input("API key (stored in the OpenIDEA secrets store)", None)?
            .ok_or("API key is required")?;
        host::secret_set("api-key", key.trim())?;
    }
    Ok((provider, model))
}

// ---------------------------------------------------------------------------
// Commitlint validation gate
// ---------------------------------------------------------------------------

fn lint_config(project: &Project, repo_root: &str) -> commitlint::Config {
    let types = commit_types();
    commitlint::load(repo_root, &types, |path| project.read_file(path).ok())
}

/// Lints a message, reports config warnings and problems, offers the
/// mechanical fixes (never changes wording) and enforces "Block write when errors".
fn gate_message(project: &Project, repo_root: &str, mut message: String, block: bool) -> Result<String, Error> {
    let config = lint_config(project, repo_root);
    if let Some(warning) = &config.warning {
        host::notify(NotificationLevel::Warning, "Commit Helper: commitlint config", warning);
    }
    let mut result = commitlint::lint(&message, &config);
    if result.has_problems() {
        host::notify(NotificationLevel::Warning, "Commit Helper: commit message check", &result.summary());
    }
    if commitlint::can_fix_mechanically(&message, &config) {
        let fixed = commitlint::apply_mechanical_fixes(&message, &config);
        if host::confirm(
            "Commit Helper: apply mechanical fixes?",
            "Trim whitespace and remove a trailing subject period. Wording is never changed.",
        )? {
            message = fixed;
            result = commitlint::lint(&message, &config);
            if result.has_problems() {
                host::notify(NotificationLevel::Warning, "Commit Helper: commit message check", &result.summary());
            }
        }
    }
    if block && result.has_errors() {
        return Err("Commit message has commitlint errors and 'Block write when errors' is enabled.".into());
    }
    Ok(message)
}

// ---------------------------------------------------------------------------
// Compose Commit Message
// ---------------------------------------------------------------------------

const CUSTOM_CHOICE: &str = "\u{1}commit-helper.custom";
const NONE_CHOICE: &str = "\u{1}commit-helper.none";

fn choose_string(
    title: &str,
    values: &[String],
    allow_custom: bool,
    allow_none: bool,
    prompt: &str,
    default: Option<&str>,
) -> Result<String, Error> {
    if values.is_empty() && !allow_custom {
        return Ok(String::new());
    }
    if values.is_empty() {
        return ask(prompt, default);
    }
    let mut items: Vec<openidea_plugin::PickItem> = values
        .iter()
        .map(|v| openidea_plugin::PickItem::new(v, v))
        .collect();
    if allow_custom {
        items.push(openidea_plugin::PickItem::new(CUSTOM_CHOICE, "Type a custom value..."));
    }
    if allow_none {
        items.push(openidea_plugin::PickItem::new(NONE_CHOICE, "(none)"));
    }
    match host::pick(title, &items)? {
        None => Err("Cancelled".into()),
        Some(choice) if choice == CUSTOM_CHOICE => ask(prompt, default),
        Some(choice) if choice == NONE_CHOICE => Ok(String::new()),
        Some(choice) => Ok(choice),
    }
}

fn current_branch(project: &Project, repo_root: &str) -> Option<String> {
    git(project, repo_root, &["branch".to_string(), "--show-current".to_string()])
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

fn recent_subjects(project: &Project, repo_root: &str) -> Vec<String> {
    git(
        project,
        repo_root,
        &[
            "log".to_string(),
            "-n".to_string(),
            "100".to_string(),
            "--pretty=format:%s".to_string(),
        ],
    )
    .map(|text| text.lines().map(|l| l.to_string()).collect())
    .unwrap_or_default()
}

fn compose_command(ctx: &Invocation) -> Result<Option<String>, Error> {
    let project = ctx.project().ok_or("No project is open")?;
    let draft = host::pending_commit()?.ok_or("No Git repository in this project")?;
    let repo_root = repo_root_for(&project, &draft).ok_or("No Git repository in this project")?;
    let config = lint_config(&project, &repo_root);
    let branch = current_branch(&project, &repo_root);
    let subjects = recent_subjects(&project, &repo_root);
    let changed: Vec<String> = draft.changes.iter().map(|c| relative_to(&repo_root, &c.path)).collect();
    let candidates = compose::scope_candidates(config.scope_enum().as_deref(), &changed, &subjects);

    let type_enum = config.type_enum();
    let allow_custom_type = type_enum.is_none();
    let type_values = type_enum.unwrap_or_else(commit_types);
    let kind = choose_string(
        "Commit type",
        &type_values,
        allow_custom_type,
        false,
        "Commit type",
        type_values.first().map(String::as_str),
    )?;

    let scope = choose_string(
        "Commit scope",
        &candidates.values,
        !candidates.restricted,
        true,
        "Commit scope (optional; blank = none)",
        None,
    )?;

    let subject = loop {
        let value = ask("Commit subject (required)", None)?;
        if !value.trim().is_empty() { break value; }
        host::notify(NotificationLevel::Warning, "Commit Helper", "The commit subject is required.");
    };

    let body = ask_multi("Commit body (optional; leave empty for none)", None)?;
    let breaking = host::confirm(
        "Breaking change?",
        "OK = this change is a breaking change (inserts ! in the header and a BREAKING CHANGE footer).",
    )?;
    let breaking_description = if breaking {
        ask_multi("Breaking change description", None)?
    } else {
        String::new()
    };

    let prefill = compose::extract_issue_any(branch.as_deref(), &subjects).unwrap_or_default();
    let issue = loop {
        let value = ask("Issue reference (PROJ-123 or #123, optional)", Some(&prefill))?;
        if value.is_empty() || compose::is_valid_issue_reference(&value) { break value; }
        host::notify(NotificationLevel::Warning, "Commit Helper", "Issue reference must look like PROJ-123 or #123, or be empty.");
    };

    let fields = compose::Fields { kind, scope, subject, body, breaking, breaking_description, issue };
    for warning in compose::warnings(&fields) {
        host::notify(NotificationLevel::Warning, "Commit Helper", &warning);
    }
    let message = compose::build(&fields);
    let message = gate_message(&project, &repo_root, message, block_on_error())?;
    if host::confirm("Commit Helper: write to the commit message box?", &message)? {
        host::set_commit_message(draft.revision, &message)?;
        host::notify(NotificationLevel::Info, "Commit Helper", "Commit message written to the commit message box. Review it before committing.");
    }
    Ok(Some(message))
}

// ---------------------------------------------------------------------------
// Generate Commit Message (0.3.1: prompt suffix, fair diff budget, cancel)
// ---------------------------------------------------------------------------

fn draft_diff(draft: &CommitDraft) -> String {
    let mut text = String::new();
    for change in &draft.changes {
        if let Some(diff) = &change.diff {
            text.push_str(diff);
            if !text.ends_with('\n') { text.push('\n'); }
        }
    }
    text
}

fn build_generate_prompt(draft: &CommitDraft, repo_root: &str, diff: &str) -> String {
    let files = draft
        .changes
        .iter()
        .map(|c| format!("- {} [{}]", relative_to(repo_root, &c.path), c.status))
        .collect::<Vec<_>>()
        .join("\n");
    let types = commit_types().join(", ");
    let budgeted = budget::allocate_diff_budget(diff, max_diff_chars()).text;
    let mut lines: Vec<String> = vec![
        "You are writing a Git commit message for the change set below.".to_string(),
        "Return ONLY the commit message text: no code fences, no commentary.".to_string(),
        String::new(),
        "Rules:".to_string(),
        format!("- Use only these types: {types}"),
        "- First line: type(scope): subject (Conventional Commits).".to_string(),
        "- Keep the subject at most 72 characters and do not end it with a period.".to_string(),
        "- Optionally add a blank line and a body; wrap body lines at 100 characters.".to_string(),
        "- Never invent changes that are not in the change list or diff.".to_string(),
        String::new(),
        "Changed files:".to_string(),
        files,
        String::new(),
        "Diff:".to_string(),
        budgeted,
    ];
    let suffix = prompt_suffix();
    if !suffix.is_empty() {
        lines.push(String::new());
        lines.push("Additional instructions from the user (must be followed):".to_string());
        lines.push(suffix);
    }
    lines.join("\n")
}

fn clean_generated_message(raw: &str) -> String {
    let mut text = raw.trim().to_string();
    if text.starts_with(&"\u{60}\u{60}\u{60}".to_string()) {
        if let Some(nl) = text.find('\n') {
            text = text[nl + 1..].to_string();
        }
        let trimmed = text.trim_end();
        if trimmed.ends_with(&"\u{60}\u{60}\u{60}".to_string()) {
            text = trimmed[..trimmed.len() - 3].to_string();
        }
    }
    if let Ok(Value::Object(obj)) = serde_json::from_str::<Value>(text.trim()) {
        if let Some(message) = obj.get("message").and_then(Value::as_str) {
            text = message.to_string();
        }
    }
    text.trim().to_string()
}

fn generate_command(ctx: &Invocation) -> Result<Option<String>, Error> {
    let project = ctx.project().ok_or("No project is open")?;
    let draft = host::pending_commit()?.ok_or("No Git repository in this project")?;
    let repo_root = repo_root_for(&project, &draft).ok_or("No Git repository in this project")?;
    let diff = draft_diff(&draft);
    if diff.trim().is_empty() {
        return Err("No included changes to generate a commit message from".into());
    }
    let (provider, model) = choose_provider()?;
    let prompt = build_generate_prompt(&draft, &repo_root, &diff);
    let raw = call_provider_ui(&provider, &model, &prompt)?;
    let message = clean_generated_message(&raw);
    if message.is_empty() {
        return Err("LLM returned an empty commit message".into());
    }
    let message = gate_message(&project, &repo_root, message, block_on_error())?;
    host::set_commit_message(draft.revision, &message)?;
    host::notify(NotificationLevel::Info, "Commit Helper", "Generated commit message written to the commit message box.");
    Ok(Some(message))
}

// ---------------------------------------------------------------------------
// Validate Commit Message + Connection test
// ---------------------------------------------------------------------------

fn validate_command(ctx: &Invocation) -> Result<Option<String>, Error> {
    let project = ctx.project().ok_or("No project is open")?;
    let draft = host::pending_commit()?.ok_or("No Git repository in this project")?;
    let repo_root = repo_root_for(&project, &draft).ok_or("No Git repository in this project")?;
    let message = draft.message.trim().to_string();
    if message.is_empty() {
        return Err("The commit message is empty".into());
    }
    let message = gate_message(&project, &repo_root, message, block_on_error())?;
    if message != draft.message {
        host::set_commit_message(draft.revision, &message)?;
    }
    let config = lint_config(&project, &repo_root);
    let result = commitlint::lint(&message, &config);
    if result.has_problems() {
        Ok(Some(result.summary()))
    } else {
        host::notify(NotificationLevel::Info, "Commit Helper", "No commitlint problems.");
        Ok(Some("No commitlint problems.".to_string()))
    }
}

fn test_connection_command(_ctx: &Invocation) -> Result<Option<String>, Error> {
    let provider = loop {
        let current = stored("provider", "openai");
        let value = ask("Provider to test: openai, anthropic, gemini, ollama, or lmstudio", Some(&current))?;
        if let Some(p) = canonical_provider(&value) { break p; }
        host::notify(NotificationLevel::Warning, "Commit Helper", "Unsupported provider. Use openai, anthropic, gemini, ollama, or lmstudio.");
    };
    if provider_is_local(&provider) {
        let models = discover_models(&provider)?;
        if models.is_empty() {
            host::notify(NotificationLevel::Warning, "Commit Helper", "GET /models returned no models.");
            return Ok(Some("GET /models returned no models".to_string()));
        }
        let list = models.iter().take(20).cloned().collect::<Vec<_>>().join(", ");
        host::notify(
            NotificationLevel::Info,
            "Commit Helper",
            &format!("Connection OK. GET /models returned {} model(s): {list}", models.len()),
        );
        return Ok(Some(format!("{} model(s): {list}", models.len())));
    }
    let mut model = stored("model", provider_default_model(&provider));
    if model.trim().is_empty() { model = provider_default_model(&provider).to_string(); }
    let model = ask("Model to test", Some(&model))?;
    if !host::secret_is_set("api-key") {
        return Err("API key is not set".into());
    }
    let reply = call_provider_ui(&provider, &model, "Reply with the single word OK.")?;
    host::notify(NotificationLevel::Info, "Commit Helper", &format!("Connection OK: {}", reply.chars().take(100).collect::<String>()));
    Ok(Some("Connection OK".to_string()))
}

// ---------------------------------------------------------------------------
// Commit / push / tag flow (0.2.3) with the 0.3.1 validation gate and budget
// ---------------------------------------------------------------------------

fn flow(ctx: &Invocation) -> Result<Option<String>, Error> {
    let project = ctx.project().ok_or("No project is open")?;
    let draft = host::pending_commit()?.ok_or("No Git repository in this project")?;
    let project_root = project.root()?;
    let repo_root = if let Some(c) = draft.changes.first() {
        c.repository.clone()
    } else {
        git(&project, &project_root, &["rev-parse".to_string(), "--show-toplevel".to_string()])?
    };

    let staged_only = host::confirm(
        "Change scope",
        "OK = generate from staged changes only. Cancel = use the changes included in the Commit window.",
    )?;

    let message = if !draft.message.trim().is_empty() {
        let edited = ask_multi("Commit message", Some(&draft.message))?;
        if edited.is_empty() { draft.message.trim().to_string() } else { edited }
    } else {
        ask_multi("Commit message", None)?
    };
    if message.trim().is_empty() { return Err("Commit message is empty".into()); }
    let message = gate_message(&project, &repo_root, message, block_on_error())?;

    let (provider, model) = choose_provider()?;

    let default_branch_examples = "feat/00.01.00\nfeat/v00.01.01\nfeat/00.02.00";
    let branch_examples = ask_multi("Branch name examples (one per line)", Some(&stored("branchExamples", default_branch_examples)))?;
    host::storage::set("branchExamples", &branch_examples)?;
    let default_tag_rules = "v00.01.00.261224.02.dev\nv00.01.00.261224.01.Beta";
    let tag_rules = ask_multi("Tag examples / rules (one per line)", Some(&stored("tagRules", default_tag_rules)))?;
    host::storage::set("tagRules", &tag_rules)?;

    let diff = if staged_only {
        git(&project, &repo_root, &["diff".to_string(), "--cached".to_string(), "--no-color".to_string()])?
    } else {
        let mut text = String::new();
        for c in &draft.changes {
            if let Some(d) = &c.diff { text.push_str(d); text.push('\n'); }
        }
        text
    };
    if diff.trim().is_empty() { return Err("No changes are available for LLM branch/tag suggestions".into()); }

    let diff_for_prompt = budget::allocate_diff_budget(&diff, max_diff_chars()).text;

    let branches = git_lines(&git(&project, &repo_root, &["branch".to_string(), "--format=%(refname:short)".to_string()])?);
    let tags = git_lines(&git(&project, &repo_root, &["tag".to_string(), "--sort=-creatordate".to_string()])?);
    let branch_prompt = format!(
        "You are naming the Git branch for the current change set.\nFollow the user branch-name examples freely; do not enforce SemVer or a fixed prefix.\n\nExamples:\n{}\n\nRecent branches:\n{}\n\nCommit message:\n{}\n\nDiff:\n{}\n\nReturn STRICT JSON only: {{\"branchName\":\"...\"}}",
        branch_examples.lines().map(|x| format!("- {}", x.trim())).collect::<Vec<_>>().join("\n"),
        branches.iter().map(|x| format!("- {x}")).collect::<Vec<_>>().join("\n"),
        message, diff_for_prompt
    );
    let branch_raw = call_provider_ui(&provider, &model, &branch_prompt)?;
    let branch_obj = parse_object(&branch_raw);
    let branch_suggestion = str_field(&branch_obj, &["branchName", "name", "branch"]);
    let branch_name = ask("New branch name (from the LLM; edit if needed)", Some(&branch_suggestion))?;
    if !valid_ref(&branch_name, true) { return Err("Invalid branch name".into()); }
    if branches.iter().any(|b| b == &branch_name) { return Err("Branch already exists".into()); }

    let tag_prompt = format!(
        "You are creating an annotated Git tag name and its message.\nUser tag examples/rules:\n{}\n\nExisting tags:\n{}\n\nBranch: {}\nCommit message:\n{}\n\nDiff:\n{}\n\nReturn STRICT JSON only: {{\"tagName\":\"...\",\"tagMessage\":\"...\"}}",
        tag_rules, tags.iter().map(|x| format!("- {x}")).collect::<Vec<_>>().join("\n"), branch_name,
        message, diff_for_prompt
    );
    let tag_raw = call_provider_ui(&provider, &model, &tag_prompt)?;
    let tag_obj = parse_object(&tag_raw);
    let tag_name = str_field(&tag_obj, &["tagName", "tag", "name"]);
    let tag_message = str_field(&tag_obj, &["tagMessage", "message"]);

    let commit = host::confirm("Step: commit", "OK = commit the included changes on the new branch. Cancel = do not commit.")?;
    let push = host::confirm("Step: push", "OK = push the new branch and set upstream. Cancel = do not push.")?;
    let tag = host::confirm("Step: annotated tag", "OK = create and push an annotated tag. Cancel = do not tag.")?;
    if !commit && !push && !tag { return Err("No steps selected".into()); }

    let tag_name = if tag {
        let t = ask("Tag name", Some(&tag_name))?;
        if !valid_ref(&t, false) { return Err("Invalid tag name".into()); }
        if tags.iter().any(|x| x == &t) { return Err("Tag already exists".into()); }
        t
    } else { String::new() };
    let tag_message = if tag { ask_multi("Annotated tag message", Some(&tag_message))? } else { String::new() };
    let mut merge_target = String::new();
    if tag && push {
        merge_target = ask("Merge to target branch before tagging (blank = no merge)", None)?;
    }
    if !merge_target.is_empty() && !branches.iter().any(|b| b == &merge_target) {
        return Err("Merge target branch is not a local branch".into());
    }

    let remotes = git_lines(&git(&project, &repo_root, &["remote".to_string()])?);
    let remote = if remotes.iter().any(|r| r == "origin") { "origin".to_string() } else { remotes.first().cloned().unwrap_or_default() };
    if (push || tag) && remote.is_empty() { return Err("No Git remote configured".into()); }

    let summary = format!("Branch: {}\ncommit: {}\npush: {}\ntag: {}\nmerge: {}",
        branch_name, commit, push, tag, if merge_target.is_empty() { "-" } else { &merge_target });
    if !host::confirm("Commit Helper: execute?", &summary)? { return Ok(None); }

    git(&project, &repo_root, &["checkout".to_string(), "-b".to_string(), branch_name.clone()])?;
    let mut done = vec![format!("branch {branch_name}")];
    if commit {
        if staged_only {
            git(&project, &repo_root, &["commit".to_string(), "-m".to_string(), message.clone()])?;
        } else {
            let prefix = format!("{}/", repo_root.trim_end_matches('/'));
            let paths: Vec<String> = draft.changes.iter().map(|c| {
                c.path.strip_prefix(&prefix).unwrap_or(&c.path).to_string()
            }).collect();
            if paths.is_empty() { return Err("There are no included changes to commit".into()); }
            let mut add = vec!["add".to_string(), "-A".to_string(), "--".to_string()];
            add.extend(paths.iter().cloned());
            git(&project, &repo_root, &add)?;
            let mut commit_args = vec!["commit".to_string(), "-m".to_string(), message.clone(), "--".to_string()];
            commit_args.extend(paths);
            git(&project, &repo_root, &commit_args)?;
        }
        done.push("commit".to_string());
    }
    if push {
        git(&project, &repo_root, &["push".to_string(), "-u".to_string(), remote.clone(), branch_name.clone()])?;
        done.push("push".to_string());
    }
    if tag {
        if !merge_target.is_empty() {
            git(&project, &repo_root, &["checkout".to_string(), merge_target.clone()])?;
            if let Err(e) = git(&project, &repo_root, &["merge".to_string(), "--no-ff".to_string(), branch_name.clone()]) {
                let _ = git(&project, &repo_root, &["merge".to_string(), "--abort".to_string()]);
                return Err(format!("Merge failed and was aborted: {e}").into());
            }
            git(&project, &repo_root, &["push".to_string(), "-u".to_string(), remote.clone(), merge_target.clone()])?;
            done.push("merge".to_string());
        }
        git(&project, &repo_root, &["tag".to_string(), "-a".to_string(), tag_name.clone(), "-m".to_string(), tag_message.clone()])?;
        git(&project, &repo_root, &["push".to_string(), remote.clone(), format!("refs/tags/{tag_name}")])?;
        done.push("tag".to_string());
    }
    host::notify(NotificationLevel::Info, "Commit Helper", &done.join(" -> "));
    Ok(Some(done.join(" -> ")))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn url_policy_allows_https_and_loopback_http_only() {
        assert!(is_allowed_base_url("https://api.openai.com/v1"));
        assert!(is_allowed_base_url("http://127.0.0.1:11434/v1"));
        assert!(is_allowed_base_url("http://localhost:1234/v1"));
        assert!(is_allowed_base_url("http://[::1]:1234/v1"));
        assert!(!is_allowed_base_url("http://example.com/v1"));
        assert!(!is_allowed_base_url("ftp://127.0.0.1/v1"));
        assert!(!is_allowed_base_url("http://127.evil.example/v1"));
        assert!(!is_allowed_base_url("http://127.0.0.999/v1"));
        assert!(is_allowed_base_url("http://127.0.0.2:11434/v1"));
        assert!(!is_allowed_base_url("not a url"));
    }

    #[test]
    fn provider_names_are_normalised() {
        assert_eq!(canonical_provider("Ollama").as_deref(), Some("ollama"));
        assert_eq!(canonical_provider("lm-studio").as_deref(), Some("lmstudio"));
        assert_eq!(canonical_provider("openai-compatible").as_deref(), Some("openai"));
        assert_eq!(canonical_provider("nope"), None);
        assert!(provider_is_local("ollama"));
        assert!(provider_is_local("lmstudio"));
        assert!(!provider_is_local("openai"));
    }

    #[test]
    fn model_discovery_accepts_openai_and_ollama_shapes() {
        let openai = r#"{"data":[{"id":"qwen2.5-coder:7b"},{"id":"llama3.1:8b"}]}"#;
        assert_eq!(parse_model_ids(openai), vec!["qwen2.5-coder:7b".to_string(), "llama3.1:8b".to_string()]);
        let ollama = r#"{"models":[{"name":"x","model":"y"}]}"#;
        assert_eq!(parse_model_ids(ollama), vec!["x".to_string()]);
        assert!(parse_model_ids("not json").is_empty());
    }

    #[test]
    fn generated_message_cleaning_strips_fences_and_json() {
        assert_eq!(clean_generated_message(&format!("{}\nfeat: x\n{}", "\u{60}".repeat(3), "\u{60}".repeat(3))), "feat: x");
        assert_eq!(clean_generated_message(r#"{"message":"fix: y"}"#), "fix: y");
        assert_eq!(clean_generated_message("  feat: z  "), "feat: z");
    }

    #[test]
    fn relative_paths_are_repo_relative() {
        assert_eq!(relative_to("/repo", "/repo/src/a.rs"), "src/a.rs");
        assert_eq!(relative_to("/repo/", "/repo/src/a.rs"), "src/a.rs");
        assert_eq!(relative_to("/repo", "/other/src/a.rs"), "/other/src/a.rs");
    }
}
