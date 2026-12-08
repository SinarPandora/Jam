# 果酱 3

基于语法简洁的中文步骤定义语言 SXDL ，可由用户添加行为的 QQ 机器人

> QQBot  
> 协议端：**NapCat**（OneBot v11 HTTP 反向）  
> 客户端：自有 `one_bot_runtime`（ZIO HTTP + BotApi）+ `jam_self` 薄壳 `JamBot`  
> 已退役并移出仓库：`one_bot_legacy` / `one_bot_protocol` / `picq_bot_x_fork` / `PicqHttpServer` / 空壳插件 `poket_memo`

## Getting Started 使用指南

推荐 JDK：**GraalVM 25**（本机路径示例 `/Library/Java/JavaVirtualMachines/graalvm-25.jdk`）。请将 `JAVA_HOME` 指向该 JDK。

语言：**Scala 3.9 LTS**。构建工具：**sbt 2.1 + sbtn**（版本见 `project/build.properties`）。版本号 **4.2.0**。日常入口：

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/graalvm-25.jdk/Contents/Home
sbtn compile
sbtn test
sbtn jam_self/stage          # 或 jam_self/installDist → jam_self/target/install/jam_self
```

无 `sbtn` 时可用 `sbt --batch <task>`。数据库迁移：`sbtn jam_self/flywayMigrate`（可用 `-Dflyway.url=` / `user` / `password` 覆盖默认值）。

SXDL [脚本手册](https://www.yuque.com/docs/share/1405438e-c596-4ce4-ad3c-483eb3057451)
[部署文档（暂时没有更新）](https://mubu.com/doc/X8zrTpx7c)

## Release History 版本历史

* 3.0.8 源推送引擎
* 3.0.7 SXDL + 彩云小梦 + 远程编辑
* 3.0.6 插件系统
* 3.0.5 RSS 订阅（预览版）+ 询问模式
* 3.0.2 字符串模板 + 图片 Bot
  * 该版本在实现过程中遭遇 CQ 关站，因此在迁移到 Mirai 前暂不发布
* 3.0.1 生物钟
* 3.0.0-beta 基础版本

## TODO 计划

* [ ] Mirai Jam
* [x] 定时任务的 SSDL
* [x] SSDL 2
* [ ] UI 界面
* [ ] Ink 语法支持
* [x] PostgreSQL + Flyway
* [x] RSS
* [x] 翻转图片
* [x] 小程序解析地址
* [x] 早安晚安
* [x] 询问系统

## Authors 关于作者

* [喵君](https://sinarpandora.github.io/)

## License 授权协议

这个项目 MIT 协议， 请点击 [LICENSE.md](LICENSE.md) 了解更多细节。

## Thanks 感谢

> [IntelliJ IDEA](https://zh.wikipedia.org/zh-hans/IntelliJ_IDEA) 是一个在各个方面都最大程度地提高开发人员的生产力的 IDE，适用于 JVM 平台语言。

特别感谢 [JetBrains](https://www.jetbrains.com/?from=Jam)
为开源项目提供免费的 [IntelliJ IDEA](https://www.jetbrains.com/idea/?from=Jam) 等 IDE 的授权  
[<img src=".github/jetbrains-variant.png" width="200"/>](https://www.jetbrains.com/?from=Jam)
