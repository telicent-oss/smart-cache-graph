# Explain access demo

Runs Smart Cache Graph and the Auth Server in Docker, with authentication and authorisation on, and a set of users who
each show a different outcome of [explain access](../../docs/explain-access.md). Every example asks for an explanation
as an administrator, then runs the same user's own query and says whether the two agree.

Built from the explain branches, so both images are local: see [Building the images](#building-the-images).

## Running it

```bash
./demo.sh up      # starts the stack (about a minute), then sets it up
./demo.sh run     # runs the examples; exits 1 if any of them goes wrong
./demo.sh reset   # puts back the accounts the examples change, and forgets tokens, so run can be repeated
./demo.sh down    # stops everything and deletes its data
```

To ask your own questions:

```bash
./demo.sh explain knowledge alice                                   # report-42 by default
./demo.sh explain knowledge alice http://example.org/demo/report-42 '{"clearance": "TS"}'
./demo.sh query knowledge alice                                     # alice's own query for the same item
```

## What's in it

| Service | Port on the host | |
|---|---|---|
| Graph | 13030 | `ENABLE_EXPLAIN`, `EXPLAIN_USER_LOOKUP_URL`, distribution lifecycle filtering, `ROUTE_TO_NAMED_GRAPHS` |
| Auth Server | 19000 | Postgres behind it |
| Keycloak | 18080 | The external IdP that the two administrators log in through |

`demo.sh` reaches the Auth Server and Keycloak from the host by their names inside the network (`auth-server:9000`,
`keycloak:8080`), as tokens and redirects use those names.

### Datasets

| Dataset | Users' attributes from | Also |
|---|---|---|
| `knowledge` | The Auth Server | `report-42` has data in an active and a withdrawn distribution, at several labels, and one triple in the default graph |
| `ontology` | Its own store, [ontology-attributes.ttl](graph/ontology-attributes.ttl), which clears alice to TS where the Auth Server says O | |
| `catalog` | The Auth Server | Requires `permitted_nationalities=EU` before anything in it can be seen |

These are the three datasets the Auth Server has permissions for (`api.{dataset}.read` and `.explain`).

### People

| Who | What they show |
|---|---|
| `explain-admin` | Asks for the explanations. Logs in through Keycloak; set up with `ADMIN_SYSTEM`, `ADMIN_USER`, the three `api.*.explain` permissions and `users.read`, but not `USER`, so can explain but can't read the data |
| `operator` | Changes accounts during the examples. Logs in through Keycloak |
| `alice` | Cleared to O, GBR: sees part of the report |
| `bob` | Cleared to TS, FRA, which the Auth Server's groupings turn into EU as well: a derived attribute |
| `carol` | Cleared, but has no permission to read |
| `dave` | Has permission to read, but no role |
| `erin` | Deactivated after getting a token: her token stops working at once |
| `frank` | Given a role after getting a token: his old token still has no role |
| `loader` | Loads the data |

All but the two administrators are service accounts, which get tokens with client credentials. People's tokens come
from logging in through Keycloak. Both kinds are swapped for a JWT through the Auth Server's forward auth, as the
gateway does.

The examples, in the order `run` shows them:

1. alice sees part of the report: labels, a withdrawn distribution and the default graph each hide something
2. bob sees more, through EU, which only the Auth Server's attribute groupings give him
3. carol: `visibility` PARTIAL, but `access` DENIED, as she can't read the dataset
4. dave: DENIED for want of a role
5. erin: DENIED as inactive, and her token is refused
6. frank: the explanation, of his account now, says he can read, while his older token is refused. The one example
   where the two are expected to differ
7. alice, hypothetically cleared to TS: `hypothetical`, with `access` NOT_DETERMINED
8. An item that doesn't exist: NOT_FOUND
9. A username the Auth Server doesn't know
10. alice in the ontology dataset: attributes from its own store, not the Auth Server's
11. bob, whom the ontology dataset's store doesn't know: DENIED, as his queries are refused
12. alice in the catalog dataset, which requires EU: DENIED
13. bob in the catalog dataset: VISIBLE
14. Who can ask for explanations

## Building the images

From the Graph worktree with the explain changes, after building it (`mvn package -DskipTests`):

```bash
docker build --build-arg PROJECT_VERSION=1.2.10-SNAPSHOT -f scg-docker/Dockerfile -t explain-demo/graph:local .
```

From the Auth Server worktree with the user lookup (`mvn package -DskipTests`):

```bash
docker build --build-arg PROJECT_VERSION=0.4.20-SNAPSHOT -f docker/Dockerfile -t explain-demo/auth-server:local .
```

Graph's image needs `scg-docker/target/docker-<version>-bom.json`, which local builds don't always make. An empty `{}`
will do for a local image.

## Things to know

- **Graph's logs:** Graph on main writes no logs at all in Docker. A dependency, `distribution-state-hibernate`, ships a
  `logback-test.xml` that turns the root logger off, and Logback prefers it to Graph's own configuration. The compose
  file names Graph's configuration explicitly to get them back.
- **Data loading:** RDF-ABAC doesn't apply an upload's `Security-Label` header to the default graph of a TriG file, so
  that data is hidden from everyone. The demo's data is in named graphs; the one default-graph file is Turtle.
- **Tokens:** `demo.sh` keeps tokens in `.state/` so that one can outlive a change to its account, as in examples 5
  and 6. They are renewed once they expire.
- **Caching:** Graph normally caches each user's `/userinfo` for 60 seconds. The demo turns that off
  (`USERINFO_CACHE_SIZE=0`), so that account changes show at once.
- **Demo-only secrets:** the passwords in [keycloak/explain-demo-realm.json](keycloak/explain-demo-realm.json), the
  client secret `demo-secret` and the forward auth secret are for this demo only.
