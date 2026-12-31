//! Static, commitlint-compatible commit message validation.
//!
//! No JavaScript/TypeScript config is executed and no npm package is loaded.
//! Supported config files: .commitlintrc (JSON), .commitlintrc.json,
//! .commitlintrc.yaml/.yml and the package.json "commitlint" field.
//! Only the built-in @commitlint/config-conventional preset is understood in
//! `extends`; any other entry is reported and ignored.

use serde_json::{Map, Value};

pub const CONVENTIONAL: &str = "@commitlint/config-conventional";

pub const STATIC_FILES: [&str; 4] = [
    ".commitlintrc",
    ".commitlintrc.json",
    ".commitlintrc.yaml",
    ".commitlintrc.yml",
];

pub const JS_FILES: [&str; 5] = [
    ".commitlintrc.js",
    ".commitlintrc.cjs",
    ".commitlintrc.mjs",
    ".commitlintrc.ts",
    ".commitlintrc.cts",
];

pub const SUPPORTED_RULES: [&str; 17] = [
    "type-enum",
    "scope-enum",
    "type-empty",
    "scope-empty",
    "subject-empty",
    "subject-full-stop",
    "subject-max-length",
    "header-max-length",
    "header-trim",
    "body-leading-blank",
    "body-max-line-length",
    "footer-leading-blank",
    "footer-max-line-length",
    "body-empty",
    "footer-empty",
    "type-case",
    "subject-case",
];

/// One parsed commitlint rule. `level`: 0 = off, 1 = warning, 2 = error.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Rule {
    pub name: String,
    pub level: i64,
    pub condition: String,
    pub values: Vec<String>,
}

impl Rule {
    pub fn enabled(&self) -> bool {
        self.level > 0
    }

    pub fn string_value(&self, default: &str) -> String {
        self.values
            .first()
            .cloned()
            .unwrap_or_else(|| default.to_string())
    }

    pub fn int_value(&self, default: i64) -> i64 {
        self.values
            .first()
            .and_then(|v| v.trim().parse::<i64>().ok())
            .unwrap_or(default)
    }
}

/// The static commitlint-compatible configuration used by the validation gate.
///
/// `source` is a short label shown next to problems (the config file name, or
/// "plugin settings"). `warning` is non-null when a config file existed but
/// could not be used (or an extends entry was ignored), in which case the
/// plugin falls back to its own settings.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Config {
    pub rules: Vec<Rule>,
    pub source: String,
    pub warning: Option<String>,
    pub from_file: bool,
}

impl Config {
    pub fn rule(&self, name: &str) -> Option<&Rule> {
        self.rules.iter().find(|r| r.name == name)
    }

    /// Allowed types from a type-enum rule, or None when no usable rule exists.
    pub fn type_enum(&self) -> Option<Vec<String>> {
        self.rule("type-enum")
            .filter(|r| r.enabled())
            .map(|r| r.values.clone())
            .filter(|v| !v.is_empty())
    }

    /// Allowed scopes from a scope-enum rule, or None when scopes are free text.
    pub fn scope_enum(&self) -> Option<Vec<String>> {
        self.rule("scope-enum")
            .filter(|r| r.enabled())
            .map(|r| r.values.clone())
            .filter(|v| !v.is_empty())
    }
}

/// Mechanical fixes the plugin is allowed to apply for the user.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Fix {
    TrimHeader,
    RemoveSubjectPeriod,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Problem {
    pub rule: String,
    pub severity: i64,
    pub message: String,
    pub fix: Option<Fix>,
}

impl Problem {
    pub fn is_error(&self) -> bool {
        self.severity >= 2
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LintResult {
    pub problems: Vec<Problem>,
    pub config: Config,
}

impl LintResult {
    pub fn errors(&self) -> Vec<&Problem> {
        self.problems.iter().filter(|p| p.is_error()).collect()
    }

    pub fn has_errors(&self) -> bool {
        self.problems.iter().any(Problem::is_error)
    }

    pub fn has_problems(&self) -> bool {
        !self.problems.is_empty()
    }

    pub fn summary(&self) -> String {
        self.problems
            .iter()
            .map(|p| format!("- [{}] {}", if p.is_error() { "error" } else { "warning" }, p.message))
            .collect::<Vec<_>>()
            .join("\n")
    }
}

/// A parsed Conventional-Commits-like message (header + body + footer).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ParsedCommit {
    pub header: String,
    pub kind: Option<String>,
    pub scope: Option<String>,
    pub bang: bool,
    pub subject: Option<String>,
    pub body_lines: Vec<String>,
    pub footer_lines: Vec<String>,
    pub has_content_after_header: bool,
    pub leading_blank_after_header: bool,
    pub leading_blank_before_footer: bool,
    pub body_present: bool,
    pub footer_present: bool,
}

fn is_blank(s: &str) -> bool {
    s.trim().is_empty()
}

fn is_type_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || c == '_' || c == '-'
}

/// Matches the commitlint config-conventional header:
/// type(scope)!: subject (type/scope optional in the parsed form).
fn match_header(header: &str) -> Option<(String, Option<String>, bool, String)> {
    let idx = header.find(": ")?;
    let mut pre = &header[..idx];
    let subject = &header[idx + 2..];
    let bang = pre.ends_with('!');
    if bang {
        pre = &pre[..pre.len() - 1];
    }
    if let Some(open) = pre.find('(') {
        if !pre.ends_with(')') {
            return None;
        }
        let inner = &pre[open + 1..pre.len() - 1];
        if inner.contains(')') {
            return None;
        }
        let ty = &pre[..open];
        if !ty.chars().all(is_type_char) {
            return None;
        }
        Some((ty.to_string(), Some(inner.to_string()), bang, subject.to_string()))
    } else {
        if !pre.chars().all(is_type_char) {
            return None;
        }
        Some((pre.to_string(), None, bang, subject.to_string()))
    }
}

