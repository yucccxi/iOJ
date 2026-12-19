from __future__ import annotations

from typing import Any

from .factories import create_interactive_problem, register_user, unique

# Protocol used by the shared test interactor:
#   interactor reads "a b" from input.txt and a mode token from answer.txt,
#   sends "a b\n" to the contestant, reads one integer from the contestant and
#   returns a verdict based on the mode.
MODE_INTERACTOR = r"""
#include <cstdio>
#include <cstdlib>
#include <cstring>

int main() {
    FILE *in = fopen("input.txt", "r");
    FILE *ans = fopen("answer.txt", "r");
    int a = 0, b = 0;
    char mode[64] = "ac";
    if (!in || fscanf(in, "%d %d", &a, &b) != 2) return 3;
    if (ans && fscanf(ans, "%63s", mode) != 1) strcpy(mode, "ac");

    if (strcmp(mode, "noopen") == 0) {
        fprintf(stderr, "never opens fifo\n");
        return 3;
    }

    FILE *to = fopen("to_contestant", "w");
    FILE *from = fopen("from_contestant", "r");
    if (!to || !from) {
        fprintf(stderr, "fopen failed\n");
        return 3;
    }
    setvbuf(to, nullptr, _IONBF, 0);

    if (strcmp(mode, "neverwrite") == 0) {
        // Opens both FIFOs but never sends anything; waits for input.
        long long ignored = 0;
        fscanf(from, "%lld", &ignored);
        return 0;
    }

    fprintf(to, "%d %d\n", a, b);
    fflush(to);

    long long x = 0;
    int got = fscanf(from, "%lld", &x);

    if (strcmp(mode, "crash") == 0) {
        int *p = nullptr;
        *p = 1;
    }
    if (strcmp(mode, "exit3") == 0) {
        fprintf(stderr, "interactor boom\n");
        return 3;
    }
    if (strcmp(mode, "exit3both") == 0) {
        printf("stdout not used\n");
        fprintf(stderr, "stderr diagnostic\n");
        return 3;
    }
    if (strcmp(mode, "sleep") == 0) {
        for (;;) {}
    }
    if (strcmp(mode, "oom") == 0) {
        for (;;) {
            void *block = malloc(8 * 1024 * 1024);
            if (!block) break;
            memset(block, 1, 8 * 1024 * 1024);
        }
        return 0;
    }
    if (strcmp(mode, "wamsg") == 0) {
        printf("wrong answer message\n");
        return 1;
    }
    if (strcmp(mode, "waempty") == 0) {
        return 1;
    }
    if (strcmp(mode, "pemsg") == 0) {
        printf("format issue\n");
        return 2;
    }
    if (strcmp(mode, "peempty") == 0) {
        return 2;
    }
    if (strcmp(mode, "stderrwa") == 0) {
        fprintf(stderr, "stderr not shown\n");
        printf("wrong from stdout\n");
        return 1;
    }
    if (strcmp(mode, "longmsg") == 0) {
        for (int i = 0; i < 2000; i++) putchar('x');
        return 1;
    }
    if (strcmp(mode, "acmsg") == 0) {
        printf("all good\n");
        return 0;
    }
    if (strcmp(mode, "waforce") == 0) {
        return 1;
    }
    if (strcmp(mode, "acearly") == 0) {
        printf("early ok\n");
        return 0;
    }
    if (strcmp(mode, "ac") == 0) {
        return (got == 1 && x == (long long) a + b) ? 0 : 1;
    }
    return 3;
}
"""

INTERACTOR_NEVER_OPENS = r"""
#include <cstdio>
int main() {
    fprintf(stderr, "never opened any fifo\n");
    return 3;
}
"""

INTERACTOR_NEVER_OPENS_CLEAN = r"""
int main() { return 0; }
"""

INTERACTOR_ONLY_READS = r"""
#include <cstdio>
int main() {
    FILE *in = fopen("from_contestant", "r");
    if (!in) return 3;
    int x = 0;
    fscanf(in, "%d", &x);
    return 0;
}
"""

INTERACTOR_OPENS_BOTH_NO_WRITE = r"""
#include <cstdio>
int main() {
    FILE *in = fopen("from_contestant", "r");
    FILE *out = fopen("to_contestant", "w");
    if (!in || !out) return 3;
    int x = 0;
    fscanf(in, "%d", &x);
    return 0;
}
"""

