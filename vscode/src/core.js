'use strict';

/**
 * Pure helpers shared by the extension host and node:test. Nothing here imports
 * vscode, so this file can be tested with plain Node.
 */

const DETAIL_MARKER = '[commit-helper:concrete-detail]';

const DEFAULT_TYPES = [
  'feat', 'fix', 'docs', 'style', 'refactor', 'perf',
  'test', 'build', 'ci', 'chore', 'revert',
];

const NOISE_PATTERNS = [
  /(^|\/)node_modules\//i,
  /(^|\/)dist\//i,
  /(^|\/)build\//i,
  /(^|\/)out\//i,
  /(^|\/)\.gradle\//i,
  /(^|\/)\.idea\//i,
  /(^|\/)target\//i,
  /(^|\/)coverage\//i,
  /\.min\.(js|css)$/i,
  /\.(png|jpe?g|gif|webp|ico|pdf|zip|jar|class|exe|dll|so|dylib)$/i,
  /(^|\/)package-lock\.json$/i,
  /(^|\/)yarn\.lock$/i,
  /(^|\/)pnpm-lock\.yaml$/i,
  /(^|\/)poetry\.lock$/i,
  /(^|\/)Cargo\.lock$/i,
];

const CONCRETE_RULES = [
  '',
  DETAIL_MARKER,
  'IMPORTANT - write change-level detail, not file-level labels:',
  '- Every item must say what changed in the code, not merely which file or module was touched.',
  '- When the diff shows a field, enum, method signature, config key or API route changing, quote the identifier exactly.',
  '- Merge changes that serve one behaviour into one item; do not repeat the same file name.',
  '- Keep each item concise (up to roughly 60 characters when possible).',
  '- Never invent a change that is not present in the diff.',
  '- Emit at most 8 items.',
  '',
].join('\n');

function statusLabel(code) {
  switch (String(code || '').charAt(0)) {
    case 'A': return 'added';
    case 'D': return 'deleted';
    case 'R': return 'renamed';
    case 'C': return 'copied';
    case '?': return 'untracked';
    default: return 'modified';
  }
}

function isNoiseFile(file) {
  const p = String(file || '').replace(/\\/g, '/');
  return NOISE_PATTERNS.some((pattern) => pattern.test(p));
}

/** Parse git diff --name-status -z. Returns [{status, path, oldPath?}]. */
function parseNameStatus(output) {
  const parts = String(output || '').split('\u0000');
  const changes = [];
  let i = 0;
  while (i < parts.length) {
    const status = parts[i++];
    if (!status) continue;
    const code = status.charAt(0);
    if (code === 'R' || code === 'C') {
      const oldPath = parts[i++];
      const newPath = parts[i++];
      if (newPath) changes.push({ status: code, oldPath, path: newPath });
    } else {
      const file = parts[i++];
      if (file) changes.push({ status: code, path: file });
    }
  }
  return changes;
}

/** Parse git diff --numstat -z; returns {path: {additions, deletions}}. */
function parseNumStat(output) {
  const parts = String(output || '').split('\u0000');
  const stats = {};
  for (let i = 0; i < parts.length; i += 1) {
    const record = parts[i];
    if (!record) continue;
    const fields = record.split('\t');
    if (fields.length >= 3) {
      const additions = fields[0] === '-' ? 0 : Number(fields[0]) || 0;
      const deletions = fields[1] === '-' ? 0 : Number(fields[1]) || 0;
      const file = fields[2];
      if (file) stats[file] = { additions, deletions };
    }
  }
  return stats;
}

function mergeStats(changes, stats) {
  return changes.map((change) => {
    const item = stats[change.path] || {};
    return Object.assign({ additions: 0, deletions: 0 }, change, item);
  });
}

function filterChanges(changes) {
  const included = [];
  const omitted = [];
  for (const change of changes || []) {
    if (isNoiseFile(change.path)) omitted.push(change);
    else included.push(change);
  }
  return { included, omitted };
}

function fileListText(changes) {
  if (!changes || changes.length === 0) return '(no changed files)';
  return changes.map((change) => {
    const label = statusLabel(change.status);
    const filePath = change.status === 'R' && change.oldPath
      ? change.oldPath + ' -> ' + change.path
      : change.path;
    const delta = (change.additions || change.deletions)
      ? ' (+' + (change.additions || 0) + '/-' + (change.deletions || 0) + ')'
      : '';
    return label + ' ' + filePath + delta;
  }).join('\n');
}