/// commitlint footer token: BREAKING CHANGE or a "Token: value" / "Token #value".
fn is_footer_line(line: &str) -> bool {
    for tok in ["BREAKING CHANGE", "BREAKING-CHANGE"] {
        if let Some(rest) = line.strip_prefix(tok) {
            if rest.starts_with(": ") || rest.starts_with(" #") {
                return true;
            }
        }
    }
    let mut chars = line.char_indices();
    let Some((_, first)) = chars.next() else {
        return false;
    };
    if !first.is_ascii_alphabetic() {
        return false;
    }
    let mut end = first.len_utf8();
    for (i, c) in chars {
        if c.is_ascii_alphanumeric() || c == '-' {
            end = i + c.len_utf8();
        } else {
            break;
        }
    }
    let rest = &line[end..];
    rest.starts_with(": ") || rest.starts_with(" #")
}

pub fn parse(message: &str) -> ParsedCommit {
    let normalized = message.replace("\r\n", "\n").replace('\r', "\n");
    let lines: Vec<&str> = normalized.split('\n').collect();
    let header = lines.first().copied().unwrap_or("").to_string();

    let (kind, scope, bang, subject) = match match_header(&header) {
        Some((t, s, b, subj)) => (Some(t), s, b, Some(subj)),
        None => (None, None, false, None),
    };

    let rest = if lines.len() > 1 { &lines[1..] } else { &[][..] };
    let Some(content_start) = rest.iter().position(|l| !is_blank(l)) else {
        return ParsedCommit {
            header,
            kind,
            scope,
            bang,
            subject,
            ..Default::default()
        };
    };

    let leading_blank_after_header = content_start > 0;

    let mut footer_start: Option<usize> = None;
    for (i, line) in rest.iter().enumerate().skip(content_start) {
        if is_blank(line) || !is_footer_line(line) {
            continue;
        }
        footer_start = Some(i);
        break;
    }

    let body_end = footer_start.unwrap_or(rest.len());
    let mut body_lines: Vec<String> = rest[content_start..body_end]
        .iter()
        .map(|s| s.to_string())
        .collect();
    while body_lines.last().map(|l| is_blank(l)).unwrap_or(false) {
        body_lines.pop();
    }
    let mut footer_lines: Vec<String> = match footer_start {
        Some(fs) => rest[fs..].iter().map(|s| s.to_string()).collect(),
        None => Vec::new(),
    };
    while footer_lines.last().map(|l| is_blank(l)).unwrap_or(false) {
        footer_lines.pop();
    }
    let footer_present = footer_start.is_some();
    let leading_blank_before_footer = footer_present
        && if footer_start.unwrap() == content_start {
            leading_blank_after_header
        } else {
            is_blank(rest[footer_start.unwrap() - 1])
        };
    let body_present = body_lines.iter().any(|l| !is_blank(l));

    ParsedCommit {
        header,
        kind,
        scope,
        bang,
        subject,
        body_lines,
        footer_lines,
        has_content_after_header: true,
        leading_blank_after_header,
        leading_blank_before_footer,
        body_present,
        footer_present,
    }
}

fn utf16_len(s: &str) -> usize {
    s.encode_utf16().count()
}

fn problem(rule: &Rule, message: String, fix: Option<Fix>) -> Problem {
    Problem {
        rule: rule.name.clone(),
        severity: rule.level.clamp(1, 2),
        message,
        fix,
    }
}

