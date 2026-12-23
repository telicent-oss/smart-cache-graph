#!/usr/bin/env bash
#
# Explain access demo. See README.md.
#
#   ./demo.sh up        Builds nothing: starts the stack from the explain-demo/* images, then sets it up
#   ./demo.sh setup     Grants the administrator's permissions and loads the data (done by up)
#   ./demo.sh run       Runs every example, comparing each explanation with the user's own query
#   ./demo.sh explain <dataset> <username> [<uri>] [<attributes JSON>]
#                       Asks for one explanation, as the administrator
#   ./demo.sh query <dataset> <account> [<uri>]
#                       Runs the account's own query for an item
#   ./demo.sh reset     Puts erin and frank back as they were, and forgets tokens, so that run can be repeated
#   ./demo.sh down      Stops the stack and deletes its data
#
set -euo pipefail

DEMO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "${DEMO_DIR}"

# Reached from the host on these ports, but by these names, as tokens and redirects use the names inside the network
AUTH=http://auth-server:9000
KEYCLOAK=http://keycloak:8080
GRAPH=http://localhost:13030
CONNECT=(--connect-to auth-server:9000:127.0.0.1:19000 --connect-to keycloak:8080:127.0.0.1:18080)
FORWARD_AUTH_SECRET=dumbySecret
CLIENT_SECRET=demo-secret
REALM_FILE="${DEMO_DIR}/keycloak/explain-demo-realm.json"
STATE_DIR="${DEMO_DIR}/.state"

ITEM=http://example.org/demo/report-42
TERM=http://example.org/demo/term-9
ENTRY=http://example.org/demo/catalog-entry-7

BOLD=$'\e[1m'
DIM=$'\e[2m'
RED=$'\e[31m'
GREEN=$'\e[32m'
RESET=$'\e[0m'

function abort() {
  echo "${RED}$*${RESET}" 1>&2
  exit 1
}

function curlc() {
  curl -s "${CONNECT[@]}" "$@"
}

# Swaps a session token for the JWT that services see, as the gateway does with forward auth
function session_to_jwt() {
  curlc -D - -o /dev/null "${AUTH}/auth/forward" -H "Authorization: Bearer $1" \
        -H "X-ForwardAuth-Secret: ${FORWARD_AUTH_SECRET}" -H "X-Forwarded-Uri: /" -H "X-Forwarded-Method: GET" \
        -H "X-Forwarded-Host: graph" | sed -n 's/^Authorization: Bearer \(.*\)\r$/\1/p'
}

# A service account's token, from its client's credentials
function account_jwt() {
  local session
  session=$(curlc -X POST "${AUTH}/oauth2/token" -d grant_type=client_credentials -d "client_id=$1" \
                  -d "client_secret=${CLIENT_SECRET}" | python3 -c 'import sys,json; print(json.load(sys.stdin).get("access_token",""))')
  [ -n "${session}" ] || return 1
  session_to_jwt "${session}"
}

# A person's token: logs in through Keycloak, then gets a token for the demo-cli client, as a browser front end would
function user_jwt() {
  local user=$1 password jar login action location code verifier challenge session
  password=$(python3 -c 'import json,sys; r=json.load(open(sys.argv[1])); print([u for u in r["users"] if u["username"]==sys.argv[2]][0]["credentials"][0]["value"])' "${REALM_FILE}" "${user}")
  jar=$(mktemp)
  login=$(mktemp)
  curlc -c "${jar}" -b "${jar}" -o "${login}" -L "${AUTH}/oauth2/authorization/external-idp"
  action=$(python3 -c 'import re,html,sys; m=re.search(r"action=\"([^\"]*)\"", open(sys.argv[1]).read()); print(html.unescape(m.group(1)) if m else "")' "${login}")
  if [ -n "${action}" ]; then
    curlc -c "${jar}" -b "${jar}" -o /dev/null -L --data-urlencode "username=${user}" --data-urlencode "password=${password}" "${action}"
  fi
  verifier=$(openssl rand -hex 32)
  challenge=$(printf %s "${verifier}" | openssl dgst -sha256 -binary | base64 | tr '+/' '-_' | tr -d '=')
  location=$(curlc -c "${jar}" -b "${jar}" -D - -o /dev/null \
                   "${AUTH}/oauth2/authorize?response_type=code&client_id=demo-cli&redirect_uri=http://localhost/callback&scope=openid&state=demo&code_challenge=${challenge}&code_challenge_method=S256" \
             | sed -n 's/^Location: \(.*\)\r$/\1/p')
  code=$(python3 -c 'import sys,urllib.parse as u; print(u.parse_qs(u.urlparse(sys.argv[1]).query).get("code",[""])[0])' "${location}")
  rm -f "${jar}" "${login}"
  [ -n "${code}" ] || return 1
  session=$(curlc -X POST "${AUTH}/oauth2/token" -d grant_type=authorization_code -d client_id=demo-cli -d "code=${code}" \
                  -d redirect_uri=http://localhost/callback -d "code_verifier=${verifier}" \
            | python3 -c 'import sys,json; print(json.load(sys.stdin).get("access_token",""))')
  session_to_jwt "${session}"
}

