# 考研书斋 · 对外部署套件（Docker 单机）

一套可直接拉起「MySQL 8 + 后端 8788 + 前端 Nginx」的编排，目标是让仓库 clone 下来就能在一台干净的 Linux 机器上对外提供服务，不必先在宿主机装 JDK 21 / Maven / Node / MySQL。

| 文件 | 作用 |
| --- | --- |
| `bootstrap.sh` | **一条命令部署**：检测 Docker、生成 `.env`（随机密钥、权限 600）、构建镜像、拉起整套栈、等健康并打印访问信息 |
| `Dockerfile.backend` | 多阶段：`maven:3.9-eclipse-temurin-21` 打包 → `eclipse-temurin:21-jre-jammy` 运行；运行数据全挂 `/data` |
| `Dockerfile.frontend` | 多阶段：`node:22` 执行 `npm ci && npm run build` → `nginx:1.27-alpine` 托管 `dist` 并反代 `/api` `/uploads` `/reports` |
| `nginx.site.conf` | 站点配置：SPA 回退、SSE 不缓冲、上传 520MB（单文件 500MB）、安全响应头、静态长缓存 |
| `nginx.tls.conf` | HTTPS 变体：443 + HTTP/2、80→https 301（保留 `/healthz` 探活）、HSTS；用法见 §8 |
| `docker-compose.yml` | 三服务编排 + 健康检查 + 数据卷；`db` 首启直接导入 `db/init` 的 V89 基线快照 |
| `.env.example` | 变量模板（数据库密码、owner 初始密码、AI 主密钥等），复制为 `.env` 使用 |
| 仓库根 `.dockerignore` | 裁剪构建上下文（node_modules、target、.git、运行数据等） |

## 1. 前置条件

- Linux（x86_64/arm64 均可），Docker Engine 24+ 与 Compose v2（`docker compose version` 可用）
- 建议 ≥ 2 核 / 4 GB 内存 / 20 GB 磁盘（后端镜像内含 Maven 依赖层，首次构建较慢）
- 一个指向本机的域名 + 证书（对外提供 HTTPS 时必需；纯 IP 访问可先跳过 TLS）

## 2. 首次部署

### 2.1 一条命令（推荐）

```bash
git clone https://github.com/fall-dust/kaoyan-studio.git && cd kaoyan-studio
bash deploy/docker/bootstrap.sh                 # 没装 Docker 就加 --install-docker
```

脚本做的事：检查 Docker/compose v2 → 没有 `.env` 就用 `.env.example` 生成一份（四个密钥全部随机、权限 600）→ `docker compose up -d --build` → 轮询 `/api/health` 直到就绪 → 打印站点地址、`owner` 初始密码、后续常用命令。**幂等**：重复执行等于重新构建并重启，已有 `.env` 绝不覆盖，数据卷不动。常用参数：

| 参数 | 用途 |
| --- | --- |
| `--port 80` | 改对外端口（同时改写 `.env` 的 `WEB_PORT`） |
| `--tag <标签>` | 指定镜像标签（默认取 git 短 SHA，便于回滚） |
| `--no-build` | 复用现有镜像只重启 |
| `--down` | 停栈（保留数据卷） |
| `--install-docker` | 用官方脚本安装 Docker（需 root/sudo） |

### 2.2 手动分步（等价，便于排查）