fn evaluate(parsed: &ParsedCommit, rule: &Rule) -> Vec<Problem> {
    let always = rule.condition != "never";
    let mut out = Vec::new();
    let mut one = |p: Problem| {
        out.push(p);
    };

    match rule.name.as_str() {
        "type-enum" => {
            let Some(ty) = parsed.kind.as_deref() else { return out };
            if ty.is_empty() {
                return out;
            }
            let matched = rule.values.iter().any(|v| v == ty);
            if always != matched {
                one(problem(
                    rule,
                    format!("type \"{ty}\" must be one of: {}", rule.values.join(", ")),
                    None,
                ));
            }
        }
        "scope-enum" => {
            let Some(scope) = parsed.scope.as_deref() else { return out };
            if is_blank(scope) {
                return out;
            }
            let matched = rule.values.iter().any(|v| v == scope);
            if always != matched {
                one(problem(
                    rule,
                    format!("scope \"{scope}\" must be one of: {}", rule.values.join(", ")),
                    None,
                ));
            }
        }
        "type-empty" => {
            let empty = parsed.kind.as_deref().map(|t| t.is_empty()).unwrap_or(true);
            if always != empty {
                one(problem(
                    rule,
                    if always {
                        "type must be empty".to_string()
                    } else {
                        "type may not be empty".to_string()
                    },
                    None,
                ));
            }
        }
        "scope-empty" => {
            let empty = parsed.scope.as_deref().map(is_blank).unwrap_or(true);
            if always != empty {
                one(problem(
                    rule,
                    if always {
                        "scope must be empty".to_string()
                    } else {
                        "scope may not be empty".to_string()
                    },
                    None,
                ));
            }
        }
        "subject-empty" => {
            let empty = parsed.subject.as_deref().map(is_blank).unwrap_or(true);
            if always != empty {
                one(problem(
                    rule,
                    if always {
                        "subject must be empty".to_string()
                    } else {
                        "subject may not be empty".to_string()
                    },
                    None,
                ));
            }
        }
        "subject-full-stop" => {
            let Some(subject) = parsed.subject.as_deref() else { return out };
            let suffix = rule.string_value(".");
            let matched = !suffix.is_empty() && subject.ends_with(&suffix);
            if always != matched {
                let fix = if always { None } else { Some(Fix::RemoveSubjectPeriod) };
                one(problem(
                    rule,
                    if always {
                        format!("subject must end with \"{suffix}\"")
                    } else {
                        format!("subject may not end with \"{suffix}\"")
                    },
                    fix,
                ));
            }
        }
        "subject-max-length" => {
            let max = rule.int_value(0);
            let length = parsed.subject.as_deref().map(utf16_len).unwrap_or(0) as i64;
            let matched = length <= max;
            if always != matched {
                one(problem(
                    rule,
                    format!("subject must not be longer than {max} characters (got {length})"),
                    None,
                ));
            }
        }
        "header-max-length" => {
            let max = rule.int_value(0);
            let length = utf16_len(&parsed.header) as i64;
            let matched = length <= max;
            if always != matched {
                one(problem(
                    rule,
                    format!("header must not be longer than {max} characters (got {length})"),
                    None,
                ));
            }
        }
        "header-trim" => {
            let matched = parsed.header.trim() == parsed.header;
            if always != matched {
                one(problem(
                    rule,
                    "header must not be surrounded by whitespace".to_string(),
                    if always { Some(Fix::TrimHeader) } else { None },
                ));
            }
        }
        "body-leading-blank" => {
            if !parsed.body_present {
                return out;
            }
            let matched = parsed.leading_blank_after_header;
            if always != matched {
                one(problem(rule, "body must have a leading blank line".to_string(), None));
            }
        }
        "body-max-line-length" => {
            let max = rule.int_value(0);
            for (index, line) in parsed.body_lines.iter().enumerate() {
                let length = utf16_len(line) as i64;
                if length > max {
                    one(problem(
                        rule,
                        format!(
                            "body line {} must not be longer than {max} characters (got {length})",
                            index + 1
                        ),
                        None,
                    ));
                }
            }
        }
        "footer-leading-blank" => {
            if !parsed.footer_present {
                return out;
            }
            let matched = parsed.leading_blank_before_footer;
            if always != matched {
                one(problem(rule, "footer must have a leading blank line".to_string(), None));
            }
        }
        "footer-max-line-length" => {
            let max = rule.int_value(0);
            for (index, line) in parsed.footer_lines.iter().enumerate() {
                let length = utf16_len(line) as i64;
                if length > max {
                    one(problem(
                        rule,
                        format!(
                            "footer line {} must not be longer than {max} characters (got {length})",
                            index + 1
                        ),
                        None,
                    ));
                }
            }
        }
        "body-empty" => {
            let empty = !parsed.body_present;
            if always != empty {
                one(problem(
                    rule,
                    if always {
                        "The body must be empty.".to_string()
                    } else {
                        "The body must not be empty.".to_string()
                    },
                    None,
                ));
            }
        }
        "footer-empty" => {
            let empty = !parsed.footer_present;
            if always != empty {
                one(problem(
                    rule,
                    if always {
                        "The footer must be empty.".to_string()
                    } else {
                        "The footer must not be empty.".to_string()
                    },
                    None,
                ));
            }
        }
        "type-case" => {
            let Some(ty) = parsed.kind.as_deref() else { return out };
            if ty.is_empty() {
                return out;
            }
            let style = rule.string_value("lower-case");
            let matched = matches_case(ty, &style);
            if always != matched {
                one(problem(rule, format!("type must be {style}"), None));
            }
        }
        "subject-case" => {
            let Some(subject) = parsed.subject.as_deref() else { return out };
            if is_blank(subject) || rule.values.is_empty() {
                return out;
            }
            let texts: Vec<&str> = rule.values.iter().map(String::as_str).collect();
            let matched: Vec<&str> = texts
                .iter()
                .copied()
                .filter(|style| matches_case(subject, style))
                .collect();
            if always {
                if matched.is_empty() {
                    one(problem(
                        rule,
                        format!("subject must be one of the configured cases: {}", rule.values.join(", ")),
                        None,
                    ));
                }
            } else if !matched.is_empty() {
                one(problem(
                    rule,
                    format!("subject must not be: {}", matched.join(", ")),
                    None,
                ));
            }
        }
        _ => {}
    }
    out
}

/// A pragmatic subset of commitlint's case checks.
pub fn matches_case(text: &str, style: &str) -> bool {
    let value = text.trim();
    if value.is_empty() {
        return false;
    }
    let rest: String = value.chars().skip(1).collect();
    match style {
        "lower-case" => value == value.to_lowercase(),
        "upper-case" => value == value.to_uppercase(),
        "sentence-case" => {
            value.chars().next().map(|c| c.is_uppercase()).unwrap_or(false)
                && rest == rest.to_lowercase()
        }
        "start-case" => value.split(' ').all(|part| part.chars().next().map(|c| c.is_uppercase()).unwrap_or(false)),
        "pascal-case" => starts_with_ascii_upper(&value) && all_alnum(&value) && value.chars().any(|c| c.is_ascii_uppercase()),
        "camel-case" => starts_with_ascii_lower(&value) && all_alnum(&value),
        "kebab-case" => is_kebab(value),
        "snake-case" => is_snake(value),
        _ => true,
    }
}

fn starts_with_ascii_upper(s: &str) -> bool {
    s.chars().next().map(|c| c.is_ascii_uppercase()).unwrap_or(false)
}

fn starts_with_ascii_lower(s: &str) -> bool {
    s.chars().next().map(|c| c.is_ascii_lowercase()).unwrap_or(false)
}

fn all_alnum(s: &str) -> bool {
    s.chars().all(|c| c.is_ascii_alphanumeric())
}

fn is_kebab(s: &str) -> bool {
    let parts: Vec<&str> = s.split('-').collect();
    !parts.is_empty()
        && parts.iter().all(|p| {
            !p.is_empty()
                && p.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit())
        })
        && starts_with_ascii_lower(s)
}