# Whether a cached JWT has expired, or will within a minute
function expired() {
  python3 - "$1" <<'EOF'
import base64, json, sys, time
try:
    payload = open(sys.argv[1]).read().strip().split(".")[1]
    exp = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))["exp"]
except Exception:
    sys.exit(0)
sys.exit(0 if exp < time.time() + 60 else 1)
EOF
}

# Tokens are cached, so that a token can outlive a change to its account, as real ones do, until they expire
function token() {
  local name=$1 file="${STATE_DIR}/token-$1"
  mkdir -p "${STATE_DIR}"
  if [ -s "${file}" ] && expired "${file}"; then
    rm -f "${file}"
  fi
  if [ ! -s "${file}" ]; then
    case "${name}" in
      explain-admin|operator) user_jwt "${name}" > "${file}" || true ;;
      *) account_jwt "${name}" > "${file}" || true ;;
    esac
  fi
  [ -s "${file}" ] || abort "Couldn't get a token for ${name}"
  cat "${file}"
}

function forget_token() {
  rm -f "${STATE_DIR}/token-$1"
}

function wait_for_stack() {
  echo "Waiting for the stack to start..."
  for _ in $(seq 1 100); do
    if curl -s -o /dev/null -w "%{http_code}" "${GRAPH}/\$/ping" 2>/dev/null | grep -q 200; then
      return 0
    fi
    sleep 3
  done
  abort "Graph didn't start, see: docker compose logs"
}

# Gets the Auth Server's ID for a person, who are given one when they first log in
function user_id() {
  curlc "${AUTH}/users" -H "Authorization: Bearer $(token operator)" \
    | python3 -c 'import sys,json
d=json.load(sys.stdin)
users=d if isinstance(d,list) else d.get("content", d.get("users", []))
print(next((u["id"] for u in users if u.get("preferredName")==sys.argv[1] or u.get("email","").startswith(sys.argv[1]+"@")), ""))' "$1"
}

# Calls the Auth Server's admin API as the operator
function admin_api() {
  local method=$1 path=$2 body=${3:-}
  if [ -n "${body}" ]; then
    curlc -X "${method}" "${AUTH}${path}" -H "Authorization: Bearer $(token operator)" -H "Content-Type: application/json" \
          -d "${body}" -o /dev/null -w "%{http_code}"
  else
    curlc -X "${method}" "${AUTH}${path}" -H "Authorization: Bearer $(token operator)" -o /dev/null -w "%{http_code}"
  fi
}

# Turns role and permission names into the IDs the admin API takes
function ids_json() {
  local roles=$1 permissions=$2
  python3 - "$(curlc "${AUTH}/roles" -H "Authorization: Bearer $(token operator)")" \
            "$(curlc "${AUTH}/permissions" -H "Authorization: Bearer $(token operator)")" "${roles}" "${permissions}" <<'EOF'
import json, sys
roles, permissions = json.loads(sys.argv[1]), json.loads(sys.argv[2])
roles = roles if isinstance(roles, list) else roles.get("roles", [])
role_ids = {r["name"]: r["id"] for r in roles}
permission_ids = {p["name"]: p["id"] for p in permissions["permissions"]}
body = {"roles": [role_ids[n] for n in sys.argv[3].split(",") if n]}
if sys.argv[4] != "-":
    body["permissions"] = [permission_ids[n] for n in sys.argv[4].split(",") if n]
print(json.dumps(body))
EOF
}

