'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const Module = require('module');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const cp = require('node:child_process');

function makeVscodeStub() {
  const commands = new Map();
  const output = {
    appendLine() {},
    show() {},
    dispose() {},
  };
  const statusBars = [];
  const makeStatusBar = () => {
    const item = {
      visible: false, text: '', tooltip: '', command: '', name: '',
      show() { this.visible = true; }, hide() { this.visible = false; }, dispose() {},
    };
    statusBars.push(item);
    return item;
  };
  const vscode = {
    env: { language: 'zh-cn' },
    StatusBarAlignment: { Left: 1 },
    ProgressLocation: { Notification: 15 },
    window: {
      createOutputChannel: () => output,
      createStatusBarItem: () => makeStatusBar(),
      showInformationMessage: async () => undefined,
      showWarningMessage: async () => undefined,
      showErrorMessage: async () => undefined,
      showInputBox: async () => undefined,
      withProgress: async (_options, task) => task({ report() {} }, { isCancellationRequested: false, onCancellationRequested() { return { dispose() {} }; } }),
      activeTextEditor: null,
    },
    commands: {
      registerCommand: (id, handler) => {
        commands.set(id, handler);
        return { dispose() {} };
      },
      executeCommand: async () => undefined,
    },
    workspace: {
      getConfiguration: () => ({ get: (_key, defaultValue) => defaultValue }),
    },
    extensions: {
      getExtension: () => undefined,
    },
  };
  return { vscode, commands, output, statusBars };
}