fn is_snake(s: &str) -> bool {
    let parts: Vec<&str> = s.split('_').collect();
    !parts.is_empty()
        && parts.iter().all(|p| {
            !p.is_empty()
                && p.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit())
        })
        && starts_with_ascii_lower(s)
}

pub fn lint(message: &str, config: &Config) -> LintResult {
    let parsed = parse(message);
    let mut problems = Vec::new();
    for rule in &config.rules {
        if rule.level <= 0 {
            continue;
        }
        problems.extend(evaluate(&parsed, rule));
    }
    LintResult { problems, config: config.clone() }
}

/// Applies only mechanical fixes: trim header/trailing whitespace and remove a
/// trailing subject period when subject-full-stop is configured as "never".
/// Never touches wording.
pub fn apply_mechanical_fixes(message: &str, config: &Config) -> String {
    let normalized = message.replace("\r\n", "\n").replace('\r', "\n");
    let mut lines: Vec<String> = normalized.split('\n').map(|l| l.trim_end().to_string()).collect();
    if lines.is_empty() {
        return message.to_string();
    }
    let trimmed = lines[0].trim().to_string();
    lines[0] = trimmed;
    if let Some(rule) = config.rule("subject-full-stop") {
        if rule.level > 0 && rule.condition == "never" {
            let suffix = rule.string_value(".");
            if let Some((_, _, _, raw_subject)) = match_header(&lines[0]) {
                if !suffix.is_empty() {
                    let mut subject = raw_subject.trim_end().to_string();
                    if subject.ends_with(&suffix) {
                        subject = subject[..subject.len() - suffix.len()].trim_end().to_string();
                    }
                    if subject != raw_subject {
                        let header = lines[0].clone();
                        let prefix_len = header.len() - raw_subject.len();
                        lines[0] = format!("{}{}", &header[..prefix_len], subject);
                    }
                }
            }
        }
    }
    lines.join("\n")
}

/// True when [apply_mechanical_fixes] would change the message.
pub fn can_fix_mechanically(message: &str, config: &Config) -> bool {
    apply_mechanical_fixes(message, config) != message
}

fn upsert(rules: &mut Vec<Rule>, rule: Rule) {
    if let Some(existing) = rules.iter_mut().find(|r| r.name == rule.name) {
        *existing = rule;
    } else {
        rules.push(rule);
    }
}

fn primitive_string(value: &Value) -> Option<String> {
    match value {
        Value::String(s) => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        Value::Bool(b) => Some(b.to_string()),
        _ => None,
    }
}

fn read_string_list(value: Option<&Value>) -> Vec<String> {
    match value {
        None | Some(Value::Null) => Vec::new(),
        Some(Value::Array(items)) => items.iter().filter_map(primitive_string).collect(),
        Some(v) => primitive_string(v).into_iter().collect(),
    }
}

fn parse_level(value: &Value) -> Option<i64> {
    match value {
        Value::Number(n) => n.as_f64().map(|f| (f as i64).clamp(0, 2)),
        Value::String(s) => match s.trim().to_lowercase().as_str() {
            "0" | "off" | "disable" | "disabled" => Some(0),
            "1" | "warn" | "warning" => Some(1),
            "2" | "error" | "err" => Some(2),
            "true" => Some(1),
            "false" => Some(0),
            _ => None,
        },
        Value::Bool(b) => Some(if *b { 1 } else { 0 }),
        _ => None,
    }
}

fn parse_rule(name: &str, value: &Value) -> Option<Rule> {
    let array = match value {
        Value::Array(a) => a,
        _ => return None,
    };
    if array.is_empty() {
        return None;
    }
    let level = parse_level(&array[0])?;
    let mut condition = "always".to_string();
    if array.len() > 1 {
        if let Some(s) = primitive_string(&array[1]) {
            let lowered = s.trim().to_lowercase();
            condition = if lowered == "never" { "never".to_string() } else { "always".to_string() };
        }
    }
    let mut values = Vec::new();
    if array.len() > 2 {
        match &array[2] {
            Value::Array(items) => {
                for item in items {
                    if let Some(s) = primitive_string(item) {
                        values.push(s);
                    }
                }
            }
            other => {
                if let Some(s) = primitive_string(other) {
                    values.push(s);
                }
            }
        }
    }
    Some(Rule { name: name.to_string(), level, condition, values })
}

/// The built-in @commitlint/config-conventional rule set (the parts we map).
pub fn conventional_rules() -> Vec<Rule> {
    let mut rules = Vec::new();
    let mut add = |name: &str, level: i64, condition: &str, values: &[&str]| {
        rules.push(Rule {
            name: name.to_string(),
            level,
            condition: condition.to_string(),
            values: values.iter().map(|s| s.to_string()).collect(),
        });
    };
    add("body-leading-blank", 1, "always", &[]);
    add("body-max-line-length", 2, "always", &["100"]);
    add("footer-leading-blank", 1, "always", &[]);
    add("footer-max-line-length", 2, "always", &["100"]);
    add("header-max-length", 2, "always", &["100"]);
    add("header-trim", 2, "always", &[]);
    add("subject-case", 2, "never", &["sentence-case", "start-case", "pascal-case", "upper-case"]);
    add("subject-empty", 2, "never", &[]);
    add("subject-full-stop", 2, "never", &["."]);
    add("type-case", 2, "always", &["lower-case"]);
    add("type-empty", 2, "never", &[]);
    add(
        "type-enum",
        2,
        "always",
        &[
            "build", "chore", "ci", "docs", "feat", "fix", "perf", "refactor", "revert", "style", "test",
        ],
    );
    rules
}

