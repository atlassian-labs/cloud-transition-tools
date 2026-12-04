# CTT Edge Proxy — design proposal

Status: **Draft proposal**

> **Implemented so far (preview):**
> - **Reverse proxy:** `/ctt/proxy/rest/**`, translating through the existing URL and API sanitisation services, with
>   streamed responses.
> - **Cloud credentials:** properties that reference environment variables (auth header, email + API token, or bearer
>   token). `ctt.proxy.cloudApiURL` selects the service-account API gateway.
> - **Inbound API key:** optional, with a start-up safety check.
> - **Unknown server IDs:** they now **fail the request** (`422 CTT_UNMAPPED_ID`, §4.2 step 4). CTTService reports
>   lookup misses to a thread-local tracker, and its lookup results are unchanged. Proxy errors carry an
>   `X-CTT-Error` code.
> - **Offline CSV loader** (`ctt.data.loader=csv`; see §6 for why): the mapping file is loaded at start-up, so no Jira DC
>   is needed. After each migration, `/load?reload=true` re-reads the full file without DC credentials.
> - **Bare cloud host:** `ctt.cloudURL` accepts a host such as `your-site.atlassian.net`.
>
> See the README section "Edge proxy", `com.atlassian.ctt.proxy` and `com.atlassian.ctt.data.loader.csv`.
> Phase 0 translator fixes (nested custom fields and the other §1.6 gaps), webhook-registration translation, and
> everything in Phase 2 are **not** implemented.

> **TL;DR** — Today CTT is a *translation service*: an integration asks CTT "what is this server
> request in cloud terms?" and then calls Jira Cloud itself, so every integration must change its
> code. The proposal is to put CTT **in the request path** as a *reverse proxy* inside the
> customer's network. Legacy integrations keep calling "Jira" exactly as before (same paths, same
> server IDs). CTT translates the request, attaches Cloud credentials, forwards it to Jira Cloud, and
> streams the response back. Browser links get a lightweight *redirect* mode. Webhooks and
> stored-ID consumers need complementary components, covered in Phase 2. Several defects in today's
> body translator must be fixed first, because a proxy would turn them into silent data corruption
> (see §1.6).

---

## 1. What CTT is today

### 1.1 The problem it solves

When Jira DC/Server is migrated to Cloud with JCMA, **keys survive** (`PRJ`, `PRJ-123`) but
**numeric IDs are reassigned** (project `10200` on DC becomes, say, `10300` on Cloud). Anything outside
Jira that references entities by numeric ID breaks or, worse, hits a *different* entity. That
includes scripts, CI jobs, 3P tools, saved JQL, URLs, and webhook/automation payloads.

JCMA exposes the old→new ID mapping as a CSV
(`GET {dc}/rest/migration/latest/report/id-mappings?cloudSiteUrl=…`). CTT loads that CSV and
offers lookup and translation APIs on top of it.

### 1.2 Architecture (as built)

```
  Admin ──POST /ctt/rest/v1/load (DC credentials)──► CTT ──GET id-mappings CSV──► Jira DC (JCMA)
                                                      │  (entityType, serverId, cloudId)
                                                      ▼
                                          MigrationStore  (memory | JDBC)
                                                      ▲
  Integration ──GET /ctt/rest/v1/api-sanitise?url=…──►│ returns {url, body} rewritten for Cloud
  Integration ──────────── then calls Jira Cloud itself ─────────────────────────────► Jira Cloud
```

CTT never talks to Jira Cloud. Its only outbound calls go to the DC (the mapping download and analytics events).

### 1.3 Components

| Layer | Class | What it does |
|---|---|---|
| Boot/config | [`CTTApplication`](../src/main/kotlin/com/atlassian/ctt/CTTApplication.kt), [`CTTServiceConfig`](../src/main/kotlin/com/atlassian/ctt/config/CTTServiceConfig.kt) | Requires `application.properties` in the working dir; picks store (`memory`/`persistent`) and loader (`jcma`). Context path `/ctt`. |
| Loader | [`JCMAMigrationMappingLoader`](../src/main/kotlin/com/atlassian/ctt/data/loader/jcma/JCMAMigrationMappingLoader.kt) | Calls JCMA with the caller-supplied DC `Authorization` header, polls every 10 s while JCMA builds the CSV (HTTP 202), then streams `entityType,serverId,cloudId` rows into the store. Runs as a coroutine. |
| Store | [`MemoryMigrationStore`](../src/main/kotlin/com/atlassian/ctt/data/store/memory/MemoryMigrationStore.kt), [`PersistentMigrationStore`](../src/main/kotlin/com/atlassian/ctt/data/store/persistent/PersistentMigrationStore.kt) | Key = `(serverUrl, entityType, id)`. Bidirectional lookup. JDBC table in [`mapping.sql`](../src/main/resources/mapping.sql). |
| Core | [`CTTService`](../src/main/kotlin/com/atlassian/ctt/service/CTTService.kt) | `load`, `translateServerIdToCloudId`, `translateCloudIdToServerId`. Returns 503 while loading, 500 if not loaded or failed, and `cloudId = 0` when no mapping exists. |
| Integrations | [`URLSanitisationService`](../src/main/kotlin/com/atlassian/ctt/service/URLSanitisationService.kt), [`APISanitisationService`](../src/main/kotlin/com/atlassian/ctt/service/APISanitisationService.kt), [`JQLSanitisationService`](../src/main/kotlin/com/atlassian/ctt/service/JQLSanitisationService.kt) | Rewrite path IDs (the ID follows its entity segment, e.g. `/project/10200`), known query params, JSON body keys ([allow-list](../src/main/kotlin/com/atlassian/ctt/integrations/api/JiraV2APIParamsARIMap.kt)), and JQL through an ANTLR-based library (`libs/jql-sanitisation-*.jar`). Jira REST **v2** only (`rest/api/2`, `rest/agile/1`, `rest/auth/1`). |
| Analytics | [`AnalyticsEventService`](../src/main/kotlin/com/atlassian/ctt/service/AnalyticsEventService.kt) | Posts usage events to the **DC** (`/rest/migration/latest/ctt/event`), reusing the DC auth header cached at `/load` time. |
| API | [`CTTServiceController`](../src/main/kotlin/com/atlassian/ctt/controller/CTTServiceController.kt) | `/rest/v1/{health, load, server-to-cloud, cloud-to-server, url-sanitise, api-sanitise, jql-sanitise}` plus Swagger at `/ctt/swagger-ui.html`. |

