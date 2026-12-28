# Hosted Wallet2 demo reset

Only the public demo in `waltid-eks`, namespace `identity-main`, uses this CronJob. Every Monday
at 02:00 UTC it deletes **all** demo accounts and wallet data, including newly created accounts.
This is a calendar reset, so a new account may last less than a week. The job does not revoke
already issued JWTs, erase browser storage, or remove backups.

The job shares the API pod's node and existing ReadWriteOnce claim. It opens the existing
`wallet2.db` for writing, takes a SQLite write lock, checks the Wallet2 table set and deletes in
foreign-key order. It checks for remaining rows and commits the reset date in the same
transaction. Concurrent writers may wait. An error rolls back the transaction, and another
Job in the same window cannot wipe newly registered accounts after a successful commit.
Review the table list when changing `Wallet2Tables`. A missing or new Wallet2 table stops the job.

## Rollout

1. Install and verify the collector and both reset alarms as described in
   `waltid-internal-tools/observability/README.md`. Confirm the signup notice appears on the
   hosted demo before the first scheduled reset.
2. Confirm the active context is `waltid-eks`, the API mounts `wallet-api2-data-volume-claim`
   and the persistence config still points to `/waltid-wallet-api2/data/wallet2.db`.
3. From the Identity root, validate the resources. Apply this overlay separately from normal
   service releases. **Applying it enables irreversible weekly deletion.**

```sh
dir=waltid-services/waltid-wallet-api2/k8s/demo-reset
python3 -B -m unittest discover -s "$dir"
kubectl -n identity-main apply --dry-run=server -k "$dir"
kubectl -n identity-main apply -k "$dir"
kubectl -n identity-main get cronjob wallet2-demo-reset
```

## Recovery

Check the latest Job and pod events, then check the reset container logs. Confirm the API pod
is running, the volume is writable and the schema matches. A Job can start up to ten minutes
late and run for at most ten minutes. A missing success signal can also mean the collector is
down. Check the Job result before considering a retry.

```sh
kubectl -n identity-main describe cronjob wallet2-demo-reset
job=$(kubectl -n identity-main get jobs --sort-by=.metadata.creationTimestamp -o name \
  | grep '^job.batch/wallet2-demo-reset-' | tail -1)
kubectl -n identity-main describe "$job"
kubectl -n identity-main logs "$job" -c reset
```

To pause future runs, patch the CronJob with
`kubectl -n identity-main patch cronjob wallet2-demo-reset -p '{"spec":{"suspend":true}}'`.
Suspension leaves any active Job running. Resolve the cause and resume with `suspend: false`.
The script rejects starts outside Monday 02:00–02:20 UTC. Do not move a missed wipe into
an unannounced time slot. Check the next scheduled Job and both alarms.
