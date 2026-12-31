'use strict';

/**
 * Static, dependency-free commitlint-compatible configuration reader and
 * validator. Nothing here executes JS/TS configs or loads npm packages.
 */

const fs = require('fs');
const path = require('path');

const CONFIG_FILES = ['.commitlintrc', '.commitlintrc.json', '.commitlintrc.yaml', '.commitlintrc.yml'];
const CONVENTIONAL_EXTENDS = '@commitlint/config-conventional';

const CONVENTIONAL_TYPES = [
  'build', 'chore', 'ci', 'docs', 'feat', 'fix',
  'perf', 'refactor', 'revert', 'style', 'test',
];

// The @commitlint/config-conventional rule subset this extension understands.
const CONVENTIONAL_RULES = {
  'type-enum': [2, 'always', CONVENTIONAL_TYPES.slice()],
  'type-empty': [2, 'never'],
  'subject-empty': [2, 'never'],
  'subject-full-stop': [2, 'never', '.'],
  'header-max-length': [2, 'always', 100],
  'header-trim': [2, 'always'],
  'body-leading-blank': [1, 'always'],
  'body-max-line-length': [2, 'always', 100],
  'footer-leading-blank': [1, 'always'],
  'footer-max-line-length': [2, 'always', 100],
};

const KNOWN_RULES = [
  'type-enum', 'scope-enum', 'type-empty', 'scope-empty', 'subject-empty',
  'subject-full-stop', 'subject-max-length', 'header-max-length', 'header-trim',
  'body-leading-blank', 'body-max-line-length', 'footer-leading-blank',
  'footer-max-line-length', 'body-empty', 'footer-empty',
];

function fallbackRules(types) {
  const list = (Array.isArray(types) ? types : []).map((item) => (
    typeof item === 'string' ? item : item && item.type ? item.type : ''
  )).filter(Boolean);
  return {
    'type-enum': [2, 'always', list.length ? list : CONVENTIONAL_TYPES.slice()],
    'subject-empty': [2, 'never'],
    'subject-max-length': [2, 'always', 72],
    'subject-full-stop': [2, 'never', '.'],
    'body-max-line-length': [2, 'always', 100],
  };
}

/* ------------------------------------------------------------------ */
/* Minimal YAML subset: block maps/sequences, flow arrays, scalars     */
/* ------------------------------------------------------------------ */

function stripYamlComment(line) {
  let quote = null;
  for (let i = 0; i < line.length; i += 1) {
    const ch = line[i];
    if (quote) {
      if (ch === '\\' && quote === '"') { i += 1; continue; }
      if (ch === quote) quote = null;
      continue;
    }
    if (ch === '"' || ch === "'") { quote = ch; continue; }
    if (ch === '#' && (i === 0 || /\s/.test(line[i - 1]))) return line.slice(0, i);
  }
  return line;
}

function splitFlow(inner) {
  const parts = [];
  let current = '';
  let depth = 0;
  let quote = null;
  for (let i = 0; i < inner.length; i += 1) {
    const ch = inner[i];
    if (quote) {
      current += ch;
      if (ch === '\\' && quote === '"') { current += inner[i + 1] || ''; i += 1; continue; }
      if (ch === quote) quote = null;
      continue;
    }
    if (ch === '"' || ch === "'") { quote = ch; current += ch; continue; }
    if (ch === '[' || ch === '{') depth += 1;
    if (ch === ']' || ch === '}') depth -= 1;
    if (ch === ',' && depth === 0) { parts.push(current); current = ''; continue; }
    current += ch;
  }
  if (current.trim()) parts.push(current);
  return parts.map((part) => part.trim()).filter((part) => part !== '');
}

function findMapColon(text) {
  let quote = null;
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (quote) {
      if (ch === '\\' && quote === '"') { i += 1; continue; }
      if (ch === quote) quote = null;
      continue;
    }
    if (ch === '"' || ch === "'") { quote = ch; continue; }
    if (ch === ':' && (i === text.length - 1 || /\s/.test(text[i + 1]))) return i;
  }
  return -1;
}

