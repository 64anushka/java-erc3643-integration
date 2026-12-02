-- The listener now uses web3j's event flowable (it replays from a start block and re-installs dropped filters
-- itself): no separate checkpoint, and no source column (an event is either live or backfilled).
ALTER TABLE approval_events DROP COLUMN source;
DROP TABLE sync_checkpoint;
