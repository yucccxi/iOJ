from __future__ import annotations

import time

import pytest

from support.factories import (
    create_problem,
    create_problem_with_case,
    register_user,
    replace_testcases,
    submit,
    submit_problem,
    unique,
    wait_submission,
)


CPP_AC = """#include <iostream>
int main() { int a, b; std::cin >> a >> b; std::cout << a + b << '\\n'; }
"""

PY_AC = "a, b = map(int, input().split())\nprint(a + b)\n"

C_AC = """#include <stdio.h>
int main(void) { int a, b; if (scanf("%d %d", &a, &b) != 2) return 1; printf("%d\\n", a + b); return 0; }
"""

JAVA_AC = """import java.util.*;
public class Main {
    public static void main(String[] args) {
        Scanner in = new Scanner(System.in);
        int a = in.nextInt(), b = in.nextInt();
        System.out.println(a + b);
    }
}
"""


def _problem(server):
    author = register_user(server, username=unique("e2e"))
    problem = create_problem_with_case(
        server,
        author["token"],
        title=unique("E2E "),
        time_limit_ms=2000,
        memory_limit_mb=256,
    )
    return author, problem


@pytest.mark.e2e
@pytest.mark.isolate
@pytest.mark.slow
@pytest.mark.parametrize(
    ("language", "code"),
    [
        ("CPP", CPP_AC),
        ("PYTHON3", PY_AC),
        ("C", C_AC),
        ("JAVA", JAVA_AC),
    ],
)
def test_accepted_languages_run_through_real_isolate(e2e_server, judge_agent, language, code):
    author, problem = _problem(e2e_server)
    submission = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language=language,
        code=code,
    )
    detail = wait_submission(
        e2e_server, submission["id"], author["token"], timeout=120
    )
    assert detail["status"] == "ACCEPTED", (
        f"status={detail['status']} compile={detail.get('compileMessage')!r} "
        f"judge={detail.get('judgeMessage')!r} cases={detail.get('cases')!r}"
    )
    assert detail["cases"], detail
    assert detail["cases"][0]["status"] == "ACCEPTED"
    assert detail["cases"][0]["message"] == "congratulations!"
    assert detail["judgeMessage"] == "congratulations!"
    assert "statusText" not in detail
    assert "statusText" not in detail["cases"][0]
    assert detail["timeUsedMs"] is not None
    assert detail["memoryUsedKb"] is not None
    assert detail["judgedAt"] is not None

    # accepted_count / solvedCount are updated by an AFTER_COMMIT listener; wait for
    # the projection instead of racing the response that exposed the judged status.
    from support.proc import wait_until

    public = wait_until(
        lambda: (
            lambda value: value if value["acceptedCount"] == 1 else False
        )(e2e_server.api().get(f"/api/v1/problems/{problem['id']}").assert_ok()),
        timeout=5,
        description="accepted_count projection",
    )
    assert public["submitCount"] == 1
    profile = wait_until(
        lambda: (
            lambda value: value if value["solvedCount"] == 1 else False
        )(e2e_server.api().get(f"/api/v1/users/by-id/{author['id']}").assert_ok()),
        timeout=5,
        description="solvedCount projection",
    )
    assert profile["solvedCount"] == 1


@pytest.mark.e2e
@pytest.mark.isolate
def test_wrong_answer_compilation_error_and_runtime_error(e2e_server, judge_agent):
    author, problem = _problem(e2e_server)

    wrong = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language="CPP",
        code="#include <iostream>\nint main(){std::cout << 0 << '\\n';}\n",
    )
    detail = wait_submission(e2e_server, wrong["id"], author["token"], timeout=120)
    assert detail["status"] == "WRONG_ANSWER", detail
    assert detail["cases"][0]["status"] == "WRONG_ANSWER"
    expected_message = (
        "Wrong answer at token 1: contestant output: 0, expected: 3"
    )
    assert detail["cases"][0]["message"] == expected_message
    assert detail["judgeMessage"] == expected_message

    compile_error = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language="CPP",
        code="this is not C++",
    )
    detail = wait_submission(
        e2e_server, compile_error["id"], author["token"], timeout=120
    )
    assert detail["status"] == "COMPILATION_ERROR", detail
    assert detail["compileMessage"]
    assert detail["judgeMessage"] is None
    assert "statusText" not in detail

    runtime_error = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language="CPP",
        code="#include <cstdlib>\nint main(){int* p=nullptr; *p=1; return 0;}\n",
    )
    detail = wait_submission(
        e2e_server, runtime_error["id"], author["token"], timeout=120
    )
    assert detail["status"] == "RUNTIME_ERROR", detail
    assert detail["judgeMessage"] == detail["cases"][0]["message"]


@pytest.mark.e2e
@pytest.mark.isolate
@pytest.mark.slow
def test_time_limit_exceeded(e2e_server, judge_agent):
    author, problem = _problem(e2e_server)
    submission = submit(
        e2e_server,
        author["token"],
        problem["id"],
        language="CPP",
        code="int main(){ for(;;){} }\n",
    )
    detail = wait_submission(
        e2e_server, submission["id"], author["token"], timeout=120
    )
    assert detail["status"] == "TIME_LIMIT_EXCEEDED", detail
    assert detail["judgeMessage"] == "Time Limit Exceeded"


@pytest.mark.e2e
@pytest.mark.isolate
def test_agent_reports_live_progress_through_websocket(e2e_server, judge_agent):
    author = register_user(e2e_server, username=unique("e2eprogress"))
    problem = create_problem(
        e2e_server,
        author["token"],
        title=unique("E2E Progress "),
        time_limit_ms=2000,
        memory_limit_mb=256,
    )
    replace_testcases(
        e2e_server,
        author["token"],
        problem["id"],
        [
            {"input": "1 2\n", "output": "3\n"},
            {"input": "2 3\n", "output": "5\n"},
            {"input": "3 4\n", "output": "7\n"},
        ],
    )
    submit_problem(e2e_server, author["token"], problem["id"])
    code = (
        "#include <iostream>\n"
        "#include <thread>\n"
        "#include <chrono>\n"
        "int main(){int a,b;std::cin>>a>>b;"
        "std::this_thread::sleep_for(std::chrono::milliseconds(250));"
        "std::cout<<a+b<<'\\n';}\n"
    )
    submission = submit(
        e2e_server, author["token"], problem["id"], language="CPP", code=code
    )
    saw_active_cases = False
    for _ in range(300):
        progress = e2e_server.api().get(
            "/api/v1/submissions/progress", params={"ids": submission["id"]}
        ).assert_ok()
        if progress["items"]:
            item = progress["items"][0]
            if item["status"] == "JUDGING" and item["cases"]:
                saw_active_cases = True
        detail = e2e_server.api().get(
            f"/api/v1/submissions/{submission['id']}", token=author["token"]
        ).assert_ok()
        if detail["status"] not in {"PENDING", "JUDGING"}:
            break
        time.sleep(0.1)
    assert detail["status"] == "ACCEPTED", detail
    assert saw_active_cases, "progress endpoint never exposed a live case"


@pytest.mark.e2e
@pytest.mark.isolate
def test_judge_agent_keeps_running_after_failures(e2e_server, judge_agent):
    # The agent must survive WA/CE/re and keep serving later submissions.
    author, problem = _problem(e2e_server)
    submission = submit(
        e2e_server, author["token"], problem["id"], language="CPP", code=CPP_AC
    )
    detail = wait_submission(
        e2e_server, submission["id"], author["token"], timeout=120
    )
    assert detail["status"] == "ACCEPTED", detail
