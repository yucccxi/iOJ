from __future__ import annotations

import json
import time

import pytest

from support.factories import (
    create_interactive_problem,
    register_user,
    replace_testcases,
    submit_problem,
    submit,
    unique,
    wait_submission,
)
from support.interactor import (
    CPP_ADD,
    INTERACTOR_DRAIN,
    INTERACTOR_HANG,
    MODE_INTERACTOR,
    interactive_problem,
)

CPP_RE = r"""
#include <cstdio>
#include <iostream>
int main() {
    std::cerr << "crash-marker-not-public" << std::endl;
    int *p = nullptr;
    *p = 1;
    return 0;
}
"""

CPP_TLE = r"""
#include <iostream>
int main() {
    long long a, b;
    if (!(std::cin >> a >> b)) return 4;
    for (;;) {}
}
"""

CPP_MLE = r"""
#include <cstring>
#include <cstdlib>
int main() {
    for (int i = 0; i < 16; i++) {
        void *p = malloc(16 * 1024 * 1024);
        if (!p) break;
        memset(p, 1, 16 * 1024 * 1024);
    }
    return 0;
}
"""

CPP_OLE = r"""
#include <cstdio>
int main() {
    char chunk[4096];
    for (int i = 0; i < (int) sizeof(chunk); i++) chunk[i] = 'A';
    for (int i = 0; i < 5000; i++) {
        if (fwrite(chunk, 1, sizeof(chunk), stdout) != sizeof(chunk)) return 1;
    }
    return 0;
}
"""

PY_ADD = "a, b = map(int, input().split())\nprint(a + b, flush=True)\n"
C_ADD = r"""
#include <stdio.h>
int main(void) {
    long long a, b;
    if (scanf("%lld %lld", &a, &b) != 2) return 4;
    printf("%lld\n", a + b);
    fflush(stdout);
    return 0;
}
"""
JAVA_ADD = r"""
import java.util.*;
public class Main {
    public static void main(String[] args) {
        Scanner in = new Scanner(System.in);
        long a = in.nextLong(), b = in.nextLong();
        System.out.println(a + b);
        System.out.flush();
    }
}
"""


def _run(server, code, interactor_source=INTERACTOR_HANG, *, time_limit_ms=2000,
         memory_limit_mb=256, output_text="", timeout=120):
    author, problem = interactive_problem(
        server,
        interactor_source,
        output_text=output_text,
        title=unique("Interactive Player "),
        time_limit_ms=time_limit_ms,
        memory_limit_mb=memory_limit_mb,
    )
    submission = submit(
        server, author["token"], problem["id"], language="CPP", code=code
    )
    return wait_submission(server, submission["id"], author["token"], timeout=timeout)


@pytest.mark.e2e
@pytest.mark.isolate
def test_contestant_compilation_error(e2e_server, judge_agent):
    detail = _run(e2e_server, "int main( { return 0; }\n")
    assert detail["status"] == "COMPILATION_ERROR", detail
    assert detail["compileMessage"]
    assert detail["judgeMessage"] is None
    assert detail["cases"] == []


@pytest.mark.e2e
@pytest.mark.isolate
def test_contestant_runtime_error_uses_fixed_message(e2e_server, judge_agent):
    detail = _run(e2e_server, CPP_RE)
    assert detail["status"] == "RUNTIME_ERROR", detail
    assert detail["cases"][0]["message"] == "Killed by signal"
    assert detail["judgeMessage"] == "Killed by signal"
    assert "crash-marker-not-public" not in (detail.get("compileMessage") or "")
    assert "crash-marker-not-public" not in json.dumps(detail["cases"])


@pytest.mark.e2e
@pytest.mark.isolate
def test_contestant_time_limit_exceeded(e2e_server, judge_agent):
    detail = _run(e2e_server, CPP_TLE, time_limit_ms=500)
    assert detail["status"] == "TIME_LIMIT_EXCEEDED", detail
    assert detail["cases"][0]["message"] == "Time Limit Exceeded"


@pytest.mark.e2e
@pytest.mark.isolate
@pytest.mark.slow
def test_contestant_memory_limit_exceeded(e2e_server, judge_agent):
    detail = _run(e2e_server, CPP_MLE, memory_limit_mb=64)
    assert detail["status"] == "MEMORY_LIMIT_EXCEEDED", detail
    assert detail["cases"][0]["message"] == "Memory Limit Exceeded"


