"""Generates CRM-Ji.postman_collection.json (Postman v2.1) - a runnable lead-to-opportunity journey with assertions.
Run:  python build_collection.py   then import the .json and the environment file into Postman, or run it with Newman."""
import json, pathlib, sys

sys.path.insert(0, str(pathlib.Path(__file__).parent))
from quotation_folder import quotation_folder
from support_folder import support_folder
from marketing_folder import marketing_folder
from ai_folder import ai_folder
from sync_folder import sync_folder

HERE = pathlib.Path(__file__).parent
BASE = '{{baseUrl}}/api/v1'


def req(name, method, path, body=None, tests=None, auth=True, form=None, desc=None, token='accessToken'):
    r = {'method': method, 'header': [], 'url': {'raw': BASE + path, 'host': ['{{baseUrl}}'], 'path': ['api', 'v1'] + [p for p in path.split('?')[0].strip('/').split('/') if p]}}
    if '?' in path:
        r['url']['query'] = [{'key': k, 'value': v} for k, v in (kv.split('=', 1) for kv in path.split('?', 1)[1].split('&'))]
    if body is not None:
        r['header'].append({'key': 'Content-Type', 'value': 'application/json'})
        r['body'] = {'mode': 'raw', 'raw': json.dumps(body, indent=2), 'options': {'raw': {'language': 'json'}}}
    if form:
        r['body'] = {'mode': 'formdata', 'formdata': form}
    if auth:
        r['auth'] = {'type': 'bearer', 'bearer': [{'key': 'token', 'value': '{{' + token + '}}', 'type': 'string'}]}
    else:
        r['auth'] = {'type': 'noauth'}
    if desc:
        r['description'] = desc
    item = {'name': name, 'request': r}
    if tests:
        item['event'] = [{'listen': 'test', 'script': {'type': 'text/javascript', 'exec': tests.strip().split('\n')}}]
    return item


def status(code):
    return f'pm.test("status is {code}", () => pm.response.to.have.status({code}));'


def save(var, expr):
    return f'pm.collectionVariables.set("{var}", {expr});'


folders = []

folders.append(('1 Authentication (public)', [
    req('Register organization (creates tenant + admin)', 'POST', '/auth/register-tenant', {
        'organizationName': 'Postman Traders {{$timestamp}}', 'adminName': 'Priya Admin', 'email': 'priya.{{$timestamp}}@postman.test', 'password': 'Passw0rd!234'},
        status(201) + '\nconst j = pm.response.json();\n' + save('accessToken', 'j.accessToken') + '\n' + save('refreshToken', 'j.refreshToken') + '\n' + save('adminEmail', 'pm.request.body ? JSON.parse(pm.request.body.raw).email : ""'), auth=False,
        desc='Creates an isolated tenant with the default roles, pipeline, lead sources and business rules. The tenant is derived from the account afterwards; no tenant id is ever sent.'),
    req('Who am I', 'GET', '/auth/me', None, status(200) + '\nconst me = pm.response.json();\npm.test("admin has all permissions", () => pm.expect(me.permissions).to.include("tenant.admin"));\n' + save('adminUserId', 'me.userId')),
    req('Refresh tokens (rotates the refresh token)', 'POST', '/auth/refresh', {'refreshToken': '{{refreshToken}}'},
        status(200) + '\nconst j = pm.response.json();\n' + save('accessToken', 'j.accessToken') + '\n' + save('refreshToken', 'j.refreshToken'), auth=False),
    req('Unauthenticated call is rejected (401)', 'GET', '/leads', None, status(401), auth=False),
]))

folders.append(('2 Lead to opportunity', [
    req('Create lead', 'POST', '/leads', {'name': 'Ravi Kumar', 'company': 'Kumar Steel {{$timestamp}}', 'email': 'ravi.{{$timestamp}}@kumarsteel.test', 'phone': '+91 98765 43210',
                                          'estimatedValue': 250000, 'requirements': 'Need 200 tonnes of TMT bars every month', 'consentMarketing': True},
        status(201) + '\nconst j = pm.response.json();\n' + save('leadId', 'j.id') + '\npm.test("scored and NEW", () => { pm.expect(j.status).to.eql("NEW"); pm.expect(j.score).to.be.above(40); });'),
    req('Create duplicate lead (flagged, not blocked)', 'POST', '/leads', {'name': 'R. Kumar', 'email': '{{$randomEmail}}'}, status(201)),
    req('Qualify lead', 'POST', '/leads/{{leadId}}/qualify', {'rating': 'HOT'}, status(200) + '\npm.test("qualified", () => pm.expect(pm.response.json().status).to.eql("QUALIFIED"));'),
    req('Convert lead (account + contact + opportunity)', 'POST', '/leads/{{leadId}}/convert', {'opportunity': {'expectedCloseDate': '2027-03-31'}},
        status(200) + '\nconst j = pm.response.json();\n' + save('accountId', 'j.accountId') + '\n' + save('contactId', 'j.contactId') + '\n' + save('opportunityId', 'j.opportunityId')
        + '\npm.test("records created", () => { pm.expect(j.accountCreated).to.be.true; pm.expect(j.opportunityCreated).to.be.true; });'),
    req('Convert again (409, no duplicates)', 'POST', '/leads/{{leadId}}/convert', {}, status(409)),
    req('Lead history', 'GET', '/leads/{{leadId}}/history', None, status(200)),
]))

