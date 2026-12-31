'use strict';

const vscode = require('vscode');
const cp = require('child_process');
const util = require('util');
const path = require('path');
const core = require('./src/core');
const commitlint = require('./src/commitlint');

const execFile = util.promisify(cp.execFile);
const SECRET_PREFIX = 'commitHelper.apiKey.';
const PROVIDERS = ['openai-compatible', 'anthropic', 'gemini', 'ollama', 'lmstudio', 'local'];

let context;
let output;
let statusBar;
let validationBar;

function activate(extensionContext) {
  context = extensionContext;
  output = vscode.window.createOutputChannel('Commit Helper');
  statusBar = vscode.window.createStatusBarItem(vscode.StatusBarAlignment.Left, 100);
  statusBar.name = 'Commit Helper';
  statusBar.text = '$(git-commit) Commit Helper';
  statusBar.tooltip = 'Generate a commit message';
  statusBar.command = 'commitHelper.generate';
  statusBar.show();
  validationBar = vscode.window.createStatusBarItem(vscode.StatusBarAlignment.Left, 99);
  validationBar.name = 'Commit Helper: commit message validation';
  validationBar.command = 'commitHelper.showValidationProblems';
  context.subscriptions.push(
    output,
    statusBar,
    validationBar,
    vscode.commands.registerCommand('commitHelper.generate', () => runGenerate(false)),
    vscode.commands.registerCommand('commitHelper.generateWithContext', () => runGenerate(true)),
    vscode.commands.registerCommand('commitHelper.compose', () => runCompose()),
    vscode.commands.registerCommand('commitHelper.format', () => formatMessage()),
    vscode.commands.registerCommand('commitHelper.releaseFlow', () => runReleaseFlow()),
    vscode.commands.registerCommand('commitHelper.setApiKey', () => setApiKey()),
    vscode.commands.registerCommand('commitHelper.testConnection', () => testConnection()),
    vscode.commands.registerCommand('commitHelper.openSettings', () =>
      vscode.commands.executeCommand('workbench.action.openSettings', '@ext:me-tool.commit-helper')),
    vscode.commands.registerCommand('commitHelper.showOutput', () => output.show()),
    vscode.commands.registerCommand('commitHelper.showValidationProblems', () => showValidationProblems()),
  );
  setupLiveValidation();
  output.appendLine('Commit Helper activated.');
}

function deactivate() {
  if (validationTimer) clearTimeout(validationTimer);
  if (output) output.dispose();
  if (statusBar) statusBar.dispose();
  if (validationBar) validationBar.dispose();
}

function zh() {
  return String(vscode.env.language || '').toLowerCase().startsWith('zh');
}

function t(en, cn) {
  return zh() ? cn : en;
}

function log(message) {
  if (output) output.appendLine('[' + new Date().toISOString() + '] ' + message);
}

function getConfig() {
  const config = vscode.workspace.getConfiguration('commitHelper');
  return {
    provider: config.get('provider', 'openai-compatible'),
    baseUrl: config.get('baseUrl', 'https://api.openai.com/v1'),
    model: config.get('model', 'gpt-4o-mini'),
    language: config.get('language', 'auto'),
    scope: config.get('scope', 'auto'),
    confirmBeforeSending: config.get('confirmBeforeSending', true),
    includeDiff: config.get('includeDiff', true),
    maxDiffChars: config.get('maxDiffChars', 60000),
    stagedOnly: config.get('stagedOnly', false),
    branchExamples: config.get('branchExamples', ['feat/00.01.00', 'feat/v00.01.01', 'feat/00.02.00']),
    tagRules: config.get('tagRules', 'v00.01.00.261224.02.dev\nv00.01.00.261224.01.Beta'),
    showReleaseAction: config.get('showReleaseAction', true),
    maxTokens: config.get('maxTokens', 4096),
    timeoutSeconds: config.get('timeoutSeconds', 120),
    formatTemplate: config.get('formatTemplate', '{subject}\n\n{items}'),
    itemLine: config.get('itemLine', '- [{type}]{scope} {text}'),
    promptTemplate: config.get('promptTemplate', ''),
    commitTypes: config.get('commitTypes', core.DEFAULT_TYPES),
    temperature: config.get('temperature', 0.2),
    promptSuffix: config.get('promptSuffix', ''),
    blockWriteOnError: config.get('blockWriteOnError', false),
  };
}

async function getGit() {
  const extension = vscode.extensions.getExtension('vscode.git');
  if (!extension) {
    throw new Error(t(
      'The built-in Git extension is not available. Enable it in Extensions.',
      '内置 Git 扩展不可用，请在扩展中启用。',
    ));
  }
  const exports = await extension.activate();
  const api = exports.getAPI(1);
  if (!api) throw new Error(t('Unsupported Git extension API.', 'Git 扩展 API 版本不受支持。'));
  return api;
}

async function getRepository() {
  const api = await getGit();
  if (!api.repositories || api.repositories.length === 0) {
    throw new Error(t('No Git repository is open.', '当前没有打开的 Git 仓库。'));
  }
  let repo = api.repositories.find((item) => item.ui && item.ui.selected);
  if (!repo && vscode.window.activeTextEditor) {
    const activePath = vscode.window.activeTextEditor.document.uri.fsPath;
    repo = api.repositories.find((item) => activePath.startsWith(item.rootUri.fsPath));
  }
  repo = repo || api.repositories[0];
  if (!repo.rootUri) throw new Error(t('Repository root is unavailable.', '仓库根目录不可用。'));
  if (!repo.inputBox) throw new Error(t('The SCM input box is unavailable.', 'SCM 提交信息框不可用。'));
  return { api, repo, root: repo.rootUri.fsPath };
}

function git(root, args) {
  return execFile('git', ['-C', root].concat(args), {
    encoding: 'utf8',
    maxBuffer: 64 * 1024 * 1024,
  });
}

async function hasHead(root) {
  try {
    await git(root, ['rev-parse', '--verify', 'HEAD']);
    return true;
  } catch (_) {
    return false;
  }
}

function parseUntracked(outputText) {
  return String(outputText || '').split('\u0000').filter(Boolean).map((file) => ({
    status: '?',
    path: file,
  }));
}

