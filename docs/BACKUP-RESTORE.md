# 商城全量数据本地灾备与还原

主站超级管理员可在「网站设置 → 数据备份」开启备份、设置密码，并将加密包保存到本机。请将备份密码、各代旧密码和原生产私有环境文件分别妥善保管。修改密码只影响之后生成的文件。浏览器显示保存完成或下载列表显示完成后，再移走备份文件。

`database.dump` 包含商城数据库的所有 schema、表、序列及 Flyway 历史。数据库使用同一 PostgreSQL 快照计量、导出两遍。媒体按导出时的文件内容读取。需要数据库与附件严格对应时，在无上传、删除及后台媒体处理的窗口执行备份。导出仅递归读取两个配置的媒体根目录，跳过符号链接及 `.env`、`.env.*` 文件。数据库账号、集群角色、宿主机配置和独立服务需要单独恢复。

## 1. 在新服务器解密并解包

使用可信来源的完整备份、新建的私有工作目录，以及支持 PBKDF2 的 OpenSSL。将下面的路径换成实际文件名。OpenSSL 会提示输入生成该文件时的备份密码。

```sh
set -eu
umask 077
BACKUP=/path/to/myshop-backup-YYYYMMDD-HHmmss.tar.gz.enc
work=$(mktemp -d)
cd "$work"
openssl enc -d -aes-256-cbc -pbkdf2 -iter 100000 -md sha256 \
  -in "$BACKUP" -out backup.tar.gz
gzip -t backup.tar.gz
tar -xzf backup.tar.gz
cat manifest.json
pg_restore --list database.dump > /dev/null
```

核对备份时间、git SHA（如有）、PostgreSQL 版本及 `include_media`。任何命令失败都应停止。清单记录的加密方式使用 CBC，完整性检查可发现下载截断或文件损坏，文件来源仍需独立确认。

## 2. 还原数据库

准备与原 PostgreSQL 主版本一致的新实例（当前生产为 16）及对应版本客户端，预建商城数据库角色。保持新服务器 API 和后台任务停止。示例在新实例创建空数据库，使用该库的所有者执行还原。通过交互提示或权限为 0600 的 `.pgpass` 提供数据库密码。

```sh
export PGHOST=127.0.0.1 PGPORT=5432 PGUSER=myshop PGDATABASE=myshop
createdb --template=template0 --owner="$PGUSER" "$PGDATABASE"
pg_restore --exit-on-error --single-transaction --no-owner --no-privileges \
  --dbname="$PGDATABASE" database.dump
psql -X -v ON_ERROR_STOP=1 -c \
  'SELECT version, success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1'
```

示例将恢复对象归属到当前商城角色；如另有数据库角色和自定义授权，按原环境补齐。核对关键表（例如订单、用户、商品）及预期记录。

## 3. 恢复媒体、密钥和应用

若 `manifest.json` 中 `include_media` 为 `true`，在新服务器为两个目录准备独立的空挂载位置。共享服务器部署使用 `MYSHOP_DATA_ROOT/uploads` 与 `MYSHOP_DATA_ROOT/private-uploads`。常规部署使用 `UPLOAD_HOST_PATH` 与 `PRIVATE_UPLOAD_HOST_PATH`。将以下变量替换为对应的绝对路径，在解包目录执行。

```sh
public_dest=/actual/new/data/uploads
private_dest=/actual/new/data/private-uploads
sudo install -d -m 0750 -o 10001 -g 10001 "$public_dest" "$private_dest"
sudo rsync -a --chown=10001:10001 --chmod=D750,F640 uploads/ "$public_dest/"
sudo rsync -a --chown=10001:10001 --chmod=D750,F640 private-uploads/ "$private_dest/"
```

核对 API 容器内挂载目标 `/app/uploads` 和 `/app/private-uploads`（或原配置的 `UPLOAD_PATH`、`PRIVATE_UPLOAD_PATH`），保持私有目录仅供已授权的 API 读取。若 `include_media=false`，请从独立媒体副本恢复数据库中引用的文件。

启动前恢复原私有 `.env` 和相关配置，尤其是 **SUPPLIER_MASTER_KEY**（用于供应商密钥及已存备份密码）、**JWT_SECRET**、数据库连接信息及支付、域名配置。数据库角色密码须与新实例匹配。备份包中没有宿主机私有环境文件。

使用与备份版本匹配的 MyShop 镜像启动，检查 API 健康、超级管理员登录、历史订单及公开图片、私有附件的授权读取。确认验收完成后清理新服务器上本次解密工作目录内的明文压缩包、数据库快照与媒体副本，保留原加密备份。
