# 考研书斋 · 对外部署套件（Docker 单机）

一套可直接拉起「MySQL 8 + 后端 8788 + 前端 Nginx」的编排，目标是让仓库 clone 下来就能在一台干净的 Linux 机器上对外提供服务，不必先在宿主机装 JDK 21 / Maven / Node / MySQL。

| 文件 | 作用 |
| --- | --- |
| `Dockerfile.backend` | 多阶段：`maven:3.9-eclipse-temurin-21` 打包 → `eclipse-temurin:21-jre-jammy` 运行；运行数据全挂 `/data` |
| `Dockerfile.frontend` | 多阶段：`node:22` 执行 `npm ci && npm run build` → `nginx:1.27-alpine` 托管 `dist` 并反代 `/api` `/uploads` `/reports` |
| `nginx.site.conf` | 站点配置：SPA 回退、SSE 不缓冲、上传 120MB、安全响应头、静态长缓存 |
| `docker-compose.yml` | 三服务编排 + 健康检查 + 数据卷；`db` 首启直接导入 `db/init` 的 V89 基线快照 |
| `.env.example` | 变量模板（数据库密码、owner 初始密码、AI 主密钥等），复制为 `.env` 使用 |
| 仓库根 `.dockerignore` | 裁剪构建上下文（node_modules、target、.git、运行数据等） |

## 1. 前置条件

- Linux（x86_64/arm64 均可），Docker Engine 24+ 与 Compose v2（`docker compose version` 可用）
- 建议 ≥ 2 核 / 4 GB 内存 / 20 GB 磁盘（后端镜像内含 Maven 依赖层，首次构建较慢）
- 一个指向本机的域名 + 证书（对外提供 HTTPS 时必需；纯 IP 访问可先跳过 TLS）

## 2. 首次部署

```bash
git clone https://github.com/fall-dust/kaoyan-studio.git && cd kaoyan-studio
cp deploy/docker/.env.example deploy/docker/.env
# 编辑 .env：填 DB_PASSWORD、DB_ROOT_PASSWORD、OWNER_PASSWORD、AI_SECRET（openssl rand -base64 32）
docker compose -f deploy/docker/docker-compose.yml --env-file deploy/docker/.env up -d --build
docker compose -f deploy/docker/docker-compose.yml ps
```

启动顺序由健康检查保证：`db` 通过 `mysqladmin ping` 后 `backend` 才起，`backend` 的 `/api/health` 通过后 `web` 才起。首次启动后端会做两件事：

1. Flyway 读 `studio_flyway_schema_history`（初始化脚本已写入 `89 BASELINE`），故不会重跑 V1–V89，只在后续版本追加迁移；
2. 库内没有 owner 时用 `OWNER_PASSWORD` 创建 owner 账号，已有 owner 则只做核对提示、不覆盖库内密码。

验证：

```bash
curl -fsS http://127.0.0.1:8080/healthz          # Nginx 存活
curl -fsS http://127.0.0.1:8080/api/health      # 后端 + 数据库连通
docker compose -f deploy/docker/docker-compose.yml logs -f backend
```

浏览器打开 `http://<服务器IP>:8080/` 用 owner 登录。对外暴露前请务必先改 `WEB_PORT`/加 TLS，并在「系统治理」里确认默认账号策略。

## 3. 数据、备份与恢复

| 卷 | 内容 | 说明 |
| --- | --- | --- |
| `kaoyan-studio_dbdata` | MySQL 数据目录 | 唯一需要长期备份的业务数据 |
| `kaoyan-studio_appdata` | `/data`：题图上传、批改报告 PDF、后端日志 | 报告与题图丢了业务还能跑，但用户上传资产会失效，建议一并备份 |

```bash
# 逻辑备份（与仓库内 tools/backup-mysql.ps1 同口径：单事务一致性快照）
docker compose -f deploy/docker/docker-compose.yml exec -T db \
  mysqldump --single-transaction --quick --no-tablespaces --skip-triggers \
  -uroot -p"$DB_ROOT_PASSWORD" kaoyan > kaoyan-$(date +%F-%H%M).sql

# 恢复
docker compose -f deploy/docker/docker-compose.yml exec -T db \
  mysql -uroot -p"$DB_ROOT_PASSWORD" kaoyan < kaoyan-2027-01-01-1637.sql
```

备份文件请落到宿主机并异地留存（对象存储/另一台机器），仅留在同一块盘上等于没有备份。

## 4. 升级一个版本