async function collectChanges(root, config) {
  const scope = ['auto', 'staged', 'all'].includes(config.scope) ? config.scope : 'auto';
  let useStaged = scope === 'staged';
  if (scope === 'auto') {
    const staged = await git(root, ['diff', '--cached', '--name-status', '-z']);
    useStaged = core.parseNameStatus(staged.stdout).length > 0;
  }

  let diffArgs;
  let statusArgs;
  let numstatArgs;
  let addUntracked = false;
  const headExists = await hasHead(root);
  if (useStaged) {
    diffArgs = ['diff', '--cached', '--no-ext-diff', '--unified=3'];
    statusArgs = ['diff', '--cached', '--name-status', '-z'];
    numstatArgs = ['diff', '--cached', '--numstat', '-z'];
  } else if (headExists) {
    diffArgs = ['diff', 'HEAD', '--no-ext-diff', '--unified=3'];
    statusArgs = ['diff', 'HEAD', '--name-status', '-z'];
    numstatArgs = ['diff', 'HEAD', '--numstat', '-z'];
    addUntracked = true;
  } else {
    diffArgs = ['diff', '--cached', '--no-ext-diff', '--unified=3'];
    statusArgs = ['diff', '--cached', '--name-status', '-z'];
    numstatArgs = ['diff', '--cached', '--numstat', '-z'];
    addUntracked = true;
  }

  const [statusResult, numstatResult, diffResult] = await Promise.all([
    git(root, statusArgs),
    git(root, numstatArgs),
    git(root, diffArgs),
  ]);
  let changes = core.mergeStats(
    core.parseNameStatus(statusResult.stdout),
    core.parseNumStat(numstatResult.stdout),
  );

  if (addUntracked) {
    try {
      const untracked = await git(root, ['ls-files', '--others', '--exclude-standard', '-z']);
      const extra = parseUntracked(untracked.stdout);
      const existing = new Set(changes.map((change) => change.path));
      changes = changes.concat(extra.filter((change) => !existing.has(change.path)));
    } catch (error) {
      log('Could not list untracked files: ' + error.message);
    }
  }

  const filtered = core.filterChanges(changes);
  if (filtered.included.length === 0) {
    throw new Error(t(
      'No changes are available. Stage a file or check the commit scope setting.',
      '没有可用变更。请先暂存文件，或检查 commit scope 设置。',
    ));
  }
  const diffText = config.includeDiff
    ? core.allocateDiffBudget(diffResult.stdout, config.maxDiffChars).text
    : '(diff content disabled)';
  return {
    changes: filtered.included,
    omitted: filtered.omitted,
    diffText,
    usedStaged: useStaged,
    fileListText: core.fileListText(filtered.included),
  };
}

async function resolveLanguage(root, config) {
  if (config.language !== 'auto') return config.language;
  let samples = [];
  try {
    const result = await git(root, ['log', '-5', '--pretty=format:%s']);
    samples = String(result.stdout || '').split('\n').filter(Boolean);
  } catch (_) {
    samples = [];
  }
  return core.detectLanguage(samples, 'auto');
}

async function getApiKey(provider) {
  if (!core.providerRequiresApiKey(provider)) return null;
  return context.secrets.get(SECRET_PREFIX + provider);
}

async function setApiKey() {
  const config = getConfig();
  if (!core.providerRequiresApiKey(config.provider)) {
    vscode.window.showInformationMessage(t('This provider does not need an API key.', '该提供商不需要 API Key。'));
    return;
  }
  const key = await vscode.window.showInputBox({
    title: t('Commit Helper: API key', 'Commit Helper：API Key'),
    prompt: t('Stored in VS Code SecretStorage, never in settings.', '只保存在 VS Code SecretStorage，不写入设置。'),
    placeHolder: config.provider,
    password: true,
    ignoreFocusOut: true,
  });
  if (!key) return;
  await context.secrets.store(SECRET_PREFIX + config.provider, key.trim());
  vscode.window.showInformationMessage(t('API key saved for ' + config.provider + '.', '已保存 ' + config.provider + ' 的 API Key。'));
  log('Saved API key for provider ' + config.provider + ' (value not logged).');
}

function providerLabel(provider) {
  if (provider === 'openai-compatible') return 'OpenAI-compatible';
  if (provider === 'anthropic') return 'Anthropic';
  if (provider === 'gemini') return 'Gemini';
  if (provider === 'ollama') return 'Ollama';
  if (provider === 'lmstudio') return 'LM Studio';
  return 'Local only';
}

function trimBaseUrl(baseUrl) {
  return String(baseUrl || '').replace(/\/+$/, '');
}

async function requestJson(url, options, timeoutMs, token) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  const cancellation = token && token.onCancellationRequested(() => controller.abort());
  try {
    const response = await fetch(url, Object.assign({}, options, { signal: controller.signal }));
    const text = await response.text();
    if (!response.ok) {
      throw new Error('HTTP ' + response.status + ': ' + text.slice(0, 240));
    }
    return text;
  } catch (error) {
    if (error && error.name === 'AbortError') {
      const canceled = token && token.isCancellationRequested;
      throw new Error(canceled ? 'Canceled by user' : 'Request timed out');
    }
    throw error;
  } finally {
    clearTimeout(timer);
    if (cancellation) cancellation.dispose();
  }
}

async function callProvider(provider, config, apiKey, prompt, token, maxTokens) {
  const timeoutMs = Math.max(10, Number(config.timeoutSeconds) || 120) * 1000;
  const tokens = Number(maxTokens || config.maxTokens) || 4096;
  if (provider === 'openai-compatible' || provider === 'ollama' || provider === 'lmstudio') {
    const base = trimBaseUrl(core.effectiveBaseUrl(provider, config.baseUrl) || core.DEFAULT_OPENAI_BASE_URL);
    const url = base.endsWith('/chat/completions') ? base : base + '/chat/completions';
    const urlProblem = core.validateBaseUrl(url);
    if (urlProblem) throw new Error(urlProblem);
    const body = {
      model: config.model,
      max_tokens: tokens,
      temperature: Number(config.temperature) || 0.2,
      stream: false,
      messages: [{ role: 'user', content: prompt }],
    };
    const headers = { 'Content-Type': 'application/json' };
    if (apiKey) headers.Authorization = 'Bearer ' + apiKey;
    const text = await requestJson(url, {
      method: 'POST',
      headers,
      body: JSON.stringify(body),
    }, timeoutMs, token);
    const data = JSON.parse(text);
    const choice = data.choices && data.choices[0];
    return String(choice && choice.message && choice.message.content ? choice.message.content : '');
  }

  if (provider === 'anthropic') {
    const base = trimBaseUrl(config.baseUrl || 'https://api.anthropic.com');
    const url = base.endsWith('/messages')
      ? base
      : base.endsWith('/v1') ? base + '/messages' : base + '/v1/messages';
    const urlProblem = core.validateBaseUrl(url);
    if (urlProblem) throw new Error(urlProblem);
    const body = {
      model: config.model,
      max_tokens: tokens,
      temperature: Number(config.temperature) || 0.2,
      messages: [{ role: 'user', content: prompt }],
    };
    const text = await requestJson(url, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'x-api-key': apiKey,
        'anthropic-version': '2023-06-01',
      },
      body: JSON.stringify(body),
    }, timeoutMs, token);
    const data = JSON.parse(text);
    const parts = (data.content || []).map((part) => part && part.text ? part.text : '');
    return parts.join('');
  }

  if (provider === 'gemini') {
    const base = trimBaseUrl(config.baseUrl || 'https://generativelanguage.googleapis.com/v1beta');
    const url = base.endsWith(':generateContent')
      ? base
      : base + '/models/' + encodeURIComponent(config.model) + ':generateContent?key=' + encodeURIComponent(apiKey);
    const urlProblem = core.validateBaseUrl(url);
    if (urlProblem) throw new Error(urlProblem);
    const body = {
      contents: [{ role: 'user', parts: [{ text: prompt }] }],
      generationConfig: { maxOutputTokens: tokens, temperature: Number(config.temperature) || 0.2 },
    };
    const text = await requestJson(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    }, timeoutMs, token);
    const data = JSON.parse(text);
    const candidate = data.candidates && data.candidates[0];
    const parts = candidate && candidate.content && candidate.content.parts ? candidate.content.parts : [];
    return parts.map((part) => part && part.text ? part.text : '').join('');
  }

  throw new Error('Unsupported provider: ' + provider);
}