```bash
git clone https://github.com/fall-dust/kaoyan-studio.git && cd kaoyan-studio
cp deploy/docker/.env.example deploy/docker/.env
# 编辑 .env：填 DB_PASSWORD、DB_ROOT_PASSWORD、OWNER_PASSWORD、AI_SECRET（openssl rand -hex 16）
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
# 先把 .env 里的变量加载到当前 shell（备份命令要用 DB_ROOT_PASSWORD）
set -a; . deploy/docker/.env; set +a

# 逻辑备份（与仓库内 tools/backup-mysql.ps1 同口径：单事务一致性快照）
docker compose -f deploy/docker/docker-compose.yml exec -T db \
  mysqldump --single-transaction --quick --no-tablespaces --skip-triggers \
  -uroot -p"$DB_ROOT_PASSWORD" "$DB_NAME" > kaoyan-$(date +%F-%H%M).sql

# 恢复（备份文件名换成实际那个）
docker compose -f deploy/docker/docker-compose.yml exec -T db \
  mysql -uroot -p"$DB_ROOT_PASSWORD" "$DB_NAME" < kaoyan-2027-01-01-1637.sql
```

备份文件请落到宿主机并异地留存（对象存储/另一台机器），仅留在同一块盘上等于没有备份。

## 4. 升级一个版本

```bash
git pull
# 1) 预演（前置见下方说明；只在能跑 MySQL 8 二进制的机器上做）
KAOYAN_DB_HOST=127.0.0.1 KAOYAN_DB_PORT=3306 KAOYAN_DB_NAME=kaoyan KAOYAN_DB_USER=kaoyan \
KAOYAN_DB_PASSWORD=*** python tools/db/rehearse-upgrade.py --out /tmp/rehearse.json
# 2) 备份（见上一节）
# 3) 改 .env 的 TAG（如 TAG=v90），再只重建后端；Flyway 在启动时落库
#    TAG 必须写进 .env 而不是只在命令行给：否则下次不带 TAG 的 up -d 会把后端换回旧镜像
docker compose -f deploy/docker/docker-compose.yml --env-file deploy/docker/.env up -d --build backend
docker compose -f deploy/docker/docker-compose.yml --env-file deploy/docker/.env logs backend | grep -i flyway
```

**预演闸门的前置条件（别在 Docker 主机上直接跑）**：`tools/db/rehearse-upgrade.py` 会用 `mysqld` 起一个全新 datadir 的临时沙箱（默认 13307）来跑迁移，靠 `MYSQL_HOME` 定位 MySQL 8 二进制，当前默认值是按 Windows 安装布局写的（`C:\Program Files\MySQL\MySQL Server 8.0`）。所以在「只有 Docker、没装 MySQL」的服务器上它跑不起来，正确做法是：

- 在本地开发机（有 MySQL 8）上跑，先把容器库临时暴露到本机：`docker compose ... ` 里给 `db` 临时加 `ports: ["127.0.0.1:3306:3306"]`（或直接在服务器上 `docker compose exec -T db mysqldump ...` 导出一份传回本地恢复）；
- 或者用上一步的全量备份在本地库恢复后再预演——两者都是「拿真实存量数据试迁移」，效果等价。

- 预演闸门必须跑：它会在临时 MySQL 上真实执行迁移，并与 `backend/src/main/resources/db/init/01-schema.sql` 对账，抓的是「迁移链能跑但快照没同步」这类只在空库部署时才炸的问题。
- 回滚：把 `.env` 的 `TAG` 改回上一个镜像标签，只重建后端重启；若迁移含破坏性 DDL，则用备份恢复数据库后再回退镜像。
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

这条路径目前只到「配置层核对」：`nginx.site.conf` 的语法在 nginx 1.18 实测过，systemd unit 按 systemd 单元规范编写但**没有在真实 systemd 主机上起过一次服务**（CI 环境是 Docker，无 systemd）。首次使用请先 `systemd-analyze verify deploy/systemd/kaoyan-studio-backend.service`，再手动 `java -jar` 跑一次确认环境变量与路径对得上，最后才交给 systemd 托管。

## 7. 验证状态（哪些实测过，哪些没有）

真机验证靠 `.github/workflows/deploy-build.yml` 这条 CI 闸门：每次 push 到 `main`，GitHub 托管 runner（带 Docker 的真实 Linux）把整套东西从零跑一遍，分三个 job——

