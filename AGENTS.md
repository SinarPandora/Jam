# Jam Agent 约定

## 测试约定（M1 / #22）

- 框架：**ScalaTest**（`AnyFlatSpec` + `Matchers`，经 `JUnitRunner` 接入 `sbtn test` / `sbtn jam_self/test`）
- 源文件行数：`SourceLineLimitSpec` 会扫 `src/main/scala` 和 `src/test/scala`。每个文件最多 500 行；已经更长的记在 `SourceLineBaseline`，只许变短，变短后把基线改成现在的行数。新文件超限就拆开，不要加进基线。
- 策略：**跟改动补测**——每个 M1 子任务触及的纯逻辑 / 可注入边界必须有对应测试
- 不做 Testcontainers、不做完整 NapCat/OneBot 集成测试；生产冒烟须维护者同意
- `Playground.scala` 是本地实验入口，已从 test 源集排除

## 通用经验（重试后成功）

能用程序拦住的几条，由 `o.lartifa.jam.sourcecheck.LessonScanSpec` 检查（CI 跑 `sbt testFull`）。

- Scala 3.9：Slick 生成的 `Row.tupled` 不存在 → 改成 `Row.apply.tupled`。`Future.sequence` 若整段表达式被期待成 `Unit`，集合类型会推失败 → 调用后补 `()`。sbt 2 里返回 `File` 或碰 Zinc/Flyway classpath 的任务用 `Def.uncached`，`installDist` 产物在 `jam_self/target/install/jam_self/lib/`（❌ 不要找 `jam_self/target/install/lib/` 或 `target/out/.../universal/stage/lib`）
- Scala 3 字符串插值后紧跟中文：❌ `$when下面是` 报 Not found → ✅ `${when}下面是`
- Scala 3.9 + `zio-blocks-next-*`：❌ 仍用 ThisBuild `-source:3.0-migration` 且不加 `-experimental` → `given`/`derives` 与 `@experimental` 引用失败 → ✅ 新模块去掉 migration、加 `-experimental`；依赖该模块的 `jam_self` 同样加 `-experimental`
- jam_self 在 `-source:3.0-migration` 下：❌ 写 `given Conversion[A, B] = ...` 报 `expression expected but '[' found` → ✅ 用 `implicit def a2b(a: A): B` 并加 `import scala.language.implicitConversions`
- jam_self（`-source:3.0-migration`）：❌ 顶层 `enum X:` 报 `Illegal start of toplevel definition` → ✅ 用 `sealed trait` + `object` 下 `case object`
- HyLogger 初始化：❌ `ConsoleColoredEnv` 依赖旧 jansi 原生库，Apple Silicon 上 `UnsatisfiedLinkError` → ✅ 用 `ConsoleEnv`
- `zio.blocks.sql.*`：❌ 写在 `import zio.*` 之前或之后用 `zio.Task` 会解析成 `zio.blocks.sql.zio` → ✅ `import zio.blocks.sql.*` 放最后，Task/Runtime 用 `_root_.zio` 或未限定名；Schema 在 jam_self migration 下用 `implicit val` 不用 `given`
- Blocks SQL 查询结果类型：❌ 在已 `import zio.blocks.sql.*` 的同文件写 `Schema.derived` companion → 遮蔽 `zio.blocks` / 与 `DbCodec.derived` 歧义 → ✅ Record/`*Hit` 放到 `database` 包单独文件
- `ChatInfo` companion 内：❌ 写裸 `None` 会解析成 `ChatInfo.None` → ✅ 用 `Option.empty` / 全限定 `scala.None`
- Blocks SQL + H2 单测：❌ `OFFSET $n LIMIT $m` 绑定参数报语法错 / `fromUrl` 偶发找不到驱动 → ✅ 分页用已校验的 `SqlLiteral`；`HikariDataSource` + `TransactorZIO.fromDataSource`（对齐生产）
- H2 + `variables` 表：❌ 列名 `value`/`type` 在 MODE=PostgreSQL 下是关键字，且 `sql"""..."type"..."""` 会变成 `""type""` → ✅ JDBC 直跑 DDL；URL 加 `NON_KEYWORDS=VALUE,TYPE`；业务 SQL 与 Flyway 一样不写引号
- 生产 SXDL：❌ 只改 `arfies_bot/conf/sxdl` 后重启会被启动拉仓冲掉 → ✅ 先提交推送 `arfies-sxdl`，再 `git pull` 到 `conf/sxdl` 后重启
- 生产换 jar：❌ 只拷 `lartifa.o.jam_self-*.jar` → 新代码引用 `one_bot_runtime` 新类时 `NoClassDefFoundError`，旧 `catchAll` 吞掉 Die 会导致 LLM 整段静默 → ✅ 按 `installDist/lib` 同步全部有变更的 `lartifa.o.*.jar`（至少 jam_self + one_bot_runtime）
- 看图超限压图：❌ 指望 PATH 里有 `cjpeg`（Homebrew 的 mozjpeg 是 keg-only 不进 PATH）→ ✅ `brew install mozjpeg`，代码会找 `/opt/homebrew/opt/mozjpeg/bin/cjpeg`（也可用 `llm_chat.vision.mozjpeg_path` / `JAM_MOZJPEG_CJPEG`）
- 生产 launchd 重启：❌ `bootout` 后再 `bootstrap` 可能报 `Input/output error` 且服务消失 → ✅ 日常只用 `launchctl kickstart -k gui/$(id -u)/com.sinar.arfiesbot`；若服务已卸掉，先 `launchctl enable` 再 `bootstrap`
- LLM 单测传 `OpenAiChatClient`：❌ 直接传未覆写 `complete` 的 `new OpenAiChatClient(() => cfg)` 且配了 `http://localhost` + 假 `apiKey` → 触发反思时真实发 HTTP，`requests-scala` 会卡死在 `PipedInputStream.awaitSpace` 并拖死 forked test worker → ✅ 单测里一律覆写 `complete` 返回固定结果或快速失败
- 云端默认只有 OpenJDK 21：❌ `sbt` 编 jam_self 报 `release version 25 not supported` → ✅ 先装 Temurin 25，`JAVA_HOME` 指过去再跑
- sbtn 一次跑多个任务：❌ `sbtn "jam_self/Test/compile" "cool_apis/compile"` 报 `Expected whitespace` → ✅ 写成一条 `sbtn "jam_self/Test/compile; cool_apis/compile"`
- sbt 2 改测试源后：❌ `jam_self/Test/compile` 仍显示 cache 100%、`testOnly` 跑到旧 class 行号 → ✅ 先 `jam_self/Test/clean` 再 compile / testOnly
- SXDL Groovy 同脚本：❌ 后面再 `def rows = …` 覆盖前面的 `def rows`（如 `$vars.listAll()`）→ 报 `The current scope already contains a variable of the name rows` → ✅ 换名（如 `treeRows`）
- SXDL Groovy 闭包：❌ 外层已有局部变量 `h`（如图高），内层再写 `{ h -> … }` → 报 `parameter list already contains a parameter of the name h`；`Phases.CONVERSION` 拦不住 → ✅ 闭包参数换名；语法检查用 `CLASS_GENERATION` 或直接 `evaluate`
- SXDL 共享库挂 `$rootScope`：❌ 把读 `$msg` / 调 `reply` 的闭包缓存进 `$rootScope`（只加载一次）→ 粘住首次 Binding，引用错人、问题串台 → ✅ `$rootScope` 只放与当前消息无关的逻辑；读消息与引用回复写在当次 lambda 脚本里
- Lambda 里打日志：❌ 直接 `log.error(...)`（`LambdaDSLWrapper` 不注入 `log`）→ 加载/渲染失败时被盖成 `No such property: log` → ✅ `try { log.error(...) } catch (Throwable ignored) {}`