function truncateDiff(diff, maxChars) {
  const text = String(diff || '');
  const limit = Math.max(1000, Number(maxChars) || 60000);
  if (text.length <= limit) return text;
  const head = text.slice(0, limit);
  return head + '\n\n[diff truncated after ' + limit + ' of ' + text.length + ' characters]\n';
}

/* ------------------------------------------------------------------ */
/* Diff character budget with fair per-file allocation                */
/* ------------------------------------------------------------------ */

function splitDiffBlocks(diffText) {
  const text = String(diffText || '');
  const starts = [];
  const re = /^diff --git /gm;
  let match;
  while ((match = re.exec(text))) starts.push(match.index);
  if (starts.length === 0) return [];
  const blocks = [];
  for (let i = 0; i < starts.length; i += 1) {
    const start = starts[i];
    const end = i + 1 < starts.length ? starts[i + 1] : text.length;
    const body = text.slice(start, end);
    blocks.push({ path: diffBlockPath(body), text: body });
  }
  return blocks;
}

function diffBlockPath(block) {
  const plus = /^\+\+\+ (?:b\/)?(.+)$/m.exec(block);
  if (plus && plus[1].trim() !== '/dev/null') return plus[1].trim();
  const minus = /^--- (?:a\/)?(.+)$/m.exec(block);
  if (minus) return minus[1].trim();
  const git = /^diff --git a\/(.*?) b\/(.*)$/m.exec(block);
  if (git) return git[2].trim();
  return 'unknown';
}

/** Water-filling: small files keep everything, the rest split the remainder. */
function fairShares(sizes, budget) {
  const shares = new Array(sizes.length).fill(0);
  const order = sizes.map((size, index) => ({ size, index })).sort((a, b) => a.size - b.size);
  let remaining = budget;
  let left = order.length;
  for (let i = 0; i < order.length; i += 1) {
    if (left <= 0) break;
    const share = Math.floor(remaining / left);
    if (order[i].size <= share) {
      shares[order[i].index] = order[i].size;
      remaining -= order[i].size;
      left -= 1;
    } else {
      for (let j = i; j < order.length; j += 1) shares[order[j].index] = share;
      break;
    }
  }
  return shares;
}

/**
 * Split a character budget fairly across the files of a unified diff. Small
 * files are kept whole; the largest files share the remaining budget. The
 * result always fits within the requested budget when the input exceeds it.
 */
function allocateDiffBudget(diffText, maxChars) {
  const text = String(diffText || '');
  const budget = Math.max(1000, Number(maxChars) || 60000);
  const blocks = splitDiffBlocks(text);
  if (text.length <= budget) {
    return { text, sampled: false, budget, totalChars: text.length, files: blocks.length,
      truncatedFiles: [], omittedFiles: [] };
  }
  if (!blocks.length) {
    const clipped = text.slice(0, Math.max(0, budget - 80));
    return { text: clipped + '\n\n[diff truncated after ' + clipped.length + ' of ' + text.length +
      ' characters]\n', sampled: true, budget, totalChars: text.length, files: 0,
      truncatedFiles: [], omittedFiles: [] };
  }

  const reserve = Math.min(800, Math.floor(budget / 8));
  const bodyBudget = budget - reserve;
  const sizes = blocks.map((block) => block.text.length);
  const shares = fairShares(sizes, bodyBudget);
  const parts = [];
  const truncatedFiles = [];
  const omittedFiles = [];
  for (let i = 0; i < blocks.length; i += 1) {
    const block = blocks[i];
    const size = sizes[i];
    const share = shares[i];
    if (share >= size) { parts.push(block.text); continue; }
    const marker = '\n... [diff truncated: ' + share + ' of ' + size + ' characters for ' +
      block.path + ']\n';
    if (share <= marker.length + 80) { omittedFiles.push(block.path); continue; }
    let piece = block.text.slice(0, share - marker.length);
    const cut = piece.lastIndexOf('\n');
    if (cut > piece.length * 0.5) piece = piece.slice(0, cut + 1);
    parts.push(piece + marker);
    truncatedFiles.push(block.path);
  }
  let note = 'NOTE: diff sampled to fit ' + budget + ' characters with a fair per-file share. ' +
    truncatedFiles.length + ' file(s) truncated; ' + omittedFiles.length + ' file(s) omitted.';
  if (omittedFiles.length) {
    note += ' Omitted: ' + omittedFiles.slice(0, 10).join(', ') +
      (omittedFiles.length > 10 ? ', ...' : '') + '.';
  }
  note = note.slice(0, Math.max(0, reserve - 2));
  let output = note + '\n\n' + parts.join('');
  if (output.length > budget) output = output.slice(0, budget);
  return { text: output, sampled: true, budget, totalChars: text.length, files: blocks.length,
    truncatedFiles, omittedFiles };
}

