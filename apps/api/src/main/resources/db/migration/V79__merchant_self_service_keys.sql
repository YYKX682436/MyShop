ALTER TABLE open_api_credentials
    ALTER COLUMN encrypted_secret DROP NOT NULL,
    ALTER COLUMN secret_suffix DROP NOT NULL,
    ADD CONSTRAINT open_api_credentials_secret_pair
        CHECK ((encrypted_secret IS NULL) = (secret_suffix IS NULL));
