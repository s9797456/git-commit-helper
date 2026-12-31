# Commit Helper 0.3.1 更新内容

> 状态：0.3.1 实现与验证稿（2026-12-31）。
> 版本口径：IntelliJ、VS Code、Orca、OpenIDEA 四平台统一 0.3.1。

## 一、对比与借鉴

- **aicommits**：借鉴本地模型预设（Ollama / LM Studio）和连接测试的模型发现。
- **cz-git**：借鉴 scope 候选、issue 关联与 breaking change 辅助。
- **commitlint**：借鉴静态配置读取、规则映射和质量门禁；默认只警告。
- **Orca Source Control AI**：补齐自定义 prompt 后缀、公平 diff 预算和生成取消。

## 二、功能项

- 提交消息质量门禁：读取常见 commitlint 静态配置；规则支持 type-enum、scope-enum、subject/header 长度、body/footer 格式、type-case、subject-case 等；默认警告，可选阻断；支持机械修复。
- Compose Commit Message：type → scope → subject → body，含 breaking change 与 issue 辅助；IntelliJ 为对话框，VS Code 为 QuickPick/InputBox 流程，Orca/OpenIDEA 为面板/提示流程。
- 本地模型：Ollama（http://127.0.0.1:11434/v1）与 LM Studio（http://127.0.0.1:1234/v1），无需 API Key，支持 /models 模型发现。
- Prompt 控制：自定义 prompt 后缀；按文件公平分配的 diff 字符预算；生成取消。
- 质量门禁覆盖生成、手改、Compose 及提交前检查平台接口。

## 三、版本与文档

- `gradle.properties`: pluginVersion 0.3.1
- `vscode/package.json`: version 0.3.1
- `orca-plugin/orca-plugin.json`: version 0.3.1
- `openidea-plugin/plugin.toml` / Cargo.toml: 0.3.1
- 四语 README、marketplace change-notes、vscode/CHANGELOG 已更新。

## 四、验证

- IntelliJ：269 tests passed。
- VS Code：39 tests passed。
- Orca：35 tests passed；orca plugin validate ok。
- OpenIDEA：28 tests passed；wasm 构建成功。
- 兼容性：见验证报告（Plugin Verifier / VS Code engine）。
- 安全：见 docs/SECURITY-VERIFICATION-0.3.1.md。
- 功能点击验证：见最终验证报告。

## 五、非目标

- 不做订阅登录、Git hook、CLI、PR 说明生成。
- 不执行 JS/TS commitlint 配置，不加载任意 npm 包。
- 不加入 .commit-helper.json 团队共享配置。
