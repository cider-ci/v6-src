# Exclusive global resources

A task can name resources of which at most one trial may be running at any
time, across all tasks, jobs, projects and executors (legacy parity). Deploy
jobs lock their target host this way, so two deploys never run Ansible or
`apt` on the same machine at once:

```yaml
task_defaults:
  exclusive_global_resources:
    zhdk-leihs-staging.ruby.zhdk.ch: true
```

Map form (`name: true` counts, `false` is ignored, inherited through
`task_defaults`) or list form (`[name, ...]`). Names are free text and
compared as written.

The lock is a dispatch rule: a pending trial is not dispatched while
another trial in state `dispatching` or `executing` belongs to a task that
shares one of its resource names. Nothing on the executor is involved; a
trial that is dispatched holds its resources until it ends. The task page
lists the resources and, while the task waits, which trial holds them.

Related but different: `exclusive_executor_resource` on a script serialises
scripts on one executor (e.g. `asdf-ruby` installs); it is enforced by the
executor, not by the dispatcher.
