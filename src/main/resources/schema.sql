-- All money is in paise.
CREATE TABLE IF NOT EXISTS merchants(
  id bigserial PRIMARY KEY, name text NOT NULL, api_key_sha256 text UNIQUE, fee_bps int NOT NULL CHECK (fee_bps BETWEEN 0 AND 1000),
  settled_at timestamptz NOT NULL DEFAULT 'epoch');

CREATE TABLE IF NOT EXISTS payments(
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  merchant_id bigint NOT NULL REFERENCES merchants,
  order_ref text NOT NULL,
  amount bigint NOT NULL CHECK (amount > 0),
  fee bigint NOT NULL DEFAULT 0, gst bigint NOT NULL DEFAULT 0, refunded bigint NOT NULL DEFAULT 0,
  method text NOT NULL CHECK (method IN ('UPI','CARD','NETBANKING')),
  status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','SUCCESS','FAILED','EXPIRED')),
  bank_ref text UNIQUE,
  created_at timestamptz NOT NULL DEFAULT now(), paid_at timestamptz,
  expires_at timestamptz NOT NULL DEFAULT now() + interval '15 minutes',
  settlement_id bigint,
  UNIQUE (merchant_id, order_ref),
  CHECK (refunded BETWEEN 0 AND amount));
CREATE INDEX IF NOT EXISTS payments_to_settle ON payments(merchant_id, paid_at) WHERE status='SUCCESS' AND settlement_id IS NULL;

CREATE TABLE IF NOT EXISTS refunds(
  id bigserial PRIMARY KEY, payment_id uuid NOT NULL REFERENCES payments, key text NOT NULL,
  amount bigint NOT NULL CHECK (amount > 0), created_at timestamptz NOT NULL DEFAULT now(),
  settlement_id bigint, UNIQUE (payment_id, key));
CREATE INDEX IF NOT EXISTS refunds_to_settle ON refunds(payment_id) WHERE settlement_id IS NULL;

CREATE TABLE IF NOT EXISTS settlements(
  id bigserial PRIMARY KEY, merchant_id bigint NOT NULL REFERENCES merchants, cutoff timestamptz NOT NULL,
  payments int NOT NULL, gross bigint NOT NULL, fees bigint NOT NULL, gst bigint NOT NULL, refunds bigint NOT NULL,
  payout bigint NOT NULL CHECK (payout >= 0),
  carried bigint NOT NULL CHECK (carried <= 0),  -- what the merchant still owes, taken from the next payout
  UNIQUE (merchant_id, cutoff));

-- Every movement has two or more rows that add up to zero.
CREATE TABLE IF NOT EXISTS ledger(
  id bigserial PRIMARY KEY, txn text NOT NULL, account text NOT NULL, merchant_id bigint, amount bigint NOT NULL,
  UNIQUE (txn, account));
CREATE INDEX IF NOT EXISTS ledger_account ON ledger(account, merchant_id);