@pytest.mark.e2e
@pytest.mark.isolate
def test_contestant_output_limit_exceeded(e2e_server, judge_agent):
    detail = _run(e2e_server, CPP_OLE, INTERACTOR_DRAIN)
    assert detail["status"] == "OUTPUT_LIMIT_EXCEEDED", detail
    assert detail["cases"][0]["message"] == "Output Limit Exceeded"


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactor_reads_input_and_answer_per_testcase(e2e_server, judge_agent):
    author = register_user(e2e_server, username=unique("imulti"))
    problem = create_interactive_problem(
        e2e_server,
        author["token"],
        MODE_INTERACTOR,
        input_text="1 2\n",
        output_text="ac",
        title=unique("Interactive Multi "),
        publish=False,
    )
    replace_testcases(
        e2e_server,
        author["token"],
        problem["id"],
        [
            {"input": "10 20\n", "output": "ac\n"},
            {"input": "-5 8\n", "output": "ac\n"},
        ],
    )
    submit_problem(e2e_server, author["token"], problem["id"])
    submission = submit(
        e2e_server, author["token"], problem["id"], language="CPP", code=CPP_ADD
    )
    detail = wait_submission(e2e_server, submission["id"], author["token"], timeout=120)
    assert detail["status"] == "ACCEPTED", detail
    assert [case["ordinal"] for case in detail["cases"]] == [1, 2]
    assert all(case["status"] == "ACCEPTED" for case in detail["cases"])


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactive_across_languages(e2e_server, judge_agent):
    cases = [
        ("PYTHON3", PY_ADD),
        ("C", C_ADD),
        ("JAVA", JAVA_ADD),
    ]
    for language, code in cases:
        author, problem = interactive_problem(
            e2e_server,
            MODE_INTERACTOR,
            output_text="ac",
            title=unique(f"Interactive {language} "),
        )
        submission = submit(
            e2e_server, author["token"], problem["id"], language=language, code=code
        )
        detail = wait_submission(
            e2e_server, submission["id"], author["token"], timeout=120
        )
        assert detail["status"] == "ACCEPTED", (
            language,
            detail["status"],
            detail.get("judgeMessage"),
            detail.get("compileMessage"),
            detail.get("cases"),
        )


@pytest.mark.e2e
@pytest.mark.isolate
def test_interactive_progress_is_visible_while_judging(e2e_server, judge_agent):
    author = register_user(e2e_server, username=unique("iprog"))
    problem = create_interactive_problem(
        e2e_server,
        author["token"],
        MODE_INTERACTOR,
        input_text="1 2\n",
        output_text="ac",
        title=unique("Interactive Progress "),
        publish=False,
    )
    replace_testcases(
        e2e_server,
        author["token"],
        problem["id"],
        [
            {"input": "1 2\n", "output": "ac\n"},
            {"input": "3 4\n", "output": "ac\n"},
        ],
    )
    submit_problem(e2e_server, author["token"], problem["id"])
    code = r"""
#include <iostream>
#include <chrono>
#include <thread>
int main() {
    long long a, b;
    if (!(std::cin >> a >> b)) return 4;
    std::this_thread::sleep_for(std::chrono::milliseconds(300));
    std::cout << (a + b) << std::endl;
    return 0;
}
"""
    submission = submit(
        e2e_server, author["token"], problem["id"], language="CPP", code=code
    )
    saw_active = False
    detail = None
    for _ in range(300):
        progress = e2e_server.api().get(
            "/api/v1/submissions/progress", params={"ids": submission["id"]}
        ).assert_ok()
        if progress["items"]:
            item = progress["items"][0]
            if item["status"] == "JUDGING" and item["cases"]:
                saw_active = True
        detail = e2e_server.api().get(
            f"/api/v1/submissions/{submission['id']}", token=author["token"]
        ).assert_ok()
        if detail["status"] not in {"PENDING", "JUDGING"}:
            break
        time.sleep(0.05)
    assert detail is not None and detail["status"] == "ACCEPTED", detail
    assert saw_active, "interactive progress was never exposed while judging"
