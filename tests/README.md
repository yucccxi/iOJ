# iOJ Python 测试

本目录是 iOJ 后端的 Python 黑盒测试套件，覆盖公开 API、内部判题协议、真实 judge-agent + Isolate 判题链路、并发和压力场景。

> 当前任务只维护 `tests/`。Java 测试删除、POM 清理、CI workflow 和 `docs/` 更新是后续独立任务。

## 1. 目录

```text
tests/
├── api/       # 公开 HTTP API、数据库、OpenAPI、权限矩阵
├── judge/     # 内部协议、Agent、Isolate、缓存、租约、恢复、并发
├── stress/    # 提交突发、热点接口、限流压力
├── support/   # MySQL/进程/HTTP/SMTP/数据工厂等测试基础设施
├── conftest.py
├── docker-compose.yml
└── pyproject.toml
```

## 2. 前置条件

- Python 3.12+（`uv` 会自动准备）
- JDK 21、Maven Wrapper（仓库自带 `./mvnw`）
- Docker / Docker Compose
- 真实 Isolate 2.7（CI 的 API、E2E、Stress 三个 job 都会安装；E2E 实际使用）
- `g++`、`gcc`、`javac`、`java`、`python3`

本机 Isolate 自检：

```bash
isolate --version
isolate --check-config
systemctl is-active isolate.service
```

没有 Isolate 时，带 `e2e` / `isolate` 标记的测试会直接失败，不会自动跳过。

## 3. 本地运行

```bash
cd tests
uv sync
```

如果当前 shell 还没有刷新 `docker` 组，可以用：

```bash
sg docker -c 'uv run pytest'
```

常用命令：

```bash
# 全部测试（API + 协议 + e2e + stress）
uv run pytest

# 不跑 e2e 和压力测试
uv run pytest -m "not e2e and not stress"

# 只跑公开 API
uv run pytest api

# 只跑真实 judge-agent + Isolate
uv run pytest -m e2e

# 只跑内部协议 / 租约 / 缓存
uv run pytest judge -m "not e2e"

# 压力测试
uv run pytest -m stress

# 只跑某个脚本
uv run pytest judge/test_judge_e2e.py -q
```

### 3.1 MySQL

默认由 pytest 会话 fixture 执行 `docker compose` 启动一个临时 MySQL 8.4.13 容器，测试结束自动删除。

如果已经有一个可用的测试 MySQL，可以跳过容器：

```bash
export IOJ_TEST_DB_HOST=127.0.0.1
export IOJ_TEST_DB_PORT=3307
export IOJ_TEST_DB_USER=root
export IOJ_TEST_DB_PASSWORD=ioj_test_root
uv run pytest
```

测试只会创建/删除以 `ioj_test_` 开头的数据库，不会碰开发库。

### 3.2 假 SMTP

邮件测试使用进程内 `aiosmtpd`，随机端口，不需要外部邮件服务。server 通过 `tests/support/smtp.py` 的捕获器读取验证码；也可以直接查询 `email_verification_codes` 表。

### 3.3 产物

每次运行的 server/agent 日志、临时配置和缓存都在：

```text
tests/.artifacts/<run-id>/
```

单个用例失败时，断言信息会带上 server/agent 日志尾部；也可以直接看对应子目录的 `server.log` / `agent.log`。

## 4. 测试标记

| 标记 | 含义 |
| --- | --- |
| `api` | 公开 API、数据库、OpenAPI |
| `judge` | 内部判题协议、租约、队列、缓存 |
| `e2e` | 需要 judge-agent + 真实 Isolate |
| `stress` | 并发/吞吐/限流压力 |
| `isolate` | 需要可执行的 Isolate |
| `slow` | 耗时明显较长 |

## 5. GitHub Actions runner

CI 使用 GitHub-hosted `ubuntu-24.04`：

- `.github/workflows/backend-tests.yml`：构建 jar，并行跑 API/协议测试、e2e、stress。
- `.github/workflows/deploy-server.yml`：`main` push 时先复用 `backend-tests.yml`，测试通过后再 SSH 到生产机构建并部署。

### 5.1 运行状态图

```mermaid
stateDiagram-v2
    [*] --> Trigger

    Trigger --> Build: PR / main push / 手动

    Build --> API: 上传 jar
    Build --> E2E: 上传 jar
    Build --> Stress: 上传 jar

    API --> Gate
    E2E --> Gate
    Stress --> Gate

    Gate --> Reports: PR / 手动 / 测试失败
    Gate --> Deploy: main push 且 API + E2E + Stress 通过

    Deploy --> Health: SSH 生产机，拉取同一 SHA 并构建
    Health --> [*]: HTTP 200
    Health --> Rollback: 健康检查失败
    Rollback --> [*]

    Reports --> [*]
```

说明：

- PR：跑 `build + API + E2E + Stress`，只上传报告，不部署。
- `main` push：`deploy-server.yml` 通过 `workflow_call` 调用 `backend-tests.yml`，API、E2E、Stress 都通过后才进入 `Deploy`。
- 手动运行 `backend-tests`：同样跑 API + E2E + Stress，不部署。
- `Deploy` 只在生产机上构建，不下载 runner 的 jar；健康检查失败自动回滚。

### 5.2 Runner 环境