- `build-and-smoke`：两个镜像真构建、`compose up` 真拉起、`db` 容器 entrypoint 真导入 `db/init`，再逐项断言库结构/健康检查/经 Nginx 的登录链路；
- `bootstrap-smoke`：直接跑用户会执行的 `bash deploy/docker/bootstrap.sh`，验证「脚本自己生成密钥 + 一条命令拉起 + 幂等重跑不换密码」；
- `nginx-tls-smoke`：用自签证书起一个 `nginx:1.27-alpine`，验证 HTTPS 变体配置的语法与握手（`nginx -t`、HTTP/2、HSTS、80→https 301）。

run 记录：`https://github.com/fall-dust/kaoyan-studio/actions/workflows/deploy-build.yml`。

最近一次全绿：run `53124232214`（commit `df30dcc`），`build-and-smoke` 135s、`bootstrap-smoke` 123s、`nginx-tls-smoke` 14s，除 `if: failure()` 的诊断步骤外全部执行成功。

| 项 | 状态 | 依据 |
| --- | --- | --- |
| `bootstrap.sh` 一条命令部署 | 已实测通过 | CI job `bootstrap-smoke`：脚本自造 `.env`（随机密钥）→ 构建 → 拉起 → 等健康 → 经 Nginx 用生成的 owner 密码登录成功；另断言 `.env` 权限 600、`--no-build` 重跑后密码未被改写 |
| `docker-compose.yml` 结构与变量解析 | 已实测通过 | CI 里 `docker compose config` 通过后再拉起；服务名/健康依赖/卷/挂载都被真实解析执行 |
| `nginx.site.conf` 语法与运行时转发 | 已实测通过 | nginx 1.18.0 `nginx -t` 单机验证 + CI 里容器内 Nginx 实际反代 `/api` 并完成 CSRF 登录（`/healthz`、SPA 入口、`/api/health` 均断言） |
| `docker build` 后端镜像 | 已实测通过 | CI 步骤「构建后端镜像」：容器内 `mvn dependency:go-offline` + `mvn package`，产出 `build/kaoyan-studio-backend-exec.jar` |
| `docker build` 前端镜像 | 已实测通过 | CI 步骤「构建前端镜像」：容器内 `npm ci` + `npm run build`（走 `tools/build-frontend.mjs`），`dist` 拷进 nginx |
| `compose up` 全栈 | 已实测通过 | CI 步骤「拉起整套栈」「等待并断言服务就绪」：db→backend→web 健康串联、`/api/health` 返回 `"status":"UP"` |
| MySQL 容器首启导入 `db/init` | 已实测通过 | CI 断言首启后库内有 86 张 `studio_` 表、Flyway 历史仅 1 行 `BASELINE`（版本与 `db/init/01-schema.sql` 末尾记录一致）、4 角色 / 15 权限 / 1 个 owner 种子 |
| 登录链路（CSRF + `/api/auth/me`） | 已实测通过 | CI 经 Nginx 拿 `/api/auth/csrf`、带 `X-XSRF-TOKEN` 登录、再读 `/api/auth/me` 校验 owner 身份 |
| 真实公网服务器上的首次部署 | **未实测** | CI 只覆盖单机容器内闭环；域名、证书、防火墙、备份盘、系统参数仍要按上文 §2 逐项确认 |
| §3 备份/恢复命令 | **未实测（未进 CI）** | 命令与 `tools/backup-mysql.ps1` 同口径（单事务一致性快照），但「在容器里 dump 再灌回」这条链路还没实跑过；首次重要升级前请先拿备份在临时库试恢复一次 |
| `bootstrap.sh --install-docker` | **未实测** | 走 `get.docker.com` 官方脚本装 Docker；本轮环境的 Docker 是静态包手动装的，没走过这个分支，首次使用请自己看一眼脚本输出 |
| HTTPS 变体 `nginx.tls.conf` | 已实测（语法与握手） | CI job `nginx-tls-smoke`：自签证书下 `nginx -t` 通过、`https /healthz` 200 + HTTP/2 协商、HSTS 头存在、80→https 301、80 上 `/healthz` 仍 200 |
| systemd 裸机托管 | **未实测** | 单元按 systemd 规范编写，但没有在真实 systemd 主机上起过服务（见 §6 末尾） |
| 多节点 / 高可用 | 未做 | 见 `docs/ha-production.md` §6 的 NOT_MEASURED 清单 |

