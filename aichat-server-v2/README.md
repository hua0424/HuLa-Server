# Aichat V2 后端基座

对应 [huaaichat/aichatoverview#536](https://github.com/huaaichat/aichatoverview/issues/536)。设计来源为伞仓 `master` 上的 [V2 冻结设计](https://github.com/huaaichat/aichatoverview/tree/d422c931b29da7b8e0d0d1120bcbaefa426f7388/docs/design/aichat-v2-refactor)。本目录独立构建 Spring Boot 3.4 / Java 21 的 `all` 镜像。HTTP 与 Netty 分别监听，`/ws/chat` 和 `/ws/plugin` 共用每个副本的 Netty 监听器。

## 本地启动

在本目录运行。复制示例后填写四项独立的开发密码。

```sh
(umask 077 && cp env/aichat-v2.env.example .env)
scripts/v2-up.sh --build
scripts/v2-split-verify.sh
```

Compose 使用独立的 `aichat-v2-dev` 项目、桥接网络与命名卷。MySQL 5.7.41 以 `linux/amd64` 运行。Redis 与 RocketMQ 4.9.4 供后续业务接入。开发 broker 的数据目录在容器内，删除容器时清除。MySQL 和 MinIO 管理凭据只用于对应依赖容器或初始化容器。应用使用本库账号和私有对象桶的前缀级读写账号。

| 用途 | 宿主机默认绑定 | 容器端口 |
| --- | --- | --- |
| Nginx 分流入口 | `127.0.0.1:28086` | 8088 |
| 副本 A、B HTTP 直连 | `127.0.0.1:28180`、`127.0.0.1:28181` | 8080 |
| 两个 WS 路由 | 经 Nginx 入口 | 同一个 8081 |
| MinIO 冒烟 | `127.0.0.1:29000` | 9000 |

开发端口由 `env/aichat-v2.env.example` 中的 `V2_*` 参数覆盖。跑指定镜像时设置 `V2_IMAGE` 并执行 `scripts/v2-up.sh --no-build`。停止时运行 `scripts/v2-down.sh`，下次启动沿用卷。复测空库可以用新 Compose 项目名和一组空闲绑定端口。

脱离 Compose 运行镜像时，通过 `SERVER_PORT` 和 `AICHAT_WS_PORT` 设置监听端口，通过 `AICHAT_INSTANCE_ID` 标记副本。配置 `SPRING_DATASOURCE_URL`、`SPRING_DATASOURCE_USERNAME`、`SPRING_DATASOURCE_PASSWORD`，以及 `AICHAT_STORAGE_ENDPOINT`、`AICHAT_STORAGE_ACCESS_KEY`、`AICHAT_STORAGE_SECRET_KEY`、`AICHAT_STORAGE_BUCKET`。应用桶由环境预先创建，权限限定在该桶及 `attachments/`、`avatars/`。Compose 为 Flyway 配置启动连接重试，适用于数据库初次就绪期间的短暂连接失败。测试机的专用 MySQL 空库、源 IP 限制、MinIO 地址及凭据由联调环境提供。

## 后端验收

`GET /health/live` 与 `GET /health/ready` 返回 HTTP 200 和 `{"status":"UP"}`。探针未通过时返回 503 和 `{"status":"DOWN"}`。就绪检查覆盖应用状态、Netty 监听与 MySQL 连通。API 前缀的路由检查用未注册路径验证 404、错误结构及请求 ID。两个 WS 路径的验收以 101 及正确的握手响应头为准。业务会话、WS ticket 及帧认证归后续任务。

在空库启动两个副本后，Flyway 通过数据库锁串行执行同一迁移。以下查询验收表数与记录。

```sh
docker compose -f docker-compose.dev.yml exec -T mysql sh -c \
  'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u"$MYSQL_USER" "$MYSQL_DATABASE"' <<'SQL'
SELECT VERSION();
SELECT COUNT(*) AS business_tables FROM information_schema.tables
 WHERE table_schema=DATABASE() AND table_name <> 'flyway_schema_history';
SELECT installed_rank, version, script, success FROM flyway_schema_history;
SQL
```

MinIO 冒烟复用同一个存储适配器。将 `AICHAT_STORAGE_ENDPOINT` 指向本机 MinIO 冒烟端口，通过环境注入该桶的应用访问密钥及桶名，然后运行 `mvn -B -ntp -Dtest=ObjectStorageTest test`。测试在两个前缀下以同一对象 ID 分别上传并读取不同内容，再清理对象。运行 `scripts/v2-minio-policy-check.sh` 验证应用账号无法写入前缀外路径，并验证匿名请求无法读取私有对象。

实测记录见 [后端 Compose 验收](evidence/compose-verification.md)。aihost 采用[单次迁移操作](evidence/flyway-aihost.md)，应用副本启动时关闭 Flyway。

## H5 同源模板

前端构建使用相对 base `./` 和 Hash 路由。将外部前端构建目录通过 `V2_H5_DIR` 挂载。目录使用各自的 `index.html`，缺失静态路径返回 404。浏览器使用同源根路径 `/api/v2`、`/ws/chat`、`/ws/plugin`，Nginx 保留客户端 Origin。运行检查脚本时可用 `V2_ORIGIN` 指定实际入口 Origin。模板日志在 [evidence](evidence/) 中单列，来自运维交接时的模拟上游。真实镜像验收覆盖后端路由和探针。

## 停止

`scripts/v2-down.sh` 按当前 Compose 项目停止服务并保留卷。
