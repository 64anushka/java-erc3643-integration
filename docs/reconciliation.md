# Reconciliation Process

The reconciliation process compares the backend's local state with TREX deals on the EVM chain and the current platform
configuration. By default, it runs 30 seconds after startup and then hourly. It reads from the chain but never submits
transactions. Deal updates, findings, and checkpoints are stored locally in the database.

## Process

1. **Scan factory and gateway events:** The process reads factory and gateway logs in configurable block batches. The
   `factory-reconcile` checkpoint records the last fully processed block. The first scan starts at
   `app.reconcile.start-block`; if unset, it uses the saved deployment block of the factory or gateway.
2. **Check the platform:** Current contract reads verify, among other things, the factory/gateway relationship, the
   implementation and ID factories, the admin's deployer permission, and whether public deployments are enabled.
3. **Reconcile deals:** Factory events are joined to gateway events by transaction to identify the requester. Deals
   created by the admin are compared with local state. Unknown local deals are checked on-chain once; confirmed deals
   are saved so they do not need to be read again on every run. Deals created by other or unknown requesters are not
   imported.

If the RPC node cannot yet provide the required block, the run ends as `DEFERRED`. Errors are recorded as `FAILED`.
If neither a deployment block nor a start block is configured, a `NO_START_BLOCK` finding is created and scanning
continues from the current chain head. Existing deals from before that block will not be found automatically. To scan
historical blocks, set `RECONCILE_START_BLOCK` and reset the `factory-reconcile` checkpoint.

## Findings and repairs

Open findings are updated by type and subject instead of being duplicated on every run. When a finding's condition no
longer applies, it is marked `RESOLVED`. Automatic repairs are also recorded as resolved entries.

| Configuration | Default | Behavior |
|---|---|---|
| `app.reconcile.orphan-policy` | `flag` | For a saved deal with no contract code: create a finding (`flag`), ignore it (`ignore`), or delete it locally (`remove`). |
| `app.reconcile.details-policy` | `chain-wins` | Update differing on-chain fields locally (`chain-wins`) or only report them (`report-only`). Price and other off-chain data are preserved. |
| `app.reconcile.missing-policy` | `import` | Import an admin-created deal missing locally (`import`) or only report it (`report-only`). |

On import, available chain data such as the token name, symbol, supply limit, and whitelist are restored. The bond price
and the list of funded wallets cannot be reconstructed. An imported deal therefore has no price initially and can only
be used for settlement or cash approval after a price has been set.

## Triggering runs and checking status

- `POST /api/reconciliation/run` starts a manual run. If a deployment, mint, or settlement is in progress, the run is
  skipped and the endpoint returns HTTP `409`.
- `GET /api/reconciliation/last` returns the last run and all open findings.
- `GET /api/reconciliation/findings` returns findings, newest first. Optionally filter by `status=OPEN` or
  `status=RESOLVED`. Pagination uses `offset` and `size` (maximum 500 per request); for example,
  `?offset=500&size=500` returns findings 501-1000. Defaults are `offset=0&size=10`.
- `POST /api/reconciliation/deals/{token}/price` sets a positive price per bond, in whole cash tokens, for an imported
  deal.

Scheduling and scan settings are under `app.reconcile` in `application.yml`. They can be overridden with
`RECONCILE_ENABLED`, `RECONCILE_INTERVAL_MS`, `RECONCILE_INITIAL_DELAY_MS`, `RECONCILE_START_BLOCK`,
`RECONCILE_BATCH_SIZE`, and the three `RECONCILE_*_POLICY` variables. The tables for runs, findings, and confirmed
deals are created by the `V4__reconciliation.sql` migration.