### 1.4 What CTT does **not** do (verified in code)

- **No call to Jira Cloud**: no forwarding, no Cloud authentication, no proxying.
- **No response translation**: Cloud IDs in responses are never mapped back to server IDs.
- **No webhooks**: nothing receives, translates, or relays webhook payloads.
- **No workflow transitions**: there is no ARI for transitions, and `{"transition":{"id":"31"}}` passes through unchanged.
- **No user translation that works on Cloud, and no email → accountId (AAID) lookup.** There is no
  email, accountId, or webhook code anywhere in `src/main`. Cloud users are `accountId` *strings* (up to
  128 chars), but the store columns are `BIGINT` and the loader does `cloudId.toLong()`, so user rows would
  be skipped. The JCMA ID mapping report does not list users anyway. The JQL library *does* recognise user
  clauses (`assignee`, `reporter`, …) and extracts their values, but `JQLSanitisationService` drops any
  value that isn't numeric, so `assignee = jsmith` is left as is. The extraction hook exists; only a string
  mapping source is missing (§4.5).
- **No authentication on CTT's own endpoints**: there is no Spring Security dependency. Anyone who can
  reach the port can call `/load`, which also makes CTT issue GETs to any `serverBaseURL` supplied
  (an SSRF vector).
- **No REST v3, `/rest/api/latest`, `/browse`, `/secure/*.jspa`, or `/rest/greenhopper`**.

### 1.5 Strengths worth keeping

- The loader/store/translator split is clean and pluggable, and the persistent store means the DC is not needed after the load.
- The JQL library is a real parser (functions, `cf[N]`, lists), not regex. Probe P7 below translated `project`, `cf[]`, and `issue` correctly.
- Multiple source DCs can feed one Cloud site.

### 1.6 Defects found (probe-verified on `main` @ `000c5ac`)

I ran representative payloads through the real `APISanitisationService`, with a mocked mapping, to check the behaviour.
**A proxy would forward these outputs straight to Cloud, so they must be fixed before or alongside Phase 1.**

| # | Input (server request) | CTT output today | Impact |
|---|---|---|---|
| P1 | `{"fields":{"customfield_17498":{"value":"Parent","child":{"value":"Child"}}}}` (cascading select) | `{"customfield_10541":"Child"}` | **Parent value lost** and the structure collapsed. The field also moved **out of `fields`**, so Jira ignores or rejects it. |
| P2 | Cascading by option id `{"id":"20001","child":{"id":"20002"}}` | `{"customfield_10541":"20002"}` | Same as P1, and option IDs are never translated. |
| P3 | `{"fields":{"customfield_17498":"text"}}` | `{"customfield_10541":"text"}` (top level) | **Every** `fields.customfield_N` loses its `fields.` parent ([APISanitisationService.kt:75-81](../src/main/kotlin/com/atlassian/ctt/service/APISanitisationService.kt)). Issue create/edit is broken. |
| P4 | `{"fields":{"project":{"id":"10200"},"priority":{"id":"3"}}}` | unchanged | **String IDs are not translated** (only JSON numbers are). Jira's own responses and most clients use strings. |
| P5 | `{"fields":{"components":[{"id":"11111"}],"fixVersions":[{"id":12121}]}}` | unchanged | **Arrays of objects are not walked**, so `components`, `versions`, and `fixVersions` are never translated, even though they are in the allow-list. |
| P6 | `{"update":{"customfield_17498":[{"set":"v"}]}}` | unchanged | The `update` verb syntax is not handled. |
| P7 | `{"jql":"project = 10200 AND cf[17498] = x AND issue = 17499"}` | `project = 10300 AND cf[10541] = x AND issue = 10542` | ✅ Works. The endpoint stays `/rest/api/2/search`, which Cloud has replaced with `/search/jql`. |
| P8 | `{"transition":{"id":"31"}, …}` | unchanged | Transitions are unsupported. The issue ID in the URL *is* translated. |
| P9 | `GET …/search?jql=project%3D10200%20AND%20summary~%22a%26b%22` | **IndexOutOfBoundsException** | The whole URL is decoded *before* the query is split ([JiraV2UrlParser.kt:31,54-56](../src/main/kotlin/com/atlassian/ctt/integrations/url/JiraV2UrlParser.kt)), so an encoded `&`, `=`, or a valueless flag (`?expand`) crashes. |
| P10 | `/rest/api/3/…`, `/rest/api/latest/…` | `MalformedURLException` | v3 and `latest` are unsupported. |
| P11 | `/rest/api/2/issue/99999` (unmapped) | passes `99999` through silently | Server and Cloud ID ranges overlap, so an unmapped server ID can silently address a **different** Cloud entity. For writes this is data corruption (see §4.3). |

Other code-level issues that matter in a proxy:

- **Re-loads never update mappings.** `PersistentMigrationStore.store` skips existing `(server, type, serverId)` rows ([PersistentMigrationStore.kt:17-25](../src/main/kotlin/com/atlassian/ctt/data/store/persistent/PersistentMigrationStore.kt)), so a mapping that changed after an incremental migration stays stale. Inserts are row by row (select, then insert), which is slow for multi-million-row CSVs.
- **Not thread-safe.** The memory store and `CTTService.loaders` are plain `LinkedHashMap`s that are read while a reload is writing to them.
- **Analytics is synchronous in the request path.** The controller's `finally` block makes a blocking POST to the **DC**. Once the DC is read-only or shut down, every call waits on OkHttp timeouts. The `jqlTranslated` attribute is also inverted (`jql == sanitisedJQL`).
- **Full request bodies are logged at INFO** (`APISanitisationService.kt:71,106`). Behind a proxy this puts PII and secrets in the logs.
- **Many-to-one mappings.** If JCMA merged several server entities into one Cloud entity (statuses or priorities with the same name, for example), `cloud→server` is ambiguous and the memory store silently keeps the last row.

---

## 2. Glossary (the terms in this proposal)

| Term | Meaning here |
|---|---|
| **Proxy (forward proxy)** | A server that sits in front of *clients* and makes requests on their behalf to many destinations, like a corporate web proxy. The destination sees the proxy rather than the client. |
| **Reverse proxy** | A server that sits in front of *a service* and receives requests *as if it were that service*, then forwards them to the real backend. Clients don't know it exists. nginx, Envoy, HAProxy, and API gateways are reverse proxies. **CTT Edge Proxy is a reverse proxy that impersonates the old Jira DC and whose backend is Jira Cloud.** |
| **Edge** | The boundary of a network, where traffic enters or leaves. "Deployed at the edge" means the component sits at the customer's network boundary, on the path between internal callers and the internet (Atlassian Cloud). It does *not* mean CDN edge compute (Cloudflare Workers, Lambda@Edge). That would move mapping data and credentials to a third party and is unnecessary for internal-to-cloud traffic. |
| **Customer environment / self-hosted** | Runs on infrastructure the customer owns and operates (Kubernetes, ECS, or a VM). Credentials, mapping data, and request payloads never leave the customer's trust boundary, and the customer owns availability. |
| **API gateway** | A reverse proxy specialised for APIs, handling auth, rate limiting, routing, and transformation. Examples are Kong, Apigee, AWS API Gateway, and Envoy. CTT could run *behind* one, or be called *by* one (Option E). |
| **Sidecar / ext_proc** | A helper process next to a proxy that the proxy calls to inspect or modify each request. Envoy's `ext_proc` lets Envoy forward and stream while an external service (CTT) rewrites headers and bodies. |
| **Request / response translation** | Rewriting the request before forwarding it (server IDs → Cloud IDs), and optionally rewriting the response before returning it (Cloud IDs → server IDs). |
| **Hostname takeover (DNS cutover)** | After migration, re-point the *old* DC hostname (`jira.corp.example`) in DNS to CTT. Callers change nothing, not even the base URL. The old TLS certificate moves to the CTT ingress. Rollback means pointing DNS back. |
| **HTTP redirect** | A 3xx response with a `Location` header that tells the client to retry elsewhere. With **301/302**, many clients switch POST→GET and drop the body. **303** is always GET. **307/308** keep method and body, but it is the *original* body, because a redirect cannot change it. |
| **Hop-by-hop headers** | Headers that apply to one connection only and must not be forwarded: `Connection`, `Keep-Alive`, `Transfer-Encoding`, `TE`, `Trailer`, `Upgrade`, and `Proxy-*`. |
| **Idempotent** | Safe to retry without changing the result (GET, PUT, DELETE). POST usually isn't, so a proxy must never auto-retry writes. |
| **Webhook relay** | An inbound proxy that receives Cloud webhooks, translates Cloud IDs/accountIds back to legacy IDs, and forwards them to existing consumers. |
| **ID space** | The set of numbers a client thinks IDs come from. A legacy client lives in the *server* ID space, and Jira Cloud speaks the *cloud* ID space. Mixing them is the main correctness risk (§4.3). |
| **PAT / API token / OAuth 2.0 client credentials / mTLS** | DC Personal Access Token, which does not work on Cloud. Cloud API token, used with an email via Basic auth. Machine-to-machine OAuth (a service account gets a short-lived bearer token). Mutual TLS, where the client also presents a certificate. |
| **Strangler fig** | A migration pattern: put a facade in front of the old system and move traffic behind it piece by piece. The edge proxy is a strangler facade for integrations. |

---

## 3. Options

### 3.1 The options

| | Option | How a legacy call flows |
|---|---|---|
| **A** | **Translate-and-forward reverse proxy** | client → CTT (translate, swap auth) → Jira Cloud → CTT → client |
| **B** | **Translate-and-redirect** | client → CTT → `307 Location: https://cloud/…translated…` → client → Jira Cloud |
| **C** | Translation API (today) | client → CTT `/api-sanitise` → client → Jira Cloud |
| **D** | Client-side interceptor/SDK | the client's HTTP library (OkHttp interceptor, Python `requests` adapter) calls CTT or an embedded mapping, then Cloud |
| **E** | Gateway plugin | an existing customer gateway (Envoy `ext_proc`, NGINX/OpenResty, Kong) forwards, and CTT acts only as the rewrite engine |
| **F** | Hostname takeover | a deployment variant of A or B: the old DC DNS name points at CTT |
| **G** | Webhook relay | Cloud webhook → CTT (Cloud→server IDs, accountId→username) → existing consumer. Complements A–F. |
| **H** | Offline bulk rewrite | rewrite stored IDs in downstream databases, configs, scripts, and automation exports with CTT's lookup APIs. Complements A–F. |

### 3.2 Why redirects (B) don't work for APIs

