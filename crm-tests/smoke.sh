#!/usr/bin/env bash
# Quick end-to-end smoke test against a running backend:  ./smoke.sh [base-url]
B=${1:-http://localhost:8095/api/v1}
j() { python -c "import sys,json; d=json.load(sys.stdin); print(eval(sys.argv[1]))" "$1"; }
S=$RANDOM
R=$(curl -s -X POST $B/auth/register-tenant -H 'Content-Type: application/json' -d "{\"organizationName\":\"Acme Traders $S\",\"adminName\":\"Asha Rao\",\"email\":\"asha$S@acme.test\",\"password\":\"Passw0rd!234\"}")
echo "register: $R" | cut -c1-200
T=$(echo "$R" | j "d['accessToken']")
A="Authorization: Bearer $T"; C='Content-Type: application/json'
echo "--- me";            curl -s $B/auth/me -H "$A" | cut -c1-300
echo "--- create lead";   L=$(curl -s -X POST $B/leads -H "$A" -H "$C" -d '{"name":"Ravi Kumar","company":"Kumar Steel","email":"ravi@kumarsteel.test","phone":"+91 98765 43210","estimatedValue":250000,"requirements":"Need 200 tonnes of TMT bars every month","consentMarketing":true}'); echo "$L" | cut -c1-400
LID=$(echo "$L" | j "d['id']")
echo "--- qualify";       curl -s -X POST $B/leads/$LID/qualify -H "$A" -H "$C" -d '{"rating":"HOT"}' | cut -c1-200
echo "--- convert";       V=$(curl -s -X POST $B/leads/$LID/convert -H "$A" -H "$C" -d '{"opportunity":{"expectedCloseDate":"2027-01-31"}}'); echo "$V"
OID=$(echo "$V" | j "d['opportunityId']")
echo "--- stages";        P=$(curl -s $B/pipelines -H "$A"); SID=$(echo "$P" | j "d[0]['stages'][2]['id']"); echo "proposal stage $SID"
echo "--- move to proposal"; curl -s -X POST $B/opportunities/$OID/stage -H "$A" -H "$C" -d "{\"stageId\":\"$SID\"}" | cut -c1-300
echo "--- dashboard";     curl -s "$B/analytics/dashboards/sales" -H "$A" | cut -c1-500
echo "--- search";        curl -s "$B/search?q=kumar" -H "$A" | cut -c1-400
echo "--- unauth";        curl -s -o /dev/null -w "%{http_code}\n" $B/leads
