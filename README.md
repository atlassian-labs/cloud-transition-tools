# Cloud Transition Tools (CTT)
[![Atlassian license](https://img.shields.io/badge/license-Apache%202.0-blue.svg?style=flat-square)](LICENSE) [![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen.svg?style=flat-square)](CONTRIBUTING.md)

A collection of APIs and utilities designed to resolve application integration issues following a cloud transition.
This primarily addresses the entity id mismatch that happens after a cloud migration.
After a cloud transition there is a possibility that the ID  of an entity may change.
For example, if there is an API access to get project details by project ID and after cloud migration if the project id
changes then the API access will lead to incorrect results. CTT provides utilities to map the entity ids.

This also provides integration fixes to solve custom integrations like URL Access, API Access
and JQL. Custom integration fixes can be built on top of these APIs to resolve the integration issues.
For example: JQL Filter translation, API translation, URL translation and 3P App usage translation.
The application is scoped by the Cloud URL. Multiple migration and scopes are supported from different server/dc to a single destination cloud.
If you have a requirement for multiple destination clouds, then you can create a new instance of the application for each destination cloud.


## Usage
CTT is built as a Spring Boot application. You can run the application as a standalone application or deploy it as a docker container.
Refer to the [loom video](https://www.loom.com/share/e176c938e0124446a0251694ae33c66f?sid=25b4c749-62b8-49d9-9303-d2c9337b6644) for a quick demo on how to use CTT.

## Installation
Use `Java 17` and `Maven 3.9.9` or later for development. More details in the Dockerfile.

1. Create `application.properties` file in root directory. Refer to
   [application.properties.template](src/main/resources/application.properties.template) for a reference.
2. Make sure to set `cloudURL` in  application.properties file along with optional values for data store and loader.
3. If you are using persistent storage, make sure to add the database details.
4. Note: We collect API usage analytics. If you do not want to send events, please set `sendAnalytics` to false

#### Build Process
Run following maven commands to build and run the application.

1. Install all required libraries

```
(cd libs && mvn clean install)
```
2. Install and run CTT application

```
mvn clean install -DskipTests
mvn spring-boot:run
```

#### Create Docker image
Run following commands to build and run the docker image.
```
docker build -t ctt .
docker run -p 8080:8080 ctt
```

#### API Endpoints
Once the application has been built, you can access the API endpoints relative to the base URL.

* Openapi API Docs `ctt/v3/api-docs`
* Swagger UI `ctt/swagger-ui.html`

## Edge proxy
CTT can also run as a reverse proxy in front of Jira Cloud. An integration keeps sending the request it sent to
Jira DC and changes only the base URL. CTT translates server IDs to cloud IDs with the same URL and API
sanitisation used by `/rest/v1/url-sanitise` and `/rest/v1/api-sanitise`. It then calls Jira Cloud
(`ctt.cloudURL`) with the configured Cloud credentials and returns the response unchanged. With the offline CSV
loader, CTT is ready to forward as soon as it has started.

```
https://jira.example.com/rest/api/2/issue/10001  ->  https://<ctt-host>/ctt/proxy/rest/api/2/issue/10001
```

#### Quick start (offline, no Jira DC needed)
1. Save the ID mapping file for your migration as CSV, for example `/etc/ctt/id-mappings.csv`. Export it with the
   JCMA ID Mapping Report or the JCMA id-mappings API, again after each incremental migration. JCMA keeps the
   report for only 14 days, so keep a copy.
2. Create `application.properties` (see the [template](src/main/resources/application.properties.template)):

   ```
   server.servlet.context-path=/ctt
   ctt.cloudURL = your-site.atlassian.net
   ctt.data.loader = csv
   ctt.data.csv.path = /etc/ctt/id-mappings.csv
   ctt.data.csv.serverBaseURL = https://jira.example.com
   ctt.data.store = memory
   ctt.sendAnalytics = false
   ctt.proxy.enabled = true
   ctt.proxy.cloud.authHeader = ${CTT_CLOUD_AUTH_HEADER}
   ctt.proxy.apiKey = ${CTT_PROXY_API_KEY}
   ```

3. Put the secrets in environment variables. The properties above read them, so the file contains no secrets:

   ```
   export CTT_CLOUD_AUTH_HEADER="Basic $(printf '%s' 'svc@example.com:<api-token>' | base64 | tr -d '\n')"
   export CTT_PROXY_API_KEY='<a random key you give to the integrations>'
   ```

4. Start CTT, with `mvn spring-boot:run` or Docker:

   ```
   docker run -p 8080:8080 -e CTT_CLOUD_AUTH_HEADER -e CTT_PROXY_API_KEY \
     -v /etc/ctt/id-mappings.csv:/etc/ctt/id-mappings.csv:ro ctt
   ```

   CTT loads the file before it starts accepting requests, and logs
   `ID mappings ready: Loaded <n> ID mappings for https://jira.example.com from /etc/ctt/id-mappings.csv`.
   No `/rest/v1/load` call is needed.
5. Integrations send their Jira DC requests to CTT:

   ```
   curl -H "X-CTT-Api-Key: $CTT_PROXY_API_KEY" https://<ctt-host>/ctt/proxy/rest/api/2/issue/17499
   ```

   CTT forwards `GET https://your-site.atlassian.net/rest/api/2/issue/<cloud id>` with the Cloud auth header,
   and returns Jira Cloud's response.

#### Offline mapping file (CSV loader)
| Property | Meaning |
|---|---|
| `ctt.data.loader = csv` | Load mappings from a file instead of from JCMA on the Jira DC |
| `ctt.data.csv.path` | Path of the CSV file. Start-up fails if it is missing or unreadable. |
| `ctt.data.csv.serverBaseURL` | Base URL of the Jira DC the file belongs to, e.g. `https://jira.example.com`. No path. The proxy uses it too, unless `ctt.proxy.serverBaseURL` is set. |
| `ctt.data.csv.loadTimeoutSeconds` | How long start-up waits for the load (default 1800). After that CTT starts anyway, and lookups return 503 until loading finishes. |

* **Format.** A header row with `entityType`, `serverId` and `cloudId`, then one mapping per row:
  `jira:issue,17499,10542`. Column order doesn't matter, and extra columns are ignored. Header names are matched
  ignoring case, spaces and `_`, so `Entity Type,Server ID,Cloud ID` also works. Quoted values and a UTF-8 byte
  order mark are handled.
* **Skipped rows.** Rows whose IDs are not numbers, such as workflows (name → UUID), and malformed rows are skipped
  and counted in the start-up log.
* **Refreshing after each (incremental) migration.** Every migration produces a new CSV containing *all* mappings so far,
  so CTT always loads the whole file. Replace the file at `ctt.data.csv.path`, then call
  `POST /ctt/rest/v1/load?serverBaseURL=<server>&reload=true`. No `Authorization` header is needed for CSV loads, and
  restarting CTT also works. While the file loads, proxied requests that need a lookup get
  `503 CTT_MAPPINGS_NOT_READY` with `Retry-After`.
* **Choosing a store.** With `ctt.data.store = memory`, the file is read on every start. With `persistent`, mappings that are
  already in the database are kept as they are, so start from an empty database when the mappings change.

#### Cloud URL and credentials
`ctt.cloudURL` is where the proxy forwards requests. It accepts a host name (`your-site.atlassian.net`) or a URL.
Set `ctt.proxy.cloudApiURL` only when requests must go to a different Jira Cloud API base URL.

**Service accounts** must call Jira through the API gateway `https://api.atlassian.com/ex/jira/{cloudId}/…`, not
`*.atlassian.net`. This also applies to API tokens created with scopes. Find the site's cloud ID and set it:

```
curl -s https://<site>/_edge/tenant_info          # {"cloudId":"<cloudId>"}
```
```
ctt.proxy.cloudApiURL = https://api.atlassian.com/ex/jira/<cloudId>
```

`ctt.cloudURL` stays the site URL (`https://<site>`); CTT still builds translated URLs on it.

Configure one Jira Cloud credential. Each property reads the environment variable in the second column when the property isn't set,
and can also reference any variable, e.g. `${MY_VAR}`:

| Property | Environment variable | Value |
|---|---|---|
| `ctt.proxy.cloud.authHeader` | `CTT_CLOUD_AUTH_HEADER` | The full header: `Basic <base64 of email:api-token>` or `Bearer <token>` |
| `ctt.proxy.cloud.email` + `ctt.proxy.cloud.apiToken` | `CTT_CLOUD_EMAIL` + `CTT_CLOUD_API_TOKEN` | Account email and API token. CTT builds the Basic header. |
| `ctt.proxy.cloud.bearerToken` | `CTT_CLOUD_BEARER_TOKEN` | Service-account scoped token or OAuth access token |
| `ctt.proxy.apiKey` | `CTT_PROXY_API_KEY` | Key callers must send in `X-CTT-Api-Key`. Without one the proxy refuses to start, unless `ctt.proxy.allowUnauthenticated=true` (trusted networks only). |

Credentials are never logged. CTT also never forwards the caller's own `Authorization` header to Jira Cloud.

With the `jcma` loader the proxy works the same way. Set `ctt.proxy.serverBaseURL` to the `serverBaseURL` used with
`/rest/v1/load`, and load the mappings before sending traffic.

#### Run it against your own sites (step by step)
In the steps below, `<jira-dc>` is your Jira DC base URL (e.g. `https://jira.example.com`), and `<site>` is your
Jira Cloud site (e.g. `your-site.atlassian.net`).

1. **Create a Jira Cloud API token.**
   1. Sign in at [id.atlassian.com/manage-profile/security/api-tokens](https://id.atlassian.com/manage-profile/security/api-tokens)
      as the Atlassian account CTT should act as. That account needs access to the Cloud site and the permissions your
      integrations need, for example browsing projects and editing issues.
   2. Select **Create API token**, enter a name (e.g. `ctt-edge-proxy`), choose an expiry date, and select **Create**.
      Use a plain API token. A token created with **Create API token with scopes**, like a service-account token, must
      be sent through the API gateway: `ctt.proxy.cloudApiURL = https://api.atlassian.com/ex/jira/<cloudId>`.
   3. Copy the token. It is shown only once. Keep it out of files, tickets and chats. If it leaks, revoke it on the
      same page.

2. **Set the environment variables** in the shell that will start CTT:

   ```
   export CTT_CLOUD_EMAIL='<email of the account that created the token>'
   printf 'Jira Cloud API token: '; read -rs CTT_CLOUD_API_TOKEN; echo; export CTT_CLOUD_API_TOKEN
   export CTT_PROXY_API_KEY="$(openssl rand -hex 24)"
   ```

   `read -rs` reads the pasted token without showing it or saving it in shell history. `CTT_PROXY_API_KEY` is the key
   integrations send in `X-CTT-Api-Key`.

3. **Check the token against Jira Cloud directly.** The response should be your account as JSON. A 401 means the email or
   token is wrong. The credentials reach curl on standard input, so they do not show up in the process list.

   ```
   printf 'user = "%s:%s"\n' "$CTT_CLOUD_EMAIL" "$CTT_CLOUD_API_TOKEN" | curl -s -K - "https://<site>/rest/api/2/myself"
   ```

4. **Get the ID mapping file.** Export it from JCMA on the Jira DC and save it as `~/work/id-mapping.csv`. Use a
   DC personal access token (Profile > Personal Access Tokens). The token is read without echo and reaches curl on
   standard input, so it stays out of the shell history and the process list. JCMA answers 202 while it generates the
   file. The download is kept only on 200, so run the `code=` and `echo` lines again after a minute until you get 200.
   Add `&invalidateCache=true` to `url` after a new migration.

   ```
   mkdir -p ~/work
   printf 'DC personal access token: '; read -rs DC_PAT; echo
   url="<jira-dc>/rest/migration/latest/report/id-mappings?cloudSiteUrl=https://<site>"
   tmp=$(mktemp)
   code=$(printf 'header = "Authorization: Bearer %s"\n' "$DC_PAT" | curl -s -K - -o "$tmp" -w '%{http_code}' "$url")
   echo "$code"; [ "$code" = 200 ] && mv "$tmp" ~/work/id-mapping.csv
   head -3 ~/work/id-mapping.csv    # entityType,serverId,cloudId ...
   unset DC_PAT
   ```

5. **Configure `application.properties`** in the directory you start CTT from. `~` is not expanded in this file, but
   `${user.home}` is:

   ```
   server.servlet.context-path=/ctt
   ctt.cloudURL = https://<site>
   ctt.data.loader = csv
   ctt.data.csv.path = ${user.home}/work/id-mapping.csv
   ctt.data.csv.serverBaseURL = <jira-dc>
   ctt.data.store = memory
   ctt.sendAnalytics = false
   ctt.proxy.enabled = true
   ctt.proxy.cloud.email = ${CTT_CLOUD_EMAIL}
   ctt.proxy.cloud.apiToken = ${CTT_CLOUD_API_TOKEN}
   ctt.proxy.apiKey = ${CTT_PROXY_API_KEY}
   ```

6. **Start CTT from the same shell**, with Java 17 (see [Build Process](#build-process)):

   ```
   mvn spring-boot:run
   ```

   Wait for `ID mappings ready: Loaded <n> ID mappings for <jira-dc> ...` in the log. If a variable is missing, start-up
   stops with `Could not resolve placeholder 'CTT_...'`.

7. **Validate.** Pick a migrated issue and a migrated project from the file, then call Jira Cloud through CTT using their
   **server** IDs:

   ```
   grep -m1 '^jira:issue,' ~/work/id-mapping.csv              # jira:issue,<server id>,<cloud id>
   grep -m1 '^jira/classic:project,' ~/work/id-mapping.csv

   curl -s "http://localhost:8080/ctt/rest/v1/server-to-cloud?serverBaseURL=<jira-dc>&entityType=jira:issue&serverId=<server id>"

   curl -s -i -H "X-CTT-Api-Key: $CTT_PROXY_API_KEY" \
     "http://localhost:8080/ctt/proxy/rest/api/2/issue/<server issue id>?fields=summary"

   curl -s -i -H "X-CTT-Api-Key: $CTT_PROXY_API_KEY" -H 'Content-Type: application/json' \
     -d '{"jql":"project = <server project id>","fields":["summary"],"maxResults":3}' \
     "http://localhost:8080/ctt/proxy/rest/api/2/search/jql"
   ```

   The issue call should return 200 with `X-CTT-Translated: true`. The body is the Cloud issue: its `key` is the same as on
   the DC, and its `id` is the cloud ID. The search uses Jira Cloud's `/search/jql` endpoint, because Cloud has removed
   `/search`. A server ID that is not in the file returns `422 CTT_UNMAPPED_ID`.

8. **After each incremental migration**, replace `~/work/id-mapping.csv` with the new file and refresh:

   ```
   curl -s -X POST -w '%{http_code}\n' "http://localhost:8080/ctt/rest/v1/load?serverBaseURL=<jira-dc>&reload=true"
   ```

   It returns 202 while loading; the log then shows `Loaded <n> ID mappings`.

#### Behaviour
* The caller's `Authorization` header (a DC PAT or DC basic auth) and its cookies are never forwarded. The
  `X-CTT-Api-Key` header, `X-Forwarded-*` headers and hop-by-hop headers are never forwarded either.
* `rest/api/2`, `rest/agile/1` and `rest/auth/1` are translated. `rest/api/latest` is treated as `rest/api/2`.
* Any other `/rest/...` path is forwarded unchanged, and the response carries `X-CTT-Translated: false`.
* Translation runs on JSON object bodies. Other bodies, such as attachments, are forwarded as is, with only the URL translated.
* Jira Cloud's status, headers and body are returned unchanged, including 429 with `Retry-After`. Redirects are not followed,
  and requests are never retried.
* **Unknown IDs fail the request.** If any server ID in the path, query, JQL or body has no mapping, CTT answers
  `422 CTT_UNMAPPED_ID` and lists every unknown ID. It does not forward the server ID, because server and cloud IDs
  overlap, so a forwarded server ID could address a different Cloud entity. Set `ctt.proxy.unmappedIds = passthrough`
  to forward such requests anyway; the IDs are then listed in the `X-CTT-Unmapped` response header (at most 20, with a
  trailing `...` when there are more) and counted in `X-CTT-Unmapped-Count`.
* CTT answers the following itself, and none of these requests is forwarded. The body has Jira's error shape plus a `ctt`
  object, and the code is also in the `X-CTT-Error` header:

  ```
  {"errorMessages":["CTT has no cloud ID for 1 server ID(s) in this request (jira:issue 20001). It was not forwarded to Jira Cloud."],
   "errors":{},
   "ctt":{"errorCode":"CTT_UNMAPPED_ID","unmappedIds":[{"entityType":"jira:issue","serverId":20001}]}}
  ```

  | Status | `X-CTT-Error` | Cause |
  |---|---|---|
  | 401 | `CTT_UNAUTHORIZED` | Missing or invalid `X-CTT-Api-Key` |
  | 413 | `CTT_BODY_TOO_LARGE` | Request body larger than `ctt.proxy.maxRequestBodyBytes` |
  | 422 | `CTT_UNMAPPED_ID` | A server ID has no mapping |
  | 422 | `CTT_UNTRANSLATABLE_REQUEST` | The request could not be parsed for translation |
  | 503 (+ `Retry-After`) | `CTT_MAPPINGS_NOT_READY` | Mappings are being loaded or refreshed |
  | 500 | `CTT_MAPPINGS_UNAVAILABLE` | Mappings were never loaded or failed to load. Call `/load` or fix the mapping file; retrying does not help. |
  | 502 | `CTT_CLOUD_UNREACHABLE` | Jira Cloud could not be reached |
  | 504 | `CTT_CLOUD_TIMEOUT` | Jira Cloud did not answer within `ctt.proxy.requestTimeoutSeconds` |

#### Authentication
| Hop | Today | Notes |
|---|---|---|
| Callers → CTT API (`/ctt/rest/v1/*`: load, lookups, sanitise) | **Open, no authentication.** | Run CTT on an internal network. Standard token-based authentication can be added if required. |
| Callers → CTT proxy (`/ctt/proxy/*`) | Shared API key in `X-CTT-Api-Key` (`ctt.proxy.apiKey`) | Without a key the proxy refuses to start unless `ctt.proxy.allowUnauthenticated=true`. The key is never forwarded. |
| CTT proxy → Jira Cloud | The Cloud credential CTT is configured with (see [Cloud URL and credentials](#cloud-url-and-credentials)) | Email + API token, a full `Authorization` header, or a bearer token, all from environment variables. Service accounts go through the API gateway. The caller's DC credentials are never sent to Cloud. |

#### Example payloads
**Cascading select (parent/child) custom field**

* To create the field on Jira DC: Administration > Issues > Custom fields > Create custom field > **Select List (cascading)**.
  Name it (e.g. `Region`), add it to the project's screens, then open its configuration, select **Edit Options**, add
  the parent options (`EMEA`), and select a parent to add its child options (`UK`, `DE`).
* To create it on Jira Cloud: Settings > Work items (Issues) > Fields > Custom fields > Create custom field >
  **Select List (cascading)**, with the same options.
* To find the field ID: `GET /rest/api/2/field` (look for `Region`). To find the option IDs, use `allowedValues` in
  create metadata (`GET /rest/api/2/issue/createmeta/<project>/issuetypes/<issueTypeId>`).

```
POST /rest/api/2/issue
{"fields":{"project":{"key":"PRJ"},"issuetype":{"name":"Task"},"summary":"Cascading test",
           "customfield_10200":{"value":"EMEA","child":{"value":"UK"}}}}

PUT /rest/api/2/issue/PRJ-1          (by option ID)
{"fields":{"customfield_10200":{"id":"10300","child":{"id":"10301"}}}}

PUT /rest/api/2/issue/PRJ-1          (update verb)
{"update":{"customfield_10200":[{"set":{"value":"EMEA","child":{"value":"DE"}}}]}}
```

Jira DC and Jira Cloud accept the same format. Through the proxy today, the custom field ID is translated but the
nested value is flattened (the parent is lost), so these payloads do not yet work (see [Limitations](#limitations)).

**Workflow transition**

```
GET  /rest/api/2/issue/PRJ-1/transitions                  # lists the transitions: {"id":"31","name":"Done",...}
POST /rest/api/2/issue/PRJ-1/transitions
{"transition":{"id":"31"},"update":{"labels":[{"add":"triaged"}],"comment":[{"add":{"body":"Closed by integration"}}]}}
```

IDs inside Jira workflows (statuses, transitions, and custom fields used in conditions, validators and post-functions)
are remapped automatically by the migration, within Jira, so workflows themselves need nothing from CTT. CTT only
matters for integrations outside Jira that call the transitions API. Through the proxy, a numeric issue ID in the
path is translated, and the transition ID is forwarded unchanged. That works when the migrated workflow kept its
transition IDs; check with `GET .../transitions` on Cloud.

#### Webhooks
Jira DC webhooks must be registered again on Jira Cloud, and their JQL filters still contain server IDs.

1. Export the DC webhooks (as a Jira DC administrator):

   ```
   curl -s -H "Authorization: Bearer <DC personal access token>" "<jira-dc>/rest/jira-webhook/1.0/webhooks" -o dc-webhooks.json
   ```

   ```
   [{"id":1,"name":"vkt test webhook","events":["jira:issue_updated","comment_created","worklog_updated"],
     "configuration":{"FILTERS":"issue = 10100 and vkt-release ~ \"Now\"","EXCLUDE_BODY":"false"},
     "url":"https://example.com/rest/webhooks/webhook1","active":true,"scopeType":"global"}]
   ```

2. Translate them. A planned CTT feature will read this file, translate the server IDs in each `FILTERS` JQL (here
   `issue = 10100` becomes the cloud ID), and write a new file in Jira Cloud's registration format. Until then, translate
   each filter with `GET /ctt/rest/v1/jql-sanitise?serverBaseURL=<jira-dc>` (the JQL as the request body).
3. Register the webhooks on Jira Cloud: Settings > System > WebHooks, or the webhooks REST API, using the translated JQL.
   Cloud delivers only to public HTTPS URLs, from Atlassian's IP ranges, and can sign deliveries with a secret.
4. Callbacks then carry **cloud** IDs (and `accountId` for users). Systems that store legacy IDs need to handle cloud IDs
   or be backfilled.

#### Limitations
* Translation quality is that of the existing API and URL sanitisation services. Known gaps are listed in
  [docs/edge-proxy-design.md](docs/edge-proxy-design.md) §1.6. They include custom fields inside `fields`, cascading-select
  values, string IDs, and arrays of objects.
* Response bodies are not translated, so they contain cloud IDs. Do not send those IDs back through the proxy (§4.3).
* Endpoints that no longer exist on Jira Cloud (for example `GET/POST /rest/api/2/search`, which returns 410) are not rewritten.
* Users (username → accountId) are not translated. Transition IDs sent by integrations, and webhook payloads, are
  passed as they are. IDs inside workflows are remapped by the migration itself.

## Documentation
[Cloud-Transition-Tools KB](https://confluence.atlassian.com/migrationkb/external-id-mapping-cloud-transition-tools-ctt-1456180780.html )

## Tests
All the unit tests can be run using below commands

* To run all tests `mvn test`
* To run specific tests `mvn test -Dtest=ClassName1,ClassName2`

## Contributions
Contributions to Cloud Transition Tools are welcome, in fact we are looking forward to it as multiple app/ vendor integrations can only
be solved by larger community/ vendor participation. It would best fit to the vendor to provide the integration fixes for their products
by using the APIs provided by CTT.

Please see [CONTRIBUTING.md](CONTRIBUTING.md) for details.

## License

Copyright (c) 2024 Atlassian US., Inc.
Apache 2.0 licensed, see [LICENSE](LICENSE) file.

[![With ❤️ from Atlassian](https://raw.githubusercontent.com/atlassian-internal/oss-assets/master/banner-cheers-light.png)](https://www.atlassian.com)
