'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const core = require('../src/core');

test('parseNameStatus handles modification and rename records', () => {
  const input = 'M\u0000src/a.js\u0000R100\u0000old.js\u0000new.js\u0000';
  const changes = core.parseNameStatus(input);
  assert.equal(changes.length, 2);
  assert.deepEqual(changes[0], { status: 'M', path: 'src/a.js' });
  assert.deepEqual(changes[1], { status: 'R', oldPath: 'old.js', path: 'new.js' });
});

test('parseNumStat reads additions and deletions', () => {
  const stats = core.parseNumStat('3\t1\tsrc/a.js\u0000');
  assert.deepEqual(stats['src/a.js'], { additions: 3, deletions: 1 });
});

test('noise files are excluded but kept in the omitted list', () => {
  const result = core.filterChanges([
    { status: 'M', path: 'src/app.js' },
    { status: 'M', path: 'node_modules/pkg/index.js' },
    { status: 'M', path: 'package-lock.json' },
  ]);
  assert.equal(result.included.length, 1);
  assert.equal(result.included[0].path, 'src/app.js');
  assert.equal(result.omitted.length, 2);
});

test('buildPrompt appends diff, file list and types when the profile omits them', () => {
  const prompt = core.buildPrompt({
    promptTemplate: 'Summarize this change in {language}.',
    language: 'Chinese',
    diffText: '--- a\n+++ b\n+hello',
    fileListText: 'modified src/app.js (+1/-0)',
    types: ['feat', 'fix'],
  });
  assert.match(prompt, /Changed files:\nmodified src\/app\.js/);
  assert.match(prompt, /Diff:\n--- a/);
  assert.match(prompt, /only allowed commit types/);
  assert.match(prompt, /Summarize this change in Chinese\./);
});

test('buildPrompt does not duplicate present diff and fileList blocks', () => {
  const prompt = core.buildPrompt({
    promptTemplate: 'Files:\n{fileList}\nDiff:\n{diff}',
    diffText: 'DIFF-BODY',
    fileListText: 'FILE-LIST',
    types: ['feat'],
  });
  assert.equal((prompt.match(/FILE-LIST/g) || []).length, 1);
  assert.equal((prompt.match(/DIFF-BODY/g) || []).length, 1);
  assert.doesNotMatch(prompt, /Changed files:/);
});

test('parseModelResponse accepts fenced JSON and empty items', () => {
  const fenced = '\u0060\u0060\u0060json\n{"subject":"feat: add cache","items":[],"issue":null}\n\u0060\u0060\u0060';
  const parsed = core.parseModelResponse(fenced);
  assert.equal(parsed.subject, 'feat: add cache');
  assert.deepEqual(parsed.items, []);
});

test('parseModelResponse rejects malformed or subject-less payloads', () => {
  assert.equal(core.parseModelResponse('not json'), null);
  assert.equal(core.parseModelResponse('{"items":[]}'), null);
  assert.equal(core.parseModelResponse('{"subject":"  "}'), null);
});

test('renderMessage renders items and falls back to subject when items are empty', () => {
  const withItems = core.renderMessage(
    { subject: 'feat: add cache', items: [{ type: 'feat', scope: 'api', text: 'add cache' }] },
    { formatTemplate: '{subject}\n\n{items}', itemLine: '- [{type}]{scope} {text}' },
  );
  assert.equal(withItems, 'feat: add cache\n\n- [feat] (api) add cache');

  const empty = core.renderMessage(
    { subject: 'chore: update', items: [] },
    { formatTemplate: '{items}' },
  );
  assert.equal(empty, 'chore: update');
});

test('localMessage groups by top-level directory and uses a configured type', () => {
  const message = core.localMessage([
    { status: 'A', path: 'src/a.js' },
    { status: 'A', path: 'src/b.js' },
    { status: 'A', path: 'docs/readme.md' },
  ], 'zh');
  assert.match(message.subject, /^feat: /);
  assert.equal(message.items.length, 2);
  assert.equal(message.items[0].scope, 'src');
});

