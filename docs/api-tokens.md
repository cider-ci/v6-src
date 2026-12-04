# API tokens

An API token lets a script or an agent act as a user without a browser
session. Users manage their tokens on their account page ("Manage API
tokens"); admins can manage those of any user.

## Use

Send the secret in the `Authorization` header, with the legacy `token`
scheme or as a bearer token, and ask for JSON:

```
curl -H 'Authorization: token <secret>' -H 'Accept: application/json' \
  https://ci.zhdk.cider-ci.com/jobs/
```

The paths are the ones the browser uses (the SPA fetches the same
resources as JSON), for example:

| Path | What |
|---|---|
| `/projects/` | projects |
| `/projects/<name>` | a project with its branches |
| `/projects/<name>/commits/<commit-id>/jobs` | the jobs of a commit |
| `/jobs/` | recent jobs (filters as in the UI, e.g. `?state=failed&project=<name>`) |
| `/projects/<name>/commits/<commit-id>/jobs/<job-id>` | a job with its tasks |
| `/projects/<name>/commits/<commit-id>/jobs/<job-id>/tasks/<task-id>` | a task with its trials |
| `/trials/<trial-id>` | a trial with its scripts |
| `/trials/<trial-id>/attachments/scripts/<script-key>` | a script's output |
| `/executors/` | executors (admin) |

Executor routes (`/executor/…`) use the executors' own tokens; an API
token is not accepted there.

## Scopes

A token acts as its user, within its scopes:

| Scope | Allows |
|---|---|
| `read` | safe requests (GET, HEAD): inspecting projects, commits, jobs, tasks, trials … |
| `write` | unsafe requests (POST, PATCH, DELETE): what the user can do in the UI (trigger, retry, abort, …) |
| `admin read` | the user's admin rights on safe requests (users, executors, settings, …) |
| `admin write` | the user's admin rights on unsafe requests |

`write` implies `read`, `admin read` implies `read`, `admin write` implies
`admin read` and `write`. Admin scopes can only be set by admins, and only
count while the user is an admin. For an agent that inspects the state of
the CI, `read` is enough.

A request outside the token's scopes gets `403`; an unknown, revoked or
expired token gets `401`.

## Lifecycle

- The secret is shown once, when the token is created; only its SHA-256
  hash is stored, the first five characters identify it in listings.
- Tokens expire after one year by default (configurable at creation, up
  to ten years); they can be revoked and deleted at any time.
- `last used` is updated at most once a minute.
- Tokens are managed with a browser session only: a request authenticated
  by a token cannot create, revoke or delete tokens.

Browser sessions take precedence: when a request carries both a valid
session cookie and a token header, the session is used.
