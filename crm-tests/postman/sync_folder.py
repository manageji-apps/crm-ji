"""Mobile sync requests, imported by build_collection.py."""


def sync_folder(req, status, save):
    nl = '\n'
    return ('5e Mobile sync', [
        req('Pull needs a sign-in (401)', 'GET', '/sync/pull', None, status(401), auth=False),
        req('Pull gives the cacheable snapshot', 'GET', '/sync/pull', None,
            status(200) + nl + 'pm.test("snapshot", () => { const p = pm.response.json(); pm.expect(p.retentionDays).to.eql(7); pm.expect(p.tasks).to.be.an("array"); pm.expect(p.user.id).to.be.a("string"); });' + nl + 'pm.collectionVariables.set("syncOpId", pm.variables.replaceIn("{{$guid}}"));'),
        req('Create a task offline (operation id is generated once)', 'POST', '/sync/push',
            {'operations': [{'opId': '{{syncOpId}}', 'type': 'TASK_CREATE', 'fields': {'subject': 'Newman offline task', 'priority': 'HIGH'}}]},
            status(200) + nl + 'pm.test("applied", () => { const r = pm.response.json().results[0]; pm.expect(r.status).to.eql("APPLIED"); pm.collectionVariables.set("syncTaskId", r.record.id); pm.collectionVariables.set("syncTaskVersion", r.record.version); });'),
        req('Repeating the same upload applies nothing twice', 'POST', '/sync/push',
            {'operations': [{'opId': '{{syncOpId}}', 'type': 'TASK_CREATE', 'fields': {'subject': 'Newman offline task', 'priority': 'HIGH'}}]},
            status(200) + nl + 'pm.test("replayed, same record", () => { const r = pm.response.json().results[0]; pm.expect(r.replayed).to.eql(true); pm.expect(r.record.id).to.eql(pm.collectionVariables.get("syncTaskId")); });'),
        req('A stale change is a conflict, not an overwrite', 'POST', '/sync/push',
            {'operations': [{'opId': '{{$guid}}', 'type': 'TASK_UPDATE', 'id': '{{syncTaskId}}', 'baseVersion': 0, 'fields': {'description': 'stale'}}]},
            status(200) + nl + 'pm.test("conflict with the server record", () => { const r = pm.response.json().results[0]; pm.expect(r.status).to.eql("CONFLICT"); pm.expect(r.server.id).to.eql(pm.collectionVariables.get("syncTaskId")); });'),
        req('Complete on the version the phone knows', 'POST', '/sync/push',
            {'operations': [{'opId': '{{$guid}}', 'type': 'TASK_COMPLETE', 'id': '{{syncTaskId}}', 'baseVersion': '{{syncTaskVersion}}', 'fields': {'outcome': 'done on the phone'}}]},
            status(200) + nl + 'pm.test("completed", () => { const r = pm.response.json().results[0]; pm.expect(r.status).to.eql("APPLIED"); pm.expect(r.record.status).to.eql("COMPLETED"); });'),
        req('An invalid change is refused for good', 'POST', '/sync/push',
            {'operations': [{'opId': '{{$guid}}', 'type': 'TASK_CREATE', 'fields': {'subject': ''}}]},
            status(200) + nl + 'pm.test("rejected", () => { const r = pm.response.json().results[0]; pm.expect(r.status).to.eql("REJECTED"); pm.expect(r.code).to.eql("VALIDATION_FAILED"); });'),
        req('An empty upload is refused (400)', 'POST', '/sync/push', {'operations': []}, status(400)),
    ])