async function completeWithRetry(provider, config, apiKey, prompt, token, requireItems) {
  const mustHaveItems = requireItems !== false;
  let raw = await callProvider(provider, config, apiKey, prompt, token, config.maxTokens);
  let parsed = core.parseModelResponse(raw);
  if (parsed && (!mustHaveItems || parsed.items.length > 0)) return parsed;

  log('First answer had no usable items; retrying with a compact instruction.');
  const compact = prompt + '\n\nReturn STRICTLY valid JSON only. ' +
    'The items array must contain at least 1 item (at most 8); each item text at most 60 characters. ' +
    'If there is a subject but no item, put the concrete change in one item instead of returning [].\n';
  raw = await callProvider(provider, config, apiKey, compact, token,
    Math.min(8192, Math.max(1024, Number(config.maxTokens) * 2)));
  parsed = core.parseModelResponse(raw);
  if (parsed && (!mustHaveItems || parsed.items.length > 0)) return parsed;
  throw new Error(t('The model returned no usable items.', '模型没有返回可用条目。'));
}

async function confirmSend(provider, changes, diffLength) {
  const detail = changes.length + t(' files, diff payload ', ' 个文件，diff 载荷 ') +
    Number(diffLength || 0).toLocaleString() + t(' characters.', ' 个字符。');
  const choice = await vscode.window.showWarningMessage(
    t('Send these changes to ' + providerLabel(provider) + '?',
      '要将这些更改发送给 ' + providerLabel(provider) + ' 吗？'),
    { modal: true, detail: detail },
    t('Send', '发送'),
  );
  return choice === t('Send', '发送');
}

/* ------------------------------------------------------------------ */
/* Commit message validation (commitlint-compatible, static config)   */
/* ------------------------------------------------------------------ */

const reportedLintWarnings = new Set();

function reportLintWarnings(warnings) {
  for (const warning of warnings || []) {
    if (reportedLintWarnings.has(warning)) continue;
    reportedLintWarnings.add(warning);
    log('commitlint: ' + warning);
    vscode.window.showWarningMessage('Commit Helper: ' + warning);
  }
}

function lintText(root, text, config) {
  let loaded;
  try {
    loaded = commitlint.loadCommitlintConfig(root, { types: config.commitTypes });
  } catch (error) {
    loaded = {
      source: null,
      rules: commitlint.fallbackRules(config.commitTypes),
      warnings: ['Could not read commitlint config: ' + error.message],
      fallback: true,
    };
  }
  reportLintWarnings(loaded.warnings);
  const result = commitlint.lint(text, loaded.rules);
  return {
    issues: result.issues,
    errors: result.errors,
    warnings: result.warnings,
    source: loaded.source,
    fallback: loaded.fallback,
  };
}

function formatLintIssues(issues) {
  return (issues || []).map((issue) => (issue.level === 2 ? 'error' : 'warning') +
    ' [' + issue.rule + '] ' + issue.message).join('\n');
}

/**
 * Gate before writing a generated/composed message: validate, show issues and
 * let the user auto-fix mechanical problems. Errors block the write only when
 * commitHelper.blockWriteOnError is enabled (default: warning only).
 */
async function gateMessage(root, config, text) {
  let current = text;
  for (let round = 0; round < 4; round += 1) {
    const result = lintText(root, current, config);
    if (result.issues.length === 0) return current;
    const blocking = Boolean(config.blockWriteOnError) && result.errors.length > 0;
    const fixed = commitlint.autoFix(current);
    const canFix = fixed !== current;
    const actions = [];
    if (canFix) actions.push(t('Auto-fix', '自动修复'));
    if (!blocking) actions.push(t('Write anyway', '仍然写入'));
    actions.push(t('Cancel', '取消'));
    const detail = formatLintIssues(result.issues) +
      (blocking ? '\n\n' + t('Blocked by the "Block write when errors" setting.',
        '已被“有错误时阻止写入”设置阻止。') : '');
    const choice = await vscode.window.showWarningMessage(
      t('Commit message validation found ' + result.issues.length + ' issue(s).',
        '提交消息校验发现 ' + result.issues.length + ' 个问题。'),
      { modal: true, detail },
      ...actions,
    );
    if (choice === t('Auto-fix', '自动修复')) { current = fixed; continue; }
    if (choice === t('Write anyway', '仍然写入')) return current;
    return null;
  }
  return null;
}

let validationTimer = null;
let lastValidation = null;
const watchedInputBoxes = new WeakSet();

function setupLiveValidation() {
  getGit().then((api) => {
    for (const repo of api.repositories || []) trackRepository(repo);
    if (typeof api.onDidOpenRepository === 'function') {
      context.subscriptions.push(api.onDidOpenRepository((repo) => trackRepository(repo)));
    }
  }).catch((error) => log('Live commit message validation unavailable: ' + error.message));
}

function trackRepository(repo) {
  const box = repo && repo.inputBox;
  if (!box || typeof box.onDidChange !== 'function' || watchedInputBoxes.has(box)) return;
  watchedInputBoxes.add(box);
  context.subscriptions.push(box.onDidChange(() => scheduleLiveValidation(repo)));
  if (box.value) scheduleLiveValidation(repo);
}