/// Rules used when no commitlint config exists: derived from the configured commit types.
pub fn fallback(types: &[String]) -> Config {
    let mut names: Vec<String> = Vec::new();
    for t in types {
        let t = t.trim();
        if !t.is_empty() && !names.iter().any(|n| n == t) {
            names.push(t.to_string());
        }
    }
    let mut rules = Vec::new();
    if !names.is_empty() {
        rules.push(Rule {
            name: "type-enum".to_string(),
            level: 2,
            condition: "always".to_string(),
            values: names,
        });
    }
    rules.push(Rule { name: "subject-empty".into(), level: 2, condition: "never".into(), values: vec![] });
    rules.push(Rule {
        name: "subject-max-length".into(),
        level: 2,
        condition: "always".into(),
        values: vec!["72".into()],
    });
    rules.push(Rule {
        name: "subject-full-stop".into(),
        level: 2,
        condition: "never".into(),
        values: vec![".".into()],
    });
    rules.push(Rule {
        name: "body-max-line-length".into(),
        level: 2,
        condition: "always".into(),
        values: vec!["100".into()],
    });
    Config { rules, source: "plugin settings".to_string(), warning: None, from_file: false }
}

pub fn config_from_object(obj: &Map<String, Value>, source: &str, types: &[String]) -> Config {
    let mut rules: Vec<Rule> = Vec::new();
    let mut unknown_extends: Vec<String> = Vec::new();
    for entry in read_string_list(obj.get("extends")) {
        let entry = entry.trim();
        if entry == CONVENTIONAL {
            for rule in conventional_rules() {
                upsert(&mut rules, rule);
            }
        } else if !entry.is_empty() {
            unknown_extends.push(entry.to_string());
        }
    }
    if let Some(Value::Object(rules_object)) = obj.get("rules") {
        for (name, value) in rules_object {
            if !SUPPORTED_RULES.contains(&name.as_str()) {
                continue;
            }
            if let Some(rule) = parse_rule(name, value) {
                upsert(&mut rules, rule);
            }
        }
    }
    let mut warnings = Vec::new();
    if !unknown_extends.is_empty() {
        warnings.push(format!(
            "Unknown commitlint extends entry ignored: {}",
            unknown_extends.join(", ")
        ));
    }
    if rules.is_empty() {
        let mut fb = fallback(types);
        warnings.push(format!("No usable rules in commitlint config {source}; using built-in rules."));
        fb.source = source.to_string();
        fb.warning = Some(warnings.join(" "));
        fb.from_file = true;
        return fb;
    }
    Config {
        rules,
        source: source.to_string(),
        warning: if warnings.is_empty() { None } else { Some(warnings.join(" ")) },
        from_file: true,
    }
}

pub fn parse_config(text: &str, file_name: &str, types: &[String]) -> Config {
    let parsed: Result<Value, String> = if file_name.ends_with(".yaml") || file_name.ends_with(".yml") {
        parse_yaml(text)
    } else if file_name.ends_with(".json") {
        serde_json::from_str(text).map_err(|e| e.to_string())
    } else {
        serde_json::from_str(text).or_else(|_| parse_yaml(text))
    };
    match parsed {
        Ok(Value::Object(obj)) => config_from_object(&obj, file_name, types),
        Ok(_) => fallback_with_warning(types, format!("Invalid commitlint config {file_name}: not a mapping")),
        Err(e) => fallback_with_warning(types, format!("Invalid commitlint config {file_name}: {e}")),
    }
}

pub fn fallback_with_warning(types: &[String], warning: String) -> Config {
    let mut config = fallback(types);
    config.warning = Some(warning);
    config
}

/// Loads the repository config from `root` through `read`, or the built-in fallback rules.
pub fn load<F: FnMut(&str) -> Option<String>>(root: &str, types: &[String], mut read: F) -> Config {
    let base = root.trim_end_matches(['/', '\\']);
    let joined = |name: &str| format!("{base}/{name}");

    for name in STATIC_FILES {
        if let Some(text) = read(&joined(name)) {
            return parse_config(&text, name, types);
        }
    }
    if let Some(text) = read(&joined("package.json")) {
        if let Ok(Value::Object(root_object)) = serde_json::from_str::<Value>(&text) {
            if let Some(Value::Object(commitlint)) = root_object.get("commitlint") {
                return config_from_object(commitlint, "package.json#commitlint", types);
            }
        }
    }
    for name in JS_FILES {
        if read(&joined(name)).is_some() {
            return fallback_with_warning(
                types,
                format!("Unsupported commitlint config {name}: JavaScript/TypeScript configs are not executed"),
            );
        }
    }
    fallback(types)
}

// ---------------------------------------------------------------------------
// Minimal YAML subset parser for .commitlintrc.yaml / .yml
// ---------------------------------------------------------------------------

fn strip_yaml_comment(line: &str) -> String {
    let chars: Vec<char> = line.chars().collect();
    let mut quote: Option<char> = None;
    for (i, c) in chars.iter().enumerate() {
        if let Some(q) = quote {
            if *c == q {
                quote = None;
            }
        } else if *c == '\'' || *c == '"' {
            quote = Some(*c);
        } else if *c == '#' && (i == 0 || chars[i - 1].is_whitespace()) {
            return chars[..i].iter().collect();
        }
    }
    line.to_string()
}

fn parse_yaml(text: &str) -> Result<Value, String> {
    let mut lines: Vec<(usize, String)> = Vec::new();
    for raw in text.lines() {
        let cleaned = strip_yaml_comment(raw);
        let trimmed = cleaned.trim();
        if trimmed.is_empty() || trimmed == "---" || trimmed == "..." {
            continue;
        }
        let indent = cleaned.chars().take_while(|c| *c == ' ').count();
        if cleaned[..indent].contains('\t') || cleaned.chars().take(indent).any(|c| c == '\t') {
            return Err("tabs are not supported in YAML indentation".to_string());
        }
        lines.push((indent, trimmed.to_string()));
    }
    if lines.is_empty() {
        return Ok(Value::Null);
    }
    let mut idx = 0;
    let value = parse_yaml_block(&lines, &mut idx, lines[0].0)?;
    if idx < lines.len() {
        return Err(format!("unexpected YAML content near: {}", lines[idx].1));
    }
    Ok(value)
}

