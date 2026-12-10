from __future__ import annotations

import pytest

from support.factories import unique


ALL_LANGUAGES = ["JAVA", "CPP", "C", "PYTHON3"]


@pytest.mark.api
def test_admin_judge_key_lifecycle_and_node_registry(default_server, admin_token):
    api = default_server.api()
    created = api.post(
        "/api/v1/admin/judge-keys", token=admin_token, json={"name": unique("lifecycle-")}
    ).assert_ok()
    key = created["key"]
    assert key.startswith("jsk_")
    assert created["prefix"]

    listed = api.get("/api/v1/admin/judge-keys", token=admin_token).assert_ok()
    entry = next(item for item in listed if item["id"] == created["id"])
    assert entry["enabled"] is True
    assert "key" not in entry
    assert "keyHash" not in entry

    api.patch(
        f"/api/v1/admin/judge-keys/{created['id']}",
        token=admin_token,
        json={"enabled": False},
    ).assert_ok()
    api.get("/internal/judge/config", token=key).assert_error(1002, status=401)

    api.patch(
        f"/api/v1/admin/judge-keys/{created['id']}",
        token=admin_token,
        json={"enabled": True},
    ).assert_ok()
    assert api.get("/internal/judge/config", token=key).code == 0

    node_id = unique("lifecycle-node-")
    api.post(
        "/internal/judge/nodes/heartbeat",
        token=key,
        json={
            "nodeId": node_id,
            "hostname": "lifecycle-host",
            "version": "0.0.1",
            "languages": ALL_LANGUAGES,
            "maxConcurrency": 2,
            "runningTasks": 1,
            "isolateVersion": "2.7",
        },
    ).assert_ok()
    nodes = api.get("/api/v1/admin/judge-nodes", token=admin_token).assert_ok()
    node = next(item for item in nodes if item["nodeId"] == node_id)
    assert node["status"] == "ONLINE"
    assert node["maxConcurrency"] == 2
    assert node["runningTasks"] == 1
    assert node["languages"] == ALL_LANGUAGES
    assert node["isolateVersion"] == "2.7"

    api.delete(f"/api/v1/admin/judge-keys/{created['id']}", token=admin_token).assert_ok()
    api.get("/internal/judge/config", token=key).assert_error(1002, status=401)


@pytest.mark.api
def test_judge_key_validation_and_duplicate_names(default_server, admin_token):
    api = default_server.api()
    name = unique("dupe-key-")
    api.post("/api/v1/admin/judge-keys", token=admin_token, json={"name": name}).assert_ok()
    # Names are labels, not unique credentials; creation is allowed but keys stay distinct.
    second = api.post(
        "/api/v1/admin/judge-keys", token=admin_token, json={"name": name}
    ).assert_ok()
    assert second["key"].startswith("jsk_")
    api.post("/api/v1/admin/judge-keys", token=admin_token, json={"name": ""}).assert_error(
        1001, status=400
    )
    api.patch(
        "/api/v1/admin/judge-keys/999999", token=admin_token, json={"enabled": False}
    ).assert_error(1004, status=404)
