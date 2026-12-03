# AltairVelocity 维护手册

## 源码基线与构建

核对基线为 `BSR-Server/AltairVelocity` 的 `master` 分支，版本 `1.2.0`，提交 `32a698e92ea98a01349778b911ba210c8d0b9121`。Website 部分依据 `BSR-Server/BSRWebsite` 提交 `412286147483789d2600862751bffc4bb2b8980d` 的只读源码。线上 Website 的部署提交未经核实。

`.github/workflows/release.yml` 设置 JDK 17。本地已使用 JDK 21 和 Gradle Wrapper 8.7 完成以下构建。`gradlew` 的 Git 模式为 `100644`，可直接通过 Bash 调用。

```sh
bash ./gradlew --no-daemon clean build
```

产物为 `build/libs/AltairVelocity-1.2.0.jar`。项目使用普通 Gradle Java 插件，未生成 Shadow 或 fat JAR。Velocity `3.3.0-SNAPSHOT` API 的注解处理器生成插件元数据。`build.gradle` 列有 Lombok `1.18.32`、okhttp `4.12.0` 和 fastjson2 `2.0.38`。仓库没有测试源码，本次验证记录的是构建成功（`test NO-SOURCE`）。本地生成的 class 文件为 major 65（Java 21），不要将这份 JAR 用在 Java 17 运行环境。下文的 Java 25 是运行 Velocity 的 JVM，与构建所用 JDK 分开记录。

## 源码职责

以下位置均相对于 `src/main/java/org/bsrserver/altair/velocity/`。

| 位置 | 职责 |
| --- | --- |
| `AltairVelocity.java` | 插件入口、依赖注入和 `/altair` 命令 |
| `config/Config.java` | 插件配置 |
| `event/EventListener.java` | 分派登录、断开、连接前和连接完成事件 |
| `accounts/` | 跟踪在线账户 |
| `data/DataManager.java` | 集中刷新数据并持久化缓存 |
| `data/ServerGroup.java` | 递归解析组继承的服务器 |
| `whitelist/WhitelistEventHandler.java` | 在连接前检查账户状态和成员关系 |
| `greeter/`、`hitokoto/`、`credential/` | 处理问候、一言输出和本地默认凭据，不向 Website 写入数据 |

## Website 数据来源与刷新

Website 是网页管理数据的权威来源。浏览器界面调用 Spring API，Velocity 插件独立从 API 拉取数据。前端不直连 Velocity，Website 也不向插件推送更新。插件启动时加载 `dataCache.dat`，后台刷新任务首次立即运行，此后每次在上一次执行结束 60 秒后再运行。控制台命令 `altair data update` 可触发刷新。排查网页修改何时在代理生效时，应核对相应数据是否已成功刷新。

Website 前端可查 `apps/web/stores/useMinecraftStore.ts` 和 `apps/web/stores/useHitokotoStore.ts`。Spring 源码位于 `apps/api/src/main/java/org/bsrserver/bsrwebsitebackend/`，相关文件为：

- `auth/controllers/AuthController.java`
- `minecraft/controllers/MinecraftProfileController.java`
- `minecraft/controllers/MinecraftServerController.java`
- `minecraft/controllers/MinecraftServerGroupController.java`
- `hitokoto/controllers/QuotationController.java`
- `auth/springsecurity/filters/KeySecuredClientFilter.java`

`backend.baseurl` 包含 `/api`。下表路径均相对于该基址，查询参数也是请求契约的一部分。

| GET 路径 | 响应中的数据字段 |
| --- | --- |
| `/v1/auth/accounts` | `data.accounts` |
| `/v1/hitokoto/quotations` | `data.quotations` |
| `/v1/minecraft/minecraftProfiles?getAll=true` | `data.minecraftProfiles` |
| `/v1/minecraft/servers` | `data.servers` |
| `/v1/minecraft/serverGroups?withServers=true&withAccounts=true` | `data.serverGroups` |

插件在五个请求中都使用 `Authorization` 请求头，认证方案为 `KeySecuredClient`。Website 过滤器仅在处理方法带有相应注解时才使用这一认证信息。插件读取一言的 GET 走匿名公开分支，携带请求头不能证明该请求可读取私有一言。禁止打印或提交 `backend.securedClientKey`，共享日志和文档中也禁止粘贴 `altair data debug` 输出、真实 `dataCache.dat` 或 `defaultCredentials.json` 内容。

## 连接前的准入判断

按插件源码排查时，从玩家 UUID 查找有效且未删除的 Minecraft 绑定，排除 `scheduledDeletionAt` 非空的记录。沿绑定找到 Website 账户后，核对账户状态，以及账户是否属于相应服务器组。最后按服务器 ID 和名称核对目标服务器，覆盖组直接包含和经继承获得的服务器。玩家 UUID 用于定位绑定，组成员关系按账户核对。Website 另有白名单接口，插件不调用该接口；连接前的判断由代理插件使用已拉取的数据执行。

## 隔离冒烟验证

以下步骤对应已验证的隔离运行。使用与部署环境相同的 Velocity `4.3.0 build 44` 二进制和 Java 25 Docker 镜像。记录分为单独加载与伴随加载两次启动，以便区分构建产物自身和运行环境提供的类。

1. 使用一次性容器，设置 `--network none`，不发布端口。准备独立的最小 Velocity 配置，显式保留空的 `[forced-hosts]` 表，否则可能继承示例主机映射。仅使用合成数据和假密钥，在容器内通过回环地址提供上述五个 API 响应，将 `backend.baseurl` 指向含 `/api` 的模拟服务基址。
2. 仅加载新构建的 `AltairVelocity-1.2.0.jar` 并观察初始化。已验证结果为初始化失败，报错 `NoClassDefFoundError: okhttp3/OkHttpClient`。
3. 使用相同条件，加入与部署版本一致的 `ChatHub-1.8.1.jar` 后再次启动。已观察到 AltairVelocity 初始化成功，五条 GET 均携带预期认证信息并成功取得模拟响应。核对请求时只记录认证方案和匹配结果，勿输出请求头的值。
4. 在代理控制台执行 `altair data update`，再执行 `altair hitokoto random`。已观察到手动刷新运行、一言命令输出合成数据中的引文，且 `dataCache.dat` 已写入。核对缓存是否写入即可，无需转储内容。

该组合中，ChatHub 捆绑了 okhttp、okio、Kotlin 和 fastjson2，代理本身提供 `com.moandjiezana.toml.Toml`。伴随加载成功揭示了这一环境中的跨插件依赖，当前 JAR 尚不能独立初始化。后续若开展打包工作，应明确所需库的依赖作用域，将应随插件分发的库纳入产物并进行包名重定位，在没有 ChatHub 的环境中验证启动后，再将产物标为自包含。

本次冒烟未使用生产数据或凭据，未请求真实 Website，也未验证真实玩家登录或切换服务器。生产环境未作变更。替换生产插件或重启代理须另行约定。

## 刷新逻辑的维护关注点

源码中，`DataManager.fillServerGroups()` 会向保留的组对象追加派生列表，部分刷新失败后仍可能追加。`ServerGroup.getAllServers()` 会递归展开继承关系。后续若受托修改此处，宜采用幂等、去重且可安全处理继承环的快照，让相同输入反复刷新得到一致结果。相应回归测试应覆盖五个模拟 API 的请求与响应契约、部分刷新失败后的状态，以及直接和继承成员关系下的准入判断。这些属于后续工作，当前基线未包含此项修复或测试。
