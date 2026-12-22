# CLAUDE.md

本文件说明 `HuLa-Server` 的根目录构建、架构与协议约定。跨组件质量判据见伞仓 `../docs/agents/verification.md`；部署与运维示例是操作参考，不代表已取得目标环境写入授权。

## Overview

`HuLa-Server`（Java 根包 `io.huaaichat`）是 Aichat 服务端工程，基于 Spring Boot 3.4 / Java 21、Netty、MySQL（JDBC + Flyway）、Redis、RocketMQ 4.9.4 与 MinIO 对象存储构建，采用单仓根目录结构打包单个 `all` 可执行镜像。

## Repository Layout

- `pom.xml` — 单模块 Maven 工程（`groupId=io.huaaichat`，`artifactId=aichat-server-v2`，`finalName=aichat-server-v2`，输出制品 `target/aichat-server-v2.jar`）。
- `Dockerfile` — 两阶段构建（Maven + Temurin 21 JRE），保留 `ARG VCS_REF` / `org.opencontainers.image.revision` 标签、运行用户 `10001:10001`、端口 `8080`（HTTP）与 `8081`（Netty WS）。
- `src/main/java/io/huaaichat/` — 入口类 `AichatApplication` 以及 `api/`、`attachment/`、`ws/` 模块。
- `src/main/resources/` — `application.properties`、Flyway 迁移脚本 `db/migration/V1..V3*.sql`（已上线迁移严禁改动原名原文）、Redis Lua 脚本 `redis/*.lua`。
- `src/test/java/io/huaaichat/` — 单元测试与可选隔离数据库/MinIO 集成测试。
- `docker-compose.dev.yml`、`nginx/`、`env/`、`scripts/`、`evidence/` — 本地隔离双副本开发/验收编排、边缘 Nginx 模板、示例环境变量、验证脚本与留痕文档。

## Build & Test Commands

```bash
# 全量编译、测试与打包（制品：target/aichat-server-v2.jar）
mvn -B -ntp clean package

# 仅执行自动化测试
mvn -B -ntp test

# 构建根目录 Docker 镜像（注入 revision）
docker build --build-arg VCS_REF="$(git rev-parse HEAD)" -t aichat-v2:dev .
```

测试范围以当前源码、POM 与实际运行输出为准：
- 默认 `mvn test` 运行离线单测；依赖一次性隔离 MySQL / Redis / MinIO 的测试类（`ObjectStorageTest`、`M2MaintenanceDatabaseTest`、`AcceptedGroupTaskDatabaseTest`、`AiclawAdmissionDatabaseTest`）在未提供对应隔离环境变量时自动跳过。
- 构建成功不能替代运行时探针、双副本联调与 Flyway 迁移实测。

## Runtime Contract & Ports

- **HTTP 端口**：默认 `8080`（`SERVER_PORT`），提供 `/api/v2/**`、`/health/live`、`/health/ready`。
- **WebSocket 端口**：默认 `8081`（`AICHAT_WS_PORT`），单 Netty 监听器同时承载 `/ws/chat` 与 `/ws/plugin`（协议 `v:2`）。
- **边缘代理与内部通信**：
  - 可信边缘代理（Nginx）通过 `AICHAT_PROXY_SECRET` 认证并透传 `X-Aichat-Client-IP`；应用强制 `server.forward-headers-strategy=none`。
  - 双副本通过 `AICHAT_INSTANCE_ID`、`AICHAT_INTERNAL_ENDPOINT`、`AICHAT_INTERNAL_SECRET` 及 Redis 路由表与 RocketMQ 协同投递。
- **消息窗口与回执**：聊天窗口与 24h 发送回执保存在 Redis（`aichat:v2:` 前缀），控制事件继续走 SQL Outbox；详见 [README.md](README.md)。
- **AI 能力（aiclaw）**：通过 `AICHAT_AICLAW_MODE`（默认 `DIRECT_ONLY`）与 `AiclawPolicy` 控制准入，经 `/ws/plugin` 与插件端通信，不引入服务端直连 LLM。
- **Flyway 迁移**：`src/main/resources/db/migration/` 下的既有迁移文件（`V1__init_aichat_v2.sql`、`V2__index_message_receipt.sql`、`V3__aiclaw_task_trigger_dedup.sql`）必须保持原名原文与校验和不变；生产/隔离环境可设 `SPRING_FLYWAY_ENABLED=false` 由单次迁移任务先执行。

## Local Isolated Compose

参考 [README.md](README.md) 使用独立 Compose project name 与空闲回环端口启动双副本和 MySQL/Redis/RocketMQ/MinIO 依赖。本地测试完成后务必停止并清理本次新建的临时容器、卷与网络，严禁触碰共享环境或他人容器。