function typeNames(types) {
  return (types || []).map((item) => {
    if (typeof item === 'string') return item;
    return item && item.type ? item.type : '';
  }).filter(Boolean);
}

function typeListText(types) {
  const names = typeNames(types && types.length ? types : DEFAULT_TYPES);
  return names.length ? names.map((name) => '- ' + name).join('\n') : '(none configured)';
}

function replaceAll(text, token, value) {
  return String(text).split(token).join(value == null ? '' : String(value));
}

function buildPrompt(options) {
  const opts = options || {};
  const template = String(opts.promptTemplate || '');
  const formatTemplate = String(opts.formatTemplate || '{subject}\n\n{items}');
  const types = typeNames(opts.types || DEFAULT_TYPES);
  const extra = String(opts.extraContext || '').trim();

  let prompt = template;
  prompt = replaceAll(prompt, '{language}', opts.language || 'Chinese');
  prompt = replaceAll(prompt, '{format}', formatTemplate);
  prompt = replaceAll(prompt, '{skeleton}', String(opts.skeleton || '(none)'));
  prompt = replaceAll(prompt, '{fileList}', String(opts.fileListText || '(no changed files)'));
  prompt = replaceAll(prompt, '{diff}', String(opts.diffText || '(diff content disabled)'));
  prompt = replaceAll(prompt, '{types}', typeListText(types));
  prompt = replaceAll(prompt, '{extraContext}', extra || '(none)');

  let suffix = '';
  if (types.length && !template.includes('{types}')) {
    suffix += '\n\nIMPORTANT - the only allowed commit types are:\n' + typeListText(types);
  }
  if (extra && !template.includes('{extraContext}')) {
    suffix += '\n\nAdditional context supplied by the user (must be honoured):\n' + extra;
  }
  if (!template.includes('{fileList}')) {
    suffix += '\n\nChanged files:\n' + String(opts.fileListText || '(no changed files)');
  }
  if (!template.includes('{diff}')) {
    suffix += '\n\nDiff:\n' + String(opts.diffText || '(diff content disabled)');
  }
  if (!template.includes(DETAIL_MARKER)) suffix += CONCRETE_RULES;
  const promptSuffix = String(opts.promptSuffix || '').trim();
  if (promptSuffix) {
    suffix += '\n\nAdditional instructions supplied by the user (must be followed):\n' + promptSuffix;
  }
  return prompt.trimEnd() + suffix + '\n';
}

function buildFormatPrompt(options) {
  const opts = options || {};
  const types = typeNames(opts.types || DEFAULT_TYPES);
  const lines = [
    'Reformat the existing git commit message below.',
    'Return STRICTLY valid JSON only, no Markdown and no commentary:',
    '{"subject":"one-line summary","items":[{"type":"feat","scope":"optional","text":"change detail"}],"issue":null}',
    '',
    'Rules:',
    '- Keep every fact from the original message; do not invent new changes.',
    '- Use the allowed types: ' + types.join(', ') + '.',
    '- Write in ' + (opts.language || 'Chinese') + '.',
    '- Use this layout: ' + String(opts.formatTemplate || '{subject}\n\n{items}'),
    '',
    'Original message:',
    String(opts.currentMessage || ''),
    '',
    'Important: return JSON only.',
    DETAIL_MARKER,
  ];
  const custom = String(opts.promptSuffix || '').trim();
  if (custom) lines.push('', 'Additional instructions supplied by the user (must be followed):', custom);
  return lines.join('\n');
}