- **Bodies can't be translated.** A 307/308 replays the *original* body, and 301/302/303 typically drop it. So every POST/PUT with IDs in the body (create, edit, transition, search) is broken by design.
- **Credentials are stripped on cross-host redirects** by mainstream clients: curl without `--location-trusted`, Python `requests`, Go `net/http`, and OkHttp all drop `Authorization` when the host changes. Java's `HttpClient` doesn't follow redirects by default. The redirected call to Cloud is then **unauthenticated**.
- **Responses are not translated**, and every call costs two round trips.
- ✅ **Where B is the right tool: browser and human links.** Old `https://jira.corp.example/browse/PRJ-1`, `/secure/RapidBoard.jspa?rapidView=123`, and `/issues/?filter=456` in emails, Confluence, Slack, and runbooks. Browsers follow 302s on GET, hold their own Cloud session, and need no body. Atlassian cannot redirect a hostname the customer owns, so this has to run in the customer environment.

### 3.3 Comparison

| Criterion | A proxy | B redirect | C API (today) | D SDK | E gateway plugin |
|---|---|---|---|---|---|
| Client code change | **None** (base URL or DNS only) | None | Every call site | Swap the HTTP client | None |
| Body translation | ✅ | ❌ | ✅ | ✅ | ✅ |
| Response translation possible | ✅ | ❌ | manual | ✅ | ✅ |
| Auth handled centrally | ✅ credential swap | ❌ stripped | ❌ | per client | ✅ |
| Extra latency | 1 hop, in-network | 2 round trips | 2 calls | ~0 | 1 hop |
| Blast radius if it fails | All integrations | Links only | Callers that use it | Per client | All gateway traffic |
| Works for webhooks and stored IDs | ❌ (needs G/H) | ❌ | ❌ | ❌ | ❌ |
| Ops burden for customer | Medium (HA service) | Low | Low | Low | Depends on gateway |
| Reuses CTT code | High | High | — | Medium (per language) | Medium (needs a streaming/ext_proc API) |

### 3.4 Recommendation

1. **A + F as the core: the CTT Edge Proxy.** The old DC hostname resolves to CTT, and CTT forwards `/rest/**` to Cloud. This delivers the "no integration code change" promise.
2. **B only for browser links (GET, non-`/rest`)**, inside the same deployment: GET `/browse/*` and `/secure/*`, `/issues/*` → 302 to the Cloud URL with IDs translated in the query.
3. **G (webhook relay) and the response-translation mode in Phase 2.** These are what downstream consumers that keep legacy IDs need.
4. **H stays a customer task**, assisted by CTT's lookup APIs plus a planned bulk endpoint.
5. Keep **C** as-is for backward compatibility. Keep the translator behind a clean interface so **E** (an Envoy `ext_proc` adapter) can be added later for customers who already run a gateway.

---

## 4. Proposed design: CTT Edge Proxy

### 4.1 Deployment topology

```
                        Customer network                                        │  Internet
 Legacy integrations                                                            │
 (scripts, CI, services, 3P tools)                                              │
   │ https://jira.corp.example/rest/api/2/issue/10001   (DNS → ingress)         │
   ▼                                                                            │
 Ingress / LB (TLS, optional mTLS) ──► CTT Edge Proxy (N stateless replicas) ──HTTPS──► https://example.atlassian.net
   (rewrites / → /ctt/proxy/)            │ ① inbound auth                       │
                                          │ ② translate path, query, JQL, body   │
 Browsers ── GET /browse/PRJ-1 ──► 302 ───┤ ③ swap credentials (Cloud auth)     │
                                          │ ④ forward, stream response back     │
                                          │ ⑤ (Phase 2) translate response      │
                                          ▼                                      │
                                   Mapping DB (JDBC: Postgres/MySQL/…)           │
                                          ▲                                      │
                             loader: JCMA (while the DC is up) or CSV file (after decommission)
```

- The proxy is served at `/ctt/proxy/**` so it can't collide with CTT's own `/ctt/rest/v1/**` admin API.
  The ingress maps the old hostname's `/` to `/ctt/proxy/`. Without hostname takeover, callers just change their base URL to `https://ctt.corp.example/ctt/proxy`.
- **The scope is explicit.** `ctt.proxy.serverBaseURL` names which DC this proxy impersonates, because mappings are keyed by server URL.

### 4.2 Request pipeline

1. **Match** `/ctt/proxy/{path}?{query}`. Classify the path:
   - Supported REST (`rest/api/2`, `rest/agile/1`, `rest/auth/1`): translate.
   - Other `/rest/**`: forward untranslated by default (configurable to reject).
   - Browser GETs (`/browse`, `/secure`, `/issues`): redirect mode (§3.4.2).
2. **Inbound auth** (§5.2).
3. **Translate**: path IDs, query params, JQL (query and body), and the JSON body through a *recursive, path-aware* walker that replaces the flatten/unflatten approach.
   It keeps structure intact, handles string *and* number IDs, arrays of objects, `fields`/`update` verbs, and `customfield_N` keys (renamed in place), and translates option IDs under custom fields.
4. **Policy on unmapped IDs**: `reject` returns 422 with the list of unmapped IDs, or `passthrough` forwards them and adds a warning header. The default is `reject` for writes and configurable for reads.
5. **Outbound auth**: set Cloud credentials (§5.3), and strip inbound CTT credentials.
6. **Forward** with JDK `HttpClient` or OkHttp and a connection pool. Drop hop-by-hop headers, set `Host` to the Cloud host, and add `X-Forwarded-For/Proto/Host`. Keep `X-Atlassian-Token`, `Accept`, `Content-Type`, and `User-Agent`. Use connect and read timeouts. **Never auto-retry non-idempotent methods.**
7. **Return** the status, headers, and body. Pass 429 and `Retry-After` through untouched. Add `X-CTT-Translated: <n>` and `X-CTT-Unmapped: <type>/<id>,…` (truncated) for observability.
8. **Non-JSON bodies** (multipart attachments, binary) are streamed without translation. JSON bodies above `ctt.proxy.maxTranslateBytes` are rejected with 413 or passed through, depending on config.