function scheduleLiveValidation(repo) {
  if (validationTimer) clearTimeout(validationTimer);
  validationTimer = setTimeout(() => {
    validationTimer = null;
    validateCommitBox(repo).catch((error) => log('Commit message validation failed: ' + error.message));
  }, 250);
}

async function validateCommitBox(repo) {
  const text = String((repo.inputBox && repo.inputBox.value) || '');
  if (!text.trim()) {
    lastValidation = null;
    if (validationBar) validationBar.hide();
    return;
  }
  const root = repo.rootUri ? repo.rootUri.fsPath : '';
  const config = getConfig();
  const result = lintText(root, text, config);
  lastValidation = { repo, text, issues: result.issues };
  if (!validationBar) return;
  if (result.issues.length === 0) {
    validationBar.text = '$(check) ' + t('Commit message OK', '提交消息通过校验');
  } else {
    validationBar.text = '$(warning) ' + t('Commit message: ' + result.issues.length + ' issue(s)',
      '提交消息：' + result.issues.length + ' 个问题');
  }
  validationBar.tooltip = result.issues.length ? formatLintIssues(result.issues) : '';
  validationBar.show();
}

async function showValidationProblems() {
  if (!lastValidation) {
    vscode.window.showInformationMessage(t('The commit message box is empty or has not been validated yet.',
      '提交信息框为空，或尚未校验。'));
    return;
  }
  const { repo, text, issues } = lastValidation;
  if (!issues.length) {
    vscode.window.showInformationMessage(t('The commit message passes validation.', '提交消息通过校验。'));
    return;
  }
  const fixed = commitlint.autoFix(text);
  const items = issues.map((issue) => ({
    label: (issue.level === 2 ? '$(error) ' : '$(warning) ') + issue.message,
    description: issue.rule,
  }));
  if (fixed !== text) {
    items.push({ label: '$(wand) ' + t('Auto-fix mechanical issues', '自动修复机械性问题'), description: '__fix__' });
  }
  const pick = await vscode.window.showQuickPick(items, {
    title: t('Commit Helper: commit message validation', 'Commit Helper：提交消息校验'),
    placeHolder: t('Pick an issue...', '选择问题…'),
  });
  if (pick && pick.description === '__fix__' && repo.inputBox) {
    repo.inputBox.value = fixed;
  }
}

async function writeToInputBox(repo, text) {
  const inputBox = repo.inputBox;
  if (!inputBox) throw new Error(t('The SCM input box is unavailable.', 'SCM 提交信息框不可用。'));
  const previous = String(inputBox.value || '');
  let next = text;
  if (previous.trim()) {
    const choice = await vscode.window.showWarningMessage(
      t('The commit message already has content.', '提交信息框已有内容。'),
      { modal: true, detail: t('Replace it with the generated message, or append?', '替换为生成内容，还是追加？') },
      t('Replace', '替换'),
      t('Append', '追加'),
    );
    if (choice === t('Append', '追加')) next = previous.trimEnd() + '\n\n' + text;
    else if (choice !== t('Replace', '替换')) return null;
  }
  inputBox.value = next;
  return { previous, written: next };
}

async function afterWrite(repo, result, fallbackError) {
  if (!result) return;
  const buttons = [t('Undo', '撤销'), t('Show Log', '查看日志')];
  const notice = fallbackError
    ? t('LLM failed; inserted the local grouping instead: ' + fallbackError.message,
      '模型调用失败，已改用本地分组：' + fallbackError.message)
    : t('Commit message inserted.', '提交信息已写入。');
  const action = fallbackError
    ? await vscode.window.showWarningMessage(notice, t('Retry', '重试'), ...buttons)
    : await vscode.window.showInformationMessage(notice, ...buttons);
  if (action === t('Undo', '撤销')) {
    if (repo.inputBox && repo.inputBox.value === result.written) repo.inputBox.value = result.previous;
  } else if (action === t('Retry', '重试')) {
    await runGenerate(false);
  } else if (action === t('Show Log', '查看日志')) {
    output.show();
  }
}

async function runGenerate(withContext) {
  let generation;
  try {
    generation = await getRepository();
  } catch (error) {
    vscode.window.showErrorMessage(error.message);
    return;
  }
  const { repo, root } = generation;
  const config = getConfig();
  const provider = config.provider;
  let extraContext = '';
  if (withContext) {
    const issue = await vscode.window.showInputBox({
      title: t('Commit Helper: issue / PR', 'Commit Helper：关联 Issue / PR'),
      prompt: t('Optional issue or pull request link/number.', '可选的 issue 或 PR 链接/编号。'),
      value: core.findIssue(repo.state && repo.state.HEAD ? repo.state.HEAD.name : '') || '',
      ignoreFocusOut: true,
    });
    if (issue === undefined) return;
    const note = await vscode.window.showInputBox({
      title: t('Commit Helper: extra context', 'Commit Helper：补充说明'),
      prompt: t('Optional notes, constraints or Skip CI.', '可选的说明、约束或 Skip CI。'),
      ignoreFocusOut: true,
    });
    if (note === undefined) return;
    extraContext = [issue ? 'Issue/PR: ' + issue : '', note ? 'Note: ' + note : ''].filter(Boolean).join('\n');
  }

  statusBar.text = '$(sync~spin) Commit Helper';
  try {
    const result = await vscode.window.withProgress({
      location: vscode.ProgressLocation.Notification,
      title: t('Commit Helper: generating...', 'Commit Helper：生成中...'),
      cancellable: true,
    }, async (progress, token) => {
      const collected = await collectChanges(root, config);
      const language = await resolveLanguage(root, config);
      const languageLabel = core.languageName(language);
      let apiKey = null;
      let canUseModel = provider !== 'local';

      if (provider !== 'local' && core.providerRequiresApiKey(provider)) {
        apiKey = await getApiKey(provider);
        if (!apiKey) {
          const choice = await vscode.window.showWarningMessage(
            t('No API key for ' + providerLabel(provider) + '.', providerLabel(provider) + ' 还没有 API Key。'),
            t('Set API Key', '设置 API Key'),
            t('Use Local Only', '仅本地生成'),
          );
          if (choice === t('Set API Key', '设置 API Key')) {
            await setApiKey();
            return { canceled: true };
          }
          if (choice !== t('Use Local Only', '仅本地生成')) return { canceled: true };
          canUseModel = false;
        }
      }
      if (canUseModel && config.confirmBeforeSending) {
        const ok = await confirmSend(provider, collected.changes, collected.diffText.length);
        if (!ok) return { canceled: true };
      }

      let modelMessage = null;
      let fallbackError = null;
      if (canUseModel) {
        progress.report({ message: t('Asking ' + providerLabel(provider) + '...', '正在请求 ' + providerLabel(provider) + '...') });
        const prompt = core.buildPrompt({
          promptTemplate: config.promptTemplate,
          language: languageLabel,
          formatTemplate: config.formatTemplate,
          diffText: collected.diffText,
          fileListText: collected.fileListText,
          types: config.commitTypes,
          extraContext: extraContext,
          promptSuffix: config.promptSuffix,
        });
        try {
          modelMessage = await completeWithRetry(provider, config, apiKey, prompt, token);
        } catch (error) {
          if (token.isCancellationRequested) throw error;
          log('Provider failed: ' + error.message);
          fallbackError = error;
        }
      }
      if (token.isCancellationRequested) throw new Error('Canceled by user');

      const message = modelMessage || core.localMessage(collected.changes, language);
      const rendered = core.renderMessage(message, {
        formatTemplate: config.formatTemplate,
        itemLine: config.itemLine,
      });
      if (!rendered.trim()) throw new Error(t('Generated message is empty.', '生成结果为空。'));
      const gated = await gateMessage(root, config, rendered);
      if (gated === null) return { canceled: true };
      return {
        rendered: gated,
        message,
        changes: collected.changes,
        diffLength: collected.diffText.length,
        fallbackError,
      };
    });

    if (result.canceled) return;
    const writeResult = await writeToInputBox(repo, result.rendered);
    if (!writeResult) return;
    log('Generated ' + result.changes.length + ' files, ' + result.diffLength +
      ' chars, provider=' + provider + ', model=' + config.model +
      ', fallback=' + Boolean(result.fallbackError));
    await afterWrite(repo, writeResult, result.fallbackError);
  } catch (error) {
    const message = error && error.message ? error.message : String(error);
    if (/Canceled by user|aborted/i.test(message) || (error && error.name === 'AbortError')) {
      vscode.window.showInformationMessage(t('Generation canceled.', '生成已取消。'));
      return;
    }
    log('Generation failed: ' + message);
    vscode.window.showErrorMessage(
      t('Commit Helper failed: ' + message, 'Commit Helper 失败：' + message),
      t('Show Log', '查看日志'),
    ).then((action) => {
      if (action === t('Show Log', '查看日志')) output.show();
    });
  } finally {
    statusBar.text = '$(git-commit) Commit Helper';
  }
}

