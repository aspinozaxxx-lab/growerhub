ALTER TABLE farm_execution ADD COLUMN reading_cursor VARCHAR(512);

CREATE TABLE auth_home_accounts (
    user_id INTEGER PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    cloud_subject INTEGER NOT NULL UNIQUE,
    offline_verifier TEXT
);

CREATE TABLE auth_home_login_requests (
    id UUID PRIMARY KEY,
    farm_id INTEGER NOT NULL REFERENCES farm_execution(farm_id) ON DELETE CASCADE,
    generation UUID NOT NULL,
    owner_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    challenge VARCHAR(64) NOT NULL,
    return_origin VARCHAR(255) NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    code_hash VARCHAR(64)
);
CREATE INDEX ix_home_login_expiry ON auth_home_login_requests(expires_at);
CREATE INDEX ix_home_login_farm ON auth_home_login_requests(farm_id);