首次在任何真实服务器上部署时，建议按「`db` → `backend` → `web`」分步 `up`，每步都用上文的 `curl` 验一遍再继续，避免一次性排查三处问题。

### 7.1 已踩过的两个镜像坑（改 Dockerfile 前先看）

1. **后端产物不在 `target/`**：`backend/pom.xml` 把 `<build><directory>` 指向 `${project.basedir}/build`，jar 是 `build/kaoyan-studio-backend-exec.jar`。写成 `target/...` 会在 `ls`/`COPY --from` 处报「No such file or directory」。
2. **前端构建脚本在 `frontend/` 之外**：`package.json` 的 `build` 是 `node ../tools/build-frontend.mjs`，该脚本按 `../tools` 的相对位置定位 `frontend/` 与构建临时目录。所以镜像里必须保持「`/src/frontend` + `/src/tools/build-frontend.mjs`」这套目录关系，且 `.dockerignore` 不能把 `tools` 整体排除（已用 `tools/*` + `!tools/build-frontend.mjs` 放行单个文件）。

CI 失败时会把两次构建日志末尾、`compose ps` 与容器日志投递成 GitHub issue（标题 `deploy-build 失败诊断 <sha>`），不需要登录也能读；诊断完记得把 issue 关掉。

## 8. 启用 HTTPS

默认站点配置只监听 80，够内网/试跑用。要对外正式开站，换成带 443 的变体 `nginx.tls.conf`（内容与 `nginx.site.conf` 的 location 规则一致，另加 443 server、80→https 301、HSTS）：

1. 把证书放成 `deploy/docker/certs/fullchain.pem` 与 `privkey.pem`（Let's Encrypt / 云厂商签发都行；自签也能跑，但浏览器会告警）；
2. 在 `docker-compose.yml` 的 `web` 服务里加两处挂载，并把端口换成 80/443——**挂载路径是相对 compose 文件所在目录**，所以写成 `./nginx.tls.conf`、`./certs`，不要写 `./deploy/docker/...`：

```yaml
    ports: ["80:80", "443:443"]
    volumes:
      - ./nginx.tls.conf:/etc/nginx/conf.d/default.conf:ro
      - ./certs:/etc/nginx/certs:ro
```

3. 重启并验证：

```bash
bash deploy/docker/bootstrap.sh --no-build     # 脚本看到 certs/fullchain.pem 会自动改用 https 轮询 /api/health
curl -I https://<域名>/healthz                 # 200，且响应带 Strict-Transport-Security
```

启用后 `.env` 里的 `WEB_PORT` 不再被使用（端口由上面的 `ports` 决定），`bootstrap.sh --port` 也随之失效；要保留自定义端口就把 `ports` 写成 `"8080:80", "8443:443"`，再用 `--tls --tls-port 8443` 校验。

注意两点：**证书与私钥绝不入库**（`.gitignore` 已忽略 `deploy/docker/certs/`）；80 端口仍保留 `/healthz` 返回 200，供容器健康检查与 LB 探活，其余路径一律 301 到 https。HSTS 一旦生效浏览器会记住一年，回滚纯 HTTP 前先确认能接受。

该配置的语法与握手已由 CI job `nginx-tls-smoke` 实测：自签证书 → 起 `nginx:1.27-alpine` → `nginx -t` 通过、`https /healthz` 200 且协商到 HTTP/2、HSTS 头存在、`http /` 301 到 https、80 上 `/healthz` 仍 200。