/** Remove fences and parse the first JSON object; null when unusable. */
function parseModelResponse(raw) {
  let text = String(raw || '').trim();
  if (!text) return null;
  text = text.replace(/^\uFEFF/, '');
  text = text.replace(/^\u0060{3}(?:json)?\s*/i, '');
  text = text.replace(/\s*\u0060{3}$/i, '');
  const start = text.indexOf('{');
  const end = text.lastIndexOf('}');
  if (start < 0 || end <= start) return null;
  let parsed;
  try {
    parsed = JSON.parse(text.slice(start, end + 1));
  } catch (_) {
    return null;
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null;
  const subject = String(parsed.subject || '').trim();
  if (!subject) return null;
  const rawItems = Array.isArray(parsed.items) ? parsed.items : [];
  const items = rawItems.map((item) => {
    if (typeof item === 'string') return { type: 'chore', scope: '', text: item.trim() };
    if (!item || typeof item !== 'object') return null;
    return {
      type: String(item.type || 'chore').trim(),
      scope: String(item.scope || '').trim(),
      text: String(item.text || '').trim(),
    };
  }).filter((item) => item && item.text);
  return {
    subject,
    items,
    issue: parsed.issue == null ? null : String(parsed.issue),
  };
}

function fillItemLine(line, item) {
  let out = String(line || '{text}');
  out = replaceAll(out, '{type}', item.type || 'chore');
  out = replaceAll(out, '{scope}', item.scope ? ' (' + item.scope + ')' : '');
  out = replaceAll(out, '{scopeRaw}', item.scope || '');
  out = replaceAll(out, '{text}', item.text || '');
  return out;
}

function renderMessage(message, options) {
  const opts = options || {};
  const subject = String((message && message.subject) || '').trim();
  const items = (message && message.items) || [];
  const itemLine = String(opts.itemLine || '{text}');
  const lines = items.map((item) => fillItemLine(itemLine, item)).filter((line) => line.trim());
  let output = String(opts.formatTemplate || '{subject}\n\n{items}');
  output = replaceAll(output, '{subject}', subject);
  output = replaceAll(output, '{items}', lines.join('\n'));
  output = replaceAll(output, '{issue}', message.issue || '');
  output = replaceAll(output, '{skeleton}', '');
  if (!output.trim()) output = [subject, lines.join('\n')].filter(Boolean).join('\n\n');
  if (!output.trim()) output = subject;
  return output.replace(/\n{3,}/g, '\n\n').trim();
}

function detectLanguage(samples, configured) {
  const option = String(configured || 'auto');
  if (option !== 'auto') return option;
  const text = (samples || []).join('\n');
  const kana = (text.match(/[\u3040-\u30ff]/g) || []).length;
  const hangul = (text.match(/[\uac00-\ud7af]/g) || []).length;
  const han = (text.match(/[\u4e00-\u9fff]/g) || []).length;
  if (kana > 0) return 'ja';
  if (hangul > 0) return 'ko';
  if (han > 0) return 'zh';
  return 'en';
}

function languageName(code) {
  return ({ zh: 'Chinese', en: 'English', ja: 'Japanese', ko: 'Korean' })[code] || 'Chinese';
}

const LOCAL_LABELS = {
  zh: { added: '新增', deleted: '删除', modified: '更新', subject: '更新 {n} 个文件', item: '{dir}（{n} 个文件）' },
  en: { added: 'add', deleted: 'remove', modified: 'update', subject: 'update {n} files', item: '{dir} ({n} files)' },
  ja: { added: '追加', deleted: '削除', modified: '更新', subject: '{n} ファイルを更新', item: '{dir}（{n} ファイル）' },
  ko: { added: '추가', deleted: '삭제', modified: '업데이트', subject: '{n}개 파일 업데이트', item: '{dir}({n}개 파일)' },
};

function localMessage(changes, language) {
  const lang = ['zh', 'en', 'ja', 'ko'].includes(language) ? language : 'zh';
  const labels = LOCAL_LABELS[lang];
  const groups = new Map();
  for (const change of changes || []) {
    const file = String(change.path || '');
    const dir = file.includes('/') ? file.split('/')[0] : '.';
    if (!groups.has(dir)) groups.set(dir, []);
    groups.get(dir).push(change);
  }
  const allAdded = changes && changes.length > 0 && changes.every((change) => change.status === 'A');
  const allDeleted = changes && changes.length > 0 && changes.every((change) => change.status === 'D');
  const type = allAdded ? 'feat' : allDeleted ? 'refactor' : 'chore';
  const subject = replaceAll(labels.subject, '{n}', (changes || []).length);
  const items = Array.from(groups.entries()).map(([dir, files]) => ({
    type,
    scope: dir === '.' ? '' : dir,
    text: replaceAll(replaceAll(labels.item, '{dir}', dir === '.' ? labels.modified : dir), '{n}', files.length),
  }));
  return { subject: type + ': ' + subject, items, issue: null };
}

function qualityWarnings(message, options) {
  const opts = options || {};
  const warnings = [];
  const subject = String((message && message.subject) || '').trim();
  const allowed = typeNames(opts.types || DEFAULT_TYPES);
  if (!subject) warnings.push('subject is empty');
  if (subject.length > 72) warnings.push('subject is longer than 72 characters');
  const conventional = /^([a-z]+)(\([^)]+\))?!?:\s+.+/.exec(subject);
  if (!conventional) warnings.push('subject does not look like Conventional Commits');
  else if (allowed.length && !allowed.includes(conventional[1])) {
    warnings.push("type '" + conventional[1] + "' is not in the configured type list");
  }
  for (const item of (message && message.items) || []) {
    if (String(item.text || '').length > 120) warnings.push('an item is longer than 120 characters');
  }
  return warnings;
}

