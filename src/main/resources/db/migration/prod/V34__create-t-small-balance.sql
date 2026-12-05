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

-- Seed the cards that get small-balance write-offs. Rows are matched by
-- account name, so an account that does not exist in this database is skipped.
INSERT INTO public.t_small_balance (account_id, owner, amount, day_of_month, charge_description, charge_category)
SELECT a.account_id, a.owner, s.amount, s.day_of_month, s.charge_description, s.charge_category
FROM (VALUES ('discoverit_brian',         1.00, 6,    'city of ramsey', 'utilities'),  -- Discover 7676
             ('discover_kari',            1.00, 6,    'city of ramsey', 'utilities'),  -- Discover 7986
             ('discover_brian',           1.99, 5,    NULL,             NULL),         -- Discover 7407
             ('barclays-cash_brian',      1.00, NULL, NULL,             NULL),         -- Barclays 9171
             ('barclays-cash_kari',       1.00, NULL, NULL,             NULL),         -- Barclays 2868
             ('oldnavy_kari',             1.00, NULL, NULL,             NULL),         -- Old Navy 3708
             ('oldnavy_brian',            1.00, NULL, NULL,             NULL),         -- Old Navy 8978
             ('gap_kari',                 1.00, NULL, NULL,             NULL),         -- GAP 5591
             ('usbank-cash_brian',        1.00, NULL, 'curbside waste', 'garbage'),    -- US Bank 5137
             ('usbank-cash_kari',         1.00, NULL, NULL,             NULL),         -- US Bank 9361
             ('menards-big-card_brian',   1.00, 4,    NULL,             NULL),         -- Menards Big Card 0002
             ('capitalone-tmobile_brian', 1.00, NULL, NULL,             NULL))         -- Capital One T-Mobile 5992
         AS s(account_name_owner, amount, day_of_month, charge_description, charge_category)
         JOIN public.t_account a ON a.account_name_owner = s.account_name_owner
ON CONFLICT ON CONSTRAINT uk_small_balance_owner_account DO NOTHING;
