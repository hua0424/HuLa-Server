# Aichat V2 服务端

对应 [huaaichat/aichatoverview#536](https://github.com/huaaichat/aichatoverview/issues/536)和 [huaaichat/aichatoverview#537](https://github.com/huaaichat/aichatoverview/issues/537)。设计来源为伞仓 `master` 上的 [V2 冻结设计](https://github.com/huaaichat/aichatoverview/tree/d422c931b29da7b8e0d0d1120bcbaefa426f7388/docs/design/aichat-v2-refactor)。本仓库根目录独立构建 Spring Boot 3.4 / Java 21 的 `all` 镜像（Maven 制品路径保持 `target/aichat-server-v2.jar`）。HTTP 与 Netty 分别监听，`/ws/chat` 和 `/ws/plugin` 共用每个副本的 Netty 监听器。

## Redis 聊天窗口（#578）

消息存储和发布遵循 [ADR-0014](https://github.com/huaaichat/aichatoverview/blob/74f6283e031d4b81ee4f0ae52b2cdf72cc1798ee/docs/adr/0014-redis-chat-history.md)。单机 Redis 中每条消息独立保留最多 1800 秒，每房超过 12 条时裁至 10 条。按发送人和 clientMessageId 保存 86400 秒的无正文回执。隔离测试可通过 Spring 属性 `aichat.chat.message-seconds`、`aichat.chat.receipt-seconds` 缩短时间，`aichat.chat.trim-trigger`、`aichat.chat.keep-count` 调整裁剪阈值。两个副本配置须一致。

HTTP 201 表示受理。仅 `chat.broker_ack` 的 SEND_OK 表示 Broker 确认，未确认的普通消息不补发。控制事件继续走 SQL Outbox。历史页的 `historyStartSeq` 标明从本页上界起连续扫描的下界，无法证明时显式返回 null。Redis 故障不回查旧表。首次成功回复需要窗口可写，已提交结果重放和无气泡终态不依赖该窗口。

切换前停止写入，排空正文发布积压，核对有效回执、附件及任务，确认兼容客户端后统一切换。V3 新列允许旧写入。若旧任务没有发送键，须在切换前核实其身份，未核实期间同房间、触发者、成员代次和目标的任务拒绝重新启动。回退保留高水位、任务和剩余回执期限，不能直接切回省略覆盖字段的旧读接口。

## 本地启动

在本目录运行。复制示例后填写独立的开发密码、内部 RPC 密钥和边缘代理密钥。

```sh
(umask 077 && cp env/aichat-v2.env.example .env)
scripts/v2-up.sh --build
scripts/v2-split-verify.sh
```

Compose 使用独立的 `aichat-v2-dev` 项目、桥接网络与命名卷。MySQL 5.7.41 以 `linux/amd64` 运行。Redis 保存一次性票据、各连接与副本路由，RocketMQ 4.9.4 转发已提交消息。一次性 mq-init 在副本启动前创建开发 topic。开发 broker 的数据目录在容器内，删除容器时清除。MySQL 和 MinIO 管理凭据只用于对应依赖容器或初始化容器。应用使用本库账号和私有对象桶的前缀级读写账号。

| 用途 | 宿主机默认绑定 | 容器端口 |
| --- | --- | --- |
| Nginx 分流入口 | `127.0.0.1:28086` | 8088 |
| 副本 A、B HTTP 直连 | `127.0.0.1:28180`、`127.0.0.1:28181` | 8080 |
| 副本 A、B WS 直连 | `127.0.0.1:29182`、`127.0.0.1:29183` | 8081 |
| MinIO 冒烟 | `127.0.0.1:29000` | 9000 |

开发端口由 `env/aichat-v2.env.example` 中的 `V2_*` 参数覆盖。跑指定镜像时设置 `V2_IMAGE` 并执行 `scripts/v2-up.sh --no-build`。停止时运行 `scripts/v2-down.sh`，下次启动沿用卷。复测空库可以用新 Compose 项目名和一组空闲绑定端口。

脱离 Compose 运行镜像时，通过 `SERVER_PORT` 和 `AICHAT_WS_PORT` 设置监听端口，通过 `AICHAT_INSTANCE_ID` 标记副本。配置 `SPRING_DATASOURCE_URL`、`SPRING_DATASOURCE_USERNAME`、`SPRING_DATASOURCE_PASSWORD`，以及 `AICHAT_STORAGE_ENDPOINT`、`AICHAT_STORAGE_ACCESS_KEY`、`AICHAT_STORAGE_SECRET_KEY`、`AICHAT_STORAGE_BUCKET`。应用桶由环境预先创建，权限限定在该桶及 `attachments/`、`avatars/`。Compose 为 Flyway 配置启动连接重试，适用于数据库初次就绪期间的短暂连接失败。测试机的专用 MySQL 空库、源 IP 限制、MinIO 地址及凭据由联调环境提供。

普通房间附件的有效期由 `AICHAT_ATTACHMENT_TTL_SECONDS` 设置，默认 `259200`（72 小时）。应用启动时要求该值为 `1` 至 `2147483647` 的十进制整数。联调用 `300`（5 分钟）时，给两个副本注入同一环境变量并重建容器。使用 Compose 时，在覆盖文件的 `replica-a.environment` 和 `replica-b.environment` 中分别注入。配置只影响新上传的普通附件，读取和清理使用每条记录存储的到期时间。头像走独立存储路径，无此有效期。

## 后端验收

`GET /health/live` 与 `GET /health/ready` 返回 HTTP 200 和 `{"status":"UP"}`。探针未通过时返回 503 和 `{"status":"DOWN"}`。就绪检查覆盖应用状态、Netty 监听与 MySQL 连通。API 前缀的路由检查用未注册路径验证 404、错误结构及请求 ID。路径冒烟覆盖两个 WS 路由的 HTTP 101。在 M1 私聊路径中，`/ws/chat` 升级后须发送 `ws.auth`，服务端核销 REST 签发的单次票据。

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

## M1 真人私聊与双副本验证

联调环境给每个副本设置唯一的 `AICHAT_INSTANCE_ID` 和仅集群内可达的 `AICHAT_INTERNAL_ENDPOINT`。两副本使用同一个 `AICHAT_INTERNAL_SECRET`、MySQL、`SPRING_DATA_REDIS_HOST`、`AICHAT_MQ_NAMESERVER`、`AICHAT_MQ_TOPIC` 和 `AICHAT_MQ_GROUP`。联调先在 Broker 建 topic；边缘代理仅开放 `/api/v2`、`/health` 和 WS 路由。可信边缘代理与应用使用独立的 `AICHAT_PROXY_SECRET`，Compose 从 `V2_PROXY_SECRET` 注入。Nginx 用其 TCP 对端地址覆盖 `X-Aichat-Client-IP`，并重新设置 `X-Aichat-Proxy-Secret`。应用仅在验证代理密钥后使用该地址限速，其余请求使用应用收到的 TCP 对端地址。生产为 Nginx 和应用注入同一代理密钥，并为内部 WS RPC 使用另一个密钥。

`AICHAT_H5_ORIGINS` 是实际浏览器入口的逗号分隔白名单。H5 Cookie 默认启用 Secure，只有本地 HTTP 样本环境使用 `V2_H5_COOKIE_SECURE=false`。

本机样本脚本依赖 Python 3 和 `websocket-client==1.8.0`。脚本每次生成两组独立的账号和房间。A 组预置顺序固定的 55 条文本，B 组验证切号隔离。`--fixtures` 可将本次账号和随机密码保存在权限为 0600 的新文件中，文件应位于仓库之外。

```sh
scripts/v2-m1-sample.py --development-http --fixtures /tmp/m1-fixture.json
```

使用空白 Compose 项目和独立端口时，通过脚本的 `--edge`、`--http-a`、`--http-b`、`--ws-a` 和 `--ws-b` 指定入口。故障验收可附加 `--compose-project v2-537-verify --compose-env /临时目录/v2-verify.env`。该模式仅用于一次性环境。它会核对 Redis 回执、两张旧表零新增及 Broker 确认，停止并恢复 Redis，再验证副本排空和重连。服务端日志和脚本标准输出记录关联标识。凭据单独保存在样本文件中。

## H5 同源模板

前端构建使用相对 base `./` 和 Hash 路由。将外部前端构建目录通过 `V2_H5_DIR` 挂载。目录使用各自的 `index.html`，缺失静态路径返回 404。浏览器使用同源根路径 `/api/v2`、`/ws/chat`、`/ws/plugin`，Nginx 保留客户端 Origin。运行检查脚本时可用 `V2_ORIGIN` 指定实际入口 Origin。模板日志在 [evidence](evidence/) 中单列，来自运维交接时的模拟上游。真实镜像验收覆盖后端路由和探针。

## 停止

`scripts/v2-down.sh` 按当前 Compose 项目停止服务并保留卷。

## M2 隔离验收

在一次性 Compose 项目启动两个 all 副本，使用独立端口、网络、数据库、MQ topic/group 和对象桶。默认保留通知裸 ID 输出。仅在 A/B 均能读取两种游标后，将两个副本的 `V2_NOTIFICATIONS_V2_ENABLED` 设为 `true`，再运行 `scripts/v2-m2-sample.py`。该脚本只接受带端口的环回地址，创建新账号并测试群事件、会员代次、游标兼容、附件绑定、Range 和两层 413。传入 `--enabled-aiclaw`、`--disabled-aiclaw` 可验证预先放入一次性数据库的实例样本。脚本使用与 M1 样本相同的 Python `websocket-client`。

`M2MaintenanceDatabaseTest` 仅在提供 `V2_M2_DISPOSABLE_JDBC_URL`、`V2_M2_DISPOSABLE_JDBC_USER` 和 `V2_M2_DISPOSABLE_JDBC_PASSWORD` 的一次性已迁移 MySQL 5.7 上启用。该测试写入和清除专用记录，要求单独的样本身份。它用同一批固定 DB UTC 时间验证精确边界和清理重试。

`AcceptedGroupTaskDatabaseTest` 还需要 `V2_DISPOSABLE_REDIS_PORT` 指向同一隔离项目映射到 127.0.0.1 的 Redis 端口。配置以上变量及 MinIO 测试变量后执行 `mvn -B -ntp test` 并检查跳过数。完成后在该项目执行 `docker compose -p <项目名> -f docker-compose.dev.yml down -v`。

对象存储应用身份只在 `attachments/` 下列举。要求存储端回收进程退出后留下的未完成 multipart。完整对象由应用按同一前缀分批回收，上传和登记的限时短于孤儿宽限。

### 附件有效期验收

从本目录运行 `scripts/v2-attachment-ttl-check.py <本机候选镜像>`。使用 Python 3.9+ 和支持 `!override` 的 Docker Compose 2.24.4+，预先准备本文件所用 Compose 的 MySQL、Redis、RocketMQ 和 MinIO 镜像。脚本创建随机项目和环回端口，退出时移除本次项目及卷。JSON 日志记录 A/B 默认、300 秒和恢复默认三段的上传及原到期时间、自然等待到期后的双副本读取、头像对照和非法配置的启动退出。MySQL 只读查询单独验证已存到期值的前 1ms 与等号判定。