function unquote(text) {
  const raw = String(text).trim();
  if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) {
    try { return JSON.parse(raw); } catch (_) { return raw.slice(1, -1); }
  }
  if (raw.length >= 2 && raw.startsWith("'") && raw.endsWith("'")) {
    return raw.slice(1, -1).replace(/''/g, "'");
  }
  return raw;
}

function parseYamlScalar(text) {
  const raw = String(text).trim();
  if (raw === '') return null;
  if (raw === '~' || raw.toLowerCase() === 'null') return null;
  if (raw === 'true') return true;
  if (raw === 'false') return false;
  if (raw.startsWith('[')) {
    if (!raw.endsWith(']')) throw new Error('Unterminated YAML flow sequence: ' + raw);
    return splitFlow(raw.slice(1, -1)).map(parseYamlScalar);
  }
  if (raw.startsWith('{')) {
    if (!raw.endsWith('}')) throw new Error('Unterminated YAML flow mapping: ' + raw);
    const object = {};
    for (const pair of splitFlow(raw.slice(1, -1))) {
      const colon = findMapColon(pair);
      if (colon < 0) throw new Error('Invalid YAML flow mapping entry: ' + pair);
      object[unquote(pair.slice(0, colon))] = parseYamlScalar(pair.slice(colon + 1));
    }
    return object;
  }
  if (raw.startsWith('"') && raw.endsWith('"') && raw.length >= 2) {
    try { return JSON.parse(raw); } catch (_) { return raw.slice(1, -1); }
  }
  if (raw.startsWith("'") && raw.endsWith("'") && raw.length >= 2) {
    return raw.slice(1, -1).replace(/''/g, "'");
  }
  if (/^-?\d+(?:\.\d+)?$/.test(raw)) return Number(raw);
  return raw;
}

/** Tiny YAML reader covering the shapes commitlint configs use. */
function parseYaml(text) {
  const lines = [];
  String(text).split(/\r?\n/).forEach((raw, index) => {
    if (/^ *\t/.test(raw)) throw new Error('YAML tabs are not supported (line ' + (index + 1) + ')');
    const cleaned = stripYamlComment(raw).replace(/\s+$/, '');
    if (!cleaned.trim()) return;
    if (/^\s*(---|\.\.\.)\s*$/.test(cleaned)) return;
    const indent = cleaned.match(/^ */)[0].length;
    lines.push({ indent, text: cleaned.trim() });
  });
  if (!lines.length) return {};
  let cursor = 0;

  function isDash(line) {
    return line.text === '-' || line.text.startsWith('- ');
  }

  function parseBlock(indent) {
    const line = lines[cursor];
    if (!line || line.indent < indent) return null;
    if (isDash(line)) return parseSequence(line.indent);
    return parseMapping(line.indent);
  }

  function readMapEntry(target, text, baseIndent) {
    const colon = findMapColon(text);
    if (colon < 0) throw new Error('Invalid YAML mapping entry: ' + text);
    const key = unquote(text.slice(0, colon));
    const rest = text.slice(colon + 1).trim();
    if (rest === '') {
      if (cursor < lines.length && lines[cursor].indent > baseIndent) {
        target[key] = parseBlock(lines[cursor].indent);
      } else {
        target[key] = null;
      }
    } else {
      target[key] = parseYamlScalar(rest);
    }
  }

  function parseMapping(indent) {
    const object = {};
    while (cursor < lines.length && lines[cursor].indent === indent && !isDash(lines[cursor])) {
      const text = lines[cursor].text;
      cursor += 1;
      readMapEntry(object, text, indent);
    }
    return object;
  }

  function parseSequence(indent) {
    const array = [];
    while (cursor < lines.length && lines[cursor].indent === indent && isDash(lines[cursor])) {
      const line = lines[cursor];
      const rest = line.text.slice(1).trim();
      cursor += 1;
      if (!rest) {
        if (cursor < lines.length && lines[cursor].indent > indent) array.push(parseBlock(lines[cursor].indent));
        else array.push(null);
      } else if (findMapColon(rest) >= 0) {
        const object = {};
        readMapEntry(object, rest, indent);
        if (cursor < lines.length && lines[cursor].indent > indent) {
          Object.assign(object, parseMapping(lines[cursor].indent));
        }
        array.push(object);
      } else {
        array.push(parseYamlScalar(rest));
      }
    }
    return array;
  }

  const value = parseBlock(lines[0].indent);
  if (cursor < lines.length) throw new Error('Unparsed YAML content near: ' + lines[cursor].text);
  return value;
}