async function formatMessage() {
  let generation;
  try {
    generation = await getRepository();
  } catch (error) {
    vscode.window.showErrorMessage(error.message);
    return;
  }
  const { repo } = generation;
  const current = String((repo.inputBox && repo.inputBox.value) || '').trim();
  if (!current) {
    vscode.window.showWarningMessage(t('Write a commit message first.', '请先在提交信息框写一条消息。'));
    return;
  }
  const config = getConfig();
  if (config.provider === 'local') {
    vscode.window.showWarningMessage(t('Formatting needs an LLM provider.', '格式化需要 LLM 提供商。'));
    return;
  }
  const needsKey = core.providerRequiresApiKey(config.provider);
  const apiKey = needsKey ? await getApiKey(config.provider) : null;
  if (needsKey && !apiKey) {
    const choice = await vscode.window.showWarningMessage(
      t('No API key for ' + providerLabel(config.provider) + '.', providerLabel(config.provider) + ' 还没有 API Key。'),
      t('Set API Key', '设置 API Key'),
    );
    if (choice === t('Set API Key', '设置 API Key')) await setApiKey();
    return;
  }
  if (config.confirmBeforeSending) {
    const choice = await vscode.window.showWarningMessage(
      t('Send the current commit message to ' + providerLabel(config.provider) + '?',
        '要将当前提交消息发送给 ' + providerLabel(config.provider) + ' 吗？'),
      { modal: true }, t('Send', '发送'));
    if (choice !== t('Send', '发送')) return;
  }
  try {
    const rendered = await vscode.window.withProgress({
      location: vscode.ProgressLocation.Notification,
      title: t('Commit Helper: formatting...', 'Commit Helper：格式化中...'),
      cancellable: true,
    }, async (progress, token) => {
      const language = await resolveLanguage(generation.root, config);
      const prompt = core.buildFormatPrompt({
        currentMessage: current,
        language: core.languageName(language),
        formatTemplate: config.formatTemplate,
        types: config.commitTypes,
        promptSuffix: config.promptSuffix,
      });
      const message = await completeWithRetry(config.provider, config, apiKey, prompt, token, false);
      return {
        message,
        rendered: core.renderMessage(message, {
          formatTemplate: config.formatTemplate,
          itemLine: config.itemLine,
        }),
      };
    });
    const gated = await gateMessage(generation.root, config, rendered.rendered);
    if (gated === null) return;
    const writeResult = await writeToInputBox(repo, gated);
    if (!writeResult) return;
    await afterWrite(repo, writeResult, null);
  } catch (error) {
    const message = error && error.message ? error.message : String(error);
    if (/Canceled by user|aborted/i.test(message)) {
      vscode.window.showInformationMessage(t('Formatting canceled.', '格式化已取消。'));
      return;
    }
    log('Format failed: ' + message);
    vscode.window.showErrorMessage(t('Commit Helper failed: ' + message, 'Commit Helper 失败：' + message));
  }
}


function listLines(output) {
  return String(output || '').split(/\r?\n/).map((x) => x.trim()).filter(Boolean);
}

async function gitFlow(root, args) {
  try {
    return await git(root, args);
  } catch (error) {
    const detail = String((error && (error.stderr || error.message)) || error).trim();
    throw new Error('git ' + args.join(' ') + ': ' + detail);
  }
}

function pickReleaseSteps() {
  return new Promise((resolve) => {
    const quickPick = vscode.window.createQuickPick();
    quickPick.title = t('Commit Helper: choose steps', 'Commit Helper：选择执行步骤');
    quickPick.canSelectMany = true;
    const items = [
      { label: 'commit', description: t('Commit the selected changes', '提交当前勾选变更'), picked: true },
      { label: 'push', description: t('Push the branch and set upstream', '推送分支并设置 upstream'), picked: false },
      { label: 'tag', description: t('Create and push an annotated tag', '创建并推送 annotated tag'), picked: false },
    ];
    quickPick.items = items;
    quickPick.selectedItems = items.filter((item) => item.picked);
    let settled = false;
    quickPick.onDidAccept(() => {
      if (settled) return;
      settled = true;
      const chosen = quickPick.selectedItems.map((item) => item.label);
      quickPick.hide();
      resolve(chosen);
    });
    quickPick.onDidHide(() => {
      if (settled) return;
      settled = true;
      resolve([]);
    });
    quickPick.show();
  });
}