function cmd_setup() {
  rm -rf "${STATE_DIR}"
  echo "${BOLD}Setting up${RESET}"
  echo "  Logging in as operator and explain-admin, which creates their Auth Server accounts"
  token operator > /dev/null
  token explain-admin > /dev/null
  local admin_id
  admin_id=$(user_id explain-admin)
  [ -n "${admin_id}" ] || abort "explain-admin has no Auth Server account"
  echo "  Granting explain-admin the explain permissions and users.read, and taking away USER: $(admin_api PUT "/users/${admin_id}" \
       "$(ids_json ADMIN_SYSTEM,ADMIN_USER api.knowledge.explain,api.ontology.explain,api.catalog.explain,users.read)")"
  # Their permissions come from /userinfo on each request, so the token they already have is fine
  cmd_reset quiet

  echo "  Loading data as loader:"
  local file dataset label type
  for file in data/*.trig data/*.ttl; do
    dataset=$(basename "${file}" | cut -d- -f1)
    label=$(sed -n 's/^# Security-Label: //p' "${file}")
    case "${file}" in *.ttl) type=text/turtle ;; *) type=application/trig ;; esac
    printf "    %-30s into %-10s labelled %-28s" "$(basename "${file}")" "${dataset}" "${label}"
    curl -s -o /dev/null -w "%{http_code}\n" -X POST "${GRAPH}/${dataset}/upload" -H "Authorization: Bearer $(token loader)" \
         -H "Content-Type: ${type}" -H "Security-Label: ${label}" --data-binary "@${file}"
  done
  echo "Ready: ./demo.sh run"
}

# Puts back the accounts that the examples change
function cmd_reset() {
  [ "${1:-}" == "quiet" ] || echo "${BOLD}Resetting erin and frank${RESET}"
  admin_api POST /service-accounts/erin/enable > /dev/null
  # Without a role, which takes away his permission too: the example grants both
  admin_api PUT /service-accounts/frank "$(ids_json "" -)" > /dev/null
  # All of them, so that every run starts with tokens that match the accounts
  rm -f "${STATE_DIR}"/token-*
}

function explain() {
  local dataset=$1 username=$2 uri=${3:-${ITEM}} attributes=${4:-}
  local body
  body=$(python3 -c 'import json,sys
b={"username": sys.argv[1], "uri": sys.argv[2]}
if sys.argv[3]: b["attributes"]=json.loads(sys.argv[3])
print(json.dumps(b))' "${username}" "${uri}" "${attributes}")
  curl -s -w "\n%{http_code}" -X POST "${GRAPH}/\$/explain/${dataset}" \
       -H "Authorization: Bearer $(token explain-admin)" -H "Content-Type: application/json" -d "${body}"
}

# Prints an explanation, or why there isn't one
function cmd_explain() {
  local response status
  response=$(explain "$@")
  status=${response##*$'\n'}
  if [ "${status}" != "200" ]; then
    echo "Explain failed with ${status}: ${response%$'\n'*}" >&2
    return 1
  fi
  echo "${response%$'\n'*}" | python3 -m json.tool
}

# The account's own query for everything about an item: status and the distinct statements it gets back
function query() {
  local dataset=$1 account=$2 uri=${3:-${ITEM}}
  curl -s -w "\n%{http_code}" "${GRAPH}/${dataset}/query" -H "Authorization: Bearer $(token "${account}")" \
       -H "Accept: application/sparql-results+json" \
       --data-urlencode "query=SELECT DISTINCT ?p ?o { { <${uri}> ?p ?o } UNION { GRAPH ?g { <${uri}> ?p ?o } } }"
}

# Shows an explanation next to what the user's own query gets, and whether they agree
function show() {
  local explanation=$1 actual=$2 expect=${3:-agree}
  python3 - "${explanation}" "${actual}" "${expect}" <<'EOF'
import json, sys
BOLD, DIM, RED, GREEN, RESET = "\033[1m", "\033[2m", "\033[31m", "\033[32m", "\033[0m"
explanation, actual, expect = sys.argv[1], sys.argv[2], sys.argv[3]
explanation, _, explain_status = explanation.rpartition("\n")
try:
    e = json.loads(explanation) if explain_status == "200" else None
except ValueError:
    e = None
if not isinstance(e, dict) or not e.get("items"):
    print(f"  {RED}=> Explain failed ({explain_status}): {explanation[:300]}{RESET}")
    sys.exit(1)
user = e.get("user", {})
print(f"  {DIM}evaluatedAt {e.get('evaluatedAt')}  hypothetical={e.get('hypothetical')}  "
      f"attributesBasis={e.get('attributesBasis')}  attributesSource={user.get('attributesSource')}{RESET}")
if "attributes" in user:
    print(f"  attributes   {json.dumps(user['attributes'])}")
if "roles" in user or "permissions" in user:
    print(f"  roles        {user.get('roles')}   permissions {user.get('permissions')}")
for name, check in e.get("checks", {}).items():
    detail = check.get("detail") or ", ".join(check.get("reasons", []))
    unmet = "; ".join(u.get("why", "") for u in check.get("unmet", []))
    colour = RED if check["outcome"] == "DENIED" else (DIM if check["outcome"] != "ALLOWED" else "")
    print(f"  check {name:<21}{colour}{check['outcome']:<14}{RESET}{DIM}{detail}{(' ' + unmet) if unmet else ''}{RESET}")
for item in e.get("items", []):
    t = item.get("triples", {})
    print(f"  item {item['uri']}")
    print(f"    visibility {BOLD}{item['visibility']}{RESET}  access {BOLD}{item['access']}{RESET}  "
          f"triples visible {t.get('visible')} of {t.get('total')}"
          + (f"  {DIM}{item['detail']}{RESET}" if item.get("detail") else ""))
    for d in item.get("denials", []):
        why = "; ".join(u.get("why", "") for u in d.get("unmet", []))
        dist = d.get("distribution")
        where = f" distribution {dist['id']} is {dist['state']}" if dist else ""
        print(f"    - {d['triples']} hidden: {', '.join(d['reasons'])}  label {d.get('label')}{where}"
              + (f"\n        {DIM}{why}{RESET}" if why else ""))
if not actual:
    sys.exit(0)
body, _, status = actual.rpartition("\n")
if status == "200":
    rows = json.loads(body)["results"]["bindings"]
    got = len(rows)
    shown = ", ".join(r["o"]["value"] for r in rows)
    print(f"  their query  200, {got} statement(s){': ' + shown if shown else ''}")
elif status in ("401", "403"):
    got = "DENIED"
    print(f"  their query  {status}")
elif status == "500":
    # What an item gets when one of its labels can't be evaluated
    got = "FAILED"
    print(f"  their query  {status}")
else:
    print(f"  their query  {status}")
    print(f"  {RED}=> unexpected status from their query: {body[:200]}{RESET}")
    sys.exit(1)
item = e["items"][0]
access = item.get("access")
if access in ("DENIED", "FAILED"):
    agree = got == access
elif access in ("VISIBLE", "PARTIAL", "HIDDEN", "NOT_FOUND"):
    agree = got == item["triples"]["visible"]
else:
    agree = None
if agree is None:
    print(f"  {DIM}=> explanation can't say ({access}), so nothing to compare{RESET}")
elif agree and expect == "agree":
    print(f"  {GREEN}=> agrees with their query{RESET}")
elif not agree and expect == "differ":
    print(f"  {GREEN}=> differs from their query, as expected here (see note){RESET}")
else:
    print(f"  {RED}=> DISAGREES with their query{RESET}")
    sys.exit(1)
EOF
}

# Counts the examples that went wrong, so that run can fail
PROBLEMS=0
function checked() {
  "$@" || PROBLEMS=$((PROBLEMS + 1))
}

# Checks the status of a request that should be refused
function expect_status() {
  local what=$1 expected=$2 actual=$3
  if [ "${actual}" == "${expected}" ]; then
    echo "  ${what}: ${actual}"
  else
    echo "  ${what}: ${RED}${actual}, expected ${expected}${RESET}"
    PROBLEMS=$((PROBLEMS + 1))
  fi
}

function example() {
  local title=$1 note=$2
  echo
  echo "${BOLD}${title}${RESET}"
  [ -z "${note}" ] || echo "${note}" | fold -s -w 110 | sed 's/^/  /'
}

function cmd_run() {
  echo "${BOLD}Explain access demo${RESET}: explanations as explain-admin, against each user's own query"

  example "1. alice, cleared to O: sees part of the report" \
    "The knowledge dataset takes users' attributes from the Auth Server. The withdrawn distribution's data is hidden from everyone, as is a triple loaded into the default graph, which queries don't see when they are routed to the named graphs."
  checked show "$(explain knowledge alice)" "$(query knowledge alice)"

  example "2. bob, cleared to TS and French: the Auth Server adds EU, a derived attribute" \
    "His account only says FRA. EU comes from the Auth Server's attribute groupings, as it does on his own requests."
  checked show "$(explain knowledge bob)" "$(query knowledge bob)"

  example "3. carol: cleared, but without permission to read the dataset" \
    "visibility is what her attributes would let her see, access is what she actually gets."
  checked show "$(explain knowledge carol)" "$(query knowledge carol)"

  example "4. dave: permission to read, but no role" ""
  checked show "$(explain knowledge dave)" "$(query knowledge dave)"

  example "5. erin: a leaver, deactivated after getting a token" \
    "erin gets a token, then the operator deactivates her account. Graph checks /userinfo on every request, so her token stops working at once."
  token erin > /dev/null
  echo "  ${DIM}deactivating erin: $(admin_api POST /service-accounts/erin/disable)${RESET}"
  checked show "$(explain knowledge erin)" "$(query knowledge erin)"

  example "6. frank: given a role after getting a token" \
    "Roles are in the token, whereas permissions and attributes come from /userinfo on each request. frank gets a token while he has no role, then the operator gives him USER. The explanation uses his account as it is now, so says he can read the report, but his old token still has no role: the explanation is of now, not of an earlier request. A new token works."
  token frank > /dev/null
  echo "  ${DIM}giving frank USER and api.knowledge.read: $(admin_api PUT /service-accounts/frank "$(ids_json USER api.knowledge.read)")${RESET}"
  checked show "$(explain knowledge frank)" "$(query knowledge frank)" differ
  forget_token frank
  echo "  ${DIM}with a new token:${RESET}"
  checked show "$(explain knowledge frank)" "$(query knowledge frank)"

  example "7. What if alice were cleared to TS? (hypothetical)" \
    "Supplied attributes are used as they are, so the account isn't looked up and its roles and permissions aren't checked: access is NOT_DETERMINED, and the result is marked hypothetical."
  checked show "$(explain knowledge alice "${ITEM}" '{"clearance": "TS"}')" ""

  example "8. An item the dataset doesn't have" ""
  checked show "$(explain knowledge alice http://example.org/demo/nothing)" "$(query knowledge alice http://example.org/demo/nothing)"

  example "9. A username the Auth Server doesn't know" ""
  checked show "$(explain knowledge nobody)" ""

  example "10. The ontology dataset has its own attribute store" \
    "It clears alice to TS, where the Auth Server says O. The explanation uses the dataset's store, as her queries do. Her account, roles and permissions still come from the Auth Server."
  checked show "$(explain ontology alice "${TERM}")" "$(query ontology alice "${TERM}")"

  example "11. bob isn't in the ontology dataset's store" ""
  checked show "$(explain ontology bob "${TERM}")" "$(query ontology bob "${TERM}")"

  example "12. The catalog dataset requires permitted_nationalities=EU before anything in it can be seen" \
    "alice (GBR) doesn't have it, so the dataset check fails."
  checked show "$(explain catalog alice "${ENTRY}")" "$(query catalog alice "${ENTRY}")"

  example "13. bob has EU, derived from FRA, so passes" ""
  checked show "$(explain catalog bob "${ENTRY}")" "$(query catalog bob "${ENTRY}")"

  example "14. Who can ask" \
    "Only callers with ADMIN_SYSTEM and api.<dataset>.explain. explain-admin can explain, but can't read the data."
  expect_status "alice asking for an explanation" 403 "$(curl -s -o /dev/null -w "%{http_code}" -X POST \
        "${GRAPH}/\$/explain/knowledge" -H "Authorization: Bearer $(token alice)" -H "Content-Type: application/json" \
        -d '{"username":"bob","uri":"'"${ITEM}"'"}')"
  expect_status "explain-admin querying the data itself" 403 "$(query knowledge explain-admin | tail -1)"
  expect_status "no token at all" 401 "$(curl -s -o /dev/null -w "%{http_code}" -X POST "${GRAPH}/\$/explain/knowledge" \
        -H "Content-Type: application/json" -d '{"username":"bob","uri":"'"${ITEM}"'"}')"

  echo
  echo "${BOLD}Audit${RESET}: the last explanation's records in Graph's log (docker compose logs graph | grep audit)"
  docker compose logs graph 2>/dev/null | grep "Explain access:" | tail -2 | sed 's/^.*Explain access: //' | cut -c1-200 | sed 's/^/  /'
  echo
  echo "Run ./demo.sh reset before running again."
  if [ "${PROBLEMS}" -gt 0 ]; then
    echo "${RED}${PROBLEMS} example(s) went wrong${RESET}"
    return 1
  fi
}

function cmd_up() {
  [ -n "$(docker images -q explain-demo/graph:local)" ] || abort "No explain-demo/graph:local image, see README.md"
  [ -n "$(docker images -q explain-demo/auth-server:local)" ] || abort "No explain-demo/auth-server:local image, see README.md"
  docker compose up -d --remove-orphans
  wait_for_stack
  cmd_setup
}

function cmd_down() {
  docker compose down -v --remove-orphans
  rm -rf "${STATE_DIR}"
}

case "${1:-}" in
  up) cmd_up ;;
  setup) cmd_setup ;;
  run) cmd_run ;;
  reset) cmd_reset ;;
  explain) shift; cmd_explain "$@" ;;
  query) shift; query "$@" ;;
  down) cmd_down ;;
  token) token "$2" ;;
  *) sed -n '3,16p' "$0" ;;
esac
