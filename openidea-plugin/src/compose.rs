//! Compose Commit Message helpers: message building, scope candidates and
//! issue reference extraction (pure logic, no I/O).

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Fields {
    pub kind: String,
    pub scope: String,
    pub subject: String,
    pub body: String,
    pub breaking: bool,
    pub breaking_description: String,
    pub issue: String,
}

pub fn header(fields: &Fields) -> String {
    let kind = fields.kind.trim();
    let scope = fields.scope.trim();
    let subject = fields.subject.trim();
    let mut prefix = String::new();
    if !kind.is_empty() || !scope.is_empty() {
        prefix.push_str(kind);
        if !scope.is_empty() {
            prefix.push('(');
            prefix.push_str(scope);
            prefix.push(')');
        }
        if fields.breaking {
            prefix.push('!');
        }
        prefix.push_str(": ");
    }
    format!("{prefix}{subject}")
}

pub fn build(fields: &Fields) -> String {
    let mut parts: Vec<String> = vec![header(fields)];
    let body = fields.body.trim();
    if !body.is_empty() {
        parts.push(body.to_string());
    }
    let mut footer: Vec<String> = Vec::new();
    let description = fields.breaking_description.trim();
    if fields.breaking && !description.is_empty() {
        footer.push(format!("BREAKING CHANGE: {description}"));
    }
    let issue = fields.issue.trim();
    if !issue.is_empty() {
        footer.push(format!("Refs: {issue}"));
    }
    if !footer.is_empty() {
        parts.push(footer.join("\n"));
    }
    format!("{}\n", parts.join("\n\n"))
}

