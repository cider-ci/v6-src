# Executors: accepted signing keys (GPG and SSH)

An executor can be restricted to commits that are **signed with one of a
given set of keys**: GPG keys, SSH signing keys, or both. Like the accepted repositories, this keeps
untrusted code off an executor, with a different trust anchor: not where
the commit comes from, but who signed it.

## Configuration

The executor reads a YAML list of ASCII armored public keys from
`/etc/cider-ci/accepted-gpg-keys.yml` (or from the env variable
`CIDER_CI_EXECUTOR_ACCEPTED_GPG_KEYS`, YAML or JSON). With Ansible it is set
by `ci_executor_accepted_gpg_keys` (`deploy/roles/executor`):

```yaml
ci_executor_accepted_gpg_keys:
  - "{{ lookup('file', 'files/gpg/release-manager.asc') }}"
  - |
    -----BEGIN PGP PUBLIC KEY BLOCK-----
    ...
    -----END PGP PUBLIC KEY BLOCK-----
```

SSH signing keys (`git config gpg.format ssh`) go in a second list of
public key lines, `/etc/cider-ci/accepted-ssh-signing-keys.yml` (or the env
variable `CIDER_CI_EXECUTOR_ACCEPTED_SSH_SIGNING_KEYS`), with Ansible
`ci_executor_accepted_ssh_signing_keys`:

```yaml
ci_executor_accepted_ssh_signing_keys:
  - "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAI... jane@example.org"
```

- With **both lists empty** (or no files) any commit is accepted, signed or
  not.
- With keys in either list, a commit must be signed with one of them: a GPG
  primary key or one of its subkeys, or one of the SSH keys.
- A key that cannot be parsed, or a file that is not a list, accepts
  nothing (fail closed) and is shown on the executor's page.
- SSH signatures are verified with `ssh-keygen -Y verify` (OpenSSH 8.1 or
  newer, 8.2 for `sk-` keys). An executor with SSH keys but without a
  usable `ssh-keygen` accepts nothing and says so on its page, which also
  shows the OpenSSH version it reported.
- The files are re-read on every sync; no restart is needed.

For an SSH signature the executor requires: the key embedded in the
signature is one of the accepted keys, the namespace is `git`, the hash is
sha256 or sha512 (no SHA-1 RSA), and `ssh-keygen` confirms the signature
over the commit. Nothing from a git or ssh configuration takes part; an
error or a timeout counts as not verified.

## How it is enforced

**On the server.** The executor reports the fingerprints of its keys on
every sync. The server only dispatches a trial to the executor when the
job's commit was **verified** against one of them (`commits.signature_fingerprint`).

The server verifies a commit signature with the keys it knows: the GPG
keys and SSH signing keys of the user whose email address is the commit's
author or committer (added by hand or imported from GitHub, see
[github-sign-in.md](../github-sign-in.md)) and global keys. **A key given to
an executor must therefore also be known to the server**, otherwise no
commit is ever verified against it and nothing is dispatched. The
executor's page marks such keys as "unknown to the server".

**On the executor.** Before templates are rendered or any script runs, the
executor checks the signature of the checked out commit itself, with its
own keys as the only trust anchor. A commit that is not signed with an
accepted key makes the trial **fail** with an error, so a misconfigured or
compromised server cannot make the executor run code nobody with an
accepted key signed.

## Why a job is not dispatched

The commit, job and task pages show the commit's signature: unsigned,
signed with a GPG key that is not trusted, signed with an SSH key that is
not trusted (with its fingerprint, which the signature itself carries), or
signed by which key. The "Match executors" button lists the executors able
to run it, like the traits. An unsigned or untrusted commit is only run by
executors without accepted keys.

On the executors list the keys column shows "any" or the number of keys;
the executor's page lists the keys with type, fingerprint and owner.

## Caveats

- An executor running a version before SSH signatures were supported
  ignores the SSH list; a server before it matches no SSH key. Either way
  nothing unsigned gets through, SSH-signed commits just are not run.
- Verifying the signature is not the same as trusting the commit: the
  signer must be trusted to only sign what may run on the executor. Combine
  the keys with the accepted repositories and branches of a deploy
  executor as needed.
- The restriction applies to the job's commit only. Submodules are not
  checked.

## Related

- [accepted-repositories.md](accepted-repositories.md): restricting an
  executor by repository, branch and job.
- The executor's traits still have to match the task's traits.
