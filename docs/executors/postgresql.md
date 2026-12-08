# PostgreSQL on the executors

Executors with the `postgresql` trait run one ephemeral PostgreSQL instance
per configured major version (`ci_executor_trait_postgresql_versions`,
role `trait-postgresql`). On ZHdK: 15 and 18.

Per version `<ver>`:

| | |
|---|---|
| port | `54<ver>` (5415, 5418) |
| env in every trial script | `PG<ver>PORT`, `PG<ver>USER`, `PG<ver>PASSWORD`, `PG<ver>DATABASE` |
| binaries | `/usr/lib/postgresql/<ver>/bin` |
| trait | `postgresql <ver>` (plus the plain `postgresql`) |
| service | `cider-ci-trait-postgresql-<ver>` |

The role `ci-exec-user` (password `ci-exec-user`, superuser) and a database
of the same name exist in each instance; trust authentication on loopback
and the unix socket. The cluster is wiped and initialised again whenever the
service starts.

Only the default version's client binaries lead `PATH`
(`ci_executor_trait_postgresql_default_version`, 15 on ZHdK), so scripts that
just call `psql` or `pg_dump` get the version-15 tools. A project on another
version puts `/usr/lib/postgresql/<ver>/bin` in front itself (madek's
`pg_env_set` does this from `PGVERSION`) and connects to `$PG<ver>PORT`.

A task that needs a particular version should require its trait:

```yaml
traits:
  postgresql 18: true
```