test('extension activates and registers all public commands', () => {
  const originalLoad = Module._load;
  const stub = makeVscodeStub();
  Module._load = function load(request, parent, isMain) {
    if (request === 'vscode') return stub.vscode;
    return originalLoad.call(this, request, parent, isMain);
  };
  delete require.cache[require.resolve('../extension')];
  try {
    const extension = require('../extension');
    const context = {
      subscriptions: [],
      secrets: { get: async () => undefined, store: async () => undefined },
    };
    extension.activate(context);
    for (const id of [
      'commitHelper.generate',
      'commitHelper.generateWithContext',
      'commitHelper.compose',
      'commitHelper.format',
      'commitHelper.setApiKey',
      'commitHelper.testConnection',
      'commitHelper.openSettings',
      'commitHelper.showOutput',
      'commitHelper.showValidationProblems',
    ]) {
      assert.ok(stub.commands.has(id), 'missing command ' + id);
    }
    assert.equal(stub.statusBars[0].text, '$(git-commit) Commit Helper');
    assert.equal(stub.statusBars[0].command, 'commitHelper.generate');
    assert.equal(stub.statusBars[1].command, 'commitHelper.showValidationProblems');
    assert.ok(context.subscriptions.length >= 12);
    extension.deactivate();
  } finally {
    Module._load = originalLoad;
    delete require.cache[require.resolve('../extension')];
  }
});
test('gateMessage warns by default and blocks errors only when configured', async () => {
  const originalLoad = Module._load;
  const stub = makeVscodeStub();
  Module._load = function load(request, parent, isMain) {
    if (request === 'vscode') return stub.vscode;
    return originalLoad.call(this, request, parent, isMain);
  };
  delete require.cache[require.resolve('../extension')];
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'commit-helper-gate-'));
  const calls = [];
  const answers = [];
  stub.vscode.window.showWarningMessage = async (...args) => { calls.push(args); return answers.shift(); };
  try {
    const extension = require('../extension');
    extension.activate({ subscriptions: [], secrets: { get: async () => undefined, store: async () => undefined } });
    const gateMessage = extension.__test.gateMessage;
    const base = { commitTypes: ['feat', 'fix'], blockWriteOnError: false };

    answers.push('仍然写入');
    assert.equal(await gateMessage(dir, base, 'nope: bad'), 'nope: bad');
    assert.ok(calls[0].some((arg) => arg === '仍然写入'));

    answers.push('取消');
    const blocked = await gateMessage(dir, Object.assign({}, base, { blockWriteOnError: true }), 'nope: bad');
    assert.equal(blocked, null);
    assert.ok(!calls[calls.length - 1].some((arg) => arg === '仍然写入'));

    answers.push('自动修复');
    const fixed = await gateMessage(dir, base, 'fix: add cache.');
    assert.equal(fixed, 'fix: add cache');

    assert.equal(await gateMessage(dir, base, 'feat: good'), 'feat: good');
  } finally {
    Module._load = originalLoad;
    delete require.cache[require.resolve('../extension')];
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

function gitSync(dir, args) {
  cp.execFileSync('git', ['-C', dir].concat(args), { stdio: 'ignore' });
}

test('commitHelper.compose writes a message with prefilled issue and no trailing period', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'commit-helper-compose-'));
  fs.mkdirSync(path.join(dir, 'src'), { recursive: true });
  gitSync(dir, ['init', '-q']);
  gitSync(dir, ['config', 'user.email', 'test@example.com']);
  gitSync(dir, ['config', 'user.name', 'Test']);
  fs.writeFileSync(path.join(dir, 'src', 'app.js'), 'one\n');
  gitSync(dir, ['add', '-A']);
  gitSync(dir, ['commit', '-q', '-m', 'init']);
  gitSync(dir, ['checkout', '-q', '-b', 'feature/PROJ-123-add']);
  fs.writeFileSync(path.join(dir, 'src', 'app.js'), 'two\n');

  const originalLoad = Module._load;
  const stub = makeVscodeStub();
  const inputBox = { value: '', onDidChange: () => ({ dispose() {} }) };
  const repo = { rootUri: { fsPath: dir }, inputBox, state: { HEAD: { name: 'feature/PROJ-123-add' } } };
  const api = { repositories: [repo], onDidOpenRepository: () => ({ dispose() {} }) };
  stub.vscode.extensions.getExtension = () => ({ activate: async () => ({ getAPI: () => api }) });
  Module._load = function load(request, parent, isMain) {
    if (request === 'vscode') return stub.vscode;
    return originalLoad.call(this, request, parent, isMain);
  };
  const inputAnswers = ['add feature', '', null];
  let issueInputValue = null;
  stub.vscode.window.showInputBox = async (options) => {
    if (options && typeof options.value === 'string' && !issueInputValue) issueInputValue = options.value;
    const next = inputAnswers.shift();
    if (next === null) return options.value;
    return next;
  };
  const pickTitles = [];
  stub.vscode.window.showQuickPick = async (items, options) => {
    pickTitles.push(options && options.title);
    if (options && /type/.test(options.title || '')) return items.find((item) => item.label === 'feat');
    return items[0];
  };
  stub.vscode.window.showWarningMessage = async (...args) => args[args.length - 1];
  delete require.cache[require.resolve('../extension')];
  try {
    const extension = require('../extension');
    extension.activate({ subscriptions: [], secrets: { get: async () => undefined, store: async () => undefined } });
    await stub.commands.get('commitHelper.compose')();
    assert.equal(issueInputValue, 'PROJ-123');
    assert.equal(repo.inputBox.value, 'feat: add feature\n\nRefs: PROJ-123');
    assert.ok(pickTitles.some((title) => /scope/.test(title || '')));
  } finally {
    Module._load = originalLoad;
    delete require.cache[require.resolve('../extension')];
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('live validation reads the SCM input box on change', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'commit-helper-live-'));
  const originalLoad = Module._load;
  const stub = makeVscodeStub();
  let listener = null;
  const inputBox = { value: '', onDidChange: (cb) => { listener = cb; return { dispose() {} }; } };
  const repo = { rootUri: { fsPath: dir }, inputBox, state: { HEAD: { name: 'main' } } };
  const api = { repositories: [repo], onDidOpenRepository: () => ({ dispose() {} }) };
  stub.vscode.extensions.getExtension = () => ({ activate: async () => ({ getAPI: () => api }) });
  Module._load = function load(request, parent, isMain) {
    if (request === 'vscode') return stub.vscode;
    return originalLoad.call(this, request, parent, isMain);
  };
  delete require.cache[require.resolve('../extension')];
  try {
    const extension = require('../extension');
    extension.activate({ subscriptions: [], secrets: { get: async () => undefined, store: async () => undefined } });
    await new Promise((resolve) => setTimeout(resolve, 20));
    assert.equal(typeof listener, 'function');
    inputBox.value = 'nope';
    listener();
    await new Promise((resolve) => setTimeout(resolve, 320));
    const bar = stub.statusBars[1];
    assert.equal(bar.visible, true);
    assert.match(bar.text, /warning/);
    assert.match(bar.tooltip, /header-format/);
    inputBox.value = '';
    listener();
    await new Promise((resolve) => setTimeout(resolve, 320));
    assert.equal(bar.visible, false);
  } finally {
    Module._load = originalLoad;
    delete require.cache[require.resolve('../extension')];
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