async function runReleaseFlow() {
  let generation;
  try {
    generation = await getRepository();
  } catch (error) {
    vscode.window.showErrorMessage(error.message);
    return;
  }
  const { repo, root } = generation;
  const config = getConfig();
  if (config.provider === 'local') {
    vscode.window.showWarningMessage(t('The LLM flow needs a configured provider.', '一键 LLM 流程需要配置 Provider。'));
    return;
  }
  let message = String((repo.inputBox && repo.inputBox.value) || '').trim();
  if (!message) {
    await runGenerate(false);
    message = String((repo.inputBox && repo.inputBox.value) || '').trim();
    if (!message) return;
  }
  const collectConfig = Object.assign({}, config, { scope: config.stagedOnly ? 'staged' : config.scope });
  let collected;
  try {
    collected = await collectChanges(root, collectConfig);
  } catch (error) {
    vscode.window.showErrorMessage(error.message);
    return;
  }
  const needsKey = core.providerRequiresApiKey(config.provider);
  const apiKey = needsKey ? await getApiKey(config.provider) : null;
  if (needsKey && !apiKey) {
    vscode.window.showWarningMessage(t('Set an API key first.', '请先设置 API Key。'));
    return;
  }
  let branches = [];
  let tags = [];
  try {
    branches = listLines((await git(root, ['branch', '--format=%(refname:short)'])).stdout);
    tags = listLines((await git(root, ['tag', '--sort=-creatordate'])).stdout).slice(0, 120);
  } catch (error) {
    vscode.window.showErrorMessage(error.message);
    return;
  }

  let branchSuggestion = '';
  let tagSuggestion = null;
  try {
    await vscode.window.withProgress({
      location: vscode.ProgressLocation.Notification,
      title: t('Commit Helper: suggesting branch and tag...', 'Commit Helper：正在生成分支和 tag 建议...'),
      cancellable: true,
    }, async (progress, token) => {
      const branchPrompt = core.buildReleaseBranchPrompt(message, collected.diffText, config.branchExamples || [], branches);
      const rawBranch = await callProvider(config.provider, config, apiKey, branchPrompt, token, config.maxTokens);
      branchSuggestion = core.parseReleaseBranch(rawBranch);
      const rawTag = await callProvider(config.provider, config, apiKey,
        core.buildReleaseTagPrompt(message, collected.diffText, branchSuggestion, config.tagRules || '', tags), token, config.maxTokens);
      tagSuggestion = core.parseReleaseTag(rawTag);
    });
  } catch (error) {
    vscode.window.showWarningMessage(t('LLM suggestion failed; enter the branch/tag manually: ' + error.message,
      'LLM 建议失败，将允许手动填写分支/tag：' + error.message));
  }

  const branchName = await vscode.window.showInputBox({
    title: t('Commit Helper: branch name', 'Commit Helper：分支名'),
    prompt: t('A new branch is created from the current HEAD and checked out.', '将从当前 HEAD 新建并切换到该分支。'),
    value: branchSuggestion,
    ignoreFocusOut: true,
    validateInput: (value) => {
      if (!core.validReleaseRef(value, true)) return t('Invalid branch name.', '分支名不合法。');
      if (branches.includes(value.trim())) return t('Branch already exists.', '分支已存在。');
      return null;
    },
  });
  if (branchName === undefined) return;

  const steps = await pickReleaseSteps();
  if (!steps.length) return;
  const commit = steps.includes('commit');
  const push = steps.includes('push');
  const tag = steps.includes('tag');
  let tagName = '';
  let tagMessage = '';
  let mergeTarget = '';
  if (tag) {
    tagName = await vscode.window.showInputBox({
      title: t('Commit Helper: tag name', 'Commit Helper：tag 名'),
      value: tagSuggestion && tagSuggestion.tagName ? tagSuggestion.tagName : '',
      ignoreFocusOut: true,
      validateInput: (value) => {
        if (!core.validReleaseRef(value, false)) return t('Invalid tag name.', 'tag 名不合法。');
        if (tags.includes(value.trim())) return t('Tag already exists.', 'tag 已存在。');
        return null;
      },
    });
    if (tagName === undefined) return;
    tagMessage = await vscode.window.showInputBox({
      title: t('Commit Helper: tag message', 'Commit Helper：tag message'),
      value: tagSuggestion && tagSuggestion.tagMessage ? tagSuggestion.tagMessage : '',
      prompt: t('Annotated tag message (single line).', 'annotated tag 说明（单行）。'),
      ignoreFocusOut: true,
    });
    if (tagMessage === undefined) return;
    if (!tagMessage.trim()) {
      vscode.window.showWarningMessage(t('Annotated tag message is required.', '必须填写 annotated tag message。'));
      return;
    }
    if (push) {
      const choice = await vscode.window.showQuickPick(
        [t('(do not merge)', '（不合并）')].concat(branches),
        { placeHolder: t('Merge to target branch before tagging (optional)', '打 tag 前合并到目标分支（可选）') },
      );
      if (choice === undefined) return;
      mergeTarget = choice === t('(do not merge)', '（不合并）') ? '' : choice;
    }
  }

  if (push || tag) {
    const remotes = listLines((await git(root, ['remote'])).stdout);
    if (!remotes.length) {
      vscode.window.showErrorMessage(t('No Git remote is configured.', '没有配置 Git remote。'));
      return;
    }
  }
  const summary = [t('Create branch: ', '新建分支：') + branchName.trim(), commit ? 'commit' : '', push ? 'push' : '',
    tag ? 'tag ' + tagName.trim() + (mergeTarget ? ' (merge to ' + mergeTarget + ')' : '') : ''].filter(Boolean).join(' | ');
  const confirm = await vscode.window.showWarningMessage(t('Execute: ', '执行：') + summary, { modal: true },
    t('Execute', '执行'));
  if (confirm !== t('Execute', '执行')) return;

  try {
    await vscode.window.withProgress({
      location: vscode.ProgressLocation.Notification,
      title: t('Commit Helper: executing...', 'Commit Helper：执行中...'),
      cancellable: false,
    }, async () => {
      await gitFlow(root, ['checkout', '-b', branchName.trim()]);
      if (commit) {
        if (collected.usedStaged) {
          await gitFlow(root, ['commit', '-m', message]);
        } else {
          const paths = (collected.changes || []).map((change) => change.path);
          if (!paths.length) throw new Error('No paths to commit.');
          await gitFlow(root, ['add', '-A', '--'].concat(paths));
          await gitFlow(root, ['commit', '-m', message, '--'].concat(paths));
        }
      }
      const remotes = listLines((await git(root, ['remote'])).stdout);
      const remote = remotes.includes('origin') ? 'origin' : remotes[0];
      if (push) await gitFlow(root, ['push', '-u', remote, branchName.trim()]);
      if (tag) {
        if (mergeTarget) {
          await gitFlow(root, ['checkout', mergeTarget]);
          try {
            await gitFlow(root, ['merge', '--no-ff', branchName.trim()]);
          } catch (error) {
            try { await git(root, ['merge', '--abort']); } catch (_) { /* ignore */ }
            throw new Error('Merge failed (merge aborted): ' + error.message);
          }
          await gitFlow(root, ['push', '-u', remote, mergeTarget]);
        }
        await gitFlow(root, ['tag', '-a', tagName.trim(), '-m', tagMessage.trim()]);
        await gitFlow(root, ['push', remote, 'refs/tags/' + tagName.trim()]);
      }
      vscode.window.showInformationMessage(t('Commit Helper: release flow completed.', 'Commit Helper：发布流程完成。'));
    });
  } catch (error) {
    log('Release flow failed: ' + error.message);
    vscode.window.showErrorMessage(t('Release flow stopped: ' + error.message, '发布流程已停止：' + error.message));
  }
}