INTERACTOR_DRAIN = r"""
#include <cstdio>
int main() {
    FILE *in = fopen("from_contestant", "r");
    FILE *out = fopen("to_contestant", "w");
    if (!in || !out) return 3;
    char buffer[4096];
    while (fread(buffer, 1, sizeof(buffer), in) > 0) {}
    return 0;
}
"""

INTERACTOR_FLOOD = r"""
#include <cstdio>
int main() {
    FILE *out = fopen("to_contestant", "w");
    if (!out) return 3;
    setvbuf(out, nullptr, _IONBF, 0);
    char chunk[1024];
    for (int i = 0; i < (int) sizeof(chunk); i++) chunk[i] = 'B';
    for (int i = 0; i < 4; i++) fwrite(chunk, 1, sizeof(chunk), out);
    fflush(out);
    return 0;
}
"""

CPP_FLOOD_STDOUT = r"""
#include <cstdio>
#include <chrono>
#include <thread>
int main() {
    char chunk[1024];
    for (int i = 0; i < (int) sizeof(chunk); i++) chunk[i] = 'A';
    for (int i = 0; i < 4; i++) fwrite(chunk, 1, sizeof(chunk), stdout);
    fflush(stdout);
    std::this_thread::sleep_for(std::chrono::milliseconds(500));
    return 0;
}
"""

CPP_LONG_WAIT = r"""
#include <chrono>
#include <thread>
int main() {
    std::this_thread::sleep_for(std::chrono::seconds(30));
    return 0;
}
"""

INTERACTOR_REVERSED_OPEN = r"""
#include <cstdio>
int main() {
    FILE *out = fopen("to_contestant", "w");
    FILE *in = fopen("from_contestant", "r");
    if (!in || !out) return 3;
    setvbuf(out, nullptr, _IONBF, 0);
    int a = 0, b = 0;
    FILE *input = fopen("input.txt", "r");
    fscanf(input, "%d %d", &a, &b);
    fprintf(out, "%d %d\n", a, b);
    fflush(out);
    long long x = 0;
    if (fscanf(in, "%lld", &x) != 1) return 2;
    return x == (long long) a + b ? 0 : 1;
}
"""

CPP_ADD = r"""
#include <iostream>
int main() {
    long long a, b;
    if (!(std::cin >> a >> b)) return 4;
    std::cout << (a + b) << std::endl;
    return 0;
}
"""

INTERACTOR_HANG = r"""
#include <cstdio>
int main() {
    FILE *in = fopen("from_contestant", "r");
    FILE *out = fopen("to_contestant", "w");
    if (!in || !out) return 3;
    int x = 0;
    fscanf(in, "%d", &x);
    for (;;) {}
}
"""

INTERACTOR_SEND_ANSWER_THEN_HANG = r"""
#include <cstdio>
int main() {
    FILE *in = fopen("from_contestant", "r");
    FILE *out = fopen("to_contestant", "w");
    FILE *ans = fopen("answer.txt", "r");
    if (!in || !out || !ans) return 3;
    setvbuf(out, nullptr, _IONBF, 0);
    char token[128] = {0};
    if (fscanf(ans, "%127s", token) != 1) return 3;
    fprintf(out, "%s\n", token);
    fflush(out);
    int x = 0;
    fscanf(in, "%d", &x);
    return 0;
}
"""

CPP_WAIT_FOREVER = r"""
#include <iostream>
int main() {
    long long a, b;
    if (!(std::cin >> a >> b)) return 4;
    for (;;) {}
}
"""

CPP_NO_STDIO = r"""
int main() { return 0; }
"""


def interactive_problem(
    server,
    interactor_source: str = MODE_INTERACTOR,
    *,
    input_text: str = "1 2\n",
    output_text: str = "ac",
    publish: bool = True,
    title: str | None = None,
    time_limit_ms: int = 2000,
    memory_limit_mb: int = 256,
) -> tuple[dict[str, Any], dict[str, Any]]:
    author = register_user(server, username=unique("iauthor"))
    problem = create_interactive_problem(
        server,
        author["token"],
        interactor_source,
        input_text=input_text,
        output_text=output_text,
        publish=publish,
        title=title or unique("Interactive "),
        time_limit_ms=time_limit_ms,
        memory_limit_mb=memory_limit_mb,
    )
    return author, problem