| 项目 | 要求 |
| --- | --- |
| OS | Ubuntu 24.04（GitHub-hosted `ubuntu-24.04`） |
| CPU / 内存 | 4 vCPU / 16 GB（GitHub-hosted 标准规格） |
| JDK | Temurin 21 |
| Python | `uv` + `tests/uv.lock` |
| Docker | 用于 MySQL 容器；runner 自带 |
| Isolate | API、E2E、Stress 三个 job 都安装；见 5.3 |
| 编译工具 | `g++`、`gcc`、`python3`、`javac`/`java` |
| 假 SMTP | 测试进程内 `aiosmtpd`，无需外部服务 |

部署密钥只在 `deploy-server` 的 deploy job 中使用；测试 job 不需要生产 secrets。

### 5.3 安装 Isolate

三个测试 job 都通过仓库内的 composite action 安装：

```text
.github/actions/install-isolate/action.yml
```

action 内执行：

```bash
sudo install -d -m 0755 /etc/apt/keyrings
curl -fsSL https://www.ucw.cz/isolate/debian/signing-key.asc \
  | sudo tee /etc/apt/keyrings/isolate.asc >/dev/null

sudo tee /etc/apt/sources.list.d/isolate.sources >/dev/null <<'EOF'
Types: deb
URIs: http://www.ucw.cz/isolate/debian/
Suites: noble-isolate
Components: main
Architectures: amd64
Signed-By: /etc/apt/keyrings/isolate.asc
EOF

sudo apt-get update
sudo apt-get install -y isolate

# Ubuntu 的 isolate 包权限是 root:isolate 4754，runner 用户必须在 isolate 组，
# 当前 shell 还没有新组时用 sg isolate 执行。
sudo usermod -aG isolate "$(id -un)"
sudo systemctl enable --now isolate.service

sg isolate -c 'isolate --check-config'
sg isolate -c 'isolate --cg --box-id=1 --init'
sg isolate -c 'isolate --cg --box-id=1 --run -- /bin/true'
sg isolate -c 'isolate --cg --box-id=1 --cleanup'
```

### 5.4 测试步骤

```bash
# 1. 构建 jar（只构建，不跑测试）
./mvnw -B -Dmaven.test.skip=true package

# 2. 安装测试依赖
cd tests
uv sync --frozen

# 3. API + 内部协议（不含 e2e / stress）
mkdir -p reports
sg isolate -c "uv run pytest -m 'not e2e and not stress' --junitxml=reports/api.xml"

# 4. 真实 Isolate e2e
sg isolate -c "uv run pytest -m e2e --junitxml=reports/e2e.xml"

# 5. 压力测试（每次 PR / main push 都跑）
sg isolate -c "uv run pytest -m stress --junitxml=reports/stress.xml"
```

workflow 中 API、E2E、Stress 是并行 job，报告会作为 artifact 上传；上面的顺序只是本地手动执行顺序。

> 当前验证码并发限流测试是硬失败：后端 `CaptchaService` 的 check-then-insert 竞态未修复时，stress job 会红并阻止部署。这是预期行为。

### 5.5 部署门禁

`deploy-server.yml` 的 `deploy` job 使用：

```yaml
needs: test
```

其中 `test` 通过 `workflow_call` 复用 `backend-tests.yml`。因此：

- API、E2E 或 Stress 任意一个失败，`deploy` 都不会启动；
- 部署 job 固定使用当前 workflow 的 `github.sha`，只部署测试过的 commit；
- 生产机构建使用 `-Dmaven.test.skip=true`，不重复跑测试；
- 部署后请求 `GET /api/v1/meta/tags`，失败恢复 `server.jar.bak`。

### 5.6 常见问题

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| `isolate: Permission denied` / exit 126 | Ubuntu 包权限为 `root:isolate 4754`，runner 不在 `isolate` 组 | `sudo usermod -aG isolate "$(id -un)"`，当前 shell 用 `sg isolate -c '...'` |
| `isolate.service` 不是 active | 服务未启动或 cgroup 委派失败 | `sudo systemctl enable --now isolate.service`，再执行 `sg isolate -c 'isolate --check-config'` |
| e2e 启动失败 | 本机找不到 Isolate | 安装 Isolate，或设置 `IOJ_TEST_ISOLATE_BINARY` 指向可执行文件；测试不会跳过 |
| Docker 权限错误 | 当前 shell 没有 docker 组 | 重新登录，或本地用 `sg docker -c 'uv run pytest'` |
| MySQL 容器启动失败 | Docker 不可用或端口被占用 | 查看 `docker compose` 日志；测试会自动选择空闲端口 |
| 报告没有上传 | pytest 在 `tests/reports/` 下生成；workflow 使用 `if: always()` | 检查 `tests/reports/` 和 `tests/.artifacts/` |

如果 Isolate 在该 runner 上不可用，需要改用 `--privileged --cgroupns=host` 的 systemd 容器运行 judge-agent，或把 e2e 放到 self-hosted runner。当前方案 A 不使用 self-hosted runner。

## 6. 隔离原则

- `default_server` 只服务公开 API 测试，不启动 Agent。
- `protocol_server` 只服务内部协议测试，避免其它测试留下的 PENDING 队列干扰 claim。
- `e2e_server` 专门给 judge-agent 使用。
- `stress_server` 专门给并发/压力测试使用。
- 每个 server 配置使用独立数据库（`ioj_test_*`）。
- 测试数据使用唯一后缀；只有断言全量计数的测试才主动清库。
- 需要控制时间的场景优先改数据库时间字段，避免固定 `sleep`。