function modelListRequest(provider, config, apiKey) {
  if (provider === 'openai-compatible' || provider === 'ollama' || provider === 'lmstudio') {
    const fallbackBase = provider === 'ollama' ? core.LOCAL_PROVIDER_URLS.ollama
      : provider === 'lmstudio' ? core.LOCAL_PROVIDER_URLS.lmstudio : core.DEFAULT_OPENAI_BASE_URL;
    const base = trimBaseUrl(core.effectiveBaseUrl(provider, config.baseUrl) || fallbackBase);
    const url = base.endsWith('/models') ? base : base + '/models';
    const headers = {};
    if (apiKey) headers.Authorization = 'Bearer ' + apiKey;
    return { url, options: { method: 'GET', headers } };
  }
  if (provider === 'anthropic') {
    const base = trimBaseUrl(config.baseUrl || 'https://api.anthropic.com');
    const url = base.endsWith('/v1') ? base + '/models' : base + '/v1/models';
    return {
      url,
      options: { method: 'GET', headers: { 'x-api-key': apiKey || '', 'anthropic-version': '2023-06-01' } },
    };
  }
  if (provider === 'gemini') {
    const base = trimBaseUrl(config.baseUrl || 'https://generativelanguage.googleapis.com/v1beta');
    return { url: base + '/models?key=' + encodeURIComponent(apiKey || ''), options: { method: 'GET' } };
  }
  return null;
}

async function discoverModels(provider, config, apiKey, token) {
  const request = modelListRequest(provider, config, apiKey);
  if (!request) return [];
  const urlProblem = core.validateBaseUrl(request.url);
  if (urlProblem) throw new Error(urlProblem);
  const timeoutMs = Math.max(10, Number(config.timeoutSeconds) || 120) * 1000;
  const text = await requestJson(request.url, request.options, timeoutMs, token);
  return core.parseModelList(text);
}

async function recentSubjects(root, count) {
  try {
    const result = await git(root, ['log', '-' + String(count), '--pretty=format:%s']);
    return String(result.stdout || '').split('\n').map((line) => line.trim()).filter(Boolean);
  } catch (_) {
    return [];
  }
}

async function pickScope(enumValues, candidates, requireScope) {
  const NO_SCOPE = '$(circle-slash) ' + t('(no scope)', '（无 scope）');
  const CUSTOM = '$(edit) ' + t('Custom scope...', '自定义 scope...');
  if (enumValues && enumValues.length) {
    const items = enumValues.map((value) => ({ label: value }));
    if (!requireScope) items.push({ label: NO_SCOPE });
    const picked = await vscode.window.showQuickPick(items, {
      title: t('Compose commit message: scope', 'Compose 提交消息：scope'),
      placeHolder: t('scope-enum from the commitlint config', '来自 commitlint 配置的 scope-enum'),
    });
    if (!picked) return undefined;
    return picked.label === NO_SCOPE ? '' : picked.label;
  }
  const items = [];
  if (!requireScope) items.push({ label: NO_SCOPE });
  for (const value of candidates) items.push({ label: value });
  items.push({ label: CUSTOM });
  const picked = await vscode.window.showQuickPick(items, {
    title: t('Compose commit message: scope', 'Compose 提交消息：scope'),
    placeHolder: t('Pick a scope or enter a custom one (optional).', '选择一个 scope，或自定义输入（可选）。'),
  });
  if (!picked) return undefined;
  if (picked.label === NO_SCOPE) return '';
  if (picked.label !== CUSTOM) return picked.label;
  const custom = await vscode.window.showInputBox({
    title: t('Compose commit message: custom scope', 'Compose 提交消息：自定义 scope'),
    prompt: t('Free text scope.', '自由输入 scope。'),
    ignoreFocusOut: true,
    validateInput: (value) => (String(value || '').trim() ? null : t('Scope is empty.', 'scope 为空。')),
  });
  return custom === undefined ? undefined : custom.trim();
}