function findIssue(text) {
  const match = /([A-Z][A-Z0-9]+-\d+)/.exec(String(text || ''));
  return match ? match[1] : null;
}


function stripFence(raw) {
  let text = String(raw || '').trim();
  if (text.startsWith('\x60\x60\x60')) {
    const body = text.replace(/^\x60\x60\x60[^\n]*\n?/, '');
    const end = body.lastIndexOf('\x60\x60\x60');
    text = (end >= 0 ? body.slice(0, end) : body).trim();
  }
  return text;
}

function parseReleaseObject(raw) {
  const text = stripFence(raw);
  const start = text.indexOf('{');
  const end = text.lastIndexOf('}');
  if (start >= 0 && end > start) {
    try { return JSON.parse(text.slice(start, end + 1)); } catch (_) { /* ignore */ }
  }
  try { return JSON.parse(text); } catch (_) { return null; }
}

function parseReleaseBranch(raw) {
  const object = parseReleaseObject(raw);
  if (object && typeof object.branchName === 'string') return object.branchName.trim();
  if (object && typeof object.name === 'string') return object.name.trim();
  const first = stripFence(raw).split(/\r?\n/).map((x) => x.trim()).find(Boolean) || '';
  return first.replace(/^branch(Name)?\s*[:=]\s*/i, '').replace(/^\x60|\x60$/g, '').trim();
}

function parseReleaseTag(raw) {
  const object = parseReleaseObject(raw);
  if (object) {
    const name = String(object.tagName || object.tag || object.name || '').trim();
    const message = String(object.tagMessage || object.message || object.description || '').trim();
    if (name) return { tagName: name, tagMessage: message };
  }
  const lines = stripFence(raw).split(/\r?\n/).map((x) => x.trim()).filter(Boolean);
  if (!lines.length) return null;
  return { tagName: lines[0].replace(/^\x60|\x60$/g, ''), tagMessage: lines.slice(1).join('\n') };
}

function validReleaseRef(name, branch) {
  const value = String(name || '').trim();
  if (!value || value.length > 240) return false;
  if (value.startsWith('-') || value.endsWith('/') || value.startsWith('/') || value.endsWith('.')) return false;
  if (value.includes('..') || value.includes('//') || value.includes('@{') || value.includes('\\')) return false;
  if (value.endsWith('.lock')) return false;
  if (/\s/.test(value)) return false;
  if (/[~^:?*\[\]]/.test(value)) return false;
  if (branch && value === '@') return false;
  return true;
}

function buildReleaseBranchPrompt(commitMessage, diffText, examples, branches) {
  return [
    'You are naming the Git branch for the current change set.',
    'Follow these user branch-name examples freely; do not enforce SemVer or a fixed prefix.',
    ...examples.slice(0, 10).map((x) => '- ' + x),
    '',
    'Recent local branches:',
    ...branches.slice(0, 60).map((x) => '- ' + x),
    '',
    'Commit message:', String(commitMessage || '').slice(0, 4000), '',
    'Code change diff:', String(diffText || '').slice(0, 12000), '',
    'Return STRICT JSON only, no Markdown: {"branchName":"...","reason":"..."}',
    'branchName must be a valid, unique Git branch name.',
  ].join('\n');
}

