from __future__ import annotations

import pytest
from websockets.exceptions import InvalidStatus

from support.factories import unique
from support.proc import wait_until
from support.ws import JudgeWs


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
    ws = JudgeWs(default_server, key, node_id, max_concurrency=2)
    ws.__enter__()
    try:
        nodes = api.get("/api/v1/admin/judge-nodes", token=admin_token).assert_ok()
        node = next(item for item in nodes if item["nodeId"] == node_id)
        assert node["status"] == "ONLINE"
        assert node["maxConcurrency"] == 2
        assert node["runningTasks"] == 0
        assert node["languages"] == ["JAVA", "CPP", "C", "PYTHON3"]
    finally:
        ws.close()

    api.delete(f"/api/v1/admin/judge-keys/{created['id']}", token=admin_token).assert_ok()
    api.get("/internal/judge/config", token=key).assert_error(1002, status=401)


@pytest.mark.api
def test_disabling_key_closes_live_connection(default_server, admin_token):
    api = default_server.api()
    created = api.post(
        "/api/v1/admin/judge-keys", token=admin_token, json={"name": unique("disable-")}
    ).assert_ok()
    key = created["key"]
    node_id = unique("disable-node-")
    ws = JudgeWs(default_server, key, node_id)
    ws.__enter__()
    try:
        wait_until(
            lambda: any(
                item["nodeId"] == node_id and item["status"] == "ONLINE"
                for item in api.get("/api/v1/admin/judge-nodes", token=admin_token).assert_ok()
            ),
            timeout=5,
            description="node online",
        )
        api.patch(
            f"/api/v1/admin/judge-keys/{created['id']}",
            token=admin_token,
            json={"enabled": False},
        ).assert_ok()
        wait_until(
            lambda: any(
                item["nodeId"] == node_id and item["status"] == "OFFLINE"
                for item in api.get("/api/v1/admin/judge-nodes", token=admin_token).assert_ok()
            ),
            timeout=5,
            description="node offline after key disable",
        )
    finally:
        ws.close()


@pytest.mark.api
def test_websocket_handshake_rejects_invalid_key(default_server):
    ws = JudgeWs(default_server, "jsk_invalid", unique("invalid-node-"))
    with pytest.raises(InvalidStatus) as error:
        ws.connect()
    assert error.value.response.status_code == 401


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