### 4.3 The ID-space problem (the most important design decision)

Server and Cloud IDs are both sequential integers that start near 10000, so **their ranges overlap almost completely**.
Server issue `12345` and Cloud issue `12345` are usually *different* issues. Consequences:

- An **unmapped** server ID that is passed through can address the wrong Cloud entity, which is why §4.2.4 defaults to reject for writes.
- A client that takes an ID **from a proxied response** (a Cloud ID) and sends it **back through the proxy** will have it translated *again*, as if it were a server ID.
  Example: create an issue via the proxy, get `"id":"10500"` back, then `POST /issue/10500/transitions`. If server issue 10500 exists, the transition hits the wrong issue.

Options:

| Approach | Safe? | Cost |
|---|---|---|
| (i) Request translation only, plus a rule that clients use **keys**, or send `X-CTT-ID-Space: cloud`, when reusing IDs from responses | Only if clients comply | Phase 1, cheap |
| (ii) **Bidirectional**: translate responses Cloud→server, so the client lives entirely in the server ID space | Yes for migrated entities. **Ambiguous for entities created after migration**, which have no server ID. | Phase 2. Entity types in a response can be recognised from their `self` URLs (`…/rest/api/2/project/{id}`). |
| (iii) (ii) plus a **virtual ID namespace** for post-migration entities: return `cloudId + OFFSET` for unmapped Cloud IDs and reverse it on the way in | Yes | Phase 2+. IDs exceed 32-bit, which can break clients that store them as `int`. |

**Proposal:** ship (i) in Phase 1, with the rule documented and enforced where possible (the header escape hatch and strict unmapped policy). Build (ii) next, and evaluate (iii) with real data.

### 4.4 Coverage: today → Phase 1 → Phase 2

