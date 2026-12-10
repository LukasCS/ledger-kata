-- Money is whole pesos in a BIGINT. No fractions, no floating point.
CREATE TABLE IF NOT EXISTS account (
  id      TEXT PRIMARY KEY,
  opening BIGINT NOT NULL,
  balance BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS transfer (
  seq             BIGSERIAL PRIMARY KEY,
  id              UUID NOT NULL UNIQUE,
  -- The rule "one key, one transfer" is this UNIQUE. Two requests with the same key meet here, in the database,
  -- not in the memory of one server.
  idempotency_key TEXT NOT NULL UNIQUE,
  -- The key as the client sent it. In safe mode it equals idempotency_key. The audit counts by this one.
  client_key      TEXT NOT NULL,
  from_account    TEXT NOT NULL REFERENCES account (id),
  to_account      TEXT NOT NULL REFERENCES account (id),
  amount          BIGINT NOT NULL CHECK (amount > 0),
  status          TEXT NOT NULL CHECK (status IN ('PENDING', 'POSTED', 'REJECTED')),
  reason          TEXT,
  replays         INTEGER NOT NULL DEFAULT 0,
  created         TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS transfer_client_key ON transfer (client_key);

-- Double entry: every posted transfer is two rows that add up to zero.
CREATE TABLE IF NOT EXISTS entry (
  id          BIGSERIAL PRIMARY KEY,
  transfer_id UUID NOT NULL REFERENCES transfer (id),
  account_id  TEXT NOT NULL REFERENCES account (id),
  amount      BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS entry_account ON entry (account_id);
CREATE INDEX IF NOT EXISTS entry_transfer ON entry (transfer_id);

INSERT INTO account (id, opening, balance) VALUES
  ('ana', 100000, 100000), ('beto', 100000, 100000), ('caro', 100000, 100000), ('dani', 100000, 100000),
  ('eli', 100000, 100000), ('fede', 100000, 100000), ('gabi', 100000, 100000), ('hugo', 100000, 100000)
ON CONFLICT (id) DO NOTHING;
