# #536 aihost 单次 Flyway 操作

候选时段为 12/11 14:00–14:30（北京时间），由阿峻在已确认的 aihost 隔离网络、专用库和执行窗口内操作。峰哥报告专用空库和账号已就绪。执行前仍需核验入口及库身份。宿主的 13306 继续绑定回环。已授权 SSH 隧道可用于访问验证，迁移容器直接使用隔离 Compose 网络内的 MySQL 服务 DNS 和 3306。现场凭据由授权渠道交接。

## 权限与前置条件

由库管理员针对预建的 `aichat_v2` 库及已核准的迁移来源授予权限。以下用占位的账号与来源说明范围。V1 和历史表建表需要 CREATE，读取迁移记录和写入结果需要 SELECT 与 INSERT。这三项在本地隔离库足以执行 V1。Flyway 历史表有主键，最小权限账户下未生成可选的 success 辅助索引。

```sql
GRANT SELECT, INSERT, CREATE ON `aichat_v2`.*
  TO 'v2_migrator'@'<approved-network-source>';
```

使用现有授权账号前复核来源和权限。两副本使用独立运行账号，并设置 `SPRING_FLYWAY_ENABLED=false`。本仓开发 Compose 对应 `V2_FLYWAY_ENABLED=false`。保持两副本停止，直到迁移后的表数和历史记录均已核验。

## 命令

从仓库根目录执行（原 `aichat-server-v2/` 目录已上移至根）。设 `V2_NETWORK` 为隔离 Compose 网络名。准备两个权限为 0600 的文件，路径分别放入 `FLYWAY_ENV_FILE`、`MYSQL_ENV_FILE`。前者含 `FLYWAY_URL`、`FLYWAY_USER`、`FLYWAY_PASSWORD`，后者含 `MYSQL_HOST`、`MYSQL_PORT`、`MYSQL_USER`、`MYSQL_PWD`。`FLYWAY_URL` 使用 `jdbc:mysql://<network-mysql-dns>:3306/aichat_v2?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`，两个文件指向同一目标。使用 Bash 运行下列命令，将终端结果按前、后两段归档。

```bash
set -euo pipefail
: "${V2_NETWORK:?}" "${FLYWAY_ENV_FILE:?}" "${MYSQL_ENV_FILE:?}"
sql() {
  docker run --rm -i --network "$V2_NETWORK" --env-file "$MYSQL_ENV_FILE" mysql:5.7.41 \
    sh -c 'mysql --batch --skip-column-names -h"$MYSQL_HOST" -P"$MYSQL_PORT" -u"$MYSQL_USER" aichat_v2'
}

before=$(sql <<'SQL'
SELECT VERSION(), DATABASE(), COUNT(*) FROM information_schema.tables
 WHERE table_schema=DATABASE();
SQL
)
printf 'Before (version/schema/objects)\t%s\n' "$before"
[[ "$before" == $'5.7.41\taichat_v2\t0' ]]
sql <<'SQL'
SELECT PRIVILEGE_TYPE FROM information_schema.SCHEMA_PRIVILEGES
 WHERE TABLE_SCHEMA=DATABASE() ORDER BY PRIVILEGE_TYPE;
SQL

docker run --rm --network "$V2_NETWORK" --env-file "$FLYWAY_ENV_FILE" \
  --mount "type=bind,src=$PWD/src/main/resources/db/migration,dst=/flyway/sql,readonly" \
  flyway/flyway:10.20.1 -connectRetries=6 -createSchemas=false -cleanDisabled=true migrate

tables=$(sql <<'SQL'
SELECT COUNT(*) FROM information_schema.tables
 WHERE table_schema=DATABASE() AND table_name <> 'flyway_schema_history';
SQL
)
history=$(sql <<'SQL'
SELECT installed_rank, version, script, success FROM flyway_schema_history ORDER BY installed_rank;
SQL
)
printf 'After (business tables)\t%s\n' "$tables"
printf 'After (rank/version/script/success)\t%s\n' "$history"
[[ "$tables" == 15 && "$history" == $'1\t1\tV1__init_aichat_v2.sql\t1' ]]
```

核验通过后，使用关闭 Flyway 的配置启动双副本，复查历史表仍只有同一条记录。关闭 Flyway 的应用只检查数据库连通性，由此操作的后置 SQL 作为上线前的 schema 门禁。迁移退出非零或取证条件不符时暂停启动，保留脱敏错误与已建对象清单，由库管理员检查现场。凭据或密码哈希不进入 Flyway 日志摘录、PR 或 Issue。

Flyway CLI 的本地校验镜像为 `flyway/flyway:10.20.1`，镜像摘要为 `sha256:88dfed741ab3f5604140e8106ad837579e0ff2efe53bf60a78b79ba6a851a658`。若现场同时需要不可变镜像引用，可在命令中使用该摘要。

## 本地隔离方案实测

另建专用本地 MySQL 5.7.41 空库，使用只具备 CREATE、INSERT、SELECT 三项库级权限的迁移账号，在隔离网络运行上面的 Flyway CLI 版本。一次 `migrate` 应用 V1 后，SQL 得到 15 张业务表和 `1 / 1 / V1__init_aichat_v2.sql / 1`。设置 `V2_FLYWAY_ENABLED=false` 启动两个真实镜像副本，两副本日志无 Flyway 初始化或执行行，历史记录与启动前逐字相同。两个定向探针及 Nginx 路由验证通过，12 次成功探针分流为 A 6 次、B 6 次。