/* ------------------------------------------------------------------ */
/* Config discovery + resolution                                      */
/* ------------------------------------------------------------------ */

function cloneRule(rule) {
  return rule.map((value) => (Array.isArray(value) ? value.slice() : value));
}

function normalizeRule(name, raw, base) {
  const entry = Array.isArray(raw) ? raw : [raw];
  const level = Number(entry[0]);
  if (!(level === 0 || level === 1 || level === 2)) {
    throw new Error('rule "' + name + '" has an invalid level');
  }
  if (level === 0) return [0];
  if (entry.length === 1) {
    if (!base) return [level, null, undefined];
    return [level, base[1], base[2]];
  }
  const condition = String(entry[1] == null ? 'always' : entry[1]).toLowerCase();
  if (condition !== 'always' && condition !== 'never') {
    throw new Error('rule "' + name + '" has an invalid condition "' + entry[1] + '"');
  }
  return [level, condition, entry[2]];
}

function resolveConfig(config, options) {
  const opts = options || {};
  const warnings = [];
  const rules = {};
  const extendsValue = config.extends;
  const extendsList = Array.isArray(extendsValue) ? extendsValue : extendsValue == null ? [] : [extendsValue];
  for (const candidate of extendsList) {
    const name = String(candidate == null ? '' : candidate).trim();
    if (name === CONVENTIONAL_EXTENDS) {
      for (const [key, value] of Object.entries(CONVENTIONAL_RULES)) rules[key] = cloneRule(value);
    } else if (name) {
      warnings.push("Unsupported commitlint extends '" + name +
        "' was ignored (only the built-in @commitlint/config-conventional preset is supported).");
    }
  }
  const rawRules = config.rules;
  if (rawRules != null) {
    if (typeof rawRules !== 'object' || Array.isArray(rawRules)) throw new Error('"rules" must be an object');
    for (const [name, raw] of Object.entries(rawRules)) {
      if (!KNOWN_RULES.includes(name) || raw == null) continue;
      rules[name] = normalizeRule(name, raw, rules[name] || null);
    }
  }
  return { rules, warnings, types: opts.types || [] };
}

function parseConfigFile(name, text) {
  if (/\.ya?ml$/.test(name)) {
    const parsed = parseYaml(text);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      throw new Error('commitlint YAML must be a mapping');
    }
    return parsed;
  }
  const parsed = JSON.parse(text);
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    throw new Error('commitlint config must be an object');
  }
  return parsed;
}

function readPackageConfig(root) {
  const file = path.join(root, 'package.json');
  if (!fs.existsSync(file)) return null;
  try {
    const pkg = JSON.parse(fs.readFileSync(file, 'utf8'));
    if (pkg && pkg.commitlint && typeof pkg.commitlint === 'object') return pkg.commitlint;
  } catch (_) { /* broken package.json is not a commitlint config */ }
  return null;
}

/**
 * Read the static commitlint config of a repository root. Falls back to the
 * plugin commit types when there is no config or the config is invalid.
 */
function loadCommitlintConfig(root, options) {
  const opts = options || {};
  const types = opts.types || [];
  const fallback = () => ({
    source: null, rules: fallbackRules(types), warnings: [], fallback: true, config: null,
  });
  let source = null;
  let text = null;
  for (const name of CONFIG_FILES) {
    const file = path.join(root || '', name);
    if (fs.existsSync(file)) { source = name; text = fs.readFileSync(file, 'utf8'); break; }
  }
  if (!source) {
    const pkg = readPackageConfig(root || '');
    if (pkg) { source = 'package.json'; text = JSON.stringify(pkg); }
  }
  if (!source) return fallback();

  try {
    const config = source === 'package.json' ? JSON.parse(text) : parseConfigFile(source, text);
    const resolved = resolveConfig(config, { types });
    return {
      source, rules: resolved.rules, warnings: resolved.warnings,
      fallback: false, config,
    };
  } catch (error) {
    return {
      source,
      rules: fallbackRules(types),
      warnings: ['Invalid commitlint config (' + source + '): ' + error.message +
        '; falling back to plugin settings.'],
      fallback: true,
      config: null,
    };
  }
}