test('qualityWarnings flags long and non-conventional subjects', () => {
  const warnings = core.qualityWarnings(
    { subject: 'update code and fix many things without a conventional type or a useful scope at all', items: [] },
    { types: ['feat', 'fix'] },
  );
  assert.ok(warnings.some((warning) => warning.includes('Conventional')));
  assert.ok(warnings.some((warning) => warning.includes('72')));
});

test('truncateDiff keeps short input and marks truncation', () => {
  assert.equal(core.truncateDiff('short', 1000), 'short');
  const long = 'x'.repeat(1200);
  const truncated = core.truncateDiff(long, 1000);
  assert.ok(truncated.length > 1000);
  assert.match(truncated, /\[diff truncated/);
});

test('detectLanguage and findIssue', () => {
  assert.equal(core.detectLanguage(['feat: 新增功能'], 'auto'), 'zh');
  assert.equal(core.detectLanguage(['feat: add feature'], 'auto'), 'en');
  assert.equal(core.findIssue('feature/PROJ-123-add-cache'), 'PROJ-123');
  assert.equal(core.findIssue('main'), null);
});


test('release helpers parse branch and tag suggestions', () => {
  assert.equal(core.parseReleaseBranch('{"branchName":"feat/00.02.01"}'), 'feat/00.02.01');
  assert.equal(core.parseReleaseBranch('feat/00.03.00'), 'feat/00.03.00');
  const tag = core.parseReleaseTag('{"tagName":"v00.01.00.261225.01.dev","tagMessage":"Release notes"}');
  assert.equal(tag.tagName, 'v00.01.00.261225.01.dev');
  assert.equal(tag.tagMessage, 'Release notes');
});

test('release helpers validate Git ref names', () => {
  assert.equal(core.validReleaseRef('feat/00.02.01', true), true);
  assert.equal(core.validReleaseRef('v00.01.00.261224.01.Beta', false), true);
  assert.equal(core.validReleaseRef('feat 00.02.01', true), false);
  assert.equal(core.validReleaseRef('bad..tag', false), false);
});

test('buildPrompt appends the custom prompt suffix only when configured', () => {
  const prompt = core.buildPrompt({ promptTemplate: 'T', promptSuffix: 'Use short subjects.' });
  assert.match(prompt, /Additional instructions/);
  assert.ok(prompt.trimEnd().endsWith('Use short subjects.'));
  assert.doesNotMatch(core.buildPrompt({ promptTemplate: 'T', promptSuffix: '   ' }), /Additional instructions/);
});

function diffBlock(filePath, bodySize) {
  const body = '+' + 'x'.repeat(bodySize);
  return 'diff --git a/' + filePath + ' b/' + filePath + '\n' +
    '--- a/' + filePath + '\n+++ b/' + filePath + '\n@@ -0,0 +1 @@\n' + body + '\n';
}

test('allocateDiffBudget keeps a fair share for every file and stays within budget', () => {
  const diff = diffBlock('big1.js', 5000) + diffBlock('big2.js', 5000) + diffBlock('big3.js', 5000);
  const result = core.allocateDiffBudget(diff, 3000);
  assert.equal(result.sampled, true);
  assert.ok(result.text.length <= 3000);
  for (const name of ['big1.js', 'big2.js', 'big3.js']) assert.ok(result.text.includes(name));
  assert.equal(result.truncatedFiles.length, 3);
  assert.ok(result.text.startsWith('NOTE:'));
});

test('allocateDiffBudget keeps small files whole and gives leftovers to large files', () => {
  const small = diffBlock('small.js', 100);
  const diff = small + diffBlock('big.js', 3000);
  const result = core.allocateDiffBudget(diff, 1000);
  assert.ok(result.text.includes(small.trimEnd()));
  assert.equal(result.truncatedFiles.includes('small.js'), false);
  assert.ok(result.text.length <= 1000);
  assert.equal(core.allocateDiffBudget('short', 1000).sampled, false);
});

test('validateBaseUrl allows HTTPS or loopback HTTP only', () => {
  assert.equal(core.validateBaseUrl('https://api.example.com/v1'), null);
  assert.equal(core.validateBaseUrl('http://127.0.0.1:11434/v1'), null);
  assert.equal(core.validateBaseUrl('http://localhost:1234/v1'), null);
  assert.equal(core.validateBaseUrl('http://[::1]:1234/v1'), null);
  assert.match(core.validateBaseUrl('http://example.com/v1'), /HTTPS/);
  assert.ok(core.validateBaseUrl('not a url'));
});

test('local provider presets default to loopback and need no API key', () => {
  assert.equal(core.effectiveBaseUrl('ollama', 'https://api.openai.com/v1'), 'http://127.0.0.1:11434/v1');
  assert.equal(core.effectiveBaseUrl('lmstudio', ''), 'http://127.0.0.1:1234/v1');
  assert.equal(core.effectiveBaseUrl('ollama', 'http://127.0.0.1:9999/v1'), 'http://127.0.0.1:9999/v1');
  assert.equal(core.providerRequiresApiKey('ollama'), false);
  assert.equal(core.providerRequiresApiKey('lmstudio'), false);
  assert.equal(core.providerRequiresApiKey('openai-compatible'), true);
});

test('parseModelList reads OpenAI, Gemini and string lists', () => {
  assert.deepEqual(core.parseModelList('{"data":[{"id":"llama3"},{"id":"qwen"}]}'), ['llama3', 'qwen']);
  assert.deepEqual(core.parseModelList({ models: [{ name: 'models/gemini-2.0-flash' }] }), ['gemini-2.0-flash']);
  assert.deepEqual(core.parseModelList('not json'), []);
});

test('issue extraction and validation handle PROJ-123 and #123', () => {
  assert.equal(core.extractIssueKey('feature/PROJ-123-add', []), 'PROJ-123');
  assert.equal(core.extractIssueKey('main', ['fix: thing #42']), '#42');
  assert.equal(core.extractIssueKey('feature/sha-256-change', []), null);
  assert.equal(core.isIssueReference('PROJ-123'), true);
  assert.equal(core.isIssueReference('#123'), true);
  assert.equal(core.isIssueReference('not an issue'), false);
  assert.equal(core.normalizeIssueReference('proj-7'), 'PROJ-7');
});

test('scopeCandidates uses changed top-level dirs and recent subject scopes', () => {
  const scopes = core.scopeCandidates([
    { path: 'src/a.js' }, { path: 'docs/x.md' }, { path: 'readme.md' },
  ], ['feat(api): x', 'fix: y']);
  assert.deepEqual(scopes, ['api', 'docs', 'src']);
});

test('composeCommitMessage builds header, body, breaking footer and issue footer', () => {
  const text = core.composeCommitMessage({
    type: 'feat', scope: 'api', subject: 'add x', body: 'more detail',
    breaking: true, breakingDescription: 'drop y', issue: 'PROJ-1',
  });
  assert.equal(text, 'feat(api)!: add x\n\nmore detail\n\nBREAKING CHANGE: drop y\nRefs: PROJ-1');
  const plain = core.composeCommitMessage({ type: 'fix', subject: 'trim x' });
  assert.equal(plain, 'fix: trim x');
});

test('format prompt also receives the prompt suffix', () => {
  const withSuffix = core.buildFormatPrompt({ currentMessage: 'x', promptSuffix: 'Be terse.' });
  assert.match(withSuffix, /Be terse\./);
  assert.doesNotMatch(core.buildFormatPrompt({ currentMessage: 'x' }), /Additional instructions/);
});

test('compose omits the BREAKING CHANGE footer when its description is empty', () => {
  assert.equal(core.composeCommitMessage({ type: 'feat', subject: 'x', breaking: true }), 'feat!: x');
});
