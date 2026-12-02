-- Last block the approval listener fully processed, so a restart (or a WebSocket reconnect) catches up from there.
CREATE TABLE sync_checkpoint (
    sync_key              VARCHAR(100)             PRIMARY KEY,
    last_processed_block  BIGINT                   NOT NULL,
    updated_at            TIMESTAMP WITH TIME ZONE NOT NULL
);
