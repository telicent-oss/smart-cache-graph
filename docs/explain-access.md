# Explain access

`POST /$/explain/{datasetName}` tells an administrator how much of an item a given user can see, and what is stopping
them seeing the rest. An item is the triples that have its URI as their subject.

Set `ENABLE_EXPLAIN=true` to enable it. Callers need the `ADMIN_SYSTEM` role **and** the `api.{datasetName}.explain`
permission, which is available to that role but has to be granted. Every request is logged to `io.telicent.explain.audit`.

The endpoint is only enabled if those can be enforced: if authentication is disabled, or `FEATURE_FLAG_AUTHORIZATION` is
`false`, it is not served, and an error is logged at startup saying why.

Set `EXPLAIN_USER_LOOKUP_URL` to the Auth Server's `/users/userinfo` endpoint. Without it, users' accounts, roles and
permissions can't be checked, and users of a dataset that takes its attributes from the Auth Server can only be
explained by supplying their attributes, because Graph doesn't hold any user's attributes by username (usernames aren't
unique, see TC-872). A warning is logged at startup for each such dataset. Users are looked up with the caller's own
token, so callers also need the `ADMIN_USER` role and `users.read` permission, as they would to look the user up
directly.

## Request

```json
{
  "username": "alice",
  "uris": [ "http://example/item" ],
  "attributes": { "clearance": "OS", "permitted_nationalities": [ "GBR", "NATO" ] }
}
```

- `uri` can be used in place of `uris` for a single item. At most 100 URIs per request.
- `username` is matched exactly. With a lookup URL it can be a user's preferred name, email address or ID, or a service
  account's name or ID.
- `attributes` is optional, and takes the `attributes` object that the Auth Server's `/userinfo` returns. It is used in
  place of the user's own, to ask "what if they had ...?".

With a lookup URL, the user's account, roles and permissions always come from the Auth Server. Their attributes come
from wherever the dataset's own queries get them, reported as `attributesSource`, with what they are as
`attributesBasis`. The first of these that applies is used:

| `attributesSource` | `attributesBasis` | When |
|---|---|---|
| `request` | `SUPPLIED` | The request has `attributes`. The result is **hypothetical**: `hypothetical` is `true`, and the user's account, roles and permissions aren't checked |
| `dataset` | `DATASET_STORE` | The dataset has its own attribute store (local or remote). They are looked up there by `username`, as the user's queries are, so `username` must be the name their token gives Graph. If the store doesn't know the user, `datasetAttributes` is `DENIED` (`USER_UNKNOWN_TO_DATASET`), as the dataset refuses all their requests |
| `auth-server` | `CURRENT_ACCOUNT` | The dataset uses the Auth Server's attributes (`authz:authServer`, with or without `authz:cache`), and the lookup URL is set. If the lookup fails the visibility is `UNKNOWN`, with the cause in `detail` |
| `none` | `NONE` | The dataset uses the Auth Server's attributes but there is no lookup URL. The visibility is `UNKNOWN` (`USER_ATTRIBUTES_UNAVAILABLE`), and `detail` says to set the lookup URL or supply `attributes` |

### Explanations are of now, not of a past request

`evaluatedAt` is when the explanation was worked out. A request the user made earlier may have been decided
differently, because:

- their account, attributes, roles or permissions may have changed since. `CURRENT_ACCOUNT` is the account as it is now;
- Graph caches each user's `/userinfo` for up to `USERINFO_CACHE_DURATION` (default 60 seconds), and their attributes for
  up to `ABAC_USERINFO_CACHE_TTL_SECONDS` (default 60), so a change can take up to a couple of minutes to apply;
- **roles come from the user's token**, so a token issued before a role change keeps the old roles until it expires,
  whereas the explanation uses the roles the account has now. Permissions and attributes come from `/userinfo` on
  each request, so aren't held in the token;
- the data, its labels and the state of its distributions may have changed.

User interfaces should show `evaluatedAt` and `attributesBasis`, and label `hypothetical` results as such.

## Response

```json
{
  "evaluatedAt": "2026-12-18T10:15:30Z",
  "hypothetical": false,
  "attributesBasis": "CURRENT_ACCOUNT",
  "user": {
    "username": "alice",
    "id": "idp:1234",
    "active": true,
    "attributesSource": "auth-server",
    "attributes": { "clearance": [ "OS" ], "permitted_nationalities": [ "GBR", "NATO" ] },
    "roles": [ "USER" ],
    "permissions": [ "api.knowledge.read" ]
  },
  "checks": {
    "account": { "outcome": "ALLOWED" },
    "datasetAuthorisation": { "outcome": "ALLOWED", "path": "/knowledge/query" },
    "datasetAttributes": { "outcome": "ALLOWED" }
  },
  "items": [ {
    "uri": "http://example/item",
    "visibility": "PARTIAL",
    "access": "PARTIAL",
    "triples": { "total": 42, "visible": 40 },
    "denials": [ {
      "triples": 2,
      "reasons": [ "LABEL_DENIED" ],
      "label": "clearance=S",
      "unmet": [ {
        "needs": "clearance = S",
        "has": [ "OS" ],
        "why": "User's 'clearance' values (OS) are below S in the hierarchy (O < OS < S < TS), or not in it"
      } ]
    } ]
  } ]
}
```

