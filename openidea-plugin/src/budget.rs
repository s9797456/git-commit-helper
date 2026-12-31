//! Diff character budget with a fair per-file allocation.
//!
//! Port of the VS Code 0.3.1 allocateDiffBudget algorithm: small files keep
//! everything, the largest files share what remains. The result always fits
//! within the requested budget.

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct BudgetResult {
    pub text: String,
    pub sampled: bool,
    pub budget: usize,
    pub total_chars: usize,
    pub files: usize,
    pub truncated_files: Vec<String>,
    pub omitted_files: Vec<String>,
}

fn char_len(s: &str) -> usize {
    s.chars().count()
}

fn char_boundary(s: &str, n: usize) -> usize {
    if n == 0 {
        return 0;
    }
    s.char_indices().nth(n).map(|(i, _)| i).unwrap_or(s.len())
}

fn take_chars(s: &str, n: usize) -> &str {
    &s[..char_boundary(s, n)]
}

/// Split a unified diff into its per-file blocks ("diff --git ..." starts).
pub fn split_diff_blocks(diff_text: &str) -> Vec<(String, String)> {
    let text = diff_text;
    let mut starts: Vec<usize> = Vec::new();
    let mut search_from = 0usize;
    while let Some(found) = text[search_from..].find("diff --git ") {
        let idx = search_from + found;
        if idx == 0 || text.as_bytes()[idx - 1] == b'\n' {
            starts.push(idx);
        }
        search_from = idx + "diff --git ".len();
    }
    let mut blocks = Vec::new();
    for i in 0..starts.len() {
        let start = starts[i];
        let end = if i + 1 < starts.len() { starts[i + 1] } else { text.len() };
        let body = &text[start..end];
        blocks.push((diff_block_path(body), body.to_string()));
    }
    blocks
}

fn line_value(block: &str, prefix: &str) -> Option<String> {
    for line in block.lines() {
        if let Some(rest) = line.strip_prefix(prefix) {
            let value = rest.trim();
            if !value.is_empty() {
                return Some(value.to_string());
            }
        }
    }
    None
}

pub fn diff_block_path(block: &str) -> String {
    if let Some(v) = line_value(block, "+++ ") {
        let v = v.strip_prefix("b/").unwrap_or(&v).trim();
        if v != "/dev/null" && !v.is_empty() {
            return v.to_string();
        }
    }
    if let Some(v) = line_value(block, "--- ") {
        let v = v.strip_prefix("a/").unwrap_or(&v).trim();
        if v != "/dev/null" && !v.is_empty() {
            return v.to_string();
        }
    }
    if let Some(line) = block.lines().find(|l| l.starts_with("diff --git ")) {
        let tail = &line["diff --git ".len()..];
        if let Some(i) = tail.rfind(" b/") {
            return tail[i + 3..].trim().to_string();
        }
    }
    "unknown".to_string()
}

/// Water-filling: small files keep everything, the rest split the remainder.
pub fn fair_shares(sizes: &[usize], budget: usize) -> Vec<usize> {
    let n = sizes.len();
    let mut shares = vec![0usize; n];
    let mut order: Vec<usize> = (0..n).collect();
    order.sort_by_key(|i| sizes[*i]);
    let mut remaining = budget;
    let mut left = n;
    for pos in 0..n {
        if left == 0 {
            break;
        }
        let share = remaining / left;
        if sizes[order[pos]] <= share {
            shares[order[pos]] = sizes[order[pos]];
            remaining -= sizes[order[pos]];
            left -= 1;
        } else {
            for &idx in &order[pos..] {
                shares[idx] = share;
            }
            break;
        }
    }
    shares
}