async function runCompose() {
  let generation;
  try {
    generation = await getRepository();
  } catch (error) {
    vscode.window.showErrorMessage(error.message);
    return;
  }
  const { repo, root } = generation;
  const config = getConfig();

  let changes = [];
  try {
    changes = (await collectChanges(root, config)).changes;
  } catch (error) {
    log('Compose: no changes available (' + error.message + ')');
  }
  const subjects = await recentSubjects(root, 100);
  const loaded = commitlint.loadCommitlintConfig(root, { types: config.commitTypes });
  reportLintWarnings(loaded.warnings);

  const typeEnum = commitlint.allowedEnum(loaded.rules, 'type-enum');
  const typeChoices = typeEnum && typeEnum.length ? typeEnum : config.commitTypes;
  if (!typeChoices || !typeChoices.length) {
    vscode.window.showWarningMessage(t('No commit types are configured.', '没有配置提交类型。'));
    return;
  }
  const typePick = await vscode.window.showQuickPick(typeChoices.map((value) => ({ label: value })), {
    title: t('Compose commit message: type', 'Compose 提交消息：type'),
    placeHolder: t('Choose the commit type', '选择提交类型'),
  });
  if (!typePick) return;
  const type = typePick.label;

  const scopeEnum = commitlint.allowedEnum(loaded.rules, 'scope-enum');
  const scopeRule = loaded.rules['scope-empty'];
  const requireScope = Boolean(scopeRule && Number(scopeRule[0]) !== 0 && String(scopeRule[1]) === 'never');
  const scope = await pickScope(scopeEnum, core.scopeCandidates(changes, subjects), requireScope);
  if (scope === undefined) return;

  const subject = await vscode.window.showInputBox({
    title: t('Compose commit message: subject', 'Compose 提交消息：subject'),
    prompt: t('Short summary. No trailing period.', '简短描述，结尾不要加句号。'),
    ignoreFocusOut: true,
    validateInput: (value) => {
      const trimmed = String(value || '').trim();
      if (!trimmed) return t('Subject is required.', '主题必填。');
      const header = type + (scope ? '(' + scope + ')' : '') + ': ' + trimmed;
      const partial = commitlint.lint(header, loaded.rules).issues
        .filter((issue) => !/^(body|footer)-/.test(issue.rule));
      if (!partial.length) return null;
      const message = formatLintIssues(partial);
      const severity = vscode.InputBoxValidationSeverity;
      return severity ? { message, severity: severity.Warning } : message;
    },
  });
  if (subject === undefined) return;

  const bodyInput = await vscode.window.showInputBox({
    title: t('Compose commit message: body (optional)', 'Compose 提交消息：body（可选）'),
    prompt: t('Optional body. Use \\n for line breaks.', '可选的 body，使用 \\n 表示换行。'),
    ignoreFocusOut: true,
  });
  if (bodyInput === undefined) return;
  const body = bodyInput.trim() ? bodyInput.replace(/\\n/g, '\n').trim() : '';

  const breakingPick = await vscode.window.showQuickPick([
    { label: t('No', '否'), description: t('Not a breaking change', '非破坏性变更') },
    { label: t('Yes', '是'), description: t('Add ! and a BREAKING CHANGE footer', '在标题加 ! 并添加 BREAKING CHANGE footer') },
  ], { title: t('Compose commit message: breaking change', 'Compose 提交消息：破坏性变更') });
  if (!breakingPick) return;
  const breaking = breakingPick.label === t('Yes', '是');
  let breakingDescription = '';
  if (breaking) {
    const description = await vscode.window.showInputBox({
      title: t('Compose commit message: breaking change description', 'Compose 提交消息：破坏性变更说明'),
      prompt: t('Describe the breaking change.', '描述破坏性变更。'),
      ignoreFocusOut: true,
    });
    if (description === undefined) return;
    breakingDescription = description.trim();
    if (!breakingDescription) {
      vscode.window.showWarningMessage(t(
        'The breaking change description is empty; add one for the BREAKING CHANGE footer.',
        '破坏性变更说明为空，请为 BREAKING CHANGE footer 补充说明。'));
    }
  }

  const branchName = repo.state && repo.state.HEAD ? repo.state.HEAD.name || '' : '';
  const issuePrefill = core.extractIssueKey(branchName, subjects) || '';
  const issueInput = await vscode.window.showInputBox({
    title: t('Compose commit message: issue (optional)', 'Compose 提交消息：issue（可选）'),
    prompt: t('PROJ-123 or #123. Leave empty to skip.', 'PROJ-123 或 #123，留空跳过。'),
    value: issuePrefill,
    ignoreFocusOut: true,
    validateInput: (value) => {
      const trimmed = String(value || '').trim();
      if (!trimmed) return null;
      return core.isIssueReference(trimmed) ? null : t('Use PROJ-123 or #123.', '请使用 PROJ-123 或 #123 格式。');
    },
  });
  if (issueInput === undefined) return;
  const issue = issueInput.trim() ? core.normalizeIssueReference(issueInput) : '';

  const composed = core.composeCommitMessage({
    type, scope, subject: subject.trim(), body, breaking, breakingDescription, issue,
  });
  const gated = await gateMessage(root, config, composed);
  if (gated === null) return;

  const confirm = await vscode.window.showWarningMessage(
    t('Write this commit message to the SCM input box?', '要把这条提交消息写入 SCM 提交框吗？'),
    { modal: true, detail: gated },
    t('Write', '写入'),
  );
  if (confirm !== t('Write', '写入')) return;

  const writeResult = await writeToInputBox(repo, gated);
  if (!writeResult) return;
  log('Composed a commit message (' + gated.length + ' chars) from ' + changes.length + ' changed file(s).');
  await afterWrite(repo, writeResult, null);
}

async function testConnection() {
  const config = getConfig();
  if (config.provider === 'local') {
    vscode.window.showInformationMessage(t('Local only mode is ready.', '本地模式可用。'));
    return;
  }
  const needsKey = core.providerRequiresApiKey(config.provider);
  const apiKey = needsKey ? await getApiKey(config.provider) : null;
  if (needsKey && !apiKey) {
    const choice = await vscode.window.showWarningMessage(
      t('Set an API key first.', '请先设置 API Key。'), t('Set API Key', '设置 API Key'));
    if (choice === t('Set API Key', '设置 API Key')) await setApiKey();
    return;
  }
  try {
    await vscode.window.withProgress({
      location: vscode.ProgressLocation.Notification,
      title: t('Commit Helper: testing connection...', 'Commit Helper：测试连接...'),
      cancellable: false,
    }, async () => {
      const started = Date.now();
      let models = [];
      try {
        models = await discoverModels(config.provider, config, apiKey, undefined);
      } catch (error) {
        log('Model discovery via /models failed: ' + error.message);
      }
      if (models.length) {
        log('Connection OK: /models returned ' + models.length + ' model(s).');
        const choice = await vscode.window.showInformationMessage(t(
          'Connection OK (' + (Date.now() - started) + ' ms). ' + models.length + ' model(s) found via /models.',
          '连接成功（' + (Date.now() - started) + ' ms）。/models 返回了 ' + models.length + ' 个模型。'),
          t('Choose model', '选择模型'));
        if (choice === t('Choose model', '选择模型')) {
          const picked = await vscode.window.showQuickPick(models, {
            title: t('Commit Helper: choose a model', 'Commit Helper：选择模型'),
            placeHolder: t('The model setting stays editable.', '模型仍可在设置中手动修改。'),
          });
          if (picked) {
            await vscode.workspace.getConfiguration('commitHelper').update('model', picked, true);
            vscode.window.showInformationMessage(t('Model set to ' + picked + '.', '模型已设为 ' + picked + '。'));
          }
        }
        return;
      }
      const text = await callProvider(config.provider, config, apiKey,
        'Reply with the single word OK.', undefined, 16);
      if (!text || !text.trim()) throw new Error(t('Empty response.', '响应为空。'));
      vscode.window.showInformationMessage(t(
        'Connection OK (' + (Date.now() - started) + ' ms).',
        '连接成功（' + (Date.now() - started) + ' ms）。'));
    });
  } catch (error) {
    vscode.window.showErrorMessage(t('Connection failed: ' + error.message, '连接失败：' + error.message));
  }
}

module.exports = { activate, deactivate, __test: { gateMessage, lintText } };
