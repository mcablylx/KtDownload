# KtDownload {{VERSION}}

> 发布说明模板：发版工作流会用 tag 替换 `{{VERSION}}` / `{{TAG}}` 生成 Release 正文。
> 打 tag 前可在此补充本次版本的主要变更。

## 本次更新

- 请在此补充本次版本的主要变更。

## 安装说明

- **Windows**：`KtDownload-{{VERSION}}.exe`
  - 从 1.0.9 / 1.0.10 升级请先手动右键「以管理员身份运行」安装本次版本；之后再发布新版本时在线更新即可自动提权并弹出安装向导。
- **macOS（Intel / x86_64）**：`KtDownload-{{VERSION}}.dmg`
  - 本包面向 Intel 芯片 Mac；Apple Silicon 机型需通过 Rosetta 2 运行。
  - 应用为 ad-hoc 签名，首次打开若提示未验证开发者，请右键 `KtDownload.app` 选择「打开」，或到「系统设置 → 隐私与安全性」点击「仍要打开」。
  - 在线更新下载 dmg 后由 Finder 挂载，请将 `KtDownload.app` 拖入「应用程序」覆盖安装。

## 已知说明

- 本项目不提供 Linux 安装包；Linux 用户可自行从源码编译。
- 标签：`{{TAG}}`
