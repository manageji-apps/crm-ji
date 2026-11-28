"""Helpdesk requests, imported by build_collection.py."""


def support_folder(req, status, save):
    nl = '\n'
    return ('5b Support tickets and SLA', [
        req('SLA policies (defaults created at provisioning)', 'GET', '/sla-policies', None,
            status(200) + nl + 'pm.test("one per priority", () => pm.expect(pm.response.json().items.length).to.eql(4));'),
        req('Create an urgent ticket', 'POST', '/tickets', {'subject': 'Router keeps rebooting', 'priority': 'URGENT', 'requesterName': 'Meera Shah', 'channel': 'PHONE'},
            status(201) + nl + 'const t = pm.response.json();' + nl + save('ticketId', 't.id') + nl + save('ticketVersion', 't.version') + nl
            + 'pm.test("numbered, new, with SLA targets", () => { pm.expect(t.number).to.match(/^T-\\d{4}-\\d{5}$/); pm.expect(t.status).to.eql("NEW"); pm.expect(t.sla.response.dueAt).to.be.a("string"); pm.expect(t.sla.response.state).to.eql("OK"); });'),
        req('Ticket without a requester is refused (422)', 'POST', '/tickets', {'subject': 'Who is this'}, status(422)),
        req('Internal note does not count as a response', 'POST', '/tickets/{{ticketId}}/comments', {'body': 'Check the PSU first', 'internal': True},
            status(200) + nl + 'pm.test("no first response yet", () => pm.expect(pm.response.json().firstResponseAt).to.eql(null));'),
        req('Public reply records the first response', 'POST', '/tickets/{{ticketId}}/comments', {'body': 'We are looking into it'},
            status(200) + nl + 'pm.test("response met", () => pm.expect(pm.response.json().sla.response.state).to.eql("MET"));'),
        req('Pausing needs a reason (422)', 'POST', '/tickets/{{ticketId}}/status', {'status': 'PENDING_CUSTOMER'}, status(422)),
        req('Waiting for customer pauses the SLA clock', 'POST', '/tickets/{{ticketId}}/status', {'status': 'PENDING_CUSTOMER', 'note': 'Asked for the serial number'},
            status(200) + nl + 'pm.test("paused", () => pm.expect(pm.response.json().sla.resolution.state).to.eql("PAUSED"));'),
        req('Customer reply resumes work', 'POST', '/tickets/{{ticketId}}/comments', {'body': 'Serial is AB123', 'fromCustomer': True},
            status(200) + nl + 'pm.test("open again, clock running", () => { const t = pm.response.json(); pm.expect(t.status).to.eql("OPEN"); pm.expect(t.sla.resolution.state).to.eql("OK"); });'),
        req('Resolve without a resolution is refused (422)', 'POST', '/tickets/{{ticketId}}/resolve', {'resolution': ' '}, status(422)),
        req('Resolve', 'POST', '/tickets/{{ticketId}}/resolve', {'resolution': 'Replaced the power supply', 'closureReason': 'Fixed'},
            status(200) + nl + 'pm.test("resolved within the target", () => { const t = pm.response.json(); pm.expect(t.status).to.eql("RESOLVED"); pm.expect(t.sla.resolution.state).to.eql("MET"); });'),
        req('Record customer feedback', 'POST', '/tickets/{{ticketId}}/feedback', {'rating': 5, 'comment': 'Quick and polite'}, status(200)),
        req('Second feedback is refused (409)', 'POST', '/tickets/{{ticketId}}/feedback', {'rating': 1}, status(409)),
        req('Close the ticket', 'POST', '/tickets/{{ticketId}}/status', {'status': 'CLOSED'}, status(200)),
        req('A closed ticket takes no more comments (409)', 'POST', '/tickets/{{ticketId}}/comments', {'body': 'late'}, status(409)),
        req('Support dashboard', 'GET', '/analytics/dashboards/support', None,
            status(200) + nl + 'pm.test("counts the resolved ticket and its rating", () => { const d = pm.response.json(); pm.expect(d.resolved30d).to.be.at.least(1); pm.expect(d.satisfaction.responses).to.be.at.least(1); });'),
        req('Global search finds tickets', 'GET', '/search?q=Router', None, status(200) + nl + 'pm.test("ticket found", () => pm.expect(pm.response.json().tickets.length).to.be.at.least(1));'),
    ])
