'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const commitlint = require('../src/commitlint');

function withDir(files, fn) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'commitlint-config-'));
  try {
    for (const [name, content] of Object.entries(files)) {
      fs.writeFileSync(path.join(dir, name), content);
    }
    return fn(dir);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

function rulesOf(text, pairs) {
  const rules = {};
  for (const pair of pairs) rules[pair[0]] = pair[1];
  return commitlint.lint(text, rules);
}

test('no config falls back to plugin commit types and default rules', () => {
  withDir({}, (dir) => {
    const loaded = commitlint.loadCommitlintConfig(dir, { types: ['feat', 'fix'] });
    assert.equal(loaded.fallback, true);
    assert.equal(loaded.source, null);
    assert.deepEqual(loaded.rules['type-enum'], [2, 'always', ['feat', 'fix']]);
    assert.equal(loaded.rules['subject-max-length'][2], 72);
    assert.ok(commitlint.lint('docs: x', loaded.rules).issues.some((i) => i.rule === 'type-enum'));
    assert.equal(commitlint.lint('feat: add cache', loaded.rules).issues.length, 0);
  });
});

test('JSON commitlint config overrides rules and honours severity levels', () => {
  const config = JSON.stringify({
    rules: {
      'type-enum': [2, 'always', ['feat', 'chore']],
      'subject-max-length': [1, 'always', 10],
      'scope-empty': [2, 'never'],
      'subject-full-stop': [0, 'never', '.'],
      'unknown-rule': [2, 'always'],
    },
  });
  withDir({ '.commitlintrc.json': config }, (dir) => {
    const loaded = commitlint.loadCommitlintConfig(dir, { types: ['feat'] });
    assert.equal(loaded.fallback, false);
    assert.equal(loaded.source, '.commitlintrc.json');
    const result = commitlint.lint('fix: a long subject here.', loaded.rules);
    assert.ok(result.errors.some((i) => i.rule === 'type-enum'));
    assert.ok(result.errors.some((i) => i.rule === 'scope-empty'));
    assert.ok(result.warnings.some((i) => i.rule === 'subject-max-length'));
    assert.ok(!result.issues.some((i) => i.rule === 'subject-full-stop'));
    assert.ok(!result.issues.some((i) => i.rule === 'unknown-rule'));
  });
});

test('YAML config supports the built-in conventional preset and flow arrays', () => {
  const yaml = [
    "# commitlint config",
    "extends:",
    "  - '@commitlint/config-conventional'",
    "rules:",
    "  type-enum:",
    "    - 2",
    "    - always",
    "    - [feat, fix]",
    "  scope-enum: [2, always, [ui, api]]",
    "  subject-max-length: [2, 'always', 10]",
  ].join('\n');
  withDir({ '.commitlintrc.yaml': yaml }, (dir) => {
    const loaded = commitlint.loadCommitlintConfig(dir, { types: ['other'] });
    assert.equal(loaded.source, '.commitlintrc.yaml');
    assert.equal(loaded.fallback, false);
    assert.equal(commitlint.lint('feat(ui): short', loaded.rules).issues.length, 0);
    assert.ok(commitlint.lint('docs(ui): short', loaded.rules).issues.some((i) => i.rule === 'type-enum'));
    assert.ok(commitlint.lint('feat(other): short', loaded.rules).issues.some((i) => i.rule === 'scope-enum'));
    assert.ok(commitlint.lint('feat(ui): short.', loaded.rules).issues.some((i) => i.rule === 'subject-full-stop'));
    assert.ok(commitlint.lint('feat(ui): longer than ten', loaded.rules).issues.some((i) => i.rule === 'subject-max-length'));
  });
});

test('package.json commitlint field is read and unknown extends are reported', () => {
  withDir({ 'package.json': JSON.stringify({ name: 'x', commitlint: { extends: ['@commitlint/config-angular'] } }) }, (dir) => {
    const loaded = commitlint.loadCommitlintConfig(dir, { types: ['feat'] });
    assert.equal(loaded.source, 'package.json');
    assert.equal(loaded.warnings.length, 1);
    assert.match(loaded.warnings[0], /config-angular/);
    assert.equal(loaded.rules['type-enum'], undefined);
  });
  withDir({ 'package.json': JSON.stringify({ commitlint: { extends: ['@commitlint/config-conventional'] } }) }, (dir) => {
    const loaded = commitlint.loadCommitlintConfig(dir, { types: ['feat'] });
    assert.ok(loaded.rules['type-enum'][2].includes('feat'));
    assert.equal(commitlint.lint('feat: okay', loaded.rules).issues.length, 0);
  });
});

test('invalid commitlint config falls back to plugin settings with a warning', () => {
  withDir({ '.commitlintrc': '{ not json' }, (dir) => {
    const loaded = commitlint.loadCommitlintConfig(dir, { types: ['feat'] });
    assert.equal(loaded.fallback, true);
    assert.match(loaded.warnings[0], /Invalid commitlint config/);
    assert.deepEqual(loaded.rules['type-enum'], [2, 'always', ['feat']]);
  });
});

test('rule mapping covers the documented commitlint rules', () => {
  assert.ok(rulesOf('fix: x', [['type-enum', [2, 'always', ['feat']]]]).issues.some((i) => i.rule === 'type-enum'));
  assert.ok(rulesOf('feat(api): x', [['scope-enum', [2, 'always', ['ui']]]]).issues.some((i) => i.rule === 'scope-enum'));
  assert.ok(rulesOf(': x', [['type-empty', [2, 'never']]]).issues.some((i) => i.rule === 'type-empty'));
  assert.ok(rulesOf('feat: x', [['scope-empty', [2, 'never']]]).issues.some((i) => i.rule === 'scope-empty'));
  assert.ok(rulesOf('feat: ', [['subject-empty', [2, 'never']]]).issues.some((i) => i.rule === 'subject-empty'));
  assert.ok(rulesOf('feat: x.', [['subject-full-stop', [2, 'never', '.']]]).issues.some((i) => i.rule === 'subject-full-stop'));
  assert.ok(rulesOf('feat: abcdef', [['subject-max-length', [2, 'always', 5]]]).issues.some((i) => i.rule === 'subject-max-length'));
  assert.ok(rulesOf('feat: abcdef', [['header-max-length', [2, 'always', 3]]]).issues.some((i) => i.rule === 'header-max-length'));
  assert.ok(rulesOf(' feat: x', [['header-trim', [2, 'always']]]).issues.some((i) => i.rule === 'header-trim'));
  assert.ok(rulesOf('feat: x\nbody', [['body-leading-blank', [2, 'always']]]).issues.some((i) => i.rule === 'body-leading-blank'));
  assert.ok(rulesOf('feat: x\n\n' + 'a'.repeat(20), [['body-max-line-length', [2, 'always', 10]]])
    .issues.some((i) => i.rule === 'body-max-line-length'));
  assert.ok(rulesOf('feat: x\nBREAKING CHANGE: y', [['footer-leading-blank', [2, 'always']]])
    .issues.some((i) => i.rule === 'footer-leading-blank'));
  assert.ok(rulesOf('feat: x\n\nBREAKING CHANGE: ' + 'a'.repeat(30), [['footer-max-line-length', [2, 'always', 10]]])
    .issues.some((i) => i.rule === 'footer-max-line-length'));
  assert.ok(rulesOf('feat: x\n\nbody', [['body-empty', [2, 'always']]]).issues.some((i) => i.rule === 'body-empty'));
  assert.ok(rulesOf('feat: x\n\nRefs: PROJ-1', [['footer-empty', [2, 'always']]])
    .issues.some((i) => i.rule === 'footer-empty'));
});

test('severity 0 disables a rule and severity 1 yields warnings only', () => {
  const disabled = rulesOf('fix: x.', [['type-enum', [0, 'always', ['feat']]], ['subject-full-stop', [0, 'never', '.']]]);
  assert.equal(disabled.issues.length, 0);
  const warned = rulesOf('fix: x.', [['type-enum', [1, 'always', ['feat']]]]);
  assert.equal(warned.errors.length, 0);
  assert.ok(warned.warnings.some((i) => i.rule === 'type-enum'));
});

test('autoFix only fixes mechanical whitespace and a trailing subject period', () => {
  const fixed = commitlint.autoFix('  feat: add thing.  \nbody line\nBREAKING CHANGE: x');
  assert.equal(fixed, 'feat: add thing\n\nbody line\n\nBREAKING CHANGE: x');
  const rules = commitlint.fallbackRules(['feat']);
  assert.equal(commitlint.lint(fixed, rules).issues.length, 0);
  assert.equal(commitlint.autoFix('feat(ui): x'), 'feat(ui): x');
  assert.equal(commitlint.autoFix('feat:no space'), 'feat: no space');
});

test('allowedEnum reads only active always enum rules', () => {
  assert.deepEqual(commitlint.allowedEnum({ 'scope-enum': [2, 'always', ['ui']] }, 'scope-enum'), ['ui']);
  assert.equal(commitlint.allowedEnum({ 'scope-enum': [0, 'always', ['ui']] }, 'scope-enum'), null);
  assert.equal(commitlint.allowedEnum({}, 'scope-enum'), null);
});

test('parseYaml handles block sequences, comments and nested entries', () => {
  const parsed = commitlint.parseYaml([
    'rules:',
    '  type-enum: [2, always, [feat, fix]]  # inline comment',
    '  subject-max-length:',
    '    - 2',
    '    - always',
    '    - 72',
  ].join('\n'));
  assert.deepEqual(parsed.rules['type-enum'], [2, 'always', ['feat', 'fix']]);
  assert.deepEqual(parsed.rules['subject-max-length'], [2, 'always', 72]);
});
