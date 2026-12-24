-- Set when the owner starts to pay, which extends expires_at once.
ALTER TABLE reservation ADD COLUMN checkout_at timestamptz;
