# Private repositories

CIDER-CI itself never carries git credentials: a project's `git_url` is its
identity (shown in the UI, returned by the API, matched by the executors'
accepted-repositories lists, written as `origin` into the trials' working
trees), so a token must not be part of it. Credentials live in git's own
credential store of the service user, configured by the `git-credentials`
role on the server and on the executors:

```yaml
ci_git_credentials:
  - host: github.com
    username: x-access-token
    token: "{{ vault_github_fetch_token }}"   # read-only, "Contents" scope
```

With that:

- the **server** fetches private projects (`git fetch <git_url>` as the
  service user picks the credential up from `~/.git-credentials`);
- the **executor** verifies the commit on the real origin (`git ls-remote`),
  with `ci_executor_verify_origin` left on, and fetches private submodules
  from the hosts in `.gitmodules` without registering them as projects.

The token appears in `~/.git-credentials` (mode 0600) of the service user
only. On an executor the trials run as that user, so trial scripts could
read it: give such a token no more than read access to the repositories
the executor is meant to build, and keep the executor's accepted list
tight. It never shows up in the working tree's `origin`, in trial output
(git does not print credentials) or in backups.

Several hosts take several entries. Per-repository tokens are possible with
`path`, which turns on `credential.useHttpPath` for that host:

```yaml
  - host: github.com
    username: x-access-token
    token: "{{ vault_token_a }}"
    path: functional-swiss/leihs-sync
```

Rotation: change the token in the inventory and run the plays; the
project's `git_url` stays untouched. A fetch that fails (an expired token
answers 401 from GitHub) puts the project's fetch state on `error` with
git's message in `last_error`, visible on the project page.

SSH remotes (`git@github.com:...`) work the same way through the service
user's `~/.ssh` (a key, `known_hosts`; the executor role installs
`ci_executor_ssh_known_hosts`), but submodules declared with `https://`
URLs would then need `url.<ssh>.insteadOf` rewrites. The credential store
needs none of that, so prefer https with a token.
