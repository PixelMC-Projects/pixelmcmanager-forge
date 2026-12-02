<p align="center">
  <img src="docs/logo.png" width="180" alt="PixelMC Manager">
</p>

<h1 align="center">PixelMC Manager · 服务器管理中心</h1>

<p align="center">
  面向服主的纯服务端管理模组与网页后台——性能监控、玩家与归档管理、白名单审批、更新日志、空服优雅重启与 PixelMC 生态统一入口。
</p>

<p align="center">
  <strong>简体中文</strong> ·
  <a href="README.en.md">English</a> ·
  <a href="https://github.com/PixelMC-Projects/pixelmcmanager-forge/releases">统一下载</a> ·
  <a href="https://github.com/PixelMC-Projects/pixelmcmanager-forge/issues">反馈问题</a> ·
  <a href="LICENSE">Apache-2.0</a>
</p>

---

**PixelMC Manager** 是一套专为 Minecraft 公益/社群服主打造的一体化服务端管理中心（**只需安装在服务端，玩家客户端无需安装**）。它把服务器性能监控、白名单招新、换周目归档、更新日志发布与日常运维全部做成清爽直观的网页后台，同时作为统一枢纽串联起 **旅人手册、纪念称号、每日一签、问舟 AI**。

## 核心特性

| 特性 | 说明 |
| --- | --- |
| **实时性能与世界监控** | 直观查看服务器 TPS / MSPT 趋势、JVM 内存堆健康状态与各维度区块/实体负载，卡顿定位一目了然。 |
| **玩家档案与跨周目归档** | 在网页端浏览在线与历史玩家统计数据，支持多周目与换包历史存档归档切换，留住服务器历代记录。 |
| **白名单自助申请与审批** | 内置玩家自助申请入口与服主审批流，含账号核验、审核记录与一键放行/驳回，招新管理更省心。 |
| **更新日志发布与社区互动** | 富文本编辑并发布整合包更新日志，自动同步至游戏内 **PixelMC-Hub（旅人手册）**，并在后台管理玩家点赞、留言回复与排行榜。 |
| **空服优雅重启** | 支持定时或预约空服自动重启与关服前倒计时播报，最大限度避免打断在线玩家游玩。 |
| **PixelMC 生态统一后台** | 原生提供扩展工作台，一套网页同时管理 **MemorialTitles（纪念称号）**、**DailyFortunes（每日一签）** 与 **WenZhou AI（问舟服务、知识库与记录）**。 |

## 支持版本与下载

Manager 仅需安装在**服务端**（本仓库为 Forge / NeoForge 与独立网页服务统一发布入口；Fabric 版本位于 [pixelmcmanager-fabric](https://github.com/PixelMC-Projects/pixelmcmanager-fabric)）：

| Minecraft | 加载器 / Java | 源码分支 |
| --- | --- | --- |
| `1.20.1` | Forge `47.3+` / Java 17 | [mc-1.20.1](https://github.com/PixelMC-Projects/pixelmcmanager-forge/tree/mc-1.20.1) |
| `1.21.1` | NeoForge / Java 21 | [neoforge/1.21.1](https://github.com/PixelMC-Projects/pixelmcmanager-forge/tree/neoforge/1.21.1) |

- 所有平台 JAR 与独立网页管理服务请前往 [Releases](https://github.com/PixelMC-Projects/pixelmcmanager-forge/releases) 获取。

## 进阶文档

- [跨模组接口规范](docs/模组接口规范.md) · [构建指南](BUILDING.md) · [重启守护说明](tools/RESTART_SUPERVISOR.md) · [第三方致谢](THIRD_PARTY.md)

---

<p align="center">
  原作者：<a href="https://github.com/PixelMC-Projects">zcpu · PixelMC</a> · 基于 <a href="LICENSE">Apache-2.0</a> 协议开源
</p>