fn parse_yaml_block(lines: &[(usize, String)], idx: &mut usize, indent: usize) -> Result<Value, String> {
    if *idx >= lines.len() {
        return Ok(Value::Null);
    }
    let (this_indent, first) = &lines[*idx];
    if *this_indent < indent {
        return Ok(Value::Null);
    }
    if first == "-" || first.starts_with("- ") {
        parse_yaml_seq(lines, idx, *this_indent)
    } else {
        parse_yaml_map(lines, idx, *this_indent)
    }
}

fn parse_yaml_seq(lines: &[(usize, String)], idx: &mut usize, indent: usize) -> Result<Value, String> {
    let mut arr = Vec::new();
    while *idx < lines.len() {
        let (cur_indent, content) = &lines[*idx];
        if *cur_indent != indent || !(content == "-" || content.starts_with("- ")) {
            break;
        }
        let rest = if content == "-" { "" } else { content[2..].trim() }.to_string();
        *idx += 1;
        if rest.is_empty() {
            if *idx < lines.len() && lines[*idx].0 > indent {
                let child_indent = lines[*idx].0;
                let value = parse_yaml_block(lines, idx, child_indent)?;
                arr.push(value);
            } else {
                arr.push(Value::Null);
            }
        } else {
            arr.push(parse_yaml_inline(&rest)?);
        }
    }
    Ok(Value::Array(arr))
}

fn find_mapping_colon(content: &str) -> Option<usize> {
    let chars: Vec<(usize, char)> = content.char_indices().collect();
    let mut quote: Option<char> = None;
    for (n, (i, c)) in chars.iter().enumerate() {
        if let Some(q) = quote {
            if *c == q {
                quote = None;
            }
        } else if *c == '\'' || *c == '"' {
            quote = Some(*c);
        } else if *c == ':' {
            let next = chars.get(n + 1).map(|(_, c)| *c);
            if next.is_none() || next == Some(' ') {
                return Some(*i);
            }
        }
    }
    None
}

fn unquote_key(key: &str) -> String {
    let t = key.trim();
    if t.len() >= 2 && t.starts_with('\'') && t.ends_with('\'') {
        t[1..t.len() - 1].replace("''", "'")
    } else if t.len() >= 2 && t.starts_with('"') && t.ends_with('"') {
        serde_json::from_str::<String>(t).unwrap_or_else(|_| t[1..t.len() - 1].to_string())
    } else {
        t.to_string()
    }
}

fn parse_yaml_map(lines: &[(usize, String)], idx: &mut usize, indent: usize) -> Result<Value, String> {
    let mut map = Map::new();
    while *idx < lines.len() {
        let (cur_indent, content) = &lines[*idx];
        if *cur_indent != indent || content == "-" || content.starts_with("- ") {
            break;
        }
        let Some(colon) = find_mapping_colon(content) else {
            return Err(format!("expected a mapping entry near: {content}"));
        };
        let key = unquote_key(&content[..colon]);
        let rest = content[colon + 1..].trim().to_string();
        *idx += 1;
        let value = if rest.is_empty() {
            if *idx < lines.len()
                && (lines[*idx].0 > indent
                    || (lines[*idx].0 == indent
                        && (lines[*idx].1 == "-" || lines[*idx].1.starts_with("- "))))
            {
                let child_indent = lines[*idx].0;
                parse_yaml_block(lines, idx, child_indent)?
            } else {
                Value::Null
            }
        } else {
            parse_yaml_inline(&rest)?
        };
        map.insert(key, value);
    }
    Ok(Value::Object(map))
}

fn parse_yaml_inline(text: &str) -> Result<Value, String> {
    let t = text.trim();
    if t.starts_with('[') {
        return parse_yaml_flow_seq(t);
    }
    if t.starts_with('{') {
        return parse_yaml_flow_map(t);
    }
    Ok(parse_yaml_scalar(t))
}

fn split_flow_items(inner: &str) -> Result<Vec<String>, String> {
    let chars: Vec<char> = inner.chars().collect();
    let mut items = Vec::new();
    let mut start = 0;
    let mut depth = 0usize;
    let mut quote: Option<char> = None;
    for (i, c) in chars.iter().enumerate() {
        if let Some(q) = quote {
            if *c == q {
                quote = None;
            }
        } else if *c == '\'' || *c == '"' {
            quote = Some(*c);
        } else if *c == '[' || *c == '{' {
            depth += 1;
        } else if *c == ']' || *c == '}' {
            if depth == 0 {
                return Err("unbalanced flow collection".to_string());
            }
            depth -= 1;
        } else if *c == ',' && depth == 0 {
            items.push(chars[start..i].iter().collect());
            start = i + 1;
        }
    }
    if quote.is_some() || depth != 0 {
        return Err("unterminated flow collection".to_string());
    }
    let tail: String = chars[start..].iter().collect();
    if !tail.trim().is_empty() {
        items.push(tail);
    }
    Ok(items)
}

fn parse_yaml_flow_seq(text: &str) -> Result<Value, String> {
    if !text.ends_with(']') {
        return Err("unterminated flow sequence".to_string());
    }
    let inner = &text[1..text.len() - 1];
    let mut arr = Vec::new();
    for item in split_flow_items(inner)? {
        arr.push(parse_yaml_inline(item.trim())?);
    }
    Ok(Value::Array(arr))
}