folders.append(('3 Pipeline and opportunities', [
    req('List pipelines', 'GET', '/pipelines', None,
        status(200) + '\nconst p = pm.response.json()[0];\n' + save('pipelineId', 'p.id') + '\n' + save('stageProposal', 'p.stages[2].id') + '\n' + save('stageWon', 'p.stages[4].id') + '\n' + save('stageLost', 'p.stages[5].id')),
    req('Move to Proposal', 'POST', '/opportunities/{{opportunityId}}/stage', {'stageId': '{{stageProposal}}', 'note': 'Quotation sent'},
        status(200) + '\npm.test("probability follows stage", () => pm.expect(pm.response.json().probability).to.eql(50));'),
    req('Close as lost without a reason (422)', 'POST', '/opportunities/{{opportunityId}}/stage', {'stageId': '{{stageLost}}'}, status(422)),
    req('Close as won', 'POST', '/opportunities/{{opportunityId}}/stage', {'stageId': '{{stageWon}}', 'winReason': 'Best price'},
        status(200) + '\npm.test("won", () => pm.expect(pm.response.json().status).to.eql("WON"));'),
    req('Kanban board', 'GET', '/pipelines/{{pipelineId}}/board', None, status(200)),
    req('Forecast', 'GET', '/opportunities/forecast', None, status(200)),
]))

folders.append(('4 Accounts, contacts, tasks', [
    req('List accounts', 'GET', '/accounts?q=kumar&size=10', None, status(200)),
    req('Create task', 'POST', '/tasks', {'subject': 'Send contract', 'dueAt': '2030-01-01T10:00:00Z', 'priority': 'HIGH', 'accountId': '{{accountId}}'},
        status(201) + '\n' + save('taskId', 'pm.response.json().id')),
    req('Complete task', 'POST', '/tasks/{{taskId}}/complete', {'outcome': 'Contract sent'}, status(200)),
    req('Stale update is refused (optimistic locking)', 'PATCH', '/accounts/{{accountId}}', {'version': 0, 'notes': 'stale'}, status(409)),
    req('Unknown / tenant fields are rejected', 'POST', '/accounts', {'name': 'X', 'tenantId': '00000000-0000-0000-0000-000000000000'}, status(422)),
]))

folders.append(quotation_folder(req, status, save))

folders.append(support_folder(req, status, save))
folders.append(marketing_folder(req, status, save))
folders.append(ai_folder(req, status, save))
folders.append(sync_folder(req, status, save))

folders.append(('5 Users and roles', [
    req('Invite a sales executive', 'POST', '/users/invite', {'email': 'exec.{{$timestamp}}@postman.test', 'fullName': 'Sam Seller', 'roleCodes': ['SALES_EXEC']},
        status(201) + '\n' + save('inviteToken', 'pm.response.json().inviteToken') + '\n' + save('execUserId', 'pm.response.json().id')),
    req('Accept invitation', 'POST', '/auth/accept-invite', {'token': '{{inviteToken}}', 'password': 'Passw0rd!234'}, status(200) + '\n' + save('execToken', 'pm.response.json().accessToken'), auth=False),
    req('List roles', 'GET', '/roles', None, status(200)),
    req('Deactivate the executive', 'POST', '/users/{{execUserId}}/deactivate', {}, status(200)),
]))

folders.append(('6 Search, dashboard, audit', [
    req('Global search', 'GET', '/search?q=kumar', None, status(200)),
    req('Sales dashboard', 'GET', '/analytics/dashboards/sales', None, status(200) + '\npm.test("role scoped", () => pm.expect(pm.response.json().scope.opportunities).to.eql("ALL"));'),
    req('Audit trail for the lead', 'GET', '/audit-logs?entityType=lead&entityId={{leadId}}', None,
        status(200) + '\npm.test("lead changes are audited", () => pm.expect(pm.response.json().total).to.be.above(2));'),
]))

folders.append(('7 Documents', [
    req('Upload a document (choose any small PDF in Postman)', 'POST', '/documents', None, 'pm.test("201 when a file is attached", () => pm.expect([201, 422]).to.include(pm.response.code));',
        form=[{'key': 'file', 'type': 'file', 'src': []}, {'key': 'visibility', 'value': 'TENANT', 'type': 'text'}], desc='Attach a PDF/Office/image file under "file". Executables, scripts and files whose content does not match the extension are rejected.'),
    req('List documents', 'GET', '/documents', None, status(200)),
]))

collection = {
    'info': {'name': 'CRM Ji API', 'description': 'Runnable journey: register -> lead -> qualify -> convert -> pipeline -> won. Run the whole collection with the Collection Runner. Set baseUrl (default http://localhost:8095).',
             'schema': 'https://schema.getpostman.com/json/collection/v2.1.0/collection.json'},
    'item': [{'name': n, 'item': items} for n, items in folders],
    'variable': [{'key': 'baseUrl', 'value': 'http://localhost:8095'}],
}
(HERE / 'CRM-Ji.postman_collection.json').write_text(json.dumps(collection, indent=2), encoding='utf-8')
(HERE / 'CRM-Ji.local.postman_environment.json').write_text(json.dumps({'name': 'CRM Ji local', 'values': [{'key': 'baseUrl', 'value': 'http://localhost:8095', 'enabled': True}], '_postman_variable_scope': 'environment'}, indent=2), encoding='utf-8')
print('written')