/// Warnings that are not lint errors: currently only an empty breaking description.
pub fn warnings(fields: &Fields) -> Vec<String> {
    if fields.breaking && fields.breaking_description.trim().is_empty() {
        return vec!["Breaking change is checked but the description is empty.".to_string()];
    }
    Vec::new()
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ScopeCandidates {
    pub values: Vec<String>,
    /// True when commitlint scope-enum exists: only those values may be used.
    pub restricted: bool,
}

fn push_unique(values: &mut Vec<String>, value: &str) {
    let v = value.trim();
    if !v.is_empty() && !values.iter().any(|x| x == v) {
        values.push(v.to_string());
    }
}

pub fn scope_candidates(
    scope_enum: Option<&[String]>,
    changed_paths: &[String],
    recent_subjects: &[String],
) -> ScopeCandidates {
    if let Some(values) = scope_enum {
        let mut enum_values: Vec<String> = Vec::new();
        for v in values {
            push_unique(&mut enum_values, v);
        }
        if !enum_values.is_empty() {
            return ScopeCandidates { values: enum_values, restricted: true };
        }
    }
    let mut values = top_level_dirs(changed_paths);
    for scope in scopes_from_subjects(recent_subjects) {
        push_unique(&mut values, &scope);
    }
    ScopeCandidates { values, restricted: false }
}

pub fn top_level_dirs(paths: &[String]) -> Vec<String> {
    let mut dirs = Vec::new();
    for path in paths {
        let normalized = path.replace('\\', "/");
        let normalized = normalized.trim_start_matches('/');
        if let Some(i) = normalized.find('/') {
            let top = &normalized[..i];
            push_unique(&mut dirs, top);
        }
    }
    dirs
}

fn scope_from_subject(subject: &str) -> Option<String> {
    let s = subject.trim();
    let open = s.find('(')?;
    let prefix = &s[..open];
    if prefix.is_empty()
        || !prefix
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
    {
        return None;
    }
    let rest = &s[open + 1..];
    let close = rest.find(')')?;
    let scope = rest[..close].trim();
    if scope.is_empty() {
        return None;
    }
    let after = &rest[close + 1..];
    if after.starts_with(": ") || after.starts_with("!: ") {
        return Some(scope.to_string());
    }
    None
}

pub fn scopes_from_subjects(subjects: &[String]) -> Vec<String> {
    let start = subjects.len().saturating_sub(100);
    let mut scopes = Vec::new();
    for subject in &subjects[start..] {
        if let Some(scope) = scope_from_subject(subject) {
            push_unique(&mut scopes, &scope);
        }
    }
    scopes
}

const BLOCKLIST: [&str; 21] = [
    "utf", "iso", "sha", "md", "rfc", "http", "https", "tls", "ssl", "ipv", "base64", "ascii",
    "unicode", "node", "jdk", "java", "vue", "es", "sha1", "sha256", "sha512",
];

struct Candidate {
    prefix: String,
    text: String,
}

fn issue_candidates(text: &str) -> Vec<Candidate> {
    let chars: Vec<char> = text.chars().collect();
    let mut out = Vec::new();
    let mut i = 0;
    while i < chars.len() {
        if (i == 0 || !chars[i - 1].is_ascii_alphanumeric()) && chars[i].is_ascii_alphabetic() {
            let mut j = i;
            while j < chars.len() && chars[j].is_ascii_alphanumeric() {
                j += 1;
            }
            if j < chars.len() && chars[j] == '-' {
                let mut k = j + 1;
                while k < chars.len() && chars[k].is_ascii_digit() {
                    k += 1;
                }
                if k > j + 1 {
                    let prefix: String = chars[i..j].iter().collect();
                    if (2..=10).contains(&prefix.chars().count()) {
                        let number: String = chars[j + 1..k].iter().collect();
                        out.push(Candidate {
                            prefix,
                            text: format!("{}-{}", chars[i..j].iter().collect::<String>(), number),
                        });
                    }
                }
                i = k.max(i + 1);
                continue;
            }
            i = j.max(i + 1);
            continue;
        }
        i += 1;
    }
    out
}

fn strict_issue(text: &str) -> Option<String> {
    issue_candidates(text)
        .into_iter()
        .find(|c| {
            c.prefix
                .chars()
                .all(|ch| ch.is_ascii_uppercase() || ch.is_ascii_digit())
        })
        .map(|c| c.text.to_uppercase())
}

fn loose_issue(text: &str) -> Option<String> {
    for candidate in issue_candidates(text) {
        let prefix = candidate.prefix.to_lowercase();
        if BLOCKLIST.contains(&prefix.as_str()) {
            continue;
        }
        return Some(candidate.text.to_uppercase());
    }
    None
}

fn first_issue_key(text: &str) -> Option<String> {
    strict_issue(text).or_else(|| loose_issue(text))
}

pub fn extract_issue(branch: Option<&str>, subjects: &[String]) -> Option<String> {
    if let Some(branch) = branch {
        if let Some(key) = first_issue_key(branch) {
            return Some(key);
        }
    }
    for subject in subjects {
        if let Some(key) = first_issue_key(subject) {
            return Some(key);
        }
    }
    None
}

fn hash_issue(text: &str) -> Option<String> {
    let chars: Vec<char> = text.chars().collect();
    for i in 0..chars.len() {
        if chars[i] == '#' && (i == 0 || !chars[i - 1].is_ascii_alphanumeric()) {
            let mut j = i + 1;
            while j < chars.len() && chars[j].is_ascii_digit() {
                j += 1;
            }
            if j > i + 1 {
                return Some(chars[i..j].iter().collect());
            }
        }
    }
    None
}

/// Prefill for the Compose dialog: a PROJ-123 key from branch/subjects when
/// present, otherwise a GitHub-style #123 reference.
pub fn extract_issue_any(branch: Option<&str>, subjects: &[String]) -> Option<String> {
    if let Some(key) = extract_issue(branch, subjects) {
        return Some(key);
    }
    if let Some(branch) = branch {
        if let Some(hash) = hash_issue(branch) {
            return Some(hash);
        }
    }
    for subject in subjects {
        if let Some(hash) = hash_issue(subject) {
            return Some(hash);
        }
    }
    None
}

/// True when text is an accepted issue reference: PROJ-123 or #123.
pub fn is_valid_issue_reference(text: &str) -> bool {
    let value = text.trim();
    if value.is_empty() {
        return false;
    }
    if let Some(rest) = value.strip_prefix('#') {
        if !rest.is_empty() && rest.chars().all(|c| c.is_ascii_digit()) {
            return true;
        }
    }
    match strict_issue(value) {
        Some(key) => key == value.to_string(),
        None => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_header_body_breaking_and_issue() {
        let fields = Fields {
            kind: "feat".into(),
            scope: "api".into(),
            subject: "add things".into(),
            body: "the body".into(),
            breaking: true,
            breaking_description: "removed the old flag".into(),
            issue: "PROJ-123".into(),
        };
        let message = build(&fields);
        assert_eq!(
            message,
            "feat(api)!: add things\n\nthe body\n\nBREAKING CHANGE: removed the old flag\nRefs: PROJ-123\n"
        );
        assert!(warnings(&fields).is_empty());
    }

    #[test]
    fn breaking_without_description_warns() {
        let fields = Fields {
            kind: "fix".into(),
            subject: "x".into(),
            breaking: true,
            ..Default::default()
        };
        let message = build(&fields);
        assert!(message.starts_with("fix!: x"));
        assert!(!message.contains("BREAKING CHANGE"));
        assert_eq!(warnings(&fields).len(), 1);
    }

    #[test]
    fn scope_enum_restricts_and_otherwise_suggests_directories_and_history() {
        let enum_values = vec!["api".to_string(), "ui".to_string()];
        let c = scope_candidates(Some(&enum_values), &["src/a".into()], &["feat(web): x".into()]);
        assert!(c.restricted);
        assert_eq!(c.values, vec!["api".to_string(), "ui".to_string()]);

        let c = scope_candidates(
            None,
            &["src/a.rs".into(), "docs/x.md".into()],
            &["feat(api): x".into(), "fix: no scope".into()],
        );
        assert!(!c.restricted);
        assert_eq!(c.values, vec!["src".to_string(), "docs".to_string(), "api".to_string()]);
    }

    #[test]
    fn extracts_issue_keys_and_hash_refs() {
        assert_eq!(extract_issue(Some("feature/PROJ-123-x"), &[]).as_deref(), Some("PROJ-123"));
        assert_eq!(extract_issue(Some("feature/proj-7-x"), &[]).as_deref(), Some("PROJ-7"));
        assert_eq!(extract_issue(Some("main"), &["fix: thing PROJ-9".into()]).as_deref(), Some("PROJ-9"));
        assert_eq!(extract_issue(Some("utf-8-support"), &[]), None);
        assert_eq!(extract_issue_any(Some("main"), &["fix: thing #42".into()]).as_deref(), Some("#42"));
        assert!(is_valid_issue_reference("PROJ-123"));
        assert!(is_valid_issue_reference("#123"));
        assert!(!is_valid_issue_reference("project"));
        assert!(!is_valid_issue_reference("PROJ-123-extra"));
    }
}
