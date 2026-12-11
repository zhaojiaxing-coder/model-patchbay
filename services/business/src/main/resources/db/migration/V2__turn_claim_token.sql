ALTER TABLE turns ADD COLUMN claim_token VARCHAR(64);

UPDATE turns
SET claim_token = md5(random()::text)
WHERE claim_token IS NULL;

ALTER TABLE turns ALTER COLUMN claim_token SET NOT NULL;
