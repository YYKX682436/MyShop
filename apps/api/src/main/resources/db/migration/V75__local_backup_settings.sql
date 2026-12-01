CREATE TABLE backup_settings (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    encrypted_password TEXT
);

INSERT INTO backup_settings (id) VALUES (1);
