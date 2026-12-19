from __future__ import annotations

import secrets
import time
from typing import Any, Iterable

from . import settings
from .http import ApiResponse
from .proc import wait_until
from .server import Server


def unique(prefix: str) -> str:
    return f"{prefix}{secrets.token_hex(4)}"


def register_user(
    server: Server,
    *,
    username: str | None = None,
    email: str | None = None,
    password: str = settings.DEFAULT_PASSWORD,
    nickname: str | None = None,
    email_code: str | None = None,
) -> dict[str, Any]:
    username = username or unique("user")
    email = email or f"{username}@example.com"
    body: dict[str, Any] = {
        "username": username,
        "email": email,
        "password": password,
    }
    if nickname is not None:
        body["nickname"] = nickname
    if email_code is not None:
        body["emailCode"] = email_code
    return server.api().post("/api/v1/auth/register", json=body).assert_ok()


def login(
    server: Server,
    account: str,
    password: str = settings.DEFAULT_PASSWORD,
    *,
    captcha_id: str | None = None,
    captcha_code: str | None = None,
) -> dict[str, Any]:
    body: dict[str, Any] = {"account": account, "password": password}
    if captcha_id is not None:
        body["captchaId"] = captcha_id
    if captcha_code is not None:
        body["captchaCode"] = captcha_code
    return server.api().post("/api/v1/auth/login", json=body).assert_ok()


def create_user(
    server: Server,
    *,
    username: str | None = None,
    password: str = settings.DEFAULT_PASSWORD,
) -> tuple[dict[str, Any], str]:
    registered = register_user(server, username=username, password=password)
    token = registered["token"]
    return registered, token


def create_problem(
    server: Server,
    token: str,
    *,
    title: str | None = None,
    description: str = "计算 a+b",
    difficulty: str = "EASY",
    problem_type: str = "STANDARD",
    time_limit_ms: int = 2000,
    memory_limit_mb: int = 256,
    rating: int | None = None,
    samples: list[dict[str, Any]] | None = None,
    tags: list[int] | None = None,
) -> dict[str, Any]:
    title = title or unique("Problem ")
    body: dict[str, Any] = {
        "title": title,
        "difficulty": difficulty,
        "problemType": problem_type,
        "description": description,
        "timeLimitMs": time_limit_ms,
        "memoryLimitMb": memory_limit_mb,
        "samples": samples if samples is not None else [{"input": "1 2\n", "output": "3\n"}],
    }
    if rating is not None:
        body["rating"] = rating
    if tags is not None:
        body["tagIds"] = tags
    return server.api().post("/api/v1/problems", token=token, json=body).assert_ok()


def set_problem_status(
    server: Server,
    token: str,
    problem_id: int,
    status: str,
) -> dict[str, Any]:
    return server.api().patch(
        f"/api/v1/problems/{problem_id}/status",
        token=token,
        json={"status": status},
    ).assert_ok()


def submit_problem(server: Server, token: str, problem_id: int) -> dict[str, Any]:
    return set_problem_status(server, token, problem_id, "PENDING_REVIEW")


def admin_set_problem_status(
    server: Server,
    admin_token: str,
    problem_id: int,
    status: str,
) -> None:
    server.api().patch(
        f"/api/v1/admin/problems/{problem_id}/status",
        token=admin_token,
        json={"status": status},
    ).assert_ok()


def replace_testcases(
    server: Server,
    token: str,
    problem_id: int,
    cases: Iterable[dict[str, str]],
) -> list[dict[str, Any]]:
    body = [{"input": case["input"], "output": case["output"]} for case in cases]
    return server.api().put(
        f"/api/v1/problems/{problem_id}/testcases", token=token, json=body
    ).assert_ok()


def create_interactive_problem(
    server: Server,
    token: str,
    interactor_code: str,
    *,
    input_text: str = "1 2\n",
    output_text: str = "",
    publish: bool = True,
    **kwargs: Any,
) -> dict[str, Any]:
    problem = create_problem(server, token, problem_type="INTERACTIVE", **kwargs)
    replace_testcases(
        server,
        token,
        problem["id"],
        [{"input": input_text, "output": output_text}],
    )
    if interactor_code:
        server.api().put(
            f"/api/v1/problems/{problem['id']}/interactor",
            token=token,
            json={"code": interactor_code},
        ).assert_ok()
    if publish:
        return submit_problem(server, token, problem["id"])
    return problem


def create_problem_with_case(
    server: Server,
    token: str,
    *,
    input_text: str = "1 2\n",
    output_text: str = "3\n",
    **kwargs: Any,
) -> dict[str, Any]:
    problem = create_problem(server, token, **kwargs)
    replace_testcases(server, token, problem["id"], [{"input": input_text, "output": output_text}])
    return submit_problem(server, token, problem["id"])


def submit(
    server: Server,
    token: str,
    problem_id: int,
    *,
    language: str = "CPP",
    code: str = "#include <iostream>\nint main(){int a,b;std::cin>>a>>b;std::cout<<a+b<<'\\n';}\n",
) -> dict[str, Any]:
    return server.api().post(
        "/api/v1/submissions",
        token=token,
        json={"problemId": problem_id, "language": language, "code": code},
    ).assert_ok()


def submission_detail(server: Server, submission_id: int, token: str | None = None) -> dict[str, Any]:
    return server.api().get(f"/api/v1/submissions/{submission_id}", token=token).assert_ok()


def wait_submission(
    server: Server,
    submission_id: int,
    token: str | None = None,
    *,
    timeout: float = 90.0,
    interval: float = 0.2,
) -> dict[str, Any]:
    def done() -> dict[str, Any] | bool:
        detail = submission_detail(server, submission_id, token)
        if detail["status"] in {"PENDING", "JUDGING"}:
            return False
        return detail

    return wait_until(
        done,
        timeout=timeout,
        interval=interval,
        description=f"submission {submission_id} to finish",
    )


def admin_ban_user(server: Server, admin_token: str, user_id: int) -> None:
    server.api().patch(
        f"/api/v1/admin/users/{user_id}/status",
        token=admin_token,
        json={"status": "BANNED"},
    ).assert_ok()


def admin_set_role(server: Server, admin_token: str, user_id: int, role: str) -> None:
    server.api().patch(
        f"/api/v1/admin/users/{user_id}/role",
        token=admin_token,
        json={"role": role},
    ).assert_ok()


def make_admin(server: Server, username: str) -> str:
    assert server.db is not None
    server.db.execute("UPDATE users SET role = 'ADMIN' WHERE username = %s", (username,))
    return login(server, username)["token"]


def wait_node_online(server: Server, node_id: str, *, timeout: float = 30.0) -> dict[str, Any]:
    def online() -> dict[str, Any] | bool:
        nodes = server.api().get(
            "/api/v1/admin/judge-nodes", token=server.login_admin()
        ).assert_ok()
        for node in nodes:
            if node.get("nodeId") == node_id and node.get("status") == "ONLINE":
                return node
        return False

    return wait_until(online, timeout=timeout, description=f"judge node {node_id} online")


def wait_http_ok(server: Server, path: str, *, timeout: float = 30.0) -> ApiResponse:
    def ok() -> ApiResponse | bool:
        response = server.api().get(path)
        return response if response.status_code == 200 else False

    return wait_until(ok, timeout=timeout, description=f"GET {path}")


def sleep_ms(ms: int) -> None:
    time.sleep(ms / 1000.0)
