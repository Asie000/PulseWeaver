-- PulseWeaver core schema: 10 tables, SQLite WAL (compatible with MySQL 8 type mappings)
PRAGMA journal_mode=WAL;
PRAGMA busy_timeout=10000;
PRAGMA foreign_keys=ON;

CREATE TABLE IF NOT EXISTS sources (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name VARCHAR(255) NOT NULL,
    type VARCHAR(32) NOT NULL DEFAULT 'RSS',
    url VARCHAR(1024) NOT NULL,
    category VARCHAR(64),
    base_weight REAL NOT NULL DEFAULT 1.0,
    etag VARCHAR(512),
    last_modified VARCHAR(255),
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    fail_count INTEGER NOT NULL DEFAULT 0,
    last_fetched_at BIGINT,
    created_at BIGINT NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_sources_url ON sources(url);

CREATE TABLE IF NOT EXISTS raw_articles (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    source_id INTEGER NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
    url VARCHAR(1024) NOT NULL,
    url_hash VARCHAR(64) NOT NULL,
    simhash VARCHAR(32),
    embedding_vector TEXT,
    title TEXT NOT NULL,
    content TEXT,
    author VARCHAR(255),
    category VARCHAR(64),
    published_at BIGINT,
    fetched_at BIGINT NOT NULL,
    event_id BIGINT REFERENCES events(id) ON DELETE SET NULL,
    process_status VARCHAR(32) NOT NULL DEFAULT 'FETCHED',
    noise_reason VARCHAR(255)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_articles_url_hash ON raw_articles(url_hash);
CREATE INDEX IF NOT EXISTS idx_articles_fetched_at ON raw_articles(fetched_at);
CREATE INDEX IF NOT EXISTS idx_articles_event ON raw_articles(event_id);
CREATE INDEX IF NOT EXISTS idx_articles_status ON raw_articles(process_status);

CREATE TABLE IF NOT EXISTS events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    topic_title TEXT NOT NULL,
    category VARCHAR(64),
    importance_score REAL NOT NULL DEFAULT 5.0,
    summary_json TEXT,
    centroid_vector TEXT,
    article_count INTEGER NOT NULL DEFAULT 0,
    status VARCHAR(32) NOT NULL DEFAULT 'NEW',
    source_weight REAL NOT NULL DEFAULT 1.0,
    preference_score REAL NOT NULL DEFAULT 5.0,
    breaking_triggered INTEGER NOT NULL DEFAULT 0,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_events_status_updated ON events(status, updated_at);
CREATE INDEX IF NOT EXISTS idx_events_created ON events(created_at);

CREATE TABLE IF NOT EXISTS event_timeline (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    event_id BIGINT NOT NULL REFERENCES events(id) ON DELETE CASCADE,
    delta_summary TEXT NOT NULL,
    cited_article_ids TEXT NOT NULL,
    happened_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_timeline_event ON event_timeline(event_id, happened_at);

CREATE TABLE IF NOT EXISTS push_jobs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name VARCHAR(255) NOT NULL,
    mode VARCHAR(32) NOT NULL DEFAULT 'DIGEST',
    cron_expr VARCHAR(64),
    channel VARCHAR(32) NOT NULL DEFAULT 'MOCK',
    target_id VARCHAR(255),
    filter_json TEXT,
    top_n INTEGER NOT NULL DEFAULT 6,
    dnd_range VARCHAR(32),
    enabled INTEGER NOT NULL DEFAULT 1,
    next_run_at BIGINT,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS push_deliveries (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    job_id BIGINT NOT NULL REFERENCES push_jobs(id) ON DELETE CASCADE,
    window_key VARCHAR(255) NOT NULL,
    event_id BIGINT NOT NULL,
    platform_msg_id VARCHAR(255),
    status VARCHAR(32) NOT NULL DEFAULT 'SENT',
    error_msg TEXT,
    retry_count INTEGER NOT NULL DEFAULT 0,
    sent_at BIGINT,
    batch_index INTEGER NOT NULL DEFAULT 1,
    batch_total INTEGER NOT NULL DEFAULT 1,
    duration_ms BIGINT NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_delivery_idem ON push_deliveries(job_id, window_key, event_id);
CREATE INDEX IF NOT EXISTS idx_delivery_job_time ON push_deliveries(job_id, sent_at);

CREATE TABLE IF NOT EXISTS push_bindings (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    channel VARCHAR(32) NOT NULL,
    platform_msg_id VARCHAR(255) NOT NULL,
    event_ids_json TEXT NOT NULL,
    pushed_at BIGINT NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_binding_msg ON push_bindings(platform_msg_id);

CREATE TABLE IF NOT EXISTS user_preferences (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id VARCHAR(128) NOT NULL DEFAULT 'default',
    dimension VARCHAR(32) NOT NULL,
    target_key VARCHAR(255) NOT NULL,
    weight REAL NOT NULL DEFAULT 0.0,
    is_blocked INTEGER NOT NULL DEFAULT 0,
    learned INTEGER NOT NULL DEFAULT 0,
    updated_at BIGINT NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_pref_user_dim_key ON user_preferences(user_id, dimension, target_key);

CREATE TABLE IF NOT EXISTS agent_traces (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    trace_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(128),
    user_query TEXT NOT NULL,
    pinned_event_id BIGINT,
    tool_calls_json TEXT,
    model_used VARCHAR(255),
    is_fallback INTEGER NOT NULL DEFAULT 0,
    tokens_in INTEGER NOT NULL DEFAULT 0,
    tokens_out INTEGER NOT NULL DEFAULT 0,
    latency_ms BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(32) NOT NULL DEFAULT 'SUCCESS',
    final_answer TEXT,
    created_at BIGINT NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_trace_id ON agent_traces(trace_id);
CREATE INDEX IF NOT EXISTS idx_trace_created ON agent_traces(created_at);

CREATE TABLE IF NOT EXISTS system_configs (
    config_key VARCHAR(128) PRIMARY KEY,
    config_value_enc TEXT NOT NULL,
    encrypted INTEGER NOT NULL DEFAULT 1,
    description TEXT,
    updated_at BIGINT NOT NULL
);

-- Idempotent cleanup for legacy databases created before foreign keys were declared (SQLite CREATE TABLE IF NOT EXISTS
-- does not retroactively add FKs, so services also clean relations transactionally).
DELETE FROM push_deliveries WHERE job_id NOT IN (SELECT id FROM push_jobs);
DELETE FROM event_timeline WHERE event_id NOT IN (SELECT id FROM events);
