-- Which AI assistant sends the "direct" visits (owner, 5 Dec 2026). Additive only.
-- The site the visitor came from, host only (no path, no query), so DIRECT and unknown sources can be checked later.
ALTER TABLE site_visit ADD COLUMN referrer_host VARCHAR(120);

-- A page read by an AI assistant's fetcher, as the website's server saw it: which bot, which page, when. Nothing about
-- any person is kept.
CREATE TABLE ai_fetch (
    id     BIGSERIAL PRIMARY KEY,
    bot    VARCHAR(40)  NOT NULL,
    path   VARCHAR(300) NOT NULL,
    at     TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_ai_fetch_at ON ai_fetch (at);
CREATE INDEX ix_ai_fetch_path_at ON ai_fetch (path, at);
