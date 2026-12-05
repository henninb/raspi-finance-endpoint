-- Per-card small-balance settings: the leftover amount a card issuer writes off
-- each cycle (posted as a "small balance payment" credit), the usual day of the
-- month it happens, and an optional default small charge used to keep the card
-- active (e.g. a $1.00 utility bill).
CREATE TABLE IF NOT EXISTS public.t_small_balance
(
    small_balance_id   BIGSERIAL PRIMARY KEY,
    account_id         BIGINT        NOT NULL REFERENCES public.t_account (account_id),
    owner              TEXT          NOT NULL,
    amount             NUMERIC(8, 2) NOT NULL DEFAULT 1.00,
    day_of_month       SMALLINT      NULL,
    charge_description TEXT          NULL,
    charge_category    TEXT          NULL,
    active_status      BOOLEAN       NOT NULL DEFAULT TRUE,
    date_added         TIMESTAMP     NOT NULL DEFAULT now(),
    date_updated       TIMESTAMP     NOT NULL DEFAULT now(),
    CONSTRAINT uk_small_balance_owner_account UNIQUE (owner, account_id),
    CONSTRAINT ck_small_balance_amount_positive CHECK (amount > 0),
    CONSTRAINT ck_small_balance_day_of_month CHECK (day_of_month BETWEEN 1 AND 31),
    CONSTRAINT ck_small_balance_charge_category_lowercase CHECK (charge_category = lower(charge_category))
);

CREATE INDEX IF NOT EXISTS idx_small_balance_owner ON public.t_small_balance (owner);

