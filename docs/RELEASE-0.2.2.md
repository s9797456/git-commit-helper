# Commit Helper 0.2.2 更新内容

> 状态：0.2.2 发布准备稿。
> 整理基准：`main` @ `c649e3d`（2026-12-23）。
> 当前公开状态：JetBrains Marketplace 公开版本为 **0.2.1**（0.3.0 需确认审核/上架状态）；VS Code 扩展 **me-tool.commit-helper-me-tool 0.1.0** 已公开。

## 一、版本更新内容项

### 版本号

- IntelliJ 插件：**0.2.2**。
- VS Code 扩展：当前为 **0.1.0**；若没有新增代码，不必为依赖升级单独递增。
- 发布前同步修改：`gradle.properties`、`marketplace/change-notes.html`、GitHub Release 说明。

### 依赖与工具链

- IntelliJ Platform Gradle Plugin：`2.19.0 → 2.20.1`
- Gson：`2.11.0 → 2.15.0`
- JUnit Jupiter：`5.11.4 → 6.1.3`
- JUnit Vintage：`5.11.4 → 6.1.3`
- GitHub Actions：
  - `actions/checkout` `4 → 7`
  - `actions/setup-java` `4 → 6`
  - `actions/setup-node` `4 → 7`
  - `actions/upload-artifact` `4 → 7`
  - `gradle/actions/setup-gradle` `4 → 6`
- VS Code job 使用 Node.js `22`。
- 当前 Kotlin Gradle 插件仍为 `2.4.20`；Gradle wrapper 仍为 `9.3.0`。

### 暂不纳入本版

- PR #11：Kotlin Gradle 插件 `2.4.20 → 2.5.0`，仍为 open，未合并。
- PR #12：Gradle wrapper `9.3.0 → 9.9.4`，仍为 open，未合并。
- 继续使用腾讯镜像 `gradle-9.3.0-bin.zip`，不要改回 `services.gradle.org`，否则受限网络下构建会失败。

## 二、操作优化项

### 发布流程

- 新增手动 GitHub Actions 工作流 `.github/workflows/publish.yml`，输入 `target` 可选：
  - `all`
  - `intellij`
  - `vscode`
- VS Code 发布切换为 **GitHub OIDC Trusted Publishing**：
  - 工作流声明 `permissions.id-token: write`
  - 命令使用 `npx @vscode/vsce publish --oidc`
  - 不再保存或使用 `VSCE_PAT`
- VSIX 改用官方 `@vscode/vsce package` 生成，避免手写 VSIX manifest 导致 LICENSE 资产缺失。
- IntelliJ job 在缺少签名/发布 secret 时跳过签名与发布，但仍上传构建产物。
- 发布工作流增加 IntelliJ ZIP 与 VSIX artifact 上传。

### 安全与仓库治理

- 新增 `SECURITY.md`：支持版本、私密漏洞报告、响应目标、安全范围、安全模型、Safe harbor。
- 启用 GitHub Private Vulnerability Reporting。
- 启用 Dependabot alerts 与 security updates。
- 新增 `.github/dependabot.yml`，覆盖 Gradle、`vscode/` 的 npm、GitHub Actions。
- 启用 CodeQL / code scanning 默认配置；已产生 CodeQL 分析结果。
- 保留 Secret scanning 与 push protection；README 增加安全报告入口。
- README 顶部加入多语言切换：English / 简体中文 / 日本語 / 한국어。
- README 内容与 0.3.0 实际安全边界同步：
  - 普通 Generate 只写提交框；
  - Smart Split 的 Apply 会提交所选分组；
  - Push 交给 IDE 原生 Push 页面。
- 补充 VS Code 扩展、发布 workflow 和 monorepo 的文档说明。
- 发布说明与文档不含个人邮箱、账号或 token。

### 扩展标识与冲突修正

- VS Code 扩展 ID 改为 `me-tool.commit-helper-me-tool`，避免与已有 `commit-helper` 重名。
- VS Code Display Name 改为 `Commit Helper for VS Code`，避免与已有显示名冲突。
- PR #4 与 #10 合并时保留：
  - JUnit Jupiter `6.1.3`
  - JUnit Vintage `6.1.3`
  - Gson `2.15.0`
- 修正旧 README 中“插件永不执行任何 git 写操作”和旧的 `VSCE_PAT` 发布描述。

## 三、功能项

### VS Code 扩展（0.1.0，已公开发布）

- 首个 VS Code MVP：Generate / Generate with Context / Format 命令。
- Provider：OpenAI-compatible、Anthropic、Gemini、Local only。
- Git diff 采集、本地分组兜底、空结果重试、写入后 Undo。
- SecretStorage 保存 API Key、发送前确认、Conventional Commits 质量检查。
- Output Channel 日志不记录 diff 或 API Key。

### IntelliJ 插件（0.3.0 已有内容；如尚未公开上架，建议并入下一版说明）

- Smart Commit Split：1–6 个文件级原子分组，消息可编辑。
- 原生 HEAD / 工作区文件对比；双击文件打开。
- 文件状态颜色：新增、修改、删除、重命名。
- Apply 只提交当前分组；其他分组保留，窗口不关闭。
- Push 使用 IntelliJ 原生 VCS Push 页面。
- 内置 **Developer Summary** Prompt profile，按业务功能生成 1–8 条说明。
- Prompt profile / 格式模板 / 条目行模板 / 提交类型 / 项目默认值。
- 四种界面与生成语言：English、简体中文、日本語、한국어。

## 四、建议的对外 Release Notes 摘要

### 新增项

- 新增 VS Code 扩展 0.1.0，支持提交消息生成、带上下文生成和格式化。
- 完善 Smart Commit Split 与 Developer Summary 的发布说明（如 0.3.0 尚未上架，随下一版一起说明）。

### 优化项

- GitHub Actions 手动发布流程，支持 IntelliJ 与 VS Code 独立发布。
- VS Code 改为 Trusted Publishing，不再依赖长期 PAT。
- 加强依赖监控、CodeQL、私密漏洞报告与安全策略。
- README 支持 English / 简体中文 / 日本語 / 한국어 切换。

### 版本更新

- 升级 IntelliJ Platform Gradle Plugin、Gson、JUnit 6、GitHub Actions 版本。
- 修复 VS Code 扩展名称冲突和 VSIX 打包资产问题。

## 五、发布前检查清单

- [ ] 确认 JetBrains 0.3.0 的审核状态；目前公开更新列表只显示到 0.2.1。
- [ ] 在可下载 Maven 依赖的环境中运行 `./gradlew test`；JUnit 6 合并后尚未完成完整验证。
- [ ] 确认 `vscode` 测试和 VSIX 打包通过；当前 13 个 VS Code 测试此前已通过。
- [ ] 决定版本号并更新 `gradle.properties`、Marketplace change notes、GitHub Release。
- [ ] 再决定是否合并 PR #11（Kotlin 2.5.0）和 PR #12（Gradle wrapper 9.9.4）。
- [ ] 运行发布前隐私扫描 `python3 scripts/check-release-notes.py`。
- [ ] 不自动 commit/push，除非由你确认后再执行。
