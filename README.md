# AI 自动答题助手 v1.8.2

- 内置固定签名证书 `app/fixed-debug.keystore`（有效期至 2054 年），解决 GitHub Actions 每次云端编译随机生成调试证书导致手机提示「签名不一致」的问题。
- 首次从旧随机签名版本切换时需卸载旧版安装一次，之后所有迭代版本（保留同一个 `app/fixed-debug.keystore` 且 `versionCode` 递增）均可直接覆盖安装，保留本地 API 配置与系统权限。