Hidden predicates and objects are never returned, only counts and labels.

### Whether the user can query the dataset at all: `checks`

These apply to the whole dataset, and are reported separately from what is visible.

| Check | Denied when |
|---|---|
| `account` | The user's account isn't active (`USER_INACTIVE`). Only known when they are looked up |
| `datasetAuthorisation` | The user's roles and permissions don't satisfy the policies for querying the dataset at `path`. Decided by Graph's own authorization engine and policies, as their requests are. `reasons` says what is missing |
| `datasetAttributes` | The user doesn't have the attributes the dataset requires (`DATASET_DENIED`), with what is missing in `unmet`, or the dataset's own attribute store doesn't know them (`USER_UNKNOWN_TO_DATASET`) |

| Outcome | Meaning |
|---|---|
| `ALLOWED` | Passed |
| `DENIED` | Failed, so the user can't query the dataset at all |
| `NOT_ENFORCED` | Not checked on requests (authentication off, or `FEATURE_FLAG_AUTHORIZATION` false), so it can't stop them |
| `NOT_EVALUATED` | Couldn't be checked, `detail` says why. For example the user wasn't looked up, so their roles aren't known |

### How much of each item: `visibility` and `access`

`visibility` is about the data alone: how much of the item the user's attributes, and the state of its distributions,
let them see. It is worked out even if a check failed, to show what they would see once that is fixed.

`access` is what the user's own queries would actually get, taking the checks into account: `DENIED` if any check is
`DENIED`, otherwise `NOT_DETERMINED` if any is `NOT_EVALUATED`, otherwise `FAILED` if a label on the item can't be
evaluated (their queries for it then fail with an error, rather than return what they can see; `triples.unevaluable`
says how many triples have such labels), otherwise the same as `visibility`. **Use `access` to
answer "can they see it?"**, and `visibility` and `checks` to explain why.

| Visibility | Meaning |
|---|---|
| `VISIBLE` / `PARTIAL` / `HIDDEN` | User can see all, some or none of the item |
| `NOT_FOUND` | The dataset has no triples about the item |
| `UNKNOWN` | The user's attributes aren't available, or the item has over 10,000 triples and those examined all agree |

| Reason | Meaning |
|---|---|
| `LABEL_DENIED` | User doesn't satisfy the label. `defaultLabel` is `true` if the data has no label of its own |
| `LABEL_INVALID` | The label can't be parsed or evaluated |
| `DISTRIBUTION_NOT_ACTIVE` | The data's distribution isn't `Active` |
| `DEFAULT_GRAPH_NOT_QUERIED` | The data is in the dataset's own default graph, which queries don't see when `ROUTE_TO_NAMED_GRAPHS` is `true`: they see the union of the named graphs instead |
| `USER_ATTRIBUTES_UNAVAILABLE` | The user's attributes couldn't be found out, `detail` says why |
| `UNEXPLAINED` | Hidden, but not for any reason checked here |

Hidden statements are grouped by reason, label and distribution, including active distributions. Named-graph groups
include `distribution.id`; `distribution.state` is included only when lifecycle filtering is configured. Default-graph
groups have no distribution.

Where an OR fails, `unmet` has an `anyOf` listing what is missing from each alternative.

## Audit

Each request writes two records to `io.telicent.explain.audit`, as single-line JSON, linked by `requestId`:

- `requested`, before the body is read or validated: who asked and the dataset;
- `answered` (or `failed`), with the validated username, URIs and any supplied attributes, and the whole response as
  `result`: who the user was resolved to, the attributes, roles and permissions used, `evaluatedAt`, every check and
  what was found for each item. Together with the data as it was at
  that time, this is enough to reconstruct the decision.

Invalid requests also write a `failed` record with the HTTP status and error response, linked to their `requested`
record. Their invalid bodies are not retained.

The audit log therefore holds users' security attributes, roles and permissions, so route it to a store with access
controls to match.

Not covered: why an item was never loaded.

A working example, with Graph and the Auth Server in Docker and a user for each of the outcomes above, is in
[scg-docker/explain-demo](../scg-docker/explain-demo/README.md).
