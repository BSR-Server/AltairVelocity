# AltairVelocity 维护约定

- 构建、同步链路、隔离冒烟验证和已知问题见[维护手册](docs/maintenance.md)。引用验证结论时，请注明依据是源码、隔离运行结果还是真实环境验证。
- Website 管理网页侧数据，Velocity 插件独立拉取。排查准入问题时，分别核对玩家绑定、账户状态、组成员关系和服务器归属。
- 禁止打印或提交 `backend.securedClientKey`。共享日志和文档中禁止粘贴 `altair data debug` 输出、真实缓存或 `defaultCredentials.json` 内容。
- 生产插件替换和代理重启均须另行约定。