/** Allowed values from an `<rule>-enum` style rule, or null when absent. */
function allowedEnum(rules, name) {
  const entry = rules && rules[name];
  if (!Array.isArray(entry)) return null;
  if (Number(entry[0]) === 0) return null;
  if (String(entry[1] || '').toLowerCase() !== 'always') return null;
  return Array.isArray(entry[2]) ? entry[2].map(String) : null;
}

/* ------------------------------------------------------------------ */
/* Validation                                                          */
/* ------------------------------------------------------------------ */

function getRule(rules, name) {
  const entry = rules && rules[name];
  if (!Array.isArray(entry)) return null;
  const level = Number(entry[0]);
  if (level !== 1 && level !== 2) return null;
  const condition = entry[1] == null ? null : String(entry[1]).toLowerCase();
  if (!condition) return null;
  return { level, condition, value: entry[2] };
}

function isFooterLine(line) {
  const text = String(line || '').trim();
  if (/^(?:BREAKING CHANGE|[A-Za-z][A-Za-z0-9-]*)(?:\([^)]*\))?:\s+.+$/.test(text)) return true;
  if (/^[A-Za-z][A-Za-z0-9-]*\s+#\d+(?:\s|$)/.test(text)) return true;
  if (/^#\d+(?:\s|$)/.test(text)) return true;
  return false;
}

function parseHeader(header) {
  const match = /^([A-Za-z0-9_-]*)(?:\(([^()]*)\))?(!)?: ([^\n]*)$/.exec(header);
  if (!match) return null;
  return { type: match[1], scope: match[2] || '', breaking: Boolean(match[3]), subject: match[4] };
}

function lint(text, rules) {
  const ruleMap = rules || {};
  const issues = [];
  const add = (name, message) => {
    const rule = getRule(ruleMap, name);
    if (!rule) return;
    issues.push({ rule: name, level: rule.level, message });
  };

  const normalized = String(text == null ? '' : text).replace(/\r\n?/g, '\n').replace(/\n+$/, '');
  const lines = normalized.split('\n');
  const header = lines[0] || '';
  const parsed = parseHeader(header);

  if (!parsed) issues.push({ rule: 'header-format', level: 2, message: 'header must look like type(scope): subject' });

  if (parsed) {
    const typeRule = getRule(ruleMap, 'type-enum');
    if (typeRule) {
      const list = Array.isArray(typeRule.value) ? typeRule.value.map(String) : [];
      const present = list.includes(parsed.type);
      if ((typeRule.condition === 'always' && !present) || (typeRule.condition === 'never' && present)) {
        add('type-enum', "type '" + parsed.type + "' must be one of: " + list.join(', '));
      }
    }
    const scopeEnum = getRule(ruleMap, 'scope-enum');
    if (scopeEnum && parsed.scope) {
      const list = Array.isArray(scopeEnum.value) ? scopeEnum.value.map(String) : [];
      const present = list.includes(parsed.scope);
      if ((scopeEnum.condition === 'always' && !present) || (scopeEnum.condition === 'never' && present)) {
        add('scope-enum', "scope '" + parsed.scope + "' must be one of: " + list.join(', '));
      }
    }
    const typeEmpty = getRule(ruleMap, 'type-empty');
    if (typeEmpty && ((typeEmpty.condition === 'never' && !parsed.type) || (typeEmpty.condition === 'always' && parsed.type))) {
      add('type-empty', typeEmpty.condition === 'never' ? 'type may not be empty' : 'type must be empty');
    }
    const scopeEmpty = getRule(ruleMap, 'scope-empty');
    if (scopeEmpty) {
      const empty = !parsed.scope;
      if ((scopeEmpty.condition === 'never' && empty) || (scopeEmpty.condition === 'always' && !empty)) {
        add('scope-empty', scopeEmpty.condition === 'never' ? 'scope may not be empty' : 'scope must be empty');
      }
    }
    const subjectEmpty = getRule(ruleMap, 'subject-empty');
    if (subjectEmpty && ((subjectEmpty.condition === 'never' && !parsed.subject) || (subjectEmpty.condition === 'always' && parsed.subject))) {
      add('subject-empty', subjectEmpty.condition === 'never' ? 'subject may not be empty' : 'subject must be empty');
    }
    const fullStop = getRule(ruleMap, 'subject-full-stop');
    if (fullStop) {
      const stop = fullStop.value == null ? '.' : String(fullStop.value);
      const ends = parsed.subject.endsWith(stop);
      if ((fullStop.condition === 'never' && ends) || (fullStop.condition === 'always' && !ends)) {
        add('subject-full-stop', "subject may not end with '" + stop + "'");
      }
    }
    const subjectLength = getRule(ruleMap, 'subject-max-length');
    if (subjectLength) {
      const max = Number(subjectLength.value);
      if (Number.isFinite(max) && parsed.subject.length > max) {
        add('subject-max-length', 'subject is ' + parsed.subject.length + ' characters; maximum is ' + max);
      }
    }
  }

  const headerLength = getRule(ruleMap, 'header-max-length');
  if (headerLength) {
    const max = Number(headerLength.value);
    if (Number.isFinite(max) && header.length > max) {
      add('header-max-length', 'header is ' + header.length + ' characters; maximum is ' + max);
    }
  }
  const headerTrim = getRule(ruleMap, 'header-trim');
  if (headerTrim) {
    const trimmed = header === header.trim();
    if ((headerTrim.condition === 'always' && !trimmed) || (headerTrim.condition === 'never' && trimmed)) {
      add('header-trim', 'header must not have leading or trailing whitespace');
    }
  }

  let last = lines.length - 1;
  while (last >= 1 && lines[last].trim() === '') last -= 1;
  let footerStart = -1;
  if (last >= 1) {
    let start = last;
    while (start > 1 && lines[start - 1].trim() !== '') start -= 1;
    if (isFooterLine(lines[start])) {
      footerStart = start;
    } else {
      for (let i = start; i <= last; i += 1) {
        if (isFooterLine(lines[i])) { footerStart = i; break; }
      }
    }
  }
  const hasFooter = footerStart !== -1;
  const bodyEnd = hasFooter ? footerStart - 1 : lines.length - 1;
  const bodyLines = lines.slice(1, bodyEnd + 1);
  const hasBody = bodyLines.some((line) => line.trim() !== '');

  const bodyLeading = getRule(ruleMap, 'body-leading-blank');
  if (bodyLeading && hasBody) {
    const blank = (lines[1] || '').trim() === '';
    if ((bodyLeading.condition === 'always' && !blank) || (bodyLeading.condition === 'never' && blank)) {
      add('body-leading-blank', 'body must start after a blank line');
    }
  }
  const footerLeading = getRule(ruleMap, 'footer-leading-blank');
  if (footerLeading && hasFooter) {
    const blank = footerStart > 1 && (lines[footerStart - 1] || '').trim() === '';
    if ((footerLeading.condition === 'always' && !blank) || (footerLeading.condition === 'never' && blank)) {
      add('footer-leading-blank', 'footer must start after a blank line');
    }
  }
  const bodyLineLength = getRule(ruleMap, 'body-max-line-length');
  if (bodyLineLength) {
    const max = Number(bodyLineLength.value);
    if (Number.isFinite(max)) {
      for (let i = 0; i < bodyLines.length; i += 1) {
        if (bodyLines[i].length > max) {
          add('body-max-line-length', 'body line ' + (i + 2) + ' is ' + bodyLines[i].length + ' characters; maximum is ' + max);
          break;
        }
      }
    }
  }
  const footerLineLength = getRule(ruleMap, 'footer-max-line-length');
  if (footerLineLength && hasFooter) {
    const max = Number(footerLineLength.value);
    if (Number.isFinite(max)) {
      const footerLinesText = lines.slice(footerStart);
      for (let i = 0; i < footerLinesText.length; i += 1) {
        if (footerLinesText[i].length > max) {
          add('footer-max-line-length', 'footer line ' + (footerStart + i + 1) + ' is ' +
            footerLinesText[i].length + ' characters; maximum is ' + max);
          break;
        }
      }
    }
  }
  const bodyEmpty = getRule(ruleMap, 'body-empty');
  if (bodyEmpty) {
    if ((bodyEmpty.condition === 'always' && hasBody) || (bodyEmpty.condition === 'never' && !hasBody)) {
      add('body-empty', bodyEmpty.condition === 'always' ? 'body must be empty' : 'body must not be empty');
    }
  }
  const footerEmpty = getRule(ruleMap, 'footer-empty');
  if (footerEmpty) {
    if ((footerEmpty.condition === 'always' && hasFooter) || (footerEmpty.condition === 'never' && !hasFooter)) {
      add('footer-empty', footerEmpty.condition === 'always' ? 'footer must be empty' : 'footer must not be empty');
    }
  }

  const errors = issues.filter((issue) => issue.level === 2);
  const warnings = issues.filter((issue) => issue.level === 1);
  return { issues, errors, warnings, valid: issues.length === 0 };
}

/* ------------------------------------------------------------------ */
/* One-click mechanical fixes                                          */
/* ------------------------------------------------------------------ */

/**
 * Fix only mechanical problems: trailing whitespace, a trailing period on
 * the subject, a missing space after the colon, blank-line placement.
 */
function autoFix(text) {
  let normalized = String(text == null ? '' : text).replace(/\r\n?/g, '\n');
  const lines = normalized.split('\n');
  for (let i = 0; i < lines.length; i += 1) lines[i] = lines[i].replace(/[ \t]+$/, '');

  let header = (lines[0] || '').trim();
  header = header.replace(/^([A-Za-z0-9_-]+(?:\([^()]*\))?!?):(?!\s)/, '$1: ');
  const match = /^([A-Za-z0-9_-]+)(?:\(([^()]*)\))?(!)?: (.*)$/.exec(header);
  if (match) {
    let subject = match[4].trimEnd();
    while (subject.endsWith('.')) subject = subject.slice(0, -1).trimEnd();
    header = match[1] + (match[2] ? '(' + match[2] + ')' : '') + (match[3] || '') + ': ' + subject;
  }

  const rest = lines.slice(1);
  while (rest.length && rest[0].trim() === '') rest.shift();
  const compact = [];
  for (const line of rest) {
    if (line.trim() === '') {
      if (compact.length && compact[compact.length - 1] !== '') compact.push('');
    } else {
      compact.push(line);
    }
  }
  while (compact.length && compact[compact.length - 1] === '') compact.pop();
  if (compact.length) {
    let last = compact.length - 1;
    while (last >= 0 && compact[last] === '') last -= 1;
    let start = last;
    while (start > 0 && compact[start - 1] !== '') start -= 1;
    let footer = isFooterLine(compact[start]) ? start : -1;
    if (footer < 0) {
      for (let i = start; i <= last; i += 1) {
        if (isFooterLine(compact[i])) { footer = i; break; }
      }
    }
    if (footer > 0 && compact[footer - 1] !== '') compact.splice(footer, 0, '');
  }
  const parts = [header];
  if (compact.length) parts.push('', ...compact);
  return parts.join('\n');
}

module.exports = {
  CONVENTIONAL_EXTENDS,
  CONVENTIONAL_RULES,
  CONVENTIONAL_TYPES,
  KNOWN_RULES,
  allowedEnum,
  autoFix,
  fallbackRules,
  isFooterLine,
  lint,
  loadCommitlintConfig,
  normalizeRule,
  parseConfigFile,
  parseHeader,
  parseYaml,
  resolveConfig,
};
