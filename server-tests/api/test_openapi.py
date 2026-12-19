from __future__ import annotations

import json

import pytest
from deepdiff import DeepDiff

from support import settings


@pytest.mark.api
def test_openapi_matches_committed_contract(auth_server):
    api = auth_server.api()
    response = api.get("/v3/api-docs")
    assert response.status_code == 200, response.describe()
    generated = response.json
    expected = json.loads(settings.OPENAPI_JSON.read_text(encoding="utf-8"))

    diff = DeepDiff(expected, generated, ignore_order=False)
    assert not diff, f"OpenAPI drift; update openapi/ioj-api-v1.json:\n{diff}"

    assert generated["info"]["title"] == "iOJ API"
    assert "/api/v1/catalog" in generated["paths"]
    assert "/api/v1/problems/{id}" in generated["paths"]
    assert "/api/v1/users/by-id/{id}" in generated["paths"]
    assert "/api/v1/users/by-username/{username}" in generated["paths"]
    assert "/api/v1/users/{id}" not in generated["paths"]
    assert (
        generated["paths"]["/api/v1/users/by-id/{id}"]["get"]["operationId"]
        == "profileById"
    )
    assert (
        generated["paths"]["/api/v1/users/by-username/{username}"]["get"]["operationId"]
        == "profileByUsername"
    )
    assert "/internal/judge/config" not in generated["paths"]
    assert "security" not in generated
    assert "/api/v1/problems/{id}/interactor" in generated["paths"]
    save_schema = generated["components"]["schemas"]["ProblemSaveRequest"]
    assert "problemType" in save_schema["required"]
    detail_props = generated["components"]["schemas"]["ProblemDetailVO"]["properties"]
    assert "problemType" in detail_props
    assert "hasInteractor" in detail_props
    login = generated["paths"]["/api/v1/auth/login"]["post"]
    assert "security" not in login
    assert "default" in login["responses"]
    assert "400" not in login["responses"]

    for name in ("SubmissionSummaryVO", "SubmissionDetailVO", "SubmissionCaseVO"):
        schema = generated["components"]["schemas"][name]
        assert "statusText" not in schema["properties"]
        assert "statusText" not in schema["required"]

    for name in ("TestcaseSummaryVO", "TestcaseDetailVO"):
        assert generated["components"]["schemas"][name]["properties"]["id"]["type"] == "string"

    for method in ("get", "delete"):
        operation = generated["paths"]["/api/v1/problems/{problemId}/testcases/{testcaseId}"][
            method
        ]
        testcase_param = next(
            param for param in operation["parameters"] if param["name"] == "testcaseId"
        )
        assert testcase_param["schema"] == {"type": "string"}


@pytest.mark.api
def test_openapi_static_file_is_served(auth_server):
    response = auth_server.api().get("/openapi/ioj-api-v1.json")
    assert response.status_code == 200
    assert "application/json" in response.headers.get("content-type", "")
    body = json.loads(response.text)
    assert body["info"]["title"] == "iOJ API"
    assert body["paths"]["/api/v1/auth/login"]["post"]
