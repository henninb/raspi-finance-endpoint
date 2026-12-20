-- V35: Allow 'nearest' as a billing cycle weekend shift.
-- 'nearest' moves a close date that lands on a weekend to the closest weekday:
-- Saturday back to Friday, Sunday forward to Monday (e.g. Connexus Energy).

ALTER TABLE public.t_account
    DROP CONSTRAINT IF EXISTS ck_billing_cycle_weekend_shift;

ALTER TABLE public.t_account
    ADD CONSTRAINT ck_billing_cycle_weekend_shift
        CHECK (billing_cycle_weekend_shift IN ('back', 'forward', 'back_sat_only', 'nearest'));
