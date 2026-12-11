# M3 后端隔离验证

后端基线为 `7766f6cf70c3dae0f883c4d04d86256d7e0bc165`。规格取自伞仓 master `c7d51e4bfe6a857506415366115eb0213e4fa5ed` 的 01 §5、02 §二至三、03 §2.4 和 §4.3、04 T05/T06/T07/T10。使用 Node 24 启动 #550 的 `tools/plugins-mock`。squash 提交 `7407dfaa717c204e96af1879fdc496c3c2243e85` 与 #543 验证头 `d466338098a59747b430a5d1a205c2fc7ff9ff70` 的夹具树均为 `373d70e37e4b6ac59722acb5b7133967c0cf7ad7`。

## 复跑

从 HuLa-Server 根目录运行。使用新的 `v2-m3-544` Compose 项目和独立的 MySQL、Redis、RocketMQ、MinIO 卷与凭据。参考 `env/aichat-v2.env.example` 生成权限为 `0600` 的环境文件。该文件设置 `V2_REPLICA_A_PORT=30480`、`V2_REPLICA_B_PORT=30481`、`V2_REPLICA_A_WS_PORT=30482`、`V2_REPLICA_B_WS_PORT=30483`、`V2_EDGE_PORT=30486`、`V2_MINIO_PORT=30490`，并为本地 H5 样本设置 `V2_H5_ORIGINS=http://127.0.0.1:30486` 和 `V2_H5_COOKIE_SECURE=false`。M2 样本需要 `V2_NOTIFICATIONS_V2_ENABLED=true`。30484 和 30485 用于夹具 HTTP / WebSocket 代理。

```sh
export V2_M3_ENV=/absolute/path/to/isolated.env
export V2_M3_MOCK=/absolute/path/to/fixed/tools/plugins-mock
set -a
source "$V2_M3_ENV"
set +a
export V2_BUILD_SHA="$(git rev-parse HEAD)"
docker compose --env-file "$V2_M3_ENV" -p v2-m3-544 -f aichat-server-v2/docker-compose.dev.yml up -d --build --wait --wait-timeout 360
(cd "$V2_M3_MOCK" && npm ci && npm test)
python3 -m venv /tmp/v2-m3-python
/tmp/v2-m3-python/bin/pip install 'PyMySQL==1.1.2' 'websockets==16.0' requests redis websocket-client
/tmp/v2-m3-python/bin/python -u aichat-server-v2/scripts/v2-m3-sample.py > m3-replay.jsonl
```

重放经固定 mock 的 `npm start` 入口。测试代理通过公开控制 API 注入 ACK、回执和快照丢帧，日志仅记录合成样本的 HTTP 状态、帧类型、代次、请求 ID、启动次数和数据库终态计数。重放会停止并恢复隔离的 replica-b，并通过 Docker bridge IP 检查任务账本和 Redis 心跳。4 小时长任务和 2 小时撤权测试使用 mock 时钟。180 秒待确认和 72 小时附件到期分别通过隔离的 Redis 心跳时间及附件到期时间测试准入边界。

M1/M2 回归使用仓库的 `scripts/v2-m1-sample.py`、`scripts/v2-m2-sample.py`，将 `--edge`、`--http-a`、`--http-b`、`--ws-a`、`--ws-b` 指向上述五个入口，其中 WebSocket URL 追加 `/ws/chat`。M1 使用 `--development-http`。Java 测试使用 JDK 21 和 `mvn -B -ntp -f aichat-server-v2/pom.xml test`。启用现有 MySQL 与 MinIO 测试时，将 `V2_M2_DISPOSABLE_JDBC_*` 和 `AICHAT_STORAGE_*` 指向同一套隔离依赖。

## 权限差集

| 表 | M3 运行账户新增用途 |
| --- | --- |
| `aiclaw_instance` | 新增 `INSERT`。沿用读取与行锁所需权限，增加实例资料、密钥、启用状态和路由代次的 `UPDATE`。 |
| `aiclaw_task` | 新增 `SELECT`、`INSERT`、`UPDATE`。 |
| `account`、`login_session`、`room`、`chat_message`、`outbox_event` | 沿用已有表级操作权限。 |

V1/V2 迁移保持原样。附件复用现有桶权限。T10 的热点压测、生产部署和回退验收属于后续范围。

R1 定向重放使用同一入口并追加 `--direct-only`。先验证启用的在线和离线 aiclaw 私聊、发送回执和终态幂等、屏蔽后的任务权限，再分别核对停用和软删后的新键与旧键。拒发前后比较房间序号、消息、回执、任务与 Outbox 行数，并重新读取原历史。普通真人 DIRECT 和群内显式 @ 一并回归。R1 复用既有表级操作权限，V1/V2 保持原样。