```bash
git pull
# 1) 预演：只读导出生产库 -> 沙箱跑待执行迁移 -> 与 db/init 快照逐表逐列对账（零差异返回 0）
KAOYAN_DB_HOST=127.0.0.1 KAOYAN_DB_PORT=3306 KAOYAN_DB_NAME=kaoyan KAOYAN_DB_USER=kaoyan \
KAOYAN_DB_PASSWORD=*** python3 tools/db/rehearse-upgrade.py --out /tmp/rehearse.json
# 2) 备份（见上一节）
# 3) 构建新镜像并只重启后端；Flyway 在启动时落库
TAG=v90 docker compose -f deploy/docker/docker-compose.yml --env-file deploy/docker/.env up -d --build backend
docker compose -f deploy/docker/docker-compose.yml logs backend | grep -i flyway
```

- 预演闸门必须跑：它会在临时 MySQL 上真实执行迁移，并与 `backend/src/main/resources/db/init/01-schema.sql` 对账，抓的是「迁移链能跑但快照没同步」这类只在空库部署时才炸的问题。
- 回滚：把 `TAG` 改回上一个镜像标签重启 `backend`；若迁移含破坏性 DDL，则用备份恢复数据库后再回退镜像。
- 新迁移落地后必须同批重导 `db/init` 快照并推 baseline 版本号（见 `backend/src/main/resources/db/init/README.md`），否则下一次空库部署会漏结构。

## 5. 多节点 / 高可用

单机编排只解决「能对外跑」。真双节点、共享数据结构、滚动升级、跨实例踢下线等要求见 `docs/ha-production.md`，反向代理侧可参考 `deploy/nginx-multi-node.conf.example`。多节点时：

- 每个 `backend` 实例的 `KAOYAN_NODE_ID` 必须不同（用于 `X-Studio-Node` 响应头与租约令牌前缀）；
- `KAOYAN_AI_SECRET` 必须相同，否则 A 节点写的 AI Key 密文 B 节点解不开；
- `/data`（上传与报告）必须落在共享存储，不能各节点各一份；
- 滚动升级按「先预演 → 备份 → 单实例落库 → 其余实例逐个换」的顺序，不要让多实例同时执行同一迁移。

## 6. 裸机部署（不用 Docker）

Docker 不可用时可直接跑 jar + systemd + 系统 Nginx：

1. 宿主机装 OpenJDK 21、MySQL 8（字符集 utf8mb4 / `lower_case_table_names=1`）、Nginx；
2. `mvn -DskipTests package` 产出 `backend/build/kaoyan-studio-backend-exec.jar`，`npm ci && npm run build` 产出 `frontend/dist`；
3. jar 放 `/opt/kaoyan-studio/app.jar`，环境变量放 `/etc/kaoyan-studio/backend.env`（权限 600），unit 用 `deploy/systemd/kaoyan-studio-backend.service`；
4. `deploy/docker/nginx.site.conf` 可直接落到 `/etc/nginx/conf.d/default.conf`，只需把 `upstream` 的 `backend:8788` 改成 `127.0.0.1:8788`、`root` 指向 `dist` 目录。

## 7. 验证状态（哪些实测过，哪些没有）

| 项 | 状态 | 依据 |
| --- | --- | --- |
| `docker-compose.yml` 结构与变量解析 | 已校验 | PyYAML 解析通过：3 服务、2 卷、环境键齐全、init 目录挂载路径相对 compose 文件正确 |
| `nginx.site.conf` 语法 | 已实测通过 | Ubuntu 22.04 / nginx 1.18.0 上 `nginx -t` 报 `test is successful`（仅把 upstream 指向 127.0.0.1、listen 临时改 18080 以避开权限干扰，其余原文未改） |
| 前端镜像构建链路（`npm ci` + `npm run build`） | 已实测通过 | Linux + node 22.24.0：`npm ci` 2m14s、`npm run build` 36.7s，产出 `dist` 7.9 MB |
| `docker build` / `compose up` 全链路 | **未实测** | 本机 Windows 与临时 Linux 环境均无 Docker，镜像构建与容器首启未跑过 |
| 后端镜像 Maven 阶段 | **未实测** | 环境只有 JDK 11，无法执行 JDK 21 打包；仓库内 `mvn -DskipTests package` 在 Windows 上已长期可用 |
| MySQL 容器首启导入 `db/init` | **未实测** | 初始化脚本本身已在独立 MySQL 8 沙箱实测（V89 空库 85 表 / 976 列，Flyway 仅 1 行 BASELINE 89），但「容器 entrypoint 自动执行」这一层未跑 |
| TLS 段 | 未启用 | 配置中为注释模板，需自备证书后放开 |

首次在任何真实服务器上部署时，建议按「`db` → `backend` → `web`」分步 `up`，每步都用上文的 `curl` 验一遍再继续，避免一次性排查三处问题。
