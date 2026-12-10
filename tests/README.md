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
- 真实 Isolate 2.7（仅 e2e 测试需要）
- `g++`、`gcc`、`javac`、`java`、`python3`

本机 Isolate 自检：

```bash
isolate --version
isolate --check-config
systemctl is-active isolate.service
```

没有 Isolate 时，带 `e2e` / `isolate` 标记的测试会自动跳过。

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

- `.github/workflows/backend-tests.yml`：构建 jar，并行跑 API/协议测试、e2e，nightly/手动跑 stress。
- `.github/workflows/deploy-server.yml`：`main` push 时先复用 `backend-tests.yml`，测试通过后再 SSH 到生产机构建并部署。

下面的步骤与 workflow 中执行的内容一致。

### 5.1 安装 Isolate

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
sudo systemctl enable --now isolate.service
isolate --check-config
isolate --cg --box-id=1 --init
isolate --cg --box-id=1 --run -- /bin/true
isolate --cg --box-id=1 --cleanup
```

### 5.2 测试步骤

```bash
./mvnw -B -Dmaven.test.skip=true package

cd tests
uv sync --frozen

# API + 内部协议（不含 e2e / stress）
uv run pytest -m "not e2e and not stress" --junitxml=reports/api.xml

# 真实 Isolate e2e
uv run pytest -m e2e --junitxml=reports/e2e.xml

# 压力测试（nightly/手动）
uv run pytest -m stress --junitxml=reports/stress.xml
```

runner 自带 Docker、sudo、systemd 和编译工具链；如果 Isolate 在该 runner 上不可用，需要改用 `--privileged --cgroupns=host` 的 systemd 容器运行 judge-agent，或把 e2e 放到 self-hosted runner。

## 6. 隔离原则

- `default_server` 只服务公开 API 测试，不启动 Agent。
- `protocol_server` 只服务内部协议测试，避免其它测试留下的 PENDING 队列干扰 claim。
- `e2e_server` 专门给 judge-agent 使用。
- `stress_server` 专门给并发/压力测试使用。
- 每个 server 配置使用独立数据库（`ioj_test_*`）。
- 测试数据使用唯一后缀；只有断言全量计数的测试才主动清库。
- 需要控制时间的场景优先改数据库时间字段，避免固定 `sleep`。
