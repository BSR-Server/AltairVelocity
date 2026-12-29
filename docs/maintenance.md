# AltairVelocity 维护手册

## 源码基线与构建

核对基线为 `BSR-Server/AltairVelocity` 的 `master` 分支，版本 `1.2.0`，提交 `32a698e92ea98a01349778b911ba210c8d0b9121`。Website 部分依据 `BSR-Server/BSRWebsite` 提交 `412286147483789d2600862751bffc4bb2b8980d` 的只读源码。线上 Website 的部署提交未经核实。

`.github/workflows/release.yml` 设置 JDK 17。本地已使用 JDK 21 和 Gradle Wrapper 8.7 完成以下构建。`gradlew` 的 Git 模式为 `100644`，可直接通过 Bash 调用。

```sh
bash ./gradlew --no-daemon clean test build
```

产物为 `build/libs/AltairVelocity-1.2.0.jar`。项目使用普通 Gradle Java 插件，不是 fat JAR；Velocity `3.3.0-SNAPSHOT` API 的注解处理器生成插件元数据。确认 Gradle 实际运行 JUnit，而非 `test NO-SOURCE`。用 JDK 21 构建出的 class 为 major 65，不能用于 Java 17 运行环境；本手册的隔离 Velocity 则运行在 Java 25 上。补丁仍保留插件元数据 `1.2.0`，部署时必须用 SHA-256 区分新旧文件。

## 源码职责

以下位置均相对于 `src/main/java/org/bsrserver/altair/velocity/`。

| 位置 | 职责 |
| --- | --- |
| `AltairVelocity.java` | 插件入口、依赖注入和 `/altair` 命令 |
| `config/Config.java` | 插件配置 |
| `event/EventListener.java` | 分派登录、断开、连接前和连接完成事件 |
| `accounts/` | 跟踪在线账户 |
| `data/DataManager.java` | 获取、完整校验并原子发布快照 |
| `data/CacheSnapshot.java`、`data/CacheFiles.java` | 按原始 ID 建反向索引；校验和原子写入本地快照 |
| `whitelist/WhitelistEventHandler.java` | 在连接前检查账户状态和成员关系 |
| `greeter/`、`hitokoto/`、`credential/` | 处理问候、一言输出和本地默认凭据，不向 Website 写入数据 |

## Website 数据来源与刷新

Website 是网页管理数据的权威来源。浏览器界面调用 Spring API，Velocity 插件独立从 API 拉取数据。前端不直连 Velocity，Website 也不向插件推送更新。插件用内存快照判断登录和切服，不在每次连接时请求 Website；`dataCache-v2.dat` 持久化最后一份完整快照，让代理在 Website 不可用时重启后仍可按缓存判断准入。插件只读取 v2，不读取或迁移旧 `dataCache.dat`。没有有效快照时拒绝准入，直到完整刷新成功。后台刷新在启动时立即运行，此后每次在上一次执行结束 60 秒后再运行。控制台命令 `altair data update` 可触发刷新：仅在新快照落盘并发布后才显示 `Data updated`，失败时显示 `Data refresh failed; cache unchanged`。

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

插件在五个请求中都使用 `Authorization` 请求头，认证方案为 `KeySecuredClient`。Website 过滤器仅在处理方法带有相应注解时才使用这一认证信息。插件读取一言的 GET 走匿名公开分支，携带请求头不能证明该请求可读取私有一言。禁止打印或提交 `backend.securedClientKey`，共享日志和文档中也禁止粘贴 `altair data debug` 输出、真实 `dataCache*.dat` 或 `defaultCredentials.json` 内容。

## 连接前的准入判断

按插件源码排查时，从玩家 UUID 查找有效且未删除的 Minecraft 绑定，排除 `scheduledDeletionAt` 非空的记录。沿绑定找到 Website 账户后，核对账户状态，以及账户是否属于相应服务器组。最后按服务器 ID 和名称核对目标服务器，覆盖组直接包含和经继承获得的服务器。玩家 UUID 用于定位绑定，组成员关系按账户核对。Website 另有白名单接口，插件不调用该接口；连接前的判断由代理插件使用已拉取的数据执行。

## 隔离冒烟验证

以下步骤对应已验证的隔离运行。使用与部署环境相同的 Velocity `4.3.0 build 44` 二进制和 Java 25 Docker 镜像。记录分为单独加载与伴随加载两次启动，以便区分构建产物自身和运行环境提供的类。