function buildReleaseTagPrompt(commitMessage, diffText, branchName, tagRules, existingTags) {
  return [
    'You are creating an annotated Git tag name and its message.',
    'User tag examples/rules (verbatim):', String(tagRules || '').slice(0, 4000), '',
    'Existing tags:', ...existingTags.slice(0, 80).map((x) => '- ' + x), '',
    'Branch: ' + branchName,
    'Commit message:', String(commitMessage || '').slice(0, 4000), '',
    'Code change diff:', String(diffText || '').slice(0, 12000), '',
    'Return STRICT JSON only, no Markdown: {"tagName":"...","tagMessage":"..."}',
    'tagName must be a valid, unique Git tag name. tagMessage is the annotated tag message.',
  ].join('\n');
}

/* ------------------------------------------------------------------ */
/* Provider URL policy + local model presets                          */
/* ------------------------------------------------------------------ */

const DEFAULT_OPENAI_BASE_URL = 'https://api.openai.com/v1';
const LOCAL_PROVIDER_URLS = {
  ollama: 'http://127.0.0.1:11434/v1',
  lmstudio: 'http://127.0.0.1:1234/v1',
};

function providerRequiresApiKey(provider) {
  return !(provider === 'local' || provider === 'ollama' || provider === 'lmstudio');
}

function effectiveBaseUrl(provider, configuredBaseUrl) {
  const configured = String(configuredBaseUrl || '').trim();
  if (Object.prototype.hasOwnProperty.call(LOCAL_PROVIDER_URLS, provider)) {
    if (!configured || configured === DEFAULT_OPENAI_BASE_URL) return LOCAL_PROVIDER_URLS[provider];
  }
  return configured;
}

function isLoopbackHost(hostname) {
  const host = String(hostname || '').toLowerCase().replace(/^\[|\]$/g, '');
  return host === 'localhost' || host === '::1' || /^127(?:\.\d{1,3}){3}$/.test(host);
}

/** HTTPS anywhere, or plain HTTP only for loopback hosts. */
function validateBaseUrl(urlString) {
  const raw = String(urlString || '').trim();
  if (!raw) return 'Base URL is empty.';
  let parsed;
  try { parsed = new URL(raw); } catch (_) { return 'Base URL is not a valid URL.'; }
  if (parsed.protocol === 'https:') return null;
  if (parsed.protocol === 'http:' && isLoopbackHost(parsed.hostname)) return null;
  return 'Only HTTPS URLs, or HTTP on localhost / 127.0.0.1 / ::1, are allowed.';
}