| Item | Today (translation API) | Phase 1 proxy | Phase 2 |
|---|---|---|---|
| Path IDs (project, issue, filter, board, sprint, version, status, …) | ✅ | ✅ | ✅ |
| Query-param IDs and JQL in the query | ✅ (crashes on encoded `&`) | ✅ fixed | ✅ |
| JQL in the body (`/search`) | ✅ | ✅. Without the adapter, Cloud answers legacy `/search` with **410 Gone**. | `/search` → `/search/jql` adapter: `startAt` shim over `nextPageToken`, `total` via `/search/approximate-count`, `expand` list → string, `reconcileIssues` injected for the caller's recent writes |
| JQL functions missing on Cloud | ❌ | ❌ | `childIssuesOf()` → `portfolioChildIssuesOf()` (JCMA doesn't rewrite filters, per [MIG-1479](https://jira.atlassian.com/browse/MIG-1479)) |
| Body: top-level numeric IDs | ✅ | ✅ | ✅ |
| Body: string IDs, arrays of objects (components, versions) | ❌ | ✅ | ✅ |
| Body: `fields.customfield_N` | ❌ (P3) | ✅ | ✅ |
| Cascading or multi-select option IDs | ❌ (P1/P2) | ✅ (structure kept, option IDs mapped) | + field-schema-aware (sprint, version, and project pickers) |
| `update` verbs | ❌ | ✅ | ✅ |
| Workflow transitions | ❌ | ❌ (flagged as unmapped) | Resolve by transition **name** via Cloud `GET /issue/{key}/transitions` |
| Users (email / username / key → accountId) | ❌ | ❌ | User mapping table (§4.5) used in JQL, body, query, and webhooks |
| Response Cloud→server IDs | ❌ | ❌ | Opt-in (§4.3 ii) |
| Webhooks | ❌ | ❌ | Webhook relay (§4.6) |
| REST v3 / `latest` | ❌ | `latest` treated as v2. v3 forwarded untranslated. | v3 (ADF is the same apart from rich text) |
| Browser links | ❌ | Redirect mode | ✅ |

### 4.5 User identity: email / username / key → accountId (AAID) — Phase 2

**Today: not supported** (§1.4). Cloud identifies users only by `accountId`, and Cloud REST no longer accepts `username` or
`userKey`. JCMA matches users across instances **by email**, so email is the join key.

**Data.** Add a new string-keyed table, separate from the numeric `migration_mapping`:

```
user_mapping(server_url, user_key, username, email, account_id, status, updated_at)
  -- status: ACTIVE | NO_CLOUD_USER | DUPLICATE_EMAIL | TOMBSTONED
```

**Loaders**, in order of preference:
1. **DC side** (key, username, email): the JCMA user CSV (`UserKey, UserName, OldEmail, NewEmail, Tombstone`). Use `NewEmail` when JCMA
   changed the email. Alternatively, page through DC `GET /rest/api/2/user/search` while the DC is up.
2. **Cloud side** (email → accountId): the **Organizations API**,
   `POST /admin/v2/orgs/{orgId}/directories/{directoryId}/users/search` with `emails` (exact match, in bulk). This needs an **org admin
   API key**. Fallback: `GET /rest/api/3/user/search?query=<email>`, which respects profile visibility (a hidden email matches only exactly).
3. Or a **customer-supplied CSV** `email,accountId` exported by their admin. This is the simplest choice when CTT shouldn't hold an org admin key.

**Lookup API.** `GET /ctt/rest/v1/user?email=|username=|key=` returns `accountId`. `GET /ctt/rest/v1/user?accountId=` returns
`username/key/email`, which the webhook relay needs.

**Where it is applied:**

| Surface | Server form | Cloud form |
|---|---|---|
| JQL user clauses (the library already extracts them) | `assignee = jsmith`, `reporter in (a, b)` | `assignee = 5b10ac8d…` |
| Body user fields (assignee, reporter, user pickers) | `{"name":"jsmith"}` / `{"key":"JIRAUSER10100"}` | `{"accountId":"5b10…"}` |
| Watchers | `POST /issue/{k}/watchers` with body `"jsmith"` | body `"5b10…"` |
| Query params | `?username=jsmith`, `?key=…` | `?accountId=…` |
| Webhooks and responses (reverse) | — | Cloud→server: add `name` and `key` next to `accountId` |

Untouched: `currentUser()`, and group functions such as `membersOf()` (groups migrate by name).

**Edge cases:**
- Deleted or tombstoned DC users and users with no Cloud account are reported as unmapped, and strict mode rejects writes that include them.
- Duplicate emails are flagged, never guessed.
- Service or bot users without an email need manual rows.

**Privacy.** Emails are personal data. The table must sit behind admin auth and be encrypted at rest by the database, and is never logged.

### 4.6 Webhooks: CTT webhook relay — Phase 2

**Today: not supported.** There is no webhook code, and the proxy (A) only handles calls *into* Cloud. Cloud webhooks raise two separate problems:
1. **Network.** Cloud delivers only from Atlassian's public egress ranges ([ip-ranges.atlassian.com](https://ip-ranges.atlassian.com/)) to
   **public HTTPS** endpoints with a globally trusted CA, and not on port 80. Internal DC-era receivers can't be reached.
2. **Content.** Payloads carry Cloud IDs, Cloud `customfield_N` keys, and `accountId`s. Consumers and the stores behind them expect legacy IDs and usernames.

```
Jira Cloud ──HTTPS──► CTT Webhook Relay (DMZ, public TLS)            ──► internal consumers (unchanged URLs/auth)
   POST /ctt/webhook/{route}   ① verify X-Hub-Signature (HMAC-SHA256, per-route secret) + optional IP allow-list
                               ② de-duplicate on X-Atlassian-Webhook-Identifier
                               ③ acknowledge 2xx immediately; enqueue (durable)
                               ④ translate Cloud → legacy (mode: translate | forward-only)
                               ⑤ deliver to the configured internal URL with the consumer's legacy auth/query token;
                                  retry with backoff, then dead-letter
```

**Payload translation**, in reverse using `translateCloudIdToServerId`:
- `issue.id`, `project.id`, `issuetype.id`, `status.id`, `priority.id`, `resolution.id`, `components[].id`, `fixVersions[].id`, `comment.id`, and sprint IDs.
- `customfield_N` keys renamed back, with option IDs translated.
- `changelog.items[].fieldId`, plus `from`/`to` for ID-valued fields.
- `self` links rebased to the legacy base URL.
- Users: `accountId` → `name`/`key` (§4.5).

**Rules:**
- **Ack fast.** Cloud retries up to 5 times, 5–15 minutes apart, on 408/409/425/429/5xx or a timeout, and payloads over 25 MB are never delivered.
  The relay must acknowledge first and process asynchronously, keeping its own retry queue towards consumers.
- **Ambiguity.**
  - Entities created after migration have no legacy ID. The relay keeps the Cloud ID and marks it (`X-CTT-Unmapped`), or applies the virtual namespace (§4.3 iii).
  - Many-to-one merges (for example two DC statuses merged into one Cloud status) make the reverse lookup ambiguous. The relay uses a configured canonical legacy ID and reports the conflict.
- **Registration.** Re-create each webhook in Cloud pointing at the relay, with a secret. The webhook's **JQL filter** is translated with CTT's JQL
  translator. JCMA docs disagree on whether DC webhooks are migrated, so verify each one.
- **Ordering.** Cloud doesn't guarantee delivery order. The relay preserves arrival order per issue, but consumers must stay order-tolerant.
- **ID-space rule.** The relay and the proxy must be used **together**, both translating, or neither (§4.3). If a store receives Cloud IDs from
  webhooks and writes them back through the proxy, they get mistranslated.

---

## 5. Authentication

There are two separate hops, and each needs its own answer.

### 5.1 Today

- **Caller → CTT: none.** No Spring Security, no API key. Network placement is the only control.
- **CTT → DC**: the `Authorization` header passed to `/load` (DC PAT or Basic) is forwarded to JCMA and, when analytics is on, cached in memory per server URL ([CTTServiceConfig.kt:39,76](../src/main/kotlin/com/atlassian/ctt/config/CTTServiceConfig.kt)).
- **CTT → Cloud**: not applicable, because CTT never calls Cloud.

### 5.2 Hop 1 — caller → CTT (inbound)

| Option | Client change | Strength | Notes |
|---|---|---|---|
| a. None (network trust) | none | weak | Only acceptable on an isolated network **and** with outbound passthrough (below). The current behaviour. |
| b. Transparent: CTT doesn't authenticate and Cloud does | callers swap the DC PAT for Cloud credentials (config, not code) | as strong as Cloud | CTT holds no secrets, and per-user audit in Cloud is preserved. |
| c. **API key** (`X-CTT-Api-Key`, stored hashed, multiple keys, rotatable) | add one header | medium | Simple, and per-integration keys give per-integration attribution. |
| d. mTLS at the ingress, identity forwarded in a trusted header | client certificate | strong | Natural in a service mesh. CTT trusts the header only from the ingress. |
| e. OAuth2/OIDC JWT from the customer IdP (Okta, Entra ID, Keycloak) | obtain a JWT | strong | Validate `iss`, `aud`, expiry, and scopes, and map `sub`/`client_id` to a Cloud credential. |
| f. **Legacy credential mapping**: accept the caller's *old* DC PAT, match its SHA-256 against a registered table, and map it to a Cloud credential | **none** | medium | The true zero-change option. The PAT is never forwarded to Cloud. |

The same mechanism also protects CTT's own admin API (`/ctt/rest/v1/load` and others). It is opt-in so existing deployments keep working, and the default logs a startup warning.

### 5.3 Hop 2 — CTT → Jira Cloud (outbound)

| Option | Audit identity in Cloud | Secrets in CTT | Notes |
|---|---|---|---|
| 1. **Passthrough** the caller's `Authorization` | the caller | none | Pairs with inbound (a) or (b). DC PATs won't work, so callers need Cloud API tokens or OAuth. |
| 2. **Service account, static credential** (email + API token via Basic, or a static bearer) | the service account | 1 secret | Simplest credential swap. All traffic shares one rate-limit budget and one audit identity. |
| 3. **Service account, OAuth 2.0 client credentials**, with CTT fetching and refreshing short-lived tokens | the service account | client id and secret | No long-lived token on the wire. CTT caches the token and refreshes it before expiry. |
| 4. **Per-integration credential map**: inbound identity (API key, cert subject, JWT `sub`, or legacy-PAT hash) → its own Cloud credential | per integration | N secrets | Keeps attribution and isolates rate limits. A generalisation of 2 and 3. |
| 5. OAuth 3LO per end user | the end user | refresh tokens | Only for user-facing tools, and overkill for machine integrations. |

**Platform facts that shape this** (public Atlassian docs, checked 2026-11-30):
- **Service accounts must call Jira through the API gateway,** `https://api.atlassian.com/ex/jira/{cloudId}/…`, *not* `https://<site>.atlassian.net`.
  The proxy therefore has `ctt.proxy.cloudApiURL`, separate from `ctt.cloudURL`, which stays the site URL used for mapping scope and redirects.
- **Scoped API tokens** expire after 1–365 days (default one year), and scopes are fixed when the token is created. Rotation means creating a new token and swapping it in.
- **OAuth 2.0 client credentials** (2LO): `POST https://auth.atlassian.com/oauth/token` with `grant_type=client_credentials`. Access tokens last 3600 s.
- **Custom domains** do not support REST calls, so API traffic stays on `*.atlassian.net` or the gateway.

**Safety rule (enforced at startup):** if outbound uses a credential owned by CTT (2–4), inbound auth must not be `none`. Otherwise CTT becomes an open relay with privileged Cloud credentials.

Secrets come from environment variables or mounted files (Kubernetes Secrets, AWS Secrets Manager, Vault), never from `application.properties` in git. They are never logged.

### 5.4 Recommended combinations

| Situation | Inbound | Outbound |
|---|---|---|
| Callers can be re-configured with Cloud tokens | b (transparent) | 1 passthrough |
| Zero client change, machine integrations | f (legacy-PAT map), or c | 4 per-integration service accounts (3 when OAuth is available) |
| Locked-down mesh | d (mTLS) | 4 |

**Phase 1 implements:** inbound `none | api-key`, outbound `passthrough | basic (email + API token) | bearer`, and the safety rule.
**Phase 2:** OAuth client-credentials refresh, per-integration credential map, legacy-PAT mapping, and JWT.

---

## 6. Initialisation and lifecycle

Today an operator must call `POST /load` with DC credentials after every start, and the memory store is empty until that happens. For a proxy:

1. **Auto-load on start-up** (`ctt.init.autoload=true`, proposed), using DC credentials from a secret, or the **CSV file loader** (`ctt.data.loader=csv`, implemented; it loads the file at start-up) for after the DC is decommissioned. The CSV is the same file JCMA produces.
2. **Readiness ≠ liveness.** `/ctt/rest/v1/health` stays the liveness check. A new `/ctt/rest/v1/ready` returns 200 only when every configured scope is `LOADED`, so the load balancer sends no traffic during a load.
3. While a load is in progress, proxied calls return **503 + `Retry-After`**. They never pass untranslated IDs through.
4. **Re-load after each incremental migration** (`reload=true`). The persistent store must **upsert** (fixing the stale-mapping defect), and loads should be batched.
5. Use the **persistent store for production**, so replicas share one DB and restarts don't re-download.
6. **Archive every CSV.** JCMA keeps the ID mapping report for only **14 days** per migration scope. The report is cumulative across runs within that scope.
7. **Make the loader tolerant.** The current KB describes the API response as an octet-stream, but the loader rejects anything that isn't `text/csv`
   ([JCMAMigrationMappingLoader.kt:94](../src/main/kotlin/com/atlassian/ctt/data/loader/jcma/JCMAMigrationMappingLoader.kt)). Accept both, and validate the header row instead.
   Workflow rows map a name to a UUID, so they aren't numeric. Skip them as a known type rather than logging a parse error per row.
8. **Re-load per destination.** A test migration into a sandbox and the final migration into production produce **different** Cloud IDs.
   Never reuse sandbox mappings, and run one CTT scope per destination site.

---

## 7. Operations

- **HA**: the proxy is stateless, so run N replicas behind the LB with a shared JDBC store. The memory store is acceptable only for a single replica or small mapping sets.
- **Rate limits**: Cloud returns 429 + `Retry-After` (seconds), and `RateLimit-Reason` says which limit was hit. CTT passes both through and never retries writes.
  - API-token traffic is governed by **burst limits per site, per endpoint, and per method** (defaults of about 100 rps for GET/POST and 50 for PUT/DELETE), plus a **per-issue write limit** of 20 per 2 s and 100 per 30 s.
  - The hourly points quota applies to Forge, Connect, and 3LO apps. Whether service-account 2LO counts as an app is undocumented.
  - A proxy doesn't create new budget: all integrations behind it share the same site budget. It can add **client-side fairness**, with optional per-integration concurrency caps, so one noisy job can't starve the rest.
- **Observability**: structured logs with method, path template, status, latency, translated count, and unmapped list. **No bodies or headers at INFO.** Add Micrometer/Actuator metrics later.
- **Analytics**: make it asynchronous and fire-and-forget, and disable it automatically when the DC is unreachable.
- **Rollback**: hostname takeover can be reversed by pointing DNS back to the (read-only) DC.
- **Failure mode**: if CTT is down, all integrations are down. That's the price of zero client change, so it needs HA, health checks, and runbooks.

---

## 8. Phased plan

| Phase | Scope |
|---|---|
| **0 — fix shared translators** (required for any proxy) | Recursive body walker (P1–P6), URL query parsing (P9), `rest/api/latest` as v2, store upsert and thread safety, loader accepts CSV or octet-stream and skips non-numeric rows (workflows), async analytics, body logging moved to DEBUG, per-ID translation report (translated/unmapped) |
| **1 — proxy MVP** | `/ctt/proxy/**` forwarder, unmapped-ID policy, auth (inbound `none\|api-key`, outbound `passthrough\|basic\|bearer`, safety rule), auto-load, readiness, 503 while loading, translation headers, browser-link redirect mode, README and docs |
| **2 — consistency and coverage** | `/search` → `/search/jql` adapter (Cloud returns 410 for `/search`), user mapping (§4.5), webhook relay (§4.6), response translation (§4.3 ii), transitions by name, `childIssuesOf` rewrite, field-schema-aware custom fields, OAuth client-credentials, credential map |
| **3 — scale and ecosystem** | Envoy `ext_proc` adapter (Option E), bulk translate endpoint for stored-ID backfills (H), metrics, Helm chart |

---

## 9. Open questions (cannot be answered from this code)

Already answered by public docs: the CSV is cumulative per scope and kept 14 days; JCMA reuses matching Cloud entities by name, so mappings can be many-to-one; and sandbox and production IDs differ.

1. Does the id-mappings CSV ever include **workflow transitions**, **custom field options**, or **users**? The public report docs list none of them.
2. Are workflow transition (action) IDs preserved when JCMA recreates a workflow?
3. Can a server entity's Cloud ID change on re-migration within the same scope?
4. Is the current API response `text/csv` or `application/octet-stream`?
5. What happens to DC admin webhooks? JCMA's docs list them as migrated, but the Cloud-hosted assistant's docs say they are not.
6. How are service-account OAuth 2LO and API-token calls rate-limited (points model or burst only), and are the limits per account?

---

## Appendix A — implementation plan for Phases 0 + 1 (file level)

No new runtime dependencies are needed. The inbound auth is a plain servlet filter, so there is no Spring Security.
Forwarding uses the JDK 17 `HttpClient`, and tests use the existing `mockwebserver` test dependency.

| Area | Change |
|---|---|
| `integrations/api/JsonBodyTranslator.kt` (new) | Recursive, path-aware JSON walker that replaces flatten/unflatten in `APISanitisationService`. Renames `customfield_N` in place, keeps the value structure, translates string or number IDs, arrays of objects, `fields`/`update` verbs, and option IDs under custom fields. |
| `service/TranslationReport.kt` (new) | Per-request record of translated, unmapped, and unsupported items. Feeds strict mode, response headers, and the audit log. |
| `integrations/url/JiraV2UrlParser.kt` | Split the raw query *before* decoding, allow valueless params, and treat `rest/api/latest` as v2. |
| `data/store/*` | Persistent store upserts. Memory store and `CTTService.loaders` use concurrent maps, and loader status is `@Volatile`. |
| `service/AnalyticsEventService.kt` | Fire-and-forget on a background scope with short timeouts, so it never runs in the request path. |
| `service/*Sanitisation*.kt` | Request bodies are logged at DEBUG only. The API translator is reused by the proxy. |
| `data/loader/jcma/JCMAMigrationMappingLoader.kt` | Accept `text/csv` or `application/octet-stream` and validate the header row. Skip non-numeric rows (workflow UUIDs) as a known type. |
| `proxy/ProxyProperties.kt` (new) | `ctt.proxy.*`: `enabled`, `serverBaseURL`, `cloudApiURL` (defaults to `ctt.cloudURL`; set to `https://api.atlassian.com/ex/jira/{cloudId}` for service accounts), `pathPrefix`, `unmappedIds` (`reject`/`passthrough`), timeouts, `maxTranslateBytes`, `cloudAuth.{mode,email,apiToken,bearerToken}`. |
| `proxy/EdgeProxyController.kt` (new) | `/{pathPrefix}/**`: classify, translate, forward, and stream back. Adds `X-CTT-*` headers. Returns 503 + `Retry-After` while loading. |
| `proxy/CloudForwarder.kt` (new) | JDK `HttpClient`. Filters hop-by-hop headers, handles `X-Forwarded-*`, timeouts, and never retries writes. |
| `proxy/auth/InboundAuthFilter.kt`, `CloudCredentialProvider.kt` (new) | Inbound `none\|api-key` (SHA-256-hashed keys, header `X-CTT-Api-Key`, which also covers the admin API when enabled). Outbound `passthrough\|basic\|bearer`. Start-up safety rule. |
| `proxy/LinkRedirector.kt` (new) | GET `/browse/*`, `/secure/*`, `/issues/*` → 302 to Cloud with IDs translated in the query. |
| `config/StartupLoader.kt` (new) and `/rest/v1/ready` | Auto-load configured scope(s) on start-up. Readiness reports 200 only when they are loaded. |
| `application.properties.template`, `README.md` | New properties and a proxy quick-start. |
| Tests | Regression tests for P1–P11, URL-parser cases, and proxy tests against MockWebServer (forwarding, headers, auth modes, strict mode, 503 while loading, 429 passthrough, redirects). |

## Appendix B — how the probe was run

A temporary JUnit test (since removed) wired real `URLSanitisationService`, `JQLSanitisationService`,
`APISanitisationService`, and the JQL library to a mocked `CTTService` with the mappings
`issue 17499→10542, project 10200→10300, customField 17498→10541, option 20001→30001, 20002→30002,
component 11111→22222, version 12121→21212, issueType 10001→10010, priority 3→33`. All 110 existing tests
pass on `main` (Java 17).