1. 使用一次性容器，设置 `--network none`，不发布端口。准备独立的最小 Velocity 配置，显式保留空的 `[forced-hosts]` 表，否则可能继承示例主机映射。仅使用合成数据和假密钥，在容器内通过回环地址提供上述五个 API 响应，将 `backend.baseurl` 指向含 `/api` 的模拟服务基址。
2. 仅加载新构建的 `AltairVelocity-1.2.0.jar` 并观察初始化。已验证结果为初始化失败，报错 `NoClassDefFoundError: okhttp3/OkHttpClient`。
3. 使用相同条件，加入与部署版本一致的 `ChatHub-1.8.1.jar` 后再次启动。已观察到 AltairVelocity 初始化成功，五条 GET 均携带预期认证信息并成功取得模拟响应。核对请求时只记录认证方案和匹配结果，勿输出请求头的值。
4. 在代理控制台执行 `altair data update`，再执行 `altair hitokoto random`。修复版应完成手动刷新、输出合成引文并写出 `dataCache-v2.dat`。模拟响应使用 Website 的 `HTTP 200`、`status: "success"` 和上表中的数据数组。只核对状态和缓存是否写入，不转储缓存。

该组合中，ChatHub 捆绑了 okhttp、okio、Kotlin 和 fastjson2，代理本身提供 `com.moandjiezana.toml.Toml`。伴随加载成功揭示了这一环境中的跨插件依赖，当前 JAR 尚不能独立初始化。后续若开展打包工作，应明确所需库的依赖作用域，将应随插件分发的库纳入产物并进行包名重定位，在没有 ChatHub 的环境中验证启动后，再将产物标为自包含。

本次冒烟未使用生产数据或凭据，未请求真实 Website，也未验证真实玩家登录或切换服务器。生产环境未作变更。替换生产插件或重启代理须另行约定。

## 白名单缓存修复与验证

以部署 JAR SHA-256 `4a9730bd463c531b4ce628c2dcabf28cdf7950d2f1a5d1fadfe84e8b47d31d79` 的字节码核对：旧版即使请求失败、组对象没有替换，也会追加父组和服务器对象；预连接时递归复制继承结果，引用重复会成倍放大中间列表。这不是单靠扩大 JVM 堆或恢复 API 能解决的问题。

新版本地收集五个接口的完整结果，先校验 HTTP 状态、响应形状、记录和跨表关系，再写入同目录临时文件，用同一加载器验证可读并原子替换 v2 文件，最后一次性发布给内存读者。读取不等待 HTTP 或文件写入；请求、解析、校验或写盘失败时沿用旧版快照。多个独立的 Website 请求不是服务端数据库事务，插件不能证明它们来自同一个服务端时间点。组、服务器及引用去重；由目标服务器沿父组反向索引访问子组，每个组至多进队一次，不展开所有服务器。登录时仍检查账号绑定、封禁和激活状态；切服仍只检查有效绑定和目标组成员资格，不额外引入封禁检查。

Gradle 回归测试覆盖重复刷新、全失败和部分失败及恢复、并发读、菱形继承与环、离线重启加载 v2、无有效快照或 v2 损坏时拒绝准入，以及登录和切服事件。测试先通过模拟 API 生成一份可读快照，再把它放到旧文件名，验证仅有旧文件时不会加载或生成 v2，且不会改动旧文件。测试不使用现场数据。

Hermes 维护机上的可重复冒烟（不带缓存启动并刷新）：

```sh
p=/var/black_servers/velocity
helper="${HERMES_HOME:-$HOME/.hermes}/skills/software-development/altair-velocity-maintenance/scripts/velocity_smoke.py"
bash ./gradlew --no-daemon clean build
python3 "$helper" --plugin build/libs/AltairVelocity-1.2.0.jar --proxy "$p/velocity-4.3.0-44.jar" --companion "$p/plugins/ChatHub-1.8.1.jar" --cache-format v2
```

## 升级与回滚（需要另行批准）

1. 核验当前 JAR 与候选哈希、现有 ChatHub、Java 版本和插件目录的读写权限。首次从旧版升级前，先从 Velocity 网络验证五个 Website API 能完整刷新。获准停机后，保留旧 JAR 到 `plugins/` 之外。上线目录只放一份同插件 ID 的 JAR。
2. 保留已有 `dataCache-v2.dat`，新版本会校验并加载；不读取、更名或删除旧 `plugins/altair-velocity/dataCache.dat`。若没有有效 v2，等待首次全量刷新成功并写出 v2；刷新失败时拒绝准入，不关闭白名单。缓存只在原主机受限目录保管，不上传、不导出。
3. 验收时核对新 JAR 哈希、启动完成、完整刷新成功、`dataCache-v2.dat` 写入及授权测试账号的实际登录/切服。隔离测试的模拟 API 和启动结果不能替代生产验收。
4. 如需回滚到原版，先确认 Website 接口可完成全量刷新，再经批准停代理。把 `dataCache.dat`（可能膨胀）和任何需要留存的 `dataCache-v2.dat` 隔离在原机受限目录，恢复核对过哈希的旧 JAR。不得把 v2 改名当旧缓存，也不要把已膨胀的旧文件放回；让旧版从健康 API 重新建缓存并抽检登录/切服。API 不可达时，不建议回滚到有缺陷的旧版：空缓存会拒绝准入，复用旧文件又会重现膨胀风险。
