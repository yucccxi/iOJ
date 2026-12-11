from __future__ import annotations

import pytest

from support.factories import create_problem, register_user, unique


@pytest.mark.api
def test_public_and_protected_endpoint_matrix(default_server):
    api = default_server.api()
    user = register_user(default_server, username=unique("matrix"))

    assert api.get(f"/api/v1/users/by-id/{user['id']}").code == 0
    assert api.get(f"/api/v1/users/by-username/{user['username']}").code == 0
    assert api.get("/api/v1/meta/languages").code == 0
    assert api.get("/api/v1/meta/tags").code == 0
    assert api.get("/api/v1/meta/scopes").code == 0
    assert api.get("/api/v1/catalog").code == 0
    assert api.get("/api/v1/submissions").code == 0

    protected = [
        ("GET", "/api/v1/auth/me", None),
        ("GET", "/api/v1/users/me", None),
        ("PATCH", "/api/v1/users/me", {"nickname": "x"}),
        ("GET", "/api/v1/problems/mine", None),
        ("POST", "/api/v1/submissions", {"problemId": 1, "language": "CPP", "code": "x"}),
        ("POST", "/api/v1/admin/tags", {"name": "x"}),
        ("POST", "/api/v1/admin/scopes", {"name": "x"}),
        ("GET", "/api/v1/admin/users", None),
        ("GET", "/api/v1/admin/problems", None),
        ("GET", "/api/v1/admin/judge-keys", None),
        ("GET", "/api/v1/admin/judge-nodes", None),
        ("GET", "/internal/judge/config", None),
    ]
    for method, path, body in protected:
        response = api.request(method, path, json=body)
        assert response.status_code == 401, (method, path, response.describe())
        assert response.code == 1002, (method, path, response.describe())

    admin_endpoints = [
        ("POST", "/api/v1/admin/tags", {"name": "x"}),
        ("POST", "/api/v1/admin/scopes", {"name": "x"}),
        ("GET", "/api/v1/admin/users", None),
        ("GET", "/api/v1/admin/problems", None),
        ("GET", "/api/v1/admin/judge-keys", None),
        ("GET", "/api/v1/admin/judge-nodes", None),
    ]
    for method, path, body in admin_endpoints:
        response = api.request(method, path, token=user["token"], json=body)
        assert response.status_code == 403, (method, path, response.describe())
        assert response.code == 1003, (method, path, response.describe())


@pytest.mark.api
def test_author_and_admin_only_resources(default_server, admin_token):
    api = default_server.api()
    owner = register_user(default_server, username=unique("secowner"))
    other = register_user(default_server, username=unique("secother"))
    problem = create_problem(default_server, owner["token"], title=unique("Secure "))
    pid = problem["id"]

    for token in (None, other["token"]):
        status = 401 if token is None else 403
        api.get(f"/api/v1/problems/{pid}/testcases", token=token).assert_error(
            1002 if token is None else 1003, status=status
        )
        api.get(f"/api/v1/problems/{pid}/checker", token=token).assert_error(
            1002 if token is None else 1003, status=status
        )

    assert api.get(f"/api/v1/problems/{pid}/testcases", token=owner["token"]).code == 0
    assert api.get(f"/api/v1/problems/{pid}/checker", token=admin_token).code == 0


@pytest.mark.api
def test_hidden_problem_is_only_visible_to_author_and_admin(review_server):
    api = review_server.api()
    author = register_user(review_server, username=unique("hidden"))
    other = register_user(review_server, username=unique("hiddenother"))
    problem = create_problem(review_server, author["token"], title=unique("Hidden "))
    pid = problem["id"]

    api.get(f"/api/v1/problems/{pid}").assert_error(3002, status=403)
    api.get(f"/api/v1/problems/{pid}", token=other["token"]).assert_error(3002, status=403)
    assert api.get(f"/api/v1/problems/{pid}", token=author["token"]).code == 0
    assert api.get(f"/api/v1/problems/{pid}", token=review_server.login_admin()).code == 0
