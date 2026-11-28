"""Marketing requests, imported by build_collection.py."""


def marketing_folder(req, status, save):
    nl = '\n'

    def numeric_version(item, var):
        # the generic CRUD endpoints want a JSON number, so the placeholder must not be quoted
        b = item['request']['body']
        b['raw'] = b['raw'].replace('"{{' + var + '}}"', '{{' + var + '}}')
        return item

    return ('5c Marketing and campaigns', [
        req('Starter e-mail template exists', 'GET', '/email-templates', None,
            status(200) + nl + 'const t = pm.response.json().items[0];' + nl + save('templateId', 't.id') + nl + 'pm.test("template carries the unsubscribe link", () => pm.expect(t.body).to.include("{{unsubscribe_link}}"));'),
        req('Unknown segment criterion is refused (422)', 'POST', '/segments', {'name': 'Bad', 'entity': 'LEAD', 'criteria': {'password': 'x'}}, status(422)),
        req('Create a consented lead', 'POST', '/leads', {'name': 'Campaign Reader', 'email': 'reader@campaign.test', 'consentMarketing': True},
            status(201) + nl + save('mkLeadA', 'pm.response.json().id')),
        req('Create a lead without consent', 'POST', '/leads', {'name': 'Campaign Silent', 'email': 'silent@campaign.test', 'consentMarketing': False},
            status(201) + nl + save('mkLeadB', 'pm.response.json().id')),
        req('Segment of new leads', 'POST', '/segments', {'name': 'New leads', 'entity': 'LEAD', 'criteria': {'status': 'NEW'}},
            status(201) + nl + save('segmentId', 'pm.response.json().id')),
        req('Segment preview separates consent', 'GET', '/segments/{{segmentId}}/preview', None,
            status(200) + nl + 'pm.test("counts", () => { const p = pm.response.json(); pm.expect(p.total).to.be.at.least(2); pm.expect(p.withoutConsent).to.be.at.least(1); pm.expect(p.canBeEmailed).to.be.at.least(1); });'),
        req('Create a campaign', 'POST', '/campaigns', {'name': 'Newman launch', 'channel': 'EMAIL', 'templateId': '{{templateId}}', 'segmentId': '{{segmentId}}', 'budget': 5000, 'currency': 'INR'},
            status(201) + nl + save('campaignId', 'pm.response.json().id') + nl + save('campaignVersion', 'pm.response.json().version') + nl + 'pm.test("starts as draft", () => pm.expect(pm.response.json().status).to.eql("DRAFT"));'),
        req('A draft cannot be sent (409)', 'POST', '/campaigns/{{campaignId}}/send', None, status(409)),
        numeric_version(req('Start the campaign', 'PATCH', '/campaigns/{{campaignId}}', {'status': 'ACTIVE', 'version': '{{campaignVersion}}'}, status(200)), 'campaignVersion'),
        req('Add the segment to the campaign', 'POST', '/campaigns/{{campaignId}}/members/from-segment', None,
            status(200) + nl + 'pm.test("added", () => pm.expect(pm.response.json().added).to.be.at.least(2));'),
        req('Mail status says whether anything is delivered', 'GET', '/marketing/mail-status', None,
            status(200) + nl + 'pm.test("log-only by default", () => { const m = pm.response.json(); pm.expect(m.provider).to.eql("LOG_ONLY"); pm.expect(m.delivers).to.eql(false); });'),
        req('Send: consent is respected, nothing claims delivery', 'POST', '/campaigns/{{campaignId}}/send', None,
            status(200) + nl + 'pm.test("one sent, others skipped, not delivered", () => { const r = pm.response.json(); pm.expect(r.sent).to.be.at.least(1); pm.expect(r.skipped).to.be.at.least(1); pm.expect(r.delivered).to.eql(false); pm.expect(r.failed).to.eql(0); });'),
        req('Sending again sends nobody twice', 'POST', '/campaigns/{{campaignId}}/send', None,
            status(200) + nl + 'pm.test("nothing new", () => pm.expect(pm.response.json().sent).to.eql(0));'),
        req('Record a campaign cost', 'POST', '/campaign-costs', {'campaignId': '{{campaignId}}', 'amount': 1250, 'description': 'Newman ads'}, status(201)),
        req('Cost must be positive (422)', 'POST', '/campaign-costs', {'campaignId': '{{campaignId}}', 'amount': 0}, status(422)),
        req('Create a web form', 'POST', '/web-forms', {'name': 'Newman landing', 'campaignId': '{{campaignId}}'},
            status(201) + nl + save('webFormId', 'pm.response.json().id') + nl + save('formKey', 'pm.response.json().publicKey')),
        req('Public form info needs no sign-in', 'GET', '/public/forms/{{formKey}}', None,
            status(200) + nl + 'pm.test("no tenant detail leaks", () => { const j = pm.response.json(); pm.expect(j.consentText).to.be.a("string"); pm.expect(j.tenantId).to.eql(undefined); });', auth=False),
        req('Submission without consent is refused (422)', 'POST', '/public/forms/{{formKey}}/submissions', {'name': 'Visitor', 'email': 'visitor@campaign.test', 'consent': False}, status(422), auth=False),
        req('Submission with consent creates an attributed lead', 'POST', '/public/forms/{{formKey}}/submissions', {'name': 'Newman Visitor', 'email': 'visitor@campaign.test', 'phone': '+91 98765 11111', 'consent': True},
            status(201), auth=False),
        req('Bot submission (honeypot) is acknowledged but not stored', 'POST', '/public/forms/{{formKey}}/submissions', {'name': 'Bot', 'email': 'bot@spam.test', 'consent': True, 'website': 'http://spam.example'}, status(201), auth=False),
        req('The captured lead carries its campaign and consent', 'GET', '/leads?q=visitor@campaign.test', None,
            status(200) + nl + 'pm.test("attributed", () => { const l = pm.response.json().items[0]; pm.expect(l.campaignName).to.eql("Newman launch"); pm.expect(l.consentMarketing).to.eql(true); });'),
        req('The bot left no lead', 'GET', '/leads?q=bot@spam.test', None, status(200) + nl + 'pm.test("none", () => pm.expect(pm.response.json().items.length).to.eql(0));'),
        req('Unknown form key looks like any other missing form (404)', 'GET', '/public/forms/{{formKey}}ff', None, status(404), auth=False),
        req('Campaign performance', 'GET', '/campaigns/{{campaignId}}/performance', None,
            status(200) + nl + 'pm.test("numbers add up", () => { const p = pm.response.json(); pm.expect(p.leads).to.eql(1); pm.expect(p.spent).to.eql(1250); pm.expect(p.costPerLead).to.eql(1250); pm.expect(p.sent).to.be.at.least(1); pm.expect(p.responded).to.eql(1); });'),
        req('Marketing dashboard', 'GET', '/analytics/dashboards/marketing', None,
            status(200) + nl + 'pm.test("totals", () => { const d = pm.response.json(); pm.expect(d.totals.active).to.be.at.least(1); pm.expect(d.campaigns.length).to.be.at.least(1); });'),
    ])
