"""Quotation and approval requests, imported by build_collection.py (kept separate so the journey reads in order)."""


def quotation_folder(req, status, save):
    nl = '\n'
    return ('5a Quotations and approvals', [
        req('Create a product', 'POST', '/products', {'sku': 'PM-{{$timestamp}}', 'name': 'Steel widget', 'unitPrice': 1000, 'taxRate': 18},
            status(201) + nl + save('productId', 'pm.response.json().id')),
        req('Open a fresh opportunity to quote', 'POST', '/opportunities', {'name': 'Quote deal {{$timestamp}}', 'accountId': '{{accountId}}'},
            status(201) + nl + save('quoteOppId', 'pm.response.json().id')),
        req('Create a quotation (client totals are ignored)', 'POST', '/quotations',
            {'name': 'Widget supply', 'opportunityId': '{{quoteOppId}}', 'total': 1, 'lines': [{'productId': '{{productId}}', 'quantity': 10, 'discountPct': 20}]},
            status(201) + nl + 'const q = pm.response.json();' + nl + save('quotationId', 'q.id') + nl + save('quotationVersion', 'q.version') + nl
            + 'pm.test("server computed 10 x 1000, 20% off, 18% tax = 9440", () => { pm.expect(Number(q.total)).to.eql(9440); pm.expect(q.status).to.eql("DRAFT"); });'),
        req('Which approvals would apply', 'GET', '/quotations/{{quotationId}}/approval-path', None,
            status(200) + nl + 'pm.test("a 20% discount needs a sales manager", () => pm.expect(pm.response.json().steps[0].approverRole).to.eql("SALES_MANAGER"));'),
        req('Submit with nobody able to approve is refused (409)', 'POST', '/quotations/{{quotationId}}/submit', {'version': '{{quotationVersion}}'},
            status(409) + nl + 'pm.test("explains why", () => pm.expect(pm.response.json().code).to.eql("NO_APPROVER"));'),
        req('Invite a sales manager', 'POST', '/users/invite', {'email': 'mgr.{{$timestamp}}@postman.test', 'fullName': 'Mona Manager', 'roleCodes': ['SALES_MANAGER']},
            status(201) + nl + save('mgrInvite', 'pm.response.json().inviteToken')),
        req('Manager accepts the invitation', 'POST', '/auth/accept-invite', {'token': '{{mgrInvite}}', 'password': 'Passw0rd!234'},
            status(200) + nl + save('mgrToken', 'pm.response.json().accessToken'), auth=False),
        req('Submit for approval', 'POST', '/quotations/{{quotationId}}/submit', {'version': '{{quotationVersion}}'},
            status(200) + nl + 'pm.test("waits for approval", () => pm.expect(pm.response.json().status).to.eql("PENDING_APPROVAL"));'),
        req('Edit while pending is refused (409)', 'PUT', '/quotations/{{quotationId}}', {'name': 'sneaky', 'version': '{{quotationVersion}}'}, status(409)),
        req('Submitter cannot approve (403)', 'POST', '/quotations/{{quotationId}}/approve', {}, status(403)),
        req('Manager inbox', 'GET', '/approvals/inbox', None, status(200) + nl + 'pm.test("one item", () => pm.expect(pm.response.json().length).to.eql(1));', token='mgrToken'),
        req('Reject without a reason is refused (422)', 'POST', '/quotations/{{quotationId}}/reject', {}, status(422), token='mgrToken'),
        req('Manager approves', 'POST', '/quotations/{{quotationId}}/approve', {'comment': 'Approved for a strategic account'},
            status(200) + nl + 'pm.test("approved and the decision is recorded", () => { const q = pm.response.json(); pm.expect(q.status).to.eql("APPROVED"); pm.expect(q.approvals[0].steps[0].decidedByName).to.eql("Mona Manager"); });', token='mgrToken'),
        req('Mark as sent', 'POST', '/quotations/{{quotationId}}/send', {}, status(200)),
        req('Customer accepts', 'POST', '/quotations/{{quotationId}}/accept', {}, status(200) + nl + 'pm.test("accepted", () => pm.expect(pm.response.json().status).to.eql("ACCEPTED"));'),
        req('Approval rules', 'GET', '/approval-rules', None, status(200) + nl + 'pm.test("two defaults", () => pm.expect(pm.response.json().length).to.eql(2));'),
    ])