function parseModelList(payload) {
  let data = payload;
  if (typeof data === 'string') {
    try { data = JSON.parse(data); } catch (_) { return []; }
  }
  if (!data) return [];
  const list = Array.isArray(data) ? data : Array.isArray(data.data) ? data.data
    : Array.isArray(data.models) ? data.models : [];
  const names = [];
  for (const item of list) {
    const name = typeof item === 'string' ? item : item && (item.id || item.name || item.model);
    if (!name) continue;
    const cleaned = String(name).replace(/^models\//, '');
    if (!names.includes(cleaned)) names.push(cleaned);
  }
  return names;
}

/* ------------------------------------------------------------------ */
/* Issue + scope helpers and the Compose Commit Message builder       */
/* ------------------------------------------------------------------ */

const ISSUE_KEY_REGEX = /(?<![A-Za-z0-9])[A-Z][A-Z0-9]{1,9}-\d+(?![0-9])/;
const ISSUE_LOOSE_REGEX = /(?<![A-Za-z0-9])[A-Za-z][A-Za-z0-9]{1,9}-\d+(?![0-9])/g;
const ISSUE_BLOCKLIST = new Set([
  'utf', 'iso', 'sha', 'md', 'rfc', 'http', 'https', 'tls', 'ssl', 'ipv',
  'base64', 'ascii', 'unicode', 'node', 'jdk', 'java', 'vue', 'es', 'sha1', 'sha256',
]);

function firstIssueMatch(text) {
  const value = String(text || '');
  const strict = ISSUE_KEY_REGEX.exec(value);
  if (strict) return strict[0].toUpperCase();
  ISSUE_LOOSE_REGEX.lastIndex = 0;
  let match;
  while ((match = ISSUE_LOOSE_REGEX.exec(value))) {
    const prefix = match[0].split('-')[0].toLowerCase();
    if (ISSUE_BLOCKLIST.has(prefix)) continue;
    return match[0].toUpperCase();
  }
  return null;
}

/** IssueKeyExtractor parity: branch first, then recent commit subjects. */
function extractIssueKey(branchName, commitSubjects) {
  if (branchName) {
    const fromBranch = firstIssueMatch(branchName);
    if (fromBranch) return fromBranch;
  }
  for (const subject of commitSubjects || []) {
    const hit = firstIssueMatch(subject);
    if (hit) return hit;
  }
  const hashFromBranch = branchName ? /#\d+/.exec(String(branchName)) : null;
  if (hashFromBranch) return hashFromBranch[0];
  for (const subject of commitSubjects || []) {
    const hit = /#\d+/.exec(String(subject));
    if (hit) return hit[0];
  }
  return null;
}

function isIssueReference(value) {
  return /^(?:[A-Za-z][A-Za-z0-9]*-\d+|#\d+)$/.test(String(value || '').trim());
}

function normalizeIssueReference(value) {
  const text = String(value || '').trim();
  if (/^#\d+$/.test(text)) return text;
  return text.toUpperCase();
}

function subjectScope(subject) {
  const match = /^[A-Za-z0-9_-]+\(([^()]+)\)!?:/.exec(String(subject || ''));
  return match ? match[1].trim() : null;
}

/** scope-enum candidates: changed top-level dirs + scopes in recent subjects. */
function scopeCandidates(changes, subjects) {
  const values = new Set();
  for (const change of changes || []) {
    const file = String(change && change.path || '').replace(/\\/g, '/');
    const index = file.indexOf('/');
    if (index > 0) values.add(file.slice(0, index));
  }
  for (const subject of subjects || []) {
    const scope = subjectScope(subject);
    if (scope) values.add(scope);
  }
  return Array.from(values).filter(Boolean).sort((a, b) => a.localeCompare(b));
}

function composeCommitMessage(fields) {
  const input = fields || {};
  const type = String(input.type || '').trim();
  const scope = String(input.scope || '').trim();
  const subject = String(input.subject || '').trim().replace(/\s+/g, ' ');
  const body = String(input.body || '').replace(/\r\n?/g, '\n').trim();
  const breaking = Boolean(input.breaking);
  const breakingDescription = String(input.breakingDescription || '').replace(/\r\n?/g, '\n').trim();
  const issue = String(input.issue || '').trim();
  const header = type + (scope ? '(' + scope + ')' : '') + (breaking ? '!' : '') + ': ' + subject;
  const paragraphs = [header];
  if (body) paragraphs.push(body);
  const footer = [];
  if (breaking && breakingDescription) footer.push('BREAKING CHANGE: ' + breakingDescription);
  if (issue) footer.push('Refs: ' + issue);
  if (footer.length) paragraphs.push(footer.join('\n'));
  return paragraphs.join('\n\n').trim();
}

module.exports = {
  DEFAULT_OPENAI_BASE_URL,
  DEFAULT_TYPES,
  LOCAL_PROVIDER_URLS,
  allocateDiffBudget,
  buildReleaseBranchPrompt, buildReleaseTagPrompt, parseReleaseBranch, parseReleaseTag, validReleaseRef,
  DETAIL_MARKER,
  buildFormatPrompt,
  buildPrompt,
  composeCommitMessage,
  detectLanguage,
  effectiveBaseUrl,
  extractIssueKey,
  fairShares,
  fileListText,
  filterChanges,
  findIssue,
  isIssueReference,
  isLoopbackHost,
  isNoiseFile,
  languageName,
  localMessage,
  mergeStats,
  normalizeIssueReference,
  parseModelList,
  parseModelResponse,
  parseNameStatus,
  parseNumStat,
  providerRequiresApiKey,
  qualityWarnings,
  renderMessage,
  scopeCandidates,
  splitDiffBlocks,
  statusLabel,
  subjectScope,
  truncateDiff,
  typeNames,
  validateBaseUrl,
};