/// Splits a character budget fairly across the files of a unified diff.
pub fn allocate_diff_budget(diff_text: &str, max_chars: usize) -> BudgetResult {
    let text = diff_text;
    let budget = max_chars.max(1000);
    let blocks = split_diff_blocks(text);
    let total = char_len(text);
    if total <= budget {
        return BudgetResult {
            text: text.to_string(),
            sampled: false,
            budget,
            total_chars: total,
            files: blocks.len(),
            truncated_files: Vec::new(),
            omitted_files: Vec::new(),
        };
    }
    if blocks.is_empty() {
        let clipped = take_chars(text, budget.saturating_sub(80)).to_string();
        let clipped_len = char_len(&clipped);
        let out = format!(
            "{clipped}\n\n[diff truncated after {clipped_len} of {total} characters]\n"
        );
        return BudgetResult {
            text: out,
            sampled: true,
            budget,
            total_chars: total,
            files: 0,
            truncated_files: Vec::new(),
            omitted_files: Vec::new(),
        };
    }

    let reserve = std::cmp::min(800, budget / 8);
    let body_budget = budget - reserve;
    let sizes: Vec<usize> = blocks.iter().map(|(_, b)| char_len(b)).collect();
    let shares = fair_shares(&sizes, body_budget);
    let mut parts = String::new();
    let mut truncated_files = Vec::new();
    let mut omitted_files = Vec::new();
    for (i, (path, block)) in blocks.iter().enumerate() {
        let size = sizes[i];
        let share = shares[i];
        if share >= size {
            parts.push_str(block);
            continue;
        }
        let marker = format!(
            "\n... [diff truncated: {share} of {size} characters for {path}]\n"
        );
        if share <= char_len(&marker) + 80 {
            omitted_files.push(path.clone());
            continue;
        }
        let mut piece = take_chars(block, share - char_len(&marker)).to_string();
        if let Some(cut) = piece.rfind('\n') {
            let cut_chars = char_len(&piece[..cut]);
            if cut_chars * 2 > char_len(&piece) {
                piece = piece[..cut + 1].to_string();
            }
        }
        parts.push_str(&piece);
        parts.push_str(&marker);
        truncated_files.push(path.clone());
    }

    let mut note = format!(
        "NOTE: diff sampled to fit {budget} characters with a fair per-file share. {} file(s) truncated; {} file(s) omitted.",
        truncated_files.len(),
        omitted_files.len()
    );
    if !omitted_files.is_empty() {
        note.push_str(" Omitted: ");
        note.push_str(&omitted_files.iter().take(10).cloned().collect::<Vec<_>>().join(", "));
        if omitted_files.len() > 10 {
            note.push_str(", ...");
        }
        note.push('.');
    }
    let note = take_chars(&note, reserve.saturating_sub(2)).to_string();
    let mut output = format!("{note}\n\n{parts}");
    if char_len(&output) > budget {
        output = take_chars(&output, budget).to_string();
    }

    BudgetResult {
        text: output,
        sampled: true,
        budget,
        total_chars: total,
        files: blocks.len(),
        truncated_files,
        omitted_files,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn block(path: &str, size: usize) -> String {
        let mut s = format!("diff --git a/{path} b/{path}\n--- a/{path}\n+++ b/{path}\n");
        while char_len(&s) < size {
            s.push_str("+xxxxxxxx\n");
        }
        s
    }

    #[test]
    fn fair_shares_keep_small_files_and_split_the_rest() {
        assert_eq!(fair_shares(&[10, 100, 100], 60), vec![10, 25, 25]);
        assert_eq!(fair_shares(&[5, 5], 100), vec![5, 5]);
        assert_eq!(fair_shares(&[], 100), Vec::<usize>::new());
        assert_eq!(fair_shares(&[10, 20], 0), vec![0, 0]);
    }

    #[test]
    fn small_diff_is_returned_unchanged() {
        let diff = block("src/a.rs", 40);
        let result = allocate_diff_budget(&diff, 1000);
        assert!(!result.sampled);
        assert_eq!(result.text, diff);
        assert_eq!(result.files, 1);
    }

    #[test]
    fn budget_is_fair_across_files_and_always_within_the_limit() {
        let mut diff = block("a/big.rs", 5000);
        diff.push_str(&block("b/small.rs", 300));
        diff.push_str(&block("c/big.rs", 5000));
        let result = allocate_diff_budget(&diff, 2000);
        assert!(result.sampled);
        assert!(char_len(&result.text) <= 2000);
        assert!(result.text.contains("b/small.rs"));
        assert!(result.truncated_files.len() >= 1);
        assert!(result.text.contains("diff truncated"));
    }

    #[test]
    fn diff_without_blocks_is_clipped_with_a_marker() {
        let text = "x".repeat(5000);
        let result = allocate_diff_budget(&text, 1000);
        assert!(result.sampled);
        assert!(char_len(&result.text) <= 1000);
        assert!(result.text.contains("diff truncated after"));
    }

    #[test]
    fn budget_has_a_minimum_of_1000() {
        let result = allocate_diff_budget(&"x".repeat(500), 10);
        assert_eq!(result.budget, 1000);
        assert!(!result.sampled);
    }
}
