"""AI assistance requests, imported by build_collection.py."""


def ai_folder(req, status, save):
    nl = '\n'

    def numeric_version(item, var):
        b = item['request']['body']
        b['raw'] = b['raw'].replace('"{{' + var + '}}"', '{{' + var + '}}')
        return item

    q = 'How long do customers have to return hardware for a refund?'
    return ('5d AI assistance', [
        req('AI is off by default and says what is connected', 'GET', '/ai/status', None,
            status(200) + nl + 'pm.test("off, no language model", () => { const s = pm.response.json(); pm.expect(s.enabled).to.eql(false); pm.expect(s.languageModel).to.eql(false); });'),
        req('Summary is refused while AI is off (409)', 'POST', '/ai/summarize', {'entity': 'LEAD', 'id': '{{leadId}}'},
            status(409) + nl + 'pm.test("code", () => pm.expect(pm.response.json().code).to.eql("AI_DISABLED"));'),
        req('AI needs a sign-in (401)', 'POST', '/ai/summarize', {'entity': 'LEAD', 'id': '{{leadId}}'}, status(401), auth=False),
        req('An administrator turns AI on', 'PUT', '/ai/settings', {'enabled': True}, status(200) + nl + 'pm.test("on", () => pm.expect(pm.response.json().enabled).to.eql(true));'),
        req('Summarise a lead', 'POST', '/ai/summarize', {'entity': 'LEAD', 'id': '{{leadId}}'},
            status(200) + nl + 'pm.test("labelled as rules, no contact details", () => { const r = pm.response.json(); pm.expect(r.generatedBy).to.eql("RULES"); pm.expect(r.summary).to.be.a("string"); pm.expect(r.summary).to.not.include("@"); });'),
        req('Suggested next steps are advice only', 'POST', '/ai/assist', {'entity': 'LEAD', 'id': '{{leadId}}'},
            status(200) + nl + 'pm.test("needs confirmation", () => { const r = pm.response.json(); pm.expect(r.requiresConfirmation).to.eql(true); pm.expect(r.actions.length).to.be.above(0); });'),
        req('E-mail draft is not sent', 'POST', '/ai/draft-email', {'entity': 'LEAD', 'id': '{{leadId}}'},
            status(200) + nl + 'pm.test("draft only", () => { const r = pm.response.json(); pm.expect(r.sent).to.eql(false); pm.expect(r.body).to.be.a("string"); });'),
        req('Unknown record type is refused (422)', 'POST', '/ai/summarize', {'entity': 'PASSWORD', 'id': '{{leadId}}'}, status(422)),
        req('Missing record is 404', 'POST', '/ai/summarize', {'entity': 'LEAD', 'id': '00000000-0000-0000-0000-000000000000'}, status(404)),
        req('Create a knowledge article (starts as draft)', 'POST', '/knowledge-articles',
            {'title': 'Refund policy {{$timestamp}}', 'body': 'Customers may return hardware within 30 days of delivery for a full refund.\n\nSoftware licences are refundable within 14 days if unused.'},
            status(201) + nl + save('articleId', 'pm.response.json().id') + nl + save('articleVersion', 'pm.response.json().version') + nl + 'pm.test("draft", () => pm.expect(pm.response.json().status).to.eql("DRAFT"));'),
        req('A draft is never used to answer', 'POST', '/ai/ask', {'question': q},
            status(200) + nl + 'pm.test("no answer", () => pm.expect(pm.response.json().answered).to.eql(false));'),
        numeric_version(req('Approve the article', 'PATCH', '/knowledge-articles/{{articleId}}', {'status': 'APPROVED', 'version': '{{articleVersion}}'},
            status(200) + nl + 'pm.test("approved", () => pm.expect(pm.response.json().status).to.eql("APPROVED"));'), 'articleVersion'),
        req('Approved article answers with a citation', 'POST', '/ai/ask', {'question': q},
            status(200) + nl + 'pm.test("answer cites the article", () => { const r = pm.response.json(); pm.expect(r.answered).to.eql(true); pm.expect(r.answer).to.include("30 days"); pm.expect(r.citations[0].articleId).to.eql(pm.collectionVariables.get("articleId")); });'),
        req('No match means no guess', 'POST', '/ai/ask', {'question': 'What is the airspeed of a swallow in the rainforest?'},
            status(200) + nl + 'pm.test("no answer", () => pm.expect(pm.response.json().answered).to.eql(false));'),
        req('Lead score is explained', 'GET', '/ai/lead-scoring/leads/{{leadId}}', None,
            status(200) + nl + 'pm.test("factors add up to the score", () => { const r = pm.response.json(); pm.expect(r.factors.reduce((a, f) => a + f.points, 0)).to.eql(r.score); });'),
        req('Lead scoring evaluation is honest about data', 'GET', '/ai/lead-scoring/evaluation', None,
            status(200) + nl + 'pm.test("verdict present", () => pm.expect(["NOT_ENOUGH_DATA", "USEFUL", "WEAK"]).to.include(pm.response.json().verdict));'),
        req('Usage log', 'GET', '/ai/usage', None,
            status(200) + nl + 'pm.test("counted", () => pm.expect(pm.response.json().totals.requests).to.be.at.least(6));'),
        req('An administrator turns AI off again', 'PUT', '/ai/settings', {'enabled': False}, status(200)),
        req('Off means off (409)', 'POST', '/ai/ask', {'question': q}, status(409)),
    ])
