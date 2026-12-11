# #536 后端 Compose 验收

2026-12-10 北京时间，本机隔离开发环境。设计来源是伞仓 master 的 `d422c931b29da7b8e0d0d1120bcbaefa426f7388`，任务与交付见 [#536](https://github.com/huaaichat/aichatoverview/issues/536) 和 [HuLa-Server PR #137](https://github.com/hua0424/HuLa-Server/pull/137)。

## 镜像与入口

| 项目 | 实测 |
| --- | --- |
| 应用构建提交（OCI revision） | `2a1e8b7ce731fb6f301da589c244ea7539fd6481` |
| 本机构建 tag | `aichat-v2:2a1e8b7ce731` |
| OCI index digest（两个容器同值） | `sha256:1f3b216f53e8be23643a9b877fa370da7b7373f5511a62eb8098369321d9e898` |
| Linux amd64 manifest digest | `sha256:0c8b599d98cfc2e826c9432031a846e886d0d4055739aed8d14adc9e6738d699` |
| 运行时 | Spring Boot 3.4.13、Java 21.0.13.1、Flyway 10.20.1 |
| 端口 | 每副本 HTTP 8080、Netty WS 8081，入口 28086，HTTP 直连 28180 / 28181，MinIO 冒烟 29000，宿主机默认回环 |
| 隔离依赖 | MySQL 5.7.41、Redis 7、RocketMQ 4.9.4 NameServer/Broker、MinIO 独立部署 |

镜像用于本机 Compose，构建标签与摘要来自 Docker BuildKit。最终 PR 中追加了 Compose 探针、Nginx 分流和验收文档，应用 Dockerfile、编译输入与构建提交相同。候选测试机的应用镜像分发和完整双副本联调等待接入。aihost 的 MinIO 隔离依赖结果在下文记录。

## 空库和迁移

启动前在 MySQL 5.7.41 的专用库中查询到 0 张表。两个副本分别执行 Flyway 启动检查，副本 A 的日志显示成功应用 1 条迁移，副本 B 显示 schema 已是最新版本。迁移后 SQL 摘要如下。

```text
mysql_version
5.7.41
business_tables
15
installed_rank	version	script	success
1	1	V1__init_aichat_v2.sql	1
ascii_bin_columns
63
non_ascii_id_key_digest_columns
0
```

两个副本分别记录 `Netty WebSocket listener bound on port 8081`。用第二套全新项目与空卷从一条 `scripts/v2-up.sh --no-build` 冷启动复跑。两副本曾在 MySQL 初次就绪期间重试，随后副本 B 应用 V1，副本 A 报告无迁移待执行。该库也得到 15 张业务表和 1 条成功迁移记录，12 次成功探针分流为 A 6 次、B 6 次。

## 真实镜像探针、路由与分流

```text
replica-a health/live 200 {"status":"UP"} requestId=smoke-replica-a-live instance=a
replica-a health/ready 200 {"status":"UP"} requestId=smoke-replica-a-ready instance=a
replica-b health/live 200 {"status":"UP"} requestId=smoke-replica-b-live instance=b
replica-b health/ready 200 {"status":"UP"} requestId=smoke-replica-b-ready instance=b
nginx health/live 200 {"status":"UP"} requestId=smoke-nginx-live instance=a
nginx health/ready 200 {"status":"UP"} requestId=smoke-nginx-ready instance=b
/api/v2 404 requestId=smoke-api-route instance=a error=NOT_FOUND
/api/v2/foundation-route-check 404 requestId=smoke-api-route instance=b error=NOT_FOUND
/ws/chat 101 Upgrade requestId=smoke-ws-chat origin=http://127.0.0.1:28086
/ws/plugin 101 Upgrade requestId=smoke-ws-plugin origin=http://127.0.0.1:28086
Successful /health/live responses: replica-a=6 replica-b=6
```

单独停掉本项目 MySQL 后，两个副本直连及 Nginx 均返回下列结果。恢复 MySQL 后再次跑通探针和路由验证。

```text
28180 /health/live {"status":"UP"}|200
28180 /health/ready {"status":"DOWN"}|503
28181 /health/live {"status":"UP"}|200
28181 /health/ready {"status":"DOWN"}|503
28086 /health/live {"status":"UP"}|200
28086 /health/ready {"status":"DOWN"}|503
```

`404 NOT_FOUND` 验证请求到达 HTTP 应用并符合错误体契约。两个 `101` 验证 WS Upgrade。业务端点与 WS ticket 核销归后续任务。

## MinIO 与日志

- 本地隔离容器使用 `ghcr.io/coollabsio/minio:RELEASE.2025-10-15T17-29-55Z`，摘要 `sha256:69b55a1c1c5dc285ce04db96689f5b2102317fc77a50680a1874ca6efd1c87f9`。容器内版本回显 `RELEASE.2025-10-15T17-29-55Z`。
- 对同一个随机对象 ID 分别写入 `attachments/`、`avatars/`，用应用账号读取并比对各自内容，最后删除并确认读失败。Maven 运行 2 项测试，失败、错误、跳过均为 0。
- `/minio/health/live` 返回 HTTP 200。`scripts/v2-minio-policy-check.sh` 确认应用凭据可以写入、读取及清理自建对象，应用凭据写入桶内授权前缀之外被拒，匿名读取仍存在的私有对象也被拒。
- 扫描 Compose 服务日志，对 4 个注入的密码或密钥精确匹配，命中数为 0。旧 `hula-server-runtime` 保持运行，本 PR 变更均在 `aichat-server-v2/`。

## aihost 联调验收方案

1. 峰哥在 aihost 用 `docker buildx imagetools inspect` 核实 `RELEASE.2025-10-15T17-29-55Z` 指向审批摘要。按 aihost 实际平台拉取 `ghcr.io/coollabsio/minio@sha256:69b55a1c1c5dc285ce04db96689f5b2102317fc77a50680a1874ca6efd1c87f9`，用 `docker image inspect` 记录 RepoDigest、OS/架构和镜像 ID，再将联调 Compose 固定到该摘要。本机验证平台为 `linux/amd64`。
2. GHCR 受阻时，使用现有同平台镜像 tar 交接。接收端先核对 tar 的 SHA-256，再 `docker load` 并核对交接方记录的镜像 ID 和平台。应用 Compose 引用刚核对过的本地镜像。Bitnami Legacy 仅为隔离备选，已有的容器报告版本为 `DEVELOPMENT.2025-05-24T17-08-30Z`，启用前单独核验其标签、摘要和平台。
3. MinIO `/minio/health/live` HTTP 200 记录为服务启动。另使用 V2 应用凭据和专用测试桶，在 `attachments/` 与 `avatars/` 分别创建对象、读取比对、清理自建对象，并验证无权限主体被拒绝。保留脱敏返回状态及镜像摘要。
4. 联调 Flyway 候选时段为 12/11 14:00–14:30（北京时间）。[单次迁移操作](flyway-aihost.md) 包含隔离网络内的命令、最小 grants、迁移前后取证，以及关闭双副本启动迁移的配置。双副本联调取证随镜像分发、专用库和 MinIO 实际接入核定，候选交接时间为 12/15 12:00（北京时间）。

本方案用于隔离开发联调。生产依赖另行确认。

## aihost 首选 MinIO 隔离实测

峰哥报告在 aihost 实测了 `ghcr.io/coollabsio/minio@sha256:69b55a1c1c5dc285ce04db96689f5b2102317fc77a50680a1874ca6efd1c87f9`，平台为 `linux/amd64`。专用桶 `aichat-v2` 的应用账号在 `checks/a/` 与 `checks/b/` 写入、读取、列举及删除自建对象均通过，清理后为空，访问其他桶返回 `AccessDenied`。这是 aihost 的独立 MinIO 依赖验证，应用镜像接入后另验 `attachments/`、`avatars/` 两个业务前缀。专用库迁移和完整双副本另行取证。

## aihost 隔离 MinIO 备选实测

峰哥报告在 aihost 核验了 `bitnamilegacy/minio@sha256:451fe6858cb770cc9d0e77ba811ce287420f781c7c1b806a386f6896471a349c`，平台为 `linux/amd64`，容器报告版本为 `DEVELOPMENT.2025-05-24T17-08-30Z`。测试 S3 端口为 19000，业务桶为 `aichat-v2`。应用账号写入、读取、列举及删除自建对象通过，访问第二测试桶被拒绝。该实测记录用于备选选型。Coollabs 仍为联调首选。

## H5 模板证据

运维交接的模拟上游日志保存在 [探针](template-check.log)、[静态资源](template-h5.log)、[分流](template-split.log) 和 [Origin](template-origin.log)。用最终 Nginx 配置另挂静态 fixture，验证根路径及子路径的相对资源和缺失资源的 404。峰哥也在模拟模板验证了目录、资源命中及缺失路径 404。

```text
/#/rooms/check document 200, relative asset /assets/app.js 200
/sub/#/rooms/check document 200, relative asset /sub/assets/app.js 200
/assets/missing.js HTTP 404
/sub/assets/missing.js HTTP 404
/login HTTP 404
```

Hash 片段保留在客户端，HTTP 静态文件验证不运行前端路由代码。真实 H5 客户端及测试机跨组件联调另行取证。

## 复跑

在独立模块目录按 [README](../README.md) 配置开发凭据，再用该构建提交或同一镜像及当前 Compose 执行。

```sh
scripts/v2-up.sh --no-build
scripts/v2-split-verify.sh
```