fn parse_yaml_flow_map(text: &str) -> Result<Value, String> {
    if !text.ends_with('}') {
        return Err("unterminated flow mapping".to_string());
    }
    let inner = &text[1..text.len() - 1];
    let mut map = Map::new();
    for item in split_flow_items(inner)? {
        let item = item.trim();
        if item.is_empty() {
            continue;
        }
        let Some(colon) = find_mapping_colon(item) else {
            return Err("expected key: value in flow mapping".to_string());
        };
        let key = unquote_key(&item[..colon]);
        let value = parse_yaml_inline(item[colon + 1..].trim())?;
        map.insert(key, value);
    }
    Ok(Value::Object(map))
}

fn parse_yaml_scalar(text: &str) -> Value {
    let t = text.trim();
    if t.is_empty() {
        return Value::Null;
    }
    if t.len() >= 2 && t.starts_with('\'') && t.ends_with('\'') {
        return Value::String(t[1..t.len() - 1].replace("''", "'"));
    }
    if t.len() >= 2 && t.starts_with('"') && t.ends_with('"') {
        if let Ok(s) = serde_json::from_str::<String>(t) {
            return Value::String(s);
        }
        return Value::String(t[1..t.len() - 1].to_string());
    }
    match t.to_lowercase().as_str() {
        "null" | "~" => return Value::Null,
        "true" => return Value::Bool(true),
        "false" => return Value::Bool(false),
        _ => {}
    }
    if let Ok(n) = t.parse::<i64>() {
        return Value::Number(n.into());
    }
    if let Ok(f) = t.parse::<f64>() {
        if let Some(n) = serde_json::Number::from_f64(f) {
            return Value::Number(n);
        }
    }
    Value::String(t.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn types() -> Vec<String> {
        vec!["feat".to_string(), "fix".to_string()]
    }

    fn conventional_config() -> Config {
        config_from_object(
            &serde_json::from_str::<Value>(r#"{"extends":["@commitlint/config-conventional"]}"#)
                .unwrap()
                .as_object()
                .unwrap()
                .clone(),
            ".commitlintrc.json",
            &types(),
        )
    }

    #[test]
    fn fallback_reports_configured_type_and_subject_rules() {
        let config = fallback(&types());
        assert!(lint("feat: add thing", &config).problems.is_empty());
        let wrong_type = lint("chore: add thing", &config);
        assert!(wrong_type.has_errors());
        assert!(wrong_type.problems.iter().any(|p| p.rule == "type-enum"));
        assert!(lint("feat: add thing.", &config).has_errors());
        assert!(lint("feat: ", &config).problems.iter().any(|p| p.rule == "subject-empty"));
        let long = format!("feat: {}", "x".repeat(73));
        assert!(lint(&long, &config).problems.iter().any(|p| p.rule == "subject-max-length"));
    }

    #[test]
    fn parses_scope_bang_and_subject() {
        let parsed = parse("feat(api)!: add thing\n\nbody\n\nBREAKING CHANGE: x");
        assert_eq!(parsed.kind.as_deref(), Some("feat"));
        assert_eq!(parsed.scope.as_deref(), Some("api"));
        assert!(parsed.bang);
        assert_eq!(parsed.subject.as_deref(), Some("add thing"));
        assert!(parsed.body_present);
        assert!(parsed.footer_present);
        let bare = parse("no colon here");
        assert!(bare.kind.is_none());
        assert!(bare.subject.is_none());
    }

    #[test]
    fn conventional_extends_enables_builtin_rules() {
        let config = conventional_config();
        assert!(lint("feat: add thing", &config).problems.is_empty());
        let bad_type = lint("Feat: add thing", &config);
        assert!(bad_type.problems.iter().any(|p| p.rule == "type-case"));
        assert!(bad_type.problems.iter().any(|p| p.rule == "type-enum"));
        let bad_case = lint("feat: Add thing", &config);
        assert!(bad_case.problems.iter().any(|p| p.rule == "subject-case"));
    }

    #[test]
    fn levels_and_conditions_are_honoured() {
        let config = config_from_object(
            &serde_json::from_str::<Value>(
                r#"{"rules":{"type-enum":[1,"always",["feat"]],"subject-empty":[0,"never"],"scope-empty":[2,"always"]}}"#,
            )
            .unwrap()
            .as_object()
            .unwrap()
            .clone(),
            "test",
            &types(),
        );
        let result = lint("fix(api): ok", &config);
        assert_eq!(result.problems.len(), 2);
        let type_problem = result.problems.iter().find(|p| p.rule == "type-enum").unwrap();
        assert_eq!(type_problem.severity, 1);
        assert!(result.problems.iter().any(|p| p.rule == "scope-empty" && p.severity == 2));
        assert!(result.has_errors());

        let named = config_from_object(
            &serde_json::from_str::<Value>(r#"{"rules":{"subject-max-length":["warn","always",42]}}"#)
                .unwrap()
                .as_object()
                .unwrap()
                .clone(),
            "test",
            &types(),
        );
        let result = lint(&format!("feat: {}", "x".repeat(50)), &named);
        assert_eq!(result.problems.len(), 1);
        assert_eq!(result.problems[0].severity, 1);
    }

    #[test]
    fn config_warnings_on_unknown_extends() {
        let config = config_from_object(
            &serde_json::from_str::<Value>(r#"{"extends":["my-other-config"]}"#)
                .unwrap()
                .as_object()
                .unwrap()
                .clone(),
            ".commitlintrc.json",
            &types(),
        );
        let warning = config.warning.unwrap_or_default();
        assert!(warning.contains("my-other-config"));
        assert!(config.from_file);
        assert!(config.rules.iter().any(|r| r.name == "subject-empty"));
    }

    #[test]
    fn invalid_config_falls_back_with_warning() {
        let config = parse_config("{ not json", ".commitlintrc.json", &types());
        assert!(config.warning.unwrap_or_default().contains("Invalid commitlint config"));
        assert_eq!(config.rules.len(), fallback(&types()).rules.len());
        assert!(!config.from_file);
        let empty = parse_config("{}", ".commitlintrc.json", &types());
        assert!(empty.warning.unwrap_or_default().contains("No usable rules"));
    }

    #[test]
    fn package_json_commitlint_field_is_loaded() {
        let files = std::collections::HashMap::from([
            ("/repo/package.json".to_string(), r#"{"name":"x","commitlint":{"rules":{"scope-enum":[2,"always",["api"]]}}}"#.to_string()),
        ]);
        let config = load("/repo", &types(), |path| files.get(path).cloned());
        assert_eq!(config.source, "package.json#commitlint");
        assert_eq!(config.scope_enum().unwrap(), vec!["api".to_string()]);
    }

    #[test]
    fn yaml_config_is_parsed() {
        let yaml = "extends:\n  - '@commitlint/config-conventional'\nrules:\n  'scope-enum':\n    - 2\n    - always\n    - [api, ui]\n  header-max-length: [1, always, 50]\n";
        let config = parse_config(yaml, ".commitlintrc.yml", &types());
        assert_eq!(config.scope_enum().unwrap(), vec!["api".to_string(), "ui".to_string()]);
        assert_eq!(config.rule("header-max-length").unwrap().level, 1);
        assert!(config.rule("type-enum").is_some());
        assert!(config.warning.is_none());
    }

    #[test]
    fn reads_yaml_block_sequences_like_the_intellij_loader() {
        let yaml = "rules:\n  type-enum:\n    - 2\n    - always\n    - [feat, fix]\n  scope-enum:\n    - 2\n    - always\n    - [api, docs]\n  subject-full-stop:\n    - 1\n    - never\n    - .\n";
        let config = parse_config(yaml, ".commitlintrc.yaml", &types());
        assert_eq!(config.type_enum().unwrap(), vec!["feat".to_string(), "fix".to_string()]);
        assert_eq!(config.scope_enum().unwrap(), vec!["api".to_string(), "docs".to_string()]);
        assert_eq!(config.rule("subject-full-stop").unwrap().level, 1);
        assert_eq!(config.rule("subject-full-stop").unwrap().values, vec![".".to_string()]);
    }

    #[test]
    fn loads_static_files_in_order_and_js_fallback() {
        let files = std::collections::HashMap::from([
            ("/repo/.commitlintrc.json".to_string(), r#"{"rules":{"scope-enum":[2,"always",["api"]]}}"#.to_string()),
            ("/repo/.commitlintrc.yaml".to_string(), "rules: {}\n".to_string()),
        ]);
        let config = load("/repo", &types(), |path| files.get(path).cloned());
        assert_eq!(config.scope_enum().unwrap(), vec!["api".to_string()]);

        let js = std::collections::HashMap::from([(
            "/repo/.commitlintrc.cjs".to_string(),
            "module.exports = {}".to_string(),
        )]);
        let config = load("/repo", &types(), |path| js.get(path).cloned());
        assert!(config.warning.unwrap_or_default().contains("not executed"));
    }

    #[test]
    fn mechanical_fixes_trim_period_and_whitespace() {
        let config = fallback(&types());
        let fixed = apply_mechanical_fixes("  feat: add thing.  \n\nbody   ", &config);
        assert_eq!(fixed, "feat: add thing\n\nbody");
        assert!(can_fix_mechanically("feat: add thing.  ", &config));
        assert!(!can_fix_mechanically("feat: add thing", &config));
        let result = lint(&fixed, &config);
        assert!(!result.has_problems());
    }

    #[test]
    fn blank_line_rules_see_body_and_footer() {
        let config = config_from_object(
            &serde_json::from_str::<Value>(
                r#"{"rules":{"body-leading-blank":[2,"always"],"footer-leading-blank":[2,"always"]}}"#,
            )
            .unwrap()
            .as_object()
            .unwrap()
            .clone(),
            "test",
            &types(),
        );
        let bad = lint("feat: x\nbody line", &config);
        assert!(bad.problems.iter().any(|p| p.rule == "body-leading-blank"));
        let good = lint("feat: x\n\nbody line", &config);
        assert!(good.problems.is_empty());

        let footer = lint("feat: x\n\nbody line\nBREAKING CHANGE: y", &config);
        assert!(footer.problems.iter().any(|p| p.rule == "footer-leading-blank"));
        let footer_ok = lint("feat: x\n\nbody line\n\nBREAKING CHANGE: y", &config);
        assert!(footer_ok.problems.iter().all(|p| p.rule != "footer-leading-blank"));
    }

    #[test]
    fn body_empty_and_footer_empty_rules_work() {
        let config = config_from_object(
            &serde_json::from_str::<Value>(r#"{"rules":{"body-empty":[2,"never"],"footer-empty":[2,"never"]}}"#)
                .unwrap()
                .as_object()
                .unwrap()
                .clone(),
            "test",
            &types(),
        );
        let result = lint("feat: x", &config);
        assert_eq!(result.problems.len(), 2);
        let ok = lint("feat: x\n\nbody\n\nBREAKING CHANGE: y", &config);
        assert!(ok.problems.is_empty());
    }

    #[test]
    fn line_length_rules_report_offending_lines() {
        let config = config_from_object(
            &serde_json::from_str::<Value>(
                r#"{"rules":{"body-max-line-length":[2,"always",5],"footer-max-line-length":[2,"always",5]}}"#,
            )
            .unwrap()
            .as_object()
            .unwrap()
            .clone(),
            "test",
            &types(),
        );
        let msg = "feat: x\n\nthis line is long\n\nBREAKING CHANGE: y";
        let result = lint(msg, &config);
        assert!(result.problems.iter().any(|p| p.rule == "body-max-line-length"));
        assert!(result.problems.iter().any(|p| p.rule == "footer-max-line-length"));
    }
}
